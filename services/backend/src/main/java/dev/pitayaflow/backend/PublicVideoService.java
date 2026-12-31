package dev.pitayaflow.backend;

import dev.pitayaflow.backend.community.CommunityReadCache;
import dev.pitayaflow.backend.community.DanmuRoomBroadcaster;
import dev.pitayaflow.backend.resilience.ArtifactCleanupService;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

/** Shared public MP4/MP3 publication lifecycle. Private interview media is never promoted. */
@Service
public final class PublicVideoService {
    private static final Logger log = LoggerFactory.getLogger(PublicVideoService.class);
    record Video(String id, long ownerId, String objectKey, String title, String sha256,
                 long size, long durationMs, long version, String status, String coverKey, Long coverVersion,
                 Integer videoWidth, Integer videoHeight, Double videoFps, String videoCodec, String audioCodec,
                 Integer audioSampleRate, Integer audioChannels, Boolean hasAudio, Integer avDurationDiffMs,
                 PublicMediaKind mediaKind) {
        Video(String id, long ownerId, String objectKey, String title, String sha256, long size, long durationMs,
                long version, String status, String coverKey, Long coverVersion) {
            this(id, ownerId, objectKey, title, sha256, size, durationMs, version, status, coverKey, coverVersion,
                    null, null, null, null, null, null, null, null, null, PublicMediaKind.MP4);
        }
        /** Stable field order; counters and cover are filled by the caller (no N+1 in list paths). */
        Map<String,Object> view(long playCount,long danmuCount,long danmuRevision) {
            var view=new LinkedHashMap<String,Object>();
            view.put("video_id",id);
            view.put("media_kind", mediaKind.name());
            view.put("owner_id",ownerId);
            view.put("title",title);
            view.put("duration_ms",durationMs);
            view.put("source_version",version);
            view.put("status",status);
            view.put("play_count",playCount);
            view.put("danmu_count",danmuCount);
            view.put("danmu_revision",danmuRevision);
            boolean visibleCover = "PUBLISHED".equals(status) && mediaKind == PublicMediaKind.MP4
                    && coverKey != null && !coverKey.isBlank() && coverVersion != null && coverVersion == version;
            view.put("cover_url", visibleCover ? "/api/v1/videos/"+id+"/cover?sourceVersion="+coverVersion : null);
            var streams = new LinkedHashMap<String,Object>();
            streams.put("video_width", videoWidth); streams.put("video_height", videoHeight);
            streams.put("video_fps", videoFps); streams.put("video_codec", videoCodec);
            streams.put("audio_codec", audioCodec); streams.put("audio_sample_rate", audioSampleRate);
            streams.put("audio_channels", audioChannels); streams.put("has_audio", hasAudio);
            streams.put("av_duration_diff_ms", avDurationDiffMs);
            view.put("media_streams", streams);
            view.put("has_audio", hasAudio);
            return view;
        }
    }
    private final JdbcTemplate db;
    private final ObjectStore objects;
    private final Probe probe;
    private final ProbeTempFiles tempFiles;
    private final TransactionTemplate transaction;
    private final CoverFrames covers;
    private final java.util.function.Consumer<String> uploadCommitObserver;
    private final java.util.function.Consumer<String> removeAckObserver;
    @Nullable
    private final ArtifactCleanupService artifactCleanup;
    @Nullable
    private final CommunityReadCache readCache;
    @Nullable
    private DanmuRoomBroadcaster danmuBroadcaster;
    @Nullable
    private MediaProcessGuard mediaProcessGuard;
    private final ScheduledExecutorService heartbeats=Executors.newScheduledThreadPool(1,task->{
        Thread thread=new Thread(task,"pf-public-video-upload-lease");thread.setDaemon(true);return thread;
    });
    @Autowired
    PublicVideoService(JdbcTemplate db,ObjectStore objects,Probe probe,ProbeTempFiles tempFiles,TransactionTemplate transaction,
                       CoverFrames covers,@Nullable ArtifactCleanupService artifactCleanup,@Nullable CommunityReadCache readCache) {
        this(db,objects,probe,tempFiles,transaction,key->{},key->{},covers,artifactCleanup,readCache);
    }
    PublicVideoService(JdbcTemplate db,ObjectStore objects,Probe probe,ProbeTempFiles tempFiles,TransactionTemplate transaction,
                       CoverFrames covers,@Nullable ArtifactCleanupService artifactCleanup) {
        this(db,objects,probe,tempFiles,transaction,key->{},key->{},covers,artifactCleanup,null);
    }
    PublicVideoService(JdbcTemplate db,ObjectStore objects,Probe probe,ProbeTempFiles tempFiles,TransactionTemplate transaction,
                       CoverFrames covers) {
        this(db,objects,probe,tempFiles,transaction,key->{},key->{},covers,null);
    }
    /** Test seam kept source-compatible: cover extraction is opt-in (disabled here). */
    PublicVideoService(JdbcTemplate db,ObjectStore objects,Probe probe,ProbeTempFiles tempFiles,TransactionTemplate transaction) {
        this(db,objects,probe,tempFiles,transaction,key->{},key->{},CoverFrames.disabled(),null);
    }
    PublicVideoService(JdbcTemplate db,ObjectStore objects,Probe probe,ProbeTempFiles tempFiles,TransactionTemplate transaction,
                       java.util.function.Consumer<String> uploadCommitObserver) {
        this(db,objects,probe,tempFiles,transaction,uploadCommitObserver,key->{},CoverFrames.disabled(),null);
    }
    PublicVideoService(JdbcTemplate db,ObjectStore objects,Probe probe,ProbeTempFiles tempFiles,TransactionTemplate transaction,
                       java.util.function.Consumer<String> uploadCommitObserver,java.util.function.Consumer<String> removeAckObserver) {
        this(db,objects,probe,tempFiles,transaction,uploadCommitObserver,removeAckObserver,CoverFrames.disabled(),null);
    }
    PublicVideoService(JdbcTemplate db,ObjectStore objects,Probe probe,ProbeTempFiles tempFiles,TransactionTemplate transaction,
                       java.util.function.Consumer<String> uploadCommitObserver,java.util.function.Consumer<String> removeAckObserver,
                       CoverFrames covers) {
        this(db,objects,probe,tempFiles,transaction,uploadCommitObserver,removeAckObserver,covers,null);
    }
    PublicVideoService(JdbcTemplate db,ObjectStore objects,Probe probe,ProbeTempFiles tempFiles,TransactionTemplate transaction,
                       java.util.function.Consumer<String> uploadCommitObserver,java.util.function.Consumer<String> removeAckObserver,
                       CoverFrames covers,@Nullable ArtifactCleanupService artifactCleanup) {
        this(db,objects,probe,tempFiles,transaction,uploadCommitObserver,removeAckObserver,covers,artifactCleanup,null);
    }
    PublicVideoService(JdbcTemplate db,ObjectStore objects,Probe probe,ProbeTempFiles tempFiles,TransactionTemplate transaction,
                       java.util.function.Consumer<String> uploadCommitObserver,java.util.function.Consumer<String> removeAckObserver,
                       CoverFrames covers,@Nullable ArtifactCleanupService artifactCleanup,@Nullable CommunityReadCache readCache) {
        this.db=db;this.objects=objects;this.probe=probe;this.tempFiles=tempFiles;this.transaction=transaction;
        this.uploadCommitObserver=uploadCommitObserver;this.removeAckObserver=removeAckObserver;this.covers=covers;
        this.artifactCleanup=artifactCleanup;this.readCache=readCache;
    }

    /** Optional because minimal test and maintenance contexts do not create native-process guards. */
    @Autowired(required = false)
    void setMediaProcessGuard(MediaProcessGuard mediaProcessGuard) {
        this.mediaProcessGuard = mediaProcessGuard;
    }

    @Autowired(required = false)
    void setDanmuBroadcaster(@Nullable DanmuRoomBroadcaster danmuBroadcaster) {
        this.danmuBroadcaster = danmuBroadcaster;
    }

    private Video row(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Video(rs.getString("id"),rs.getLong("owner_id"),rs.getString("object_key"),rs.getString("title"),
                rs.getString("content_sha256"),rs.getLong("size_bytes"),rs.getLong("duration_ms"),
                rs.getLong("source_version"),rs.getString("status"),
                rs.getString("cover_key"),rs.getObject("cover_version",Long.class),
                nullableInt(rs, "video_width"), nullableInt(rs, "video_height"), nullableDouble(rs, "video_fps"),
                nullableString(rs, "video_codec"), nullableString(rs, "audio_codec"),
                nullableInt(rs, "audio_sample_rate"), nullableInt(rs, "audio_channels"),
                nullableBoolean(rs, "has_audio"), nullableInt(rs, "av_duration_diff_ms"),
                PublicMediaKind.valueOf(rs.getString("media_kind")));
    }
    private static Integer nullableInt(java.sql.ResultSet rs, String column) { try { return rs.getObject(column, Integer.class); } catch (java.sql.SQLException ignored) { return null; } }
    private static Double nullableDouble(java.sql.ResultSet rs, String column) { try { return rs.getObject(column, Double.class); } catch (java.sql.SQLException ignored) { return null; } }
    private static String nullableString(java.sql.ResultSet rs, String column) { try { return rs.getString(column); } catch (java.sql.SQLException ignored) { return null; } }
    private static Boolean nullableBoolean(java.sql.ResultSet rs, String column) { try { return rs.getObject(column, Boolean.class); } catch (java.sql.SQLException ignored) { return null; } }
    Video owned(String id,long owner) {
        var rows=db.query("SELECT * FROM pf_public_video WHERE id=? AND owner_id=?",(rs,n)->row(rs),id,owner);
        if(rows.size()!=1)throw ApiError.missing();return rows.getFirst();
    }
    Video visible(String id) {
        var rows=db.query("SELECT * FROM pf_public_video WHERE id=? AND status='PUBLISHED'",(rs,n)->row(rs),id);
        if(rows.size()!=1)throw ApiError.missing();return rows.getFirst();
    }
    /**
     * PF-S3-02: one query for cards, counters read from the narrow pf_video_stats row (V16) instead
     * of aggregating pf_video_danmu / pf_video_play per request. A video without a stats row (only
     * possible for rows inserted outside upload) lists as zero.
     */
    private static final String LIST_COLUMNS =
            "SELECT v.*,COALESCE(s.play_total,0) AS plays,COALESCE(s.danmu_count,0) AS danmu,COALESCE(s.danmu_revision,0) AS danmu_revision "
            + "FROM pf_public_video v LEFT JOIN pf_video_stats s ON s.video_id=v.id ";
    /** Page size of /videos and /videos/mine; the query asks for one more row to know whether more exist. */
    static final int LIST_PAGE=100;
    /** The list query: published or one owner's, optionally after a (created_at, id) cursor, newest first. */
    static String listSql(boolean mine,boolean cursor) {
        return LIST_COLUMNS+"WHERE "+(mine?"v.owner_id=?":"v.status='PUBLISHED'")
                +(cursor?" AND (v.created_at<? OR (v.created_at=? AND v.id<?))":"")
                +" ORDER BY v.created_at DESC,v.id DESC LIMIT "+(LIST_PAGE+1);
    }
    /** One list page; the next cursor is the last returned row's (created_at, id) and is only set when more exist. */
    record Page(List<Map<String,Object>> items,boolean hasMore,Instant nextBeforeCreatedAt,String nextBeforeId) {}
    private record Listed(Map<String,Object> view,Instant createdAt,String id) {}
    Page publishedPage(Instant beforeCreatedAt,String beforeId) {return page(false,0,beforeCreatedAt,beforeId);}
    Page minePage(long owner,Instant beforeCreatedAt,String beforeId) {return page(true,owner,beforeCreatedAt,beforeId);}
    private Page page(boolean mine,long owner,Instant beforeCreatedAt,String beforeId) {
        boolean hasId=beforeId!=null&&!beforeId.isBlank();
        if((beforeCreatedAt==null)!=!hasId)throw ApiError.bad("beforeCreatedAt and beforeId must be given together");
        boolean cursor=beforeCreatedAt!=null;
        List<Object> args=new ArrayList<>();
        if(mine)args.add(owner);
        if(cursor){Timestamp at=Timestamp.from(beforeCreatedAt);args.add(at);args.add(at);args.add(beforeId);}
        List<Listed> rows=db.query(listSql(mine,cursor),(rs,n)->new Listed(card(rs),
                rs.getTimestamp("created_at").toInstant(),rs.getString("id")),args.toArray());
        boolean more=rows.size()>LIST_PAGE;
        List<Listed> kept=more?rows.subList(0,LIST_PAGE):rows;
        Listed last=more?kept.getLast():null;
        return new Page(kept.stream().map(Listed::view).toList(),more,last==null?null:last.createdAt(),last==null?null:last.id());
    }
    /** First page only; kept for callers that predate the cursor. */
    List<Map<String,Object>> published() {return publishedPage(null,null).items();}
    List<Map<String,Object>> mine(long owner) {return minePage(owner,null,null).items();}
    /** Status, version and counters come from one snapshot, just as for a published card. */
    Map<String, Object> publishedDetail(String id) {
        var rows = db.query(LIST_COLUMNS + "WHERE v.id=? AND v.status='PUBLISHED'",
                (rs, n) -> card(rs), id);
        if (rows.size() != 1) throw ApiError.missing();
        return rows.getFirst();
    }

    private Map<String, Object> card(java.sql.ResultSet rs) throws java.sql.SQLException {
        return row(rs).view(rs.getLong("plays"), rs.getLong("danmu"), rs.getLong("danmu_revision"));
    }

    /** Counters for write responses, including owner-only drafts. */
    Map<String,Object> viewFor(Video video) {
        var rows=db.queryForList("SELECT play_total,danmu_count,danmu_revision FROM pf_video_stats WHERE video_id=?",video.id());
        if(rows.isEmpty())return video.view(0,0,0);
        var row=rows.getFirst();
        return video.view(((Number)row.get("play_total")).longValue(),((Number)row.get("danmu_count")).longValue(),
                ((Number)row.get("danmu_revision")).longValue());
    }
    Map<String,Object> upload(long owner,String title,boolean rightsConfirmed,MultipartFile file) throws Exception {
        validate(title,rightsConfirmed,file);
        String id=UUID.randomUUID().toString(),key="public-video/"+id+"/1";
        Uploaded uploaded=storeFile(owner,id,key,file);
        insertDraft(owner,title,id,key,uploaded,draftId->{});
        return viewFor(owned(id,owner));
    }
    /** Caller owns the merged file. The session fence and draft must commit in the same transaction. */
    public String uploadChunkedDraft(long owner, String title, boolean rightsConfirmed, String filename,
                                    Path file, String expectedHash,
                                    java.util.function.Consumer<String> completeSession) throws Exception {
        validatePublication(title,rightsConfirmed);
        String id=UUID.randomUUID().toString(), key="public-video/"+id+"/1";
        Uploaded uploaded=storePath(owner,id,key,file,filename,MediaService.MAX_CHUNKED_UPLOAD_BYTES,expectedHash);
        insertDraft(owner,title,id,key,uploaded,completeSession);
        return id;
    }
    private void insertDraft(long owner,String title,String id,String key,Uploaded uploaded,
                             java.util.function.Consumer<String> completeSession) {
        try {
            transaction.executeWithoutResult(tx->{
                requireLiveIntent(key,uploaded.claimToken());
                db.update("INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at,video_width,video_height,video_fps,video_codec,audio_codec,audio_sample_rate,audio_channels,has_audio,av_duration_diff_ms,audio_stream_count,media_kind) VALUES(?,?,?,?,?,?,?,1,'DRAFT',NOW(3),?,?,?,?,?,?,?,?,?,?,?)",
                        id,owner,key,title.trim(),uploaded.sha256(),uploaded.size(),uploaded.durationMs(),
                        uploaded.videoWidth(),uploaded.videoHeight(),uploaded.videoFps(),uploaded.videoCodec(),uploaded.audioCodec(),
                        uploaded.audioSampleRate(),uploaded.audioChannels(),uploaded.hasAudio(),uploaded.avDurationDiffMs(),uploaded.audioStreamCount(),
                        uploaded.mediaKind().name());
                // PF-S3-02: the counters row exists from the start, so every later maintenance UPDATE hits one row.
                db.update("INSERT INTO pf_video_stats(video_id) VALUES(?)",id);
                completeSession.accept(id);
                deleteIntent(key,uploaded.claimToken());
                commitPendingWrite(uploaded.pendingWriteId(), id);
            });
            uploadCommitObserver.accept(key); // test seam for a committed write whose response acknowledgement is lost
        } catch(Exception failure) {
            reapOwnIntent(key,uploaded.claimToken());
            throw failure;
        }
    }
    Map<String,Object> replace(String id,long owner,long expectedVersion,String title,boolean rightsConfirmed,MultipartFile file) throws Exception {
        validate(title,rightsConfirmed,file);
        Video before=owned(id,owner);
        if(!"DRAFT".equals(before.status())&&!"PUBLISHED".equals(before.status()))throw ApiError.missing();
        if(expectedVersion!=before.version())throw ApiError.conflict("video source version changed");
        String key="public-video/"+id+"/"+(expectedVersion+1)+"-"+UUID.randomUUID();
        Uploaded uploaded=storeFile(owner,id,key,file);
        try {
            transaction.executeWithoutResult(tx->{
                requireLiveIntent(key,uploaded.claimToken());
                var rows=db.queryForList("SELECT owner_id,source_version,status,object_key,cover_key FROM pf_public_video WHERE id=? FOR UPDATE",id);
                if(rows.size()!=1 || ((Number)rows.getFirst().get("owner_id")).longValue()!=owner ||
                        ((Number)rows.getFirst().get("source_version")).longValue()!=expectedVersion ||
                        "WITHDRAWN".equals(rows.getFirst().get("status"))) {throw ApiError.conflict("video source version changed");}
                String old=(String)rows.getFirst().get("object_key");
                String oldCover=(String)rows.getFirst().get("cover_key");
                db.update("UPDATE pf_public_video SET object_key=?,title=?,content_sha256=?,size_bytes=?,duration_ms=?,video_width=?,video_height=?,video_fps=?,video_codec=?,audio_codec=?,audio_sample_rate=?,audio_channels=?,has_audio=?,av_duration_diff_ms=?,audio_stream_count=?,media_kind=?,source_version=source_version+1,"
                                + "evidence_revision=evidence_revision+1,comment_revision=comment_revision+1,status='DRAFT',"
                                + "rights_confirmed_at=NOW(3),cover_key=NULL,cover_version=NULL WHERE id=?",
                        key,title.trim(),uploaded.sha256(),uploaded.size(),uploaded.durationMs(),uploaded.videoWidth(),uploaded.videoHeight(),
                        uploaded.videoFps(),uploaded.videoCodec(),uploaded.audioCodec(),uploaded.audioSampleRate(),uploaded.audioChannels(),
                        uploaded.hasAudio(),uploaded.avDurationDiffMs(),uploaded.audioStreamCount(),uploaded.mediaKind().name(),id);
                try {
                    db.update("UPDATE pf_video_mode_report SET status='STALE',updated_at=CURRENT_TIMESTAMP(3) "
                            + "WHERE video_id=? AND source_version=? AND status IN ('READY','PARTIAL')", id, expectedVersion);
                } catch (org.springframework.jdbc.BadSqlGrammarException unavailable) {
                    log.debug("mode_report_stale_update_skipped type={}", unavailable.getClass().getSimpleName());
                }
                db.update("DELETE FROM pf_video_embedding WHERE video_id=? AND source_version=?", id, expectedVersion);
                enqueueRetiredKeyframes(id, expectedVersion);
                if (artifactCleanup != null) {
                    if (old != null && !old.isBlank()) {
                        artifactCleanup.enqueueCleanup("PUBLIC_VIDEO", id, "MINIO", old);
                    }
                    if (oldCover != null && !oldCover.isBlank()) {
                        artifactCleanup.enqueueCleanup("PUBLIC_VIDEO", id, "MINIO", oldCover);
                    }
                } else {
                    db.update("INSERT INTO pf_video_retired_object(object_key) VALUES(?)", old);
                    if (oldCover != null) {
                        db.update("INSERT INTO pf_video_retired_object(object_key) VALUES(?)", oldCover);
                    }
                }
                deleteIntent(key,uploaded.claimToken());
                commitPendingWrite(uploaded.pendingWriteId(), id);
            });
        } catch(Exception failure) {
            reapOwnIntent(key,uploaded.claimToken());
            throw failure;
        }
        // Keep pf_video_stats updates outside the pf_public_video FOR UPDATE transaction to prevent AB-BA deadlocks.
        try {
            db.update("UPDATE pf_video_stats SET comment_count=0 WHERE video_id=?", id);
        } catch (org.springframework.jdbc.BadSqlGrammarException ignored) {
            // Partial schema test fixtures.
        }
        if (readCache != null) {
            readCache.evictPublicSearch();
            readCache.evictFeedAndTrending();
            readCache.evictUserSpace(owner);
            readCache.evictDanmuDensity(id, expectedVersion);
            readCache.evictComments(id);
            readCache.evictRelated(id);
        }
        if (artifactCleanup == null) {
            reapRetired();
        }
        return viewFor(owned(id,owner));
    }
    private record Uploaded(String sha256,long size,long durationMs,String claimToken,@Nullable String pendingWriteId,
            Integer videoWidth,Integer videoHeight,Double videoFps,String videoCodec,String audioCodec,
            Integer audioSampleRate,Integer audioChannels,Boolean hasAudio,Integer avDurationDiffMs,Integer audioStreamCount,
            PublicMediaKind mediaKind) {}
    private Uploaded storeFile(long owner,String videoId,String key,MultipartFile file) throws Exception {
        var temp=tempFiles.create();Exception primary=null;
        try {
            try(InputStream input=file.getInputStream()){Files.copy(input,temp,java.nio.file.StandardCopyOption.REPLACE_EXISTING);}
            return storePath(owner,videoId,key,temp,file.getOriginalFilename(),MediaService.MAX_UPLOAD_BYTES,null);
        } catch(Exception failure){primary=failure;throw failure;}
        finally{tempFiles.cleanup(temp,primary);}
    }
    private Uploaded storePath(long owner,String videoId,String key,Path temp,@Nullable String filename,long limit,
                               @Nullable String expectedHash) throws Exception {
        long size=Files.size(temp);
        if(size<1||size>limit)throw ApiError.bad("invalid video size");
        var details=probe.inspect(temp,Duration.ofSeconds(12));
        PublicMediaKind mediaKind = PublicMediaKind.inspect(filename, details);
        long duration=Math.round(((Number)details.get("duration_seconds")).doubleValue()*1000);
        if(duration<1||duration>MediaService.MAX_DURATION_MS)throw ApiError.bad("invalid video duration");
        String sha=MediaService.sha256File(temp);
        if(expectedHash!=null&&!expectedHash.equals(sha))throw ApiError.conflict("UPLOAD_DIGEST_MISMATCH");
        String token=UUID.randomUUID().toString();
        db.update("INSERT INTO pf_object_intent(object_key,state,claim_token,lease_until) VALUES(?,'UPLOADING',?,DATE_ADD(NOW(3),INTERVAL 30 SECOND))",key,token);
        String pendingWriteId = artifactCleanup == null ? null
                : artifactCleanup.registerPendingWrite(owner, "PUBLIC_VIDEO", videoId, "MINIO", key, 300);
        AtomicBoolean leaseLost=new AtomicBoolean();
        ScheduledFuture<?> heartbeat=heartbeats.scheduleWithFixedDelay(()->{
            try {
                if(db.update("UPDATE pf_object_intent SET lease_until=DATE_ADD(NOW(3),INTERVAL 30 SECOND),updated_at=NOW(3) WHERE object_key=? AND claim_token=? AND state='UPLOADING' AND lease_until>NOW(3)",key,token)==0) {
                    leaseLost.set(true);
                }
            } catch(Exception error){leaseLost.set(true);}
        },5,5,TimeUnit.SECONDS);
        try {
            objects.put(key,temp);
            if(leaseLost.get())throw ApiError.conflict("public video upload qualification expired");
            Integer diff=integer(details.get("av_duration_diff_ms"));
            return new Uploaded(sha,size,duration,token,pendingWriteId,
                    integer(details.get("video_width")), integer(details.get("video_height")),
                    decimal(details.get("video_fps")), textOrNull(details.get("video_codec")),
                    textOrNull(details.get("audio_codec")), integer(details.get("audio_sample_rate")),
                    integer(details.get("audio_channels")), booleanOrNull(details.get("has_audio")),
                    diff!=null&&diff>=0 ? diff : null,integer(details.get("audio_stream_count")), mediaKind);
        } catch(Exception failure){
            reapOwnIntent(key,token);
            throw failure;
        } finally {heartbeat.cancel(true);}
    }
    private static Integer integer(Object value) { return value instanceof Number number ? number.intValue() : null; }
    private static Double decimal(Object value) { return value instanceof Number number ? number.doubleValue() : null; }
    private static String textOrNull(Object value) { return value == null ? null : String.valueOf(value); }
    private static Boolean booleanOrNull(Object value) { return value instanceof Boolean bool ? bool : null; }
    private void commitPendingWrite(@Nullable String writeId, String videoId) {
        if (artifactCleanup == null || writeId == null) {
            return;
        }
        artifactCleanup.commitWrite(writeId);
    }
    private void requireLiveIntent(String key,String token) {
        var rows=db.queryForList("SELECT state,claim_token,lease_until>NOW(3) AS live FROM pf_object_intent WHERE object_key=? FOR UPDATE",key);
        if(rows.size()!=1||!"UPLOADING".equals(rows.getFirst().get("state"))||!token.equals(rows.getFirst().get("claim_token"))||
                ((Number)rows.getFirst().get("live")).intValue()!=1) {throw ApiError.conflict("public video upload qualification expired");}
    }
    private void deleteIntent(String key,String token) {
        if(db.update("DELETE FROM pf_object_intent WHERE object_key=? AND claim_token=? AND state='UPLOADING'",key,token)!=1) {
            throw ApiError.conflict("public video upload qualification changed");
        }
    }
    private void reapOwnIntent(String key,String token) {
        try {if(claimIntentForReap(key,token,false))reapIntent(key);}
        catch(Exception ignored){log.warn("public_video_object_reap_retry exception_type={}",ignored.getClass().getSimpleName());}
    }
    void reconcileObjectIntents() {
        db.update("DELETE FROM pf_object_intent WHERE state='REMOVED' AND removed_at<DATE_SUB(NOW(3),INTERVAL 2 MINUTE) AND object_key LIKE 'public-video/%'");
        for(String key:db.queryForList("SELECT object_key FROM pf_object_intent WHERE object_key LIKE 'public-video/%' AND (state IN ('REAPING','REMOVED') OR (state='UPLOADING' AND (lease_until IS NULL OR lease_until<NOW(3)))) ORDER BY updated_at,object_key LIMIT 100",String.class)) {
            try {if(claimIntentForReap(key,null,true))reapIntent(key);}
            catch(Exception error){log.warn("public_video_object_reap_retry exception_type={}",error.getClass().getSimpleName());}
        }
    }
    private boolean claimIntentForReap(String key,String token,boolean expiredOnly) {
        return Boolean.TRUE.equals(transaction.execute(tx->{
            var rows=db.queryForList("SELECT state,claim_token,COALESCE(lease_until>NOW(3),0) AS live FROM pf_object_intent WHERE object_key=? FOR UPDATE",key);
            if(rows.size()!=1)return false;
            var row=rows.getFirst();
            if(token!=null&&!token.equals(row.get("claim_token")))return false;
            Integer refs=db.queryForObject("SELECT (SELECT COUNT(*) FROM pf_public_video WHERE object_key=?)+(SELECT COUNT(*) FROM pf_media WHERE object_key=?)",Integer.class,key,key);
            if(refs>0){db.update("DELETE FROM pf_object_intent WHERE object_key=?",key);return false;}
            if("UPLOADING".equals(row.get("state"))) {
                if(expiredOnly&&((Number)row.get("live")).intValue()==1)return false;
                db.update("UPDATE pf_object_intent SET state='REAPING',updated_at=NOW(3) WHERE object_key=? AND state='UPLOADING'",key);
                return true;
            }
            return "REAPING".equals(row.get("state"))||"REMOVED".equals(row.get("state"));
        }));
    }
    private void reapIntent(String key) throws Exception {
        objects.remove(key);
        removeAckObserver.accept(key); // test seam for a delete whose acknowledgement is lost
        db.update("UPDATE pf_object_intent SET state='REMOVED',removed_at=COALESCE(removed_at,NOW(3)),updated_at=NOW(3) WHERE object_key=? AND state IN ('REAPING','REMOVED')",key);
    }
    @PreDestroy void stopHeartbeats(){heartbeats.shutdownNow();}
    private static void validate(String title,boolean rightsConfirmed,MultipartFile file) {
        validatePublication(title,rightsConfirmed);
        if(file==null||file.isEmpty()||file.getSize()>MediaService.MAX_UPLOAD_BYTES)throw ApiError.bad("invalid video size");
    }
    public static void validatePublication(String title,boolean rightsConfirmed) {
        if(!rightsConfirmed)throw ApiError.bad("explicit publication rights required");
        if(title==null||title.isBlank()||title.strip().length()>120)throw ApiError.bad("invalid title");
    }
    void publish(String id,long owner,long version) {
        var draft=owned(id,owner);
        if(draft.version()!=version)throw ApiError.conflict("video source version changed");
        if(!"DRAFT".equals(draft.status()))throw ApiError.conflict("video is not draft");
        // Admission relies on the probed source and attestation. No recognition work is scheduled.
        if(!draft.objectKey().startsWith("public-video/"+id+"/") || draft.size()<1 || draft.durationMs()<1
                || draft.durationMs()>MediaService.MAX_DURATION_MS || draft.title().isBlank()) {
            throw ApiError.conflict("video source unavailable");
        }
        // Keep object storage I/O outside the lock. A concurrent replacement invalidates the check below.
        long storedBytes;
        try { storedBytes=objects.size(draft.objectKey()); }
        catch(Exception unavailable) {
            log.warn("video_source_check_failed video_id={} type={}",id,unavailable.getClass().getSimpleName());
            throw ApiError.serviceUnavailable("VIDEO_SOURCE_CHECK_UNAVAILABLE");
        }
        if(storedBytes!=draft.size())throw ApiError.conflict("video source unavailable");
        transaction.executeWithoutResult(tx->{
            var rows=db.queryForList("SELECT owner_id,source_version,status,rights_confirmed_at,object_key "
                    + "FROM pf_public_video WHERE id=? FOR UPDATE",id);
            if(rows.size()!=1||((Number)rows.getFirst().get("owner_id")).longValue()!=owner)throw ApiError.missing();
            if(((Number)rows.getFirst().get("source_version")).longValue()!=version
                    || !draft.objectKey().equals(rows.getFirst().get("object_key")))throw ApiError.conflict("video source version changed");
            if(!"DRAFT".equals(rows.getFirst().get("status")))throw ApiError.conflict("video is not draft");
            if(rows.getFirst().get("rights_confirmed_at")==null)throw ApiError.bad("explicit publication rights required");
            db.update("UPDATE pf_public_video SET status='PUBLISHED' WHERE id=?",id);
        });
        // Best-effort: a failed cover never blocks a successful publication.
        if (draft.mediaKind() == PublicMediaKind.MP4) {
            generateCover(id, version);
        }
        if (readCache != null) {
            readCache.evictPublicSearch();
            readCache.evictFeedAndTrending();
            readCache.evictUserSpace(owner);
        }
    }
    /**
     * Extracts one JPEG frame (10% of duration, fallback first frame) into the private bucket.
     * Only runs for an already PUBLISHED public video; private media is never read here.
     * Any failure leaves cover_key NULL and is logged — publish stays successful.
     */
    private void generateCover(String id,long version) {
        if(!covers.enabled())return;
        Path source=null,target=null,work=null;
        try {
            var rows=db.queryForList("SELECT object_key,duration_ms FROM pf_public_video WHERE id=? AND source_version=? AND status='PUBLISHED'",id,version);
            if(rows.size()!=1)return;
            String objectKey=(String)rows.getFirst().get("object_key");
            long duration=((Number)rows.getFirst().get("duration_ms")).longValue();
            source=tempFiles.create();
            // ffmpeg picks the muxer from the extension; a name-less temp file would fail.
            work=Files.createTempDirectory("pf-cover-");
            target=work.resolve("cover.jpg");
            objects.copyTo(objectKey,source,MediaService.MAX_CHUNKED_UPLOAD_BYTES);
            long at=Math.max(0,Math.round(duration*0.10));
            boolean rendered = renderCover(source, target, at);
            if(!rendered){log.warn("cover_unavailable video={} version={}",id,version);return;}
            String coverKey="public-video/"+id+"/cover/"+version;
            objects.put(coverKey,target);
            int updated=db.update("UPDATE pf_public_video SET cover_key=?,cover_version=? WHERE id=? AND source_version=? AND status='PUBLISHED'",
                    coverKey,version,id,version);
            if(updated!=1)objects.remove(coverKey); // replaced concurrently: do not serve a stale cover
        } catch(Exception error) {
            log.warn("cover_generation_failed video={} version={} type={}",id,version,error.getClass().getSimpleName());
        } finally {
            tempFiles.cleanup(source,null);
            tempFiles.cleanup(target,null);
            if(work!=null) {
                try(var paths=Files.walk(work)) {
                    for(Path path:paths.sorted(java.util.Comparator.reverseOrder()).toList())Files.deleteIfExists(path);
                } catch(Exception cleanupError) {
                    log.debug("cover_temp_cleanup_skipped work={} type={}",work,cleanupError.getClass().getSimpleName());
                }
            }
        }
    }

    private boolean renderCover(Path source, Path target, long atMs) throws Exception {
        if (mediaProcessGuard == null) {
            boolean rendered = covers.render(source, target, atMs);
            return rendered || covers.render(source, target, 0);
        }
        return mediaProcessGuard.withFfmpegPermit(() -> {
            boolean rendered = covers.render(source, target, atMs);
            return rendered || covers.render(source, target, 0);
        });
    }
    void withdraw(String id,long owner,long version) {
        transaction.executeWithoutResult(tx->{
            // PF-LV-13 / S3-03 R3: the cleanup below deletes only question rows, which no danmu send or
            // counted play ever locks, so this path still takes the video row alone and never the
            // statistics row (no "video row → statistics row" order). Taking the statistics row here would
            // queue withdraw behind every concurrent send (DanmuWriteStorageTest measured P95 1281 ms).
            var rows=db.queryForList("SELECT owner_id,source_version,status,object_key,cover_key FROM pf_public_video WHERE id=? FOR UPDATE",id);
            if(rows.size()!=1||((Number)rows.getFirst().get("owner_id")).longValue()!=owner)throw ApiError.missing();
            if(((Number)rows.getFirst().get("source_version")).longValue()!=version)throw ApiError.conflict("video source version changed");
            if(!"PUBLISHED".equals(rows.getFirst().get("status")))throw ApiError.conflict("video is not published");
            String objectKey = (String) rows.getFirst().get("object_key");
            String coverKey = (String) rows.getFirst().get("cover_key");
            db.update("UPDATE pf_public_video SET status='WITHDRAWN',evidence_revision=evidence_revision+1,"
                    + "comment_revision=comment_revision+1 WHERE id=?",id);
            try {
                db.update("UPDATE pf_video_mode_report SET status='STALE',updated_at=CURRENT_TIMESTAMP(3) "
                        + "WHERE video_id=? AND source_version=? AND status IN ('READY','PARTIAL')", id, version);
            } catch (org.springframework.jdbc.BadSqlGrammarException unavailable) {
                log.debug("mode_report_withdraw_stale_update_skipped type={}", unavailable.getClass().getSimpleName());
            }
            deleteQuestionAnswers(id);
            db.update("DELETE FROM pf_course_note WHERE video_id=?", id);
            db.update("DELETE FROM pf_video_embedding WHERE video_id=? AND source_version=?", id, version);
            try {
                db.update("DELETE FROM pf_course_series_item WHERE video_id=?", id);
            } catch (Exception ignored) {
                // Schema without series table in minimal unit stubs.
            }
            enqueueRetiredKeyframes(id, version);
            if (artifactCleanup != null) {
                if (objectKey != null && !objectKey.isBlank()) {
                    artifactCleanup.enqueueCleanup("PUBLIC_VIDEO", id, "MINIO", objectKey);
                }
                if (coverKey != null && !coverKey.isBlank()) {
                    artifactCleanup.enqueueCleanup("PUBLIC_VIDEO", id, "MINIO", coverKey);
                }
            }
        });
        // 加入外层事务时，必须等外层提交后才能断开订阅并清理缓存。
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    onWithdrawCommitted(id, owner, version);
                }
            });
            return;
        }
        onWithdrawCommitted(id, owner, version);
    }

    private void onWithdrawCommitted(String id, long owner, long version) {
        if (danmuBroadcaster != null) {
            danmuBroadcaster.closeRoomOnWithdraw(id, version);
        }
        if (readCache != null) {
            readCache.evictPublicSearch();
            readCache.evictFeedAndTrending();
            readCache.evictUserSpace(owner);
            readCache.evictDanmuDensity(id, version);
            readCache.evictComments(id);
            readCache.evictRelated(id);
        }
    }
    /**
     * PF-LV-13: a withdrawn video takes its question threads, turns and feedback with it, children first,
     * under the video row lock. Question admission and publication lock the video row shared before any
     * question row, so they wait for this transaction instead of crossing it. An attempt still running
     * fails at its next lease renewal (VIDEO_WITHDRAWN) and has no turn row left to publish into.
     */
    private void deleteQuestionAnswers(String id) {
        int feedback=db.update("DELETE f FROM pf_video_qa_feedback f JOIN pf_video_qa_turn t ON t.id=f.turn_id JOIN pf_video_qa_thread h ON h.id=t.thread_id WHERE h.video_id=?",id);
        int turns=db.update("DELETE t FROM pf_video_qa_turn t JOIN pf_video_qa_thread h ON h.id=t.thread_id WHERE h.video_id=?",id);
        int threads=db.update("DELETE FROM pf_video_qa_thread WHERE video_id=?",id);
        if(threads>0)log.info("video_qa_withdraw_cleanup video_id={} threads={} turns={} feedback={}",id,threads,turns,feedback);
    }
    /** Version-bound cover lookup; anything else (withdrawn, stale version, missing) is a 404. */
    String coverKey(String id,long version) {
        var rows=db.queryForList("SELECT cover_key,cover_version FROM pf_public_video WHERE id=? AND status='PUBLISHED'",id);
        if(rows.size()!=1)throw ApiError.missing();
        Object key=rows.getFirst().get("cover_key"),stored=rows.getFirst().get("cover_version");
        if(key==null||stored==null||((Number)stored).longValue()!=version)throw ApiError.missing();
        return (String)key;
    }
    byte[] coverBytes(String key) {
        try {
            return objects.get(key);
        } catch (ObjectStore.BucketUnavailableException unavailable) {
            log.warn("public_cover_bucket_unavailable key={} type={}", key, unavailable.getClass().getSimpleName());
            throw ApiError.serviceUnavailable("SERVICE_UNAVAILABLE");
        } catch (Exception error) {
            throw ApiError.missing();
        }
    }
    /**
     * Deduplicated play counter: the same user/video pair counts at most once per 10 minutes.
     * Counting is best-effort and must never fail playback; no IP, no user agent, no profile.
     *
     * <p>PF-S3-02: the play row and pf_video_stats.play_total change in one transaction. Counted plays
     * of one video take the stats row lock first, so the total is recomputed from pf_video_play under
     * that lock and a corrupted total heals on the next counted play. A missing stats row fails the
     * whole transaction (the play row is not written either); playback itself is unaffected.
     */
    private void enqueueRetiredKeyframes(String videoId, long version) {
        if (artifactCleanup == null) {
            return;
        }
        try {
            List<String> keys = db.queryForList(
                    "SELECT DISTINCT thumbnail_object_key FROM pf_video_segment "
                            + "WHERE video_id = ? AND source_version = ? AND source_type = 'VISUAL' AND thumbnail_object_key IS NOT NULL",
                    String.class, videoId, version);
            for (String kfKey : keys) {
                if (kfKey != null && !kfKey.isBlank()) {
                    artifactCleanup.enqueueCleanup("VIDEO_KEYFRAME", videoId, "MINIO", kfKey);
                }
            }
        } catch (Exception ignored) {
            // Best-effort cleanup for schemas or unit test mocks without thumbnail_object_key.
        }
    }

    void recordPlay(String id,long userId) {
        try {
            // Lock-free PK pre-check: 95%+ of Range 206 streaming requests fall inside the 10-minute
            // dedup window; return immediately without opening a write transaction or taking
            // pf_video_stats FOR UPDATE (prevents play streaming from blocking live danmaku writes).
            List<Integer> recent = db.queryForList(
                    "SELECT 1 FROM pf_video_play WHERE video_id=? AND user_id=? AND last_play_at>DATE_SUB(NOW(3),INTERVAL 10 MINUTE) LIMIT 1",
                    Integer.class, id, userId);
            if (!recent.isEmpty()) {
                return;
            }
            transaction.executeWithoutResult(tx->{
                if(db.queryForList("SELECT play_total FROM pf_video_stats WHERE video_id=? FOR UPDATE",id).size()!=1) {
                    throw new IllegalStateException("video stats row missing");
                }
                int counted=db.update("UPDATE pf_video_play SET last_play_at=NOW(3),play_total=play_total+1 "
                        + "WHERE video_id=? AND user_id=? AND last_play_at<=DATE_SUB(NOW(3),INTERVAL 10 MINUTE)",id,userId);
                if(counted==0)counted=db.update("INSERT IGNORE INTO pf_video_play(video_id,user_id,last_play_at,play_total) VALUES(?,?,NOW(3),1)",id,userId);
                if(counted==0)return; // deduplicated inside the window: nothing changed
                if(db.update("UPDATE pf_video_stats SET play_total=play_total+1 WHERE video_id=?",id)!=1) {
                    throw new IllegalStateException("video stats row missing");
                }
                try {
                    db.update("INSERT INTO pf_video_daily_stats(video_id, stat_date, play_count) VALUES(?, CURRENT_DATE(), 1) "
                            + "ON DUPLICATE KEY UPDATE play_count = play_count + 1", id);
                } catch (Exception ignored) {
                    // Best-effort daily telemetry (tolerant of unit stubs without V48 table).
                }
            });
        } catch(Exception error) {
            log.debug("play_count_skipped video={} type={}",id,error.getClass().getSimpleName());
        }
    }
    /** Explicit reconciliation path that repairs pf_video_stats.play_total from pf_video_play without hot-path SUM scans. */
    long reconcilePlayTotal(String id) {
        return transaction.execute(tx -> {
            if (db.queryForList("SELECT play_total FROM pf_video_stats WHERE video_id=? FOR UPDATE", id).size() != 1) {
                throw new IllegalStateException("video stats row missing");
            }
            Long truth = db.queryForObject(
                    "SELECT COALESCE(SUM(play_total),0) FROM pf_video_play WHERE video_id=?", Long.class, id);
            long normalized = truth == null ? 0L : truth;
            db.update("UPDATE pf_video_stats SET play_total=? WHERE video_id=?", normalized, id);
            return normalized;
        });
    }
    InputStream openRange(String key,long offset,long length) throws java.io.IOException {
        try{return objects.openRange(key,offset,length);}catch(Exception error){throw new java.io.IOException("public video read failed",error);}
    }
    void reapRetired() {
        for(String key:db.queryForList("SELECT object_key FROM pf_video_retired_object ORDER BY retired_at LIMIT 100",String.class)) {
            try { objects.remove(key);db.update("DELETE FROM pf_video_retired_object WHERE object_key=?",key); }
            catch(Exception error) { log.warn("public_video_retire_retry exception_type={}",error.getClass().getSimpleName()); }
        }
    }
}
