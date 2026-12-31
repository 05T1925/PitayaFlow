package dev.pitayaflow.backend;

import dev.pitayaflow.backend.community.CommunityReadCache;
import dev.pitayaflow.backend.community.DanmuRoomBroadcaster;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/** Version-bound synthetic evidence and timeline comments; neither reads interview transcripts. */
@Service
public final class VideoLearningService {
    private final JdbcTemplate db;
    private final PublicVideoService videos;
    private final TransactionTemplate transaction;
    /** PF-S3-02: danmu windows read their revision and rows in one read-only snapshot. */
    private final TransactionTemplate snapshot;
    /**
     * PF-S3-03 (R1): danmu sends run at REPEATABLE READ, pinned rather than inherited. At that level the
     * conditional insert share-locks the video row and reads its latest committed version; at READ
     * COMMITTED it would read a snapshot and could store a danmu on a version that was just replaced.
     */
    private final TransactionTemplate sendTransaction;
    private final DanmuAdmission danmuAdmission = new DanmuAdmission();
    @Nullable
    private final DanmuRoomBroadcaster broadcaster;
    @Nullable
    private final CommunityReadCache readCache;
    /** Danmu window page size: default and hard upper bound (a larger limit is a 400, not truncated). */
    static final int WINDOW_DEFAULT=200,WINDOW_MAX=500;
    private static final Pattern HEX_COLOR = Pattern.compile("^#[0-9a-fA-F]{6}$");
    private static final Set<String> DANMU_MODES = Set.of("scroll", "top", "bottom");
    @Autowired
    VideoLearningService(JdbcTemplate db,PublicVideoService videos,TransactionTemplate transaction,
            @Nullable DanmuRoomBroadcaster broadcaster,@Nullable CommunityReadCache readCache) {
        this.db=db;this.videos=videos;this.transaction=transaction;this.broadcaster=broadcaster;this.readCache=readCache;
        var manager=java.util.Objects.requireNonNull(transaction.getTransactionManager());
        this.snapshot=new TransactionTemplate(manager);
        this.snapshot.setReadOnly(true);
        this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.sendTransaction=new TransactionTemplate(manager);
        this.sendTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }
    /** Test seam kept source-compatible for existing storage tests without live SSE rooms. */
    VideoLearningService(JdbcTemplate db,PublicVideoService videos,TransactionTemplate transaction) {
        this(db,videos,transaction,null,null);
    }
    VideoLearningService(JdbcTemplate db,PublicVideoService videos,TransactionTemplate transaction,
            @Nullable DanmuRoomBroadcaster broadcaster) {
        this(db,videos,transaction,broadcaster,null);
    }
    record Segment(long id,long startMs,long endMs,String sourceType,String text,String origin,String timePrecision) {
        Map<String,Object> view(String videoId,long version) {return Map.of("segment_id",id,"video_id",videoId,
                "source_version",version,"start_ms",startMs,"end_ms",endMs,"source_type",sourceType,
                "origin",VideoSegmentOrigin.wire(origin),"time_precision",
                VideoSegmentOrigin.resolveTimePrecision(origin,timePrecision),"text",text);}
    }
    private Segment segment(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Segment(rs.getLong("id"),rs.getLong("start_ms"),rs.getLong("end_ms"),rs.getString("source_type"),rs.getString("text_content"),
                rs.getString("origin"),rs.getString("time_precision"));
    }
    Map<String,Object> addSegment(String id,long owner,long version,long start,long end,String sourceType,String text,boolean synthetic) {
        if(!synthetic)throw ApiError.bad("explicit origin required");
        return addAuthoredSegment(id,owner,version,start,end,sourceType,text,"SYNTHETIC");
    }
    Map<String,Object> addAuthoredSegment(String id,long owner,long version,long start,long end,String sourceType,
                                          String text,String origin) {
        if(!"MANUAL".equals(origin)&&!"SYNTHETIC".equals(origin))throw ApiError.bad("explicit origin required");
        if(sourceType==null||!List.of("NARRATION","VISUAL","INTERACTION").contains(sourceType))throw ApiError.bad("invalid source type");
        if(text==null||text.isBlank()||text.strip().length()>600)throw ApiError.bad("invalid source text");
        return transaction.execute(tx->{
            var rows=db.queryForList("SELECT owner_id,source_version,status,duration_ms,media_kind FROM pf_public_video WHERE id=? FOR UPDATE",id);
            if(rows.size()!=1||((Number)rows.getFirst().get("owner_id")).longValue()!=owner)throw ApiError.missing();
            var row=rows.getFirst();
            if(((Number)row.get("source_version")).longValue()!=version)throw ApiError.conflict("video source version changed");
            if(!"DRAFT".equals(row.get("status")))throw ApiError.conflict("video is not draft");
            if ("MP3".equals(row.get("media_kind")) && "VISUAL".equals(sourceType)) {
                throw ApiError.bad("invalid source type");
            }
            if(start<0||end<=start||end>((Number)row.get("duration_ms")).longValue())throw ApiError.bad("invalid source range");
            db.update("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content,origin) VALUES(?,?,?,?,?,?,?)",
                    id,version,start,end,sourceType,text.strip(),origin);
            reviseEvidence(id, owner);
            Long key=db.queryForObject("SELECT LAST_INSERT_ID()",Long.class);
            return new Segment(key,start,end,sourceType,text.strip(),origin,"AUTHORED").view(id,version);
        });
    }
    List<Map<String,Object>> segments(String id,long version) {
        var video=videos.visible(id);
        if(video.version()!=version)throw ApiError.missing();
        return db.query("SELECT * FROM pf_video_segment WHERE video_id=? AND source_version=? ORDER BY start_ms,id",
                (rs,n)->segment(rs).view(id,version),id,version);
    }
    private static final int CAPTIONS_MAX = 20_000;
    private static final int CAPTION_IMPORT_MAX_BYTES = 2 * 1024 * 1024;
    private static final String CAPTION_FILTER = "source_type='NARRATION' AND "
            + "origin IN ('ASR','MANUAL','SYNTHETIC','SYNTHETIC_SCRIPT','PUBLISHER_ASR','COMMUNITY_SUB','AUTHOR_FILE','LOCAL_ASR')";
    List<Map<String,Object>> captions(String id, @Nullable Long atMs, @Nullable Long fromMs, @Nullable Long toMs, int limit) {
        if (limit < 1 || limit > 500) throw ApiError.bad("invalid caption cursor");
        return queryCaptions(id, atMs, fromMs, toMs, limit);
    }
    Map<String,Object> captionsPage(String id, @Nullable Long atMs, @Nullable Long fromMs, @Nullable Long toMs,
            @Nullable Long afterStartMs, @Nullable Long afterId, int limit) {
        if (limit < 1 || limit > 500) throw ApiError.bad("invalid caption cursor");
        if ((afterStartMs == null) != (afterId == null) || (afterStartMs != null && (afterStartMs < 0 || afterId < 0))) {
            throw ApiError.bad("afterStartMs and afterId must be provided together");
        }
        var video = videos.visible(id);
        long version = video.version();
        List<Map<String,Object>> rows = queryCaptionRows(id, version, atMs, fromMs, toMs, afterStartMs, afterId, limit + 1);
        boolean more = rows.size() > limit;
        List<Map<String,Object>> items = more ? List.copyOf(rows.subList(0, limit)) : rows;
        Map<String,Object> out = new LinkedHashMap<>();
        out.put("items", items); out.put("has_more", more);
        Map<String,Object> cursor = new LinkedHashMap<>();
        if (!items.isEmpty()) {
            Map<String,Object> last = items.getLast();
            cursor.put("afterStartMs", last.get("start_ms")); cursor.put("afterId", last.get("segment_id"));
        } else if (afterStartMs != null) {
            cursor.put("afterStartMs", afterStartMs); cursor.put("afterId", afterId);
        }
        out.put("next_cursor", cursor.isEmpty() ? null : cursor);
        return out;
    }
    private List<Map<String,Object>> queryCaptions(String id, @Nullable Long atMs, @Nullable Long fromMs, @Nullable Long toMs, int limit) {
        var video = videos.visible(id);
        long version = video.version();
        return queryCaptionRows(id, version, atMs, fromMs, toMs, null, null, limit);
    }
    private List<Map<String,Object>> queryCaptionRows(String id, long version, @Nullable Long atMs, @Nullable Long fromMs,
            @Nullable Long toMs, @Nullable Long afterStartMs, @Nullable Long afterId, int limit) {
        long from = fromMs == null ? 0L : Math.max(0L, fromMs);
        long to = toMs == null ? Long.MAX_VALUE : Math.max(from, toMs);
        StringBuilder sql = new StringBuilder(
                "SELECT id,start_ms,end_ms,source_type,origin,time_precision,text_content FROM pf_video_segment "
                        + "WHERE video_id=? AND source_version=? AND " + CAPTION_FILTER
                        + " AND start_ms < ? AND end_ms > ?");
        List<Object> args = new ArrayList<>(List.of(id, version, to, from));
        if (atMs != null) {
            sql.append(" AND start_ms<=? AND end_ms>?");
            args.add(atMs); args.add(atMs);
        }
        if (afterStartMs != null) {
            sql.append(" AND (start_ms>? OR (start_ms=? AND id>?))");
            args.add(afterStartMs); args.add(afterStartMs); args.add(afterId);
        }
        sql.append(" ORDER BY start_ms,id LIMIT ?");
        args.add(limit);
        return db.queryForList(sql.toString(), args.toArray()).stream()
                .filter(row -> VideoSegmentOrigin.canQuote((String) row.get("source_type"), (String) row.get("origin")))
                .map(row -> {
            Map<String,Object> item = new LinkedHashMap<>();
            item.put("segment_id", row.get("id")); item.put("video_id", id);
            item.put("source_version", version); item.put("start_ms", row.get("start_ms"));
            item.put("end_ms", row.get("end_ms")); item.put("source_type", row.get("source_type"));
            String origin = VideoSegmentOrigin.wire((String) row.get("origin"));
            item.put("origin", origin);
            item.put("time_precision", VideoSegmentOrigin.resolveTimePrecision(origin, (String) row.get("time_precision")));
            item.put("text", row.get("text_content"));
            return item;
        }).toList();
    }
    String captionsVtt(String id) {
        return captionString(id, true);
    }
    String captionsSrt(String id) {
        return captionString(id, false);
    }
    private String captionString(String id, boolean vtt) {
        var output = new java.io.ByteArrayOutputStream();
        try { captionsStream(id, vtt).writeTo(output); }
        catch (IOException error) { throw new UncheckedIOException(error); }
        return output.toString(java.nio.charset.StandardCharsets.UTF_8);
    }
    StreamingResponseBody captionsStream(String id, boolean vtt) {
        // 在异步响应开始前校验发布状态，撤回或未发布的视频同步返回 404。
        long version = currentPublishedVersion(id);
        requireCaptionExportLimit(id, version);
        return output -> {
            var current = videos.visible(id);
            if (current.version() != version) throw ApiError.conflict("video source version changed");
            try {
                writeCaptionPages(new java.io.OutputStreamWriter(output, java.nio.charset.StandardCharsets.UTF_8), id, version, vtt);
            } catch (IOException error) { throw new UncheckedIOException(error); }
        };
    }
    private void requireCaptionExportLimit(String id, long version) {
        Integer count = db.queryForObject("SELECT COUNT(*) FROM pf_video_segment WHERE video_id=? AND source_version=? AND "
                + CAPTION_FILTER, Integer.class, id, version);
        if (count != null && count > CAPTIONS_MAX) throw ApiError.bad("caption export exceeds 20000 cues");
    }
    private void writeCaptionPages(java.io.Writer output, String id, long version, boolean vtt) throws IOException {
        if (vtt) { output.write("WEBVTT"); output.write('\n'); output.write('\n'); }
        long afterMs = -1, afterId = -1; int index = 1;
        while (true) {
            var current = videos.visible(id);
            if (current.version() != version) throw ApiError.conflict("video source version changed");
            List<Map<String,Object>> rows = queryCaptionRows(id, version, null, null, null, afterMs < 0 ? null : afterMs, afterId < 0 ? null : afterId, 500);
            if (rows.isEmpty()) break;
            for (Map<String,Object> row : rows) {
                long start = ((Number) row.get("start_ms")).longValue(); long end = ((Number) row.get("end_ms")).longValue();
                output.write(Integer.toString(index++)); output.write('\n');
                output.write(captionTime(start, vtt)); output.write(" --> "); output.write(captionTime(end, vtt)); output.write('\n');
                output.write(String.valueOf(row.getOrDefault("text", ""))); output.write('\n'); output.write('\n');
                afterMs = start; afterId = ((Number) row.get("segment_id")).longValue();
            }
            output.flush();
            if (rows.size() < 500) break;
        }
    }

    Map<String,Object> importCaptions(String id, long owner, long version, String origin, String lang, String format, String content) {
        if (format == null || !"vtt".equalsIgnoreCase(format)) throw ApiError.bad("format must be vtt");
        if (origin == null || !VideoSegmentOrigin.IMPORTED_CAPTION_ORIGINS.contains(origin)) throw ApiError.bad("invalid caption origin");
        if (lang == null || !lang.matches("[a-zA-Z]{2,8}(?:-[a-zA-Z0-9]{1,8})*") || lang.length() > 16) throw ApiError.bad("invalid caption language");
        if (content == null || content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > CAPTION_IMPORT_MAX_BYTES) {
            throw ApiError.bad("caption content exceeds 2 MiB");
        }
        WebVttParser.Result parsed = WebVttParser.parse(content);
        return java.util.Objects.requireNonNull(transaction.execute(tx -> {
            var rows = db.queryForList("SELECT owner_id,source_version,status,duration_ms FROM pf_public_video WHERE id=? FOR UPDATE", id);
            if (rows.size() != 1 || ((Number) rows.getFirst().get("owner_id")).longValue() != owner) throw ApiError.missing();
            var video = rows.getFirst();
            if (((Number) video.get("source_version")).longValue() != version) throw ApiError.missing();
            if (!"DRAFT".equals(video.get("status"))) throw ApiError.conflict("video is not draft");
            long duration = ((Number) video.get("duration_ms")).longValue();
            List<Object[]> values = new ArrayList<>(); int rejected = parsed.rejected(); int split = 0;
            int cueIndex = 0;
            for (WebVttParser.Cue cue : parsed.cues()) {
                if (cue.endMs() > duration) { rejected++; continue; }
                List<String> pieces = PublicVideoNarration.split(cue.text());
                long span = cue.endMs() - cue.startMs();
                if (span < pieces.size()) { rejected++; continue; }
                split += pieces.size() - 1;
                for (int i = 0; i < pieces.size(); i++) {
                    long start = cue.startMs() + span * i / pieces.size(); long end = cue.startMs() + span * (i + 1) / pieces.size();
                    values.add(new Object[] {id, version, start, end, "NARRATION", pieces.get(i), origin, "IMPORTED_CUE", origin.toLowerCase(java.util.Locale.ROOT) + "-" + cueIndex + "-" + i, TranscriptService.hash(pieces.get(i)), lang});
                }
                cueIndex++;
            }
            if (values.isEmpty()) throw new CaptionImportRejected(Math.max(1, rejected));
            if (values.size() > CAPTIONS_MAX) throw ApiError.bad("CAPTION_CUE_LIMIT");
            Integer replaced = db.queryForObject("SELECT COUNT(*) FROM pf_video_segment WHERE video_id=? AND source_version=? AND source_type='NARRATION' AND origin=?", Integer.class, id, version, origin);
            db.update("DELETE FROM pf_video_segment WHERE video_id=? AND source_version=? AND source_type='NARRATION' AND origin=?", id, version, origin);
            for (int from = 0; from < values.size(); from += 200) {
                db.batchUpdate("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content,origin,time_precision,unit_key,text_sha256,caption_lang) VALUES(?,?,?,?,?,?,?,?,?,?,?)", values.subList(from, Math.min(from + 200, values.size())));
            }
            reviseEvidence(id, owner);
            Map<String,Object> out = new LinkedHashMap<>(); out.put("video_id", id); out.put("source_version", version); out.put("origin", origin); out.put("lang", lang);
            out.put("imported", values.size()); out.put("replaced", replaced == null ? 0 : replaced); out.put("split", split); out.put("rejected", rejected);
            return out;
        }));
    }
    /** Shared by authored segments and subtitle imports; cache eviction happens only after commit. */
    private void reviseEvidence(String id, long owner) {
        if (db.update("UPDATE pf_public_video SET evidence_revision=evidence_revision+1,updated_at=updated_at WHERE id=?", id) != 1) {
            throw new IllegalStateException("video disappeared during evidence revision");
        }
        if (readCache == null || !org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) return;
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCommit() {
                        readCache.evictPublicSearch(); readCache.evictFeedAndTrending();
                        readCache.evictUserSpace(owner); readCache.evictRelated(id);
                    }
                });
    }
    private static String captionTime(long millis, boolean vtt) {
        long safe = Math.max(0L, millis); long hours=safe/3_600_000L; long minutes=(safe/60_000L)%60;
        long seconds=(safe/1_000L)%60; long fraction=safe%1_000L;
        return String.format(Locale.ROOT, "%02d:%02d:%02d%c%03d", hours, minutes, seconds, vtt ? '.' : ',', fraction);
    }
    List<Map<String,Object>> ownSegments(String id,long owner,long version) {
        var video=videos.owned(id,owner);
        if(video.version()!=version||"WITHDRAWN".equals(video.status()))throw ApiError.missing();
        return db.query("SELECT * FROM pf_video_segment WHERE video_id=? AND source_version=? ORDER BY start_ms,id",
                (rs,n)->segment(rs).view(id,version),id,version);
    }
    /** PF-S3-03: the client's id for one send, a UUID in its canonical text form. */
    private static final Pattern EVENT_ID=Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    /** One validated send; the text is already stripped and the event id lower-cased. */
    private record DanmuSend(String videoId,long sender,long version,long playbackMs,String text,String eventId,String color,String mode) {
        Map<String,Object> view(long danmuId) {
            var out = new LinkedHashMap<String,Object>();
            out.put("danmu_id",danmuId);out.put("video_id",videoId);out.put("source_version",version);
            out.put("playback_ms",playbackMs);out.put("text",text);out.put("sender_id",sender);
            out.put("color",color);out.put("mode",mode);
            return out;
        }
    }
    private static String normalizeColor(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return "#FFFFFF";
        }
        String trimmed = raw.trim();
        return HEX_COLOR.matcher(trimmed).matches() ? trimmed.toUpperCase(Locale.ROOT) : "#FFFFFF";
    }
    private static String normalizeMode(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return "scroll";
        }
        String lowered = raw.trim().toLowerCase(Locale.ROOT);
        return DANMU_MODES.contains(lowered) ? lowered : "scroll";
    }
    /** The rate row refused the send; raised inside the transaction so the rollback runs before the replay check. */
    private static final class RateLimited extends RuntimeException {
        private static final long serialVersionUID=1L;
        RateLimited() {super("danmu rate limit",null,false,false);}
    }
    /**
     * PF-S3-03: one idempotent danmu send that does not lock the video row.
     *
     * <p>A send whose (video, sender, clientEventId) already has a row is answered with that row when the
     * content (source version, playback position, stripped text) matches, and is a 409 otherwise; this
     * check runs before the rate limit (R4), and again after a 429 or a unique-key hit, because the
     * concurrent twin of this request may have committed in between. A new send runs in one REPEATABLE
     * READ transaction (R1): see {@link #insert}.
     */
    Map<String,Object> sendDanmu(String id,long sender,long version,long playbackMs,String text,String clientEventId) {
        return sendDanmu(id,sender,version,playbackMs,text,clientEventId,null,null);
    }
    Map<String,Object> sendDanmu(String id,long sender,long version,long playbackMs,String text,String clientEventId,
            @Nullable String rawColor,@Nullable String rawMode) {
        if(text==null||text.isBlank()||text.strip().length()>160)throw ApiError.bad("invalid danmu text");
        if(clientEventId==null||!EVENT_ID.matcher(clientEventId).matches())throw ApiError.bad("clientEventId must be a UUID");
        if(id==null||id.length()>36)throw ApiError.missing();
        var send=new DanmuSend(id,sender,version,playbackMs,text.strip(),clientEventId.toLowerCase(Locale.ROOT),
                normalizeColor(rawColor),normalizeMode(rawMode));
        return danmuAdmission.submit(id, () -> sendAdmitted(send));
    }

    private Map<String,Object> sendAdmitted(DanmuSend send) {
        var replayed=replay(send);
        if(replayed!=null)return replayed;
        try {
            Map<String,Object> created=sendTransaction.execute(tx->insert(send));
            if(broadcaster!=null&&created!=null)broadcaster.publish(send.videoId(),created);
            if(readCache!=null){
                readCache.evictDanmuDensity(send.videoId(),send.version());
            }
            return created;
        } catch(RateLimited|DuplicateKeyException lost) {
            var twin=replay(send);
            if(twin!=null)return twin;
            if(lost instanceof RateLimited)throw new ApiError(HttpStatus.TOO_MANY_REQUESTS,"danmu rate limit");
            throw lost;
        }
    }
    /** The row this sender already wrote under the same event id: the original answer, or 409 for other content. */
    private Map<String,Object> replay(DanmuSend send) {
        var rows=db.queryForList("SELECT id,source_version,playback_ms,text_content FROM pf_video_danmu WHERE video_id=? AND sender_id=? AND client_event_id=?",
                send.videoId(),send.sender(),send.eventId());
        if(rows.isEmpty())return null;
        var row=rows.getFirst();
        if(((Number)row.get("source_version")).longValue()!=send.version()||((Number)row.get("playback_ms")).longValue()!=send.playbackMs()
                ||!send.text().equals(row.get("text_content"))) {
            throw ApiError.conflict("clientEventId already used for a different danmu");
        }
        return send.view(((Number)row.get("id")).longValue());
    }
    /**
     * The send transaction. Lock order (R3): rate row, then stats row, then the video row with a shared
     * lock taken by the conditional insert. Sends to one video stay serialized on the narrow stats row;
     * every successful mutation applies its delta exactly once. Publication-side writes only lock
     * the video row; they wait for at most the one send holding the shared lock, not for the queue.
     * Counted plays (PublicVideoService.recordPlay) also take the stats row before the video row (its
     * foreign-key check); a path that locks the video row first and the stats row second deadlocks with
     * them, as the V16 send did.
     */
    private Map<String,Object> insert(DanmuSend send) {
        // R3 lock order: rate row -> stats row -> video row (shared). Do not add a reverse path.
        db.update("INSERT INTO pf_video_danmu_rate(video_id,sender_id,last_sent_at) VALUES(?,?,DATE_SUB(NOW(3),INTERVAL 1 DAY)) "
                + "ON DUPLICATE KEY UPDATE video_id=video_id",send.videoId(),send.sender());
        if(db.update("UPDATE pf_video_danmu_rate SET last_sent_at=NOW(3) WHERE video_id=? AND sender_id=? "
                + "AND last_sent_at<DATE_SUB(NOW(3),INTERVAL 2 SECOND)",send.videoId(),send.sender())==0) {
            throw new RateLimited();
        }
        if(db.queryForList("SELECT danmu_revision FROM pf_video_stats WHERE video_id=? FOR UPDATE",send.videoId()).isEmpty()) {
            if(db.queryForObject("SELECT COUNT(*) FROM pf_public_video WHERE id=? AND status='PUBLISHED'",Integer.class,send.videoId())==0) {
                throw ApiError.missing();
            }
            throw new IllegalStateException("video stats row missing");
        }
        // Atomic version check: under REPEATABLE READ the SELECT part share-locks the video row and reads
        // its latest committed state, so a replacement in flight is waited for, never written past.
        int inserted=db.update("INSERT INTO pf_video_danmu(video_id,source_version,sender_id,playback_ms,text_content,color,mode,client_event_id) "
                + "SELECT ?,?,?,?,?,?,?,? FROM pf_public_video WHERE id=? AND source_version=? AND status='PUBLISHED' AND ? BETWEEN 0 AND duration_ms",
                send.videoId(),send.version(),send.sender(),send.playbackMs(),send.text(),send.color(),send.mode(),send.eventId(),
                send.videoId(),send.version(),send.playbackMs());
        if(inserted!=1)throw refusal(send);
        Long key=db.queryForObject("SELECT LAST_INSERT_ID()",Long.class);
        if (db.update("UPDATE pf_video_stats SET danmu_count=danmu_count+1,danmu_revision=danmu_revision+1 WHERE video_id=?", send.videoId()) != 1) {
            throw new IllegalStateException("video stats row missing");
        }
        try {
            db.update("INSERT INTO pf_video_daily_stats(video_id, stat_date, danmu_count) VALUES(?, CURRENT_DATE(), 1) "
                    + "ON DUPLICATE KEY UPDATE danmu_count = danmu_count + 1", send.videoId());
        } catch (Exception ignored) {
            // Daily telemetry is optional on older test fixtures; the authoritative narrow counter already committed.
        }
        return send.view(key);
    }
    /**
     * V16 counts all retained rows across replacements. Only timeline and evidence queries filter by
     * source version. Explicit maintenance holds the same statistics lock as direct sends and deletes.
     */
    void reconcileDanmuCount(String videoId) {
        sendTransaction.executeWithoutResult(state -> {
            if (db.queryForList("SELECT danmu_revision FROM pf_video_stats WHERE video_id=? FOR UPDATE", videoId).isEmpty()) {
                throw new IllegalStateException("video stats row missing");
            }
            if(db.update("UPDATE pf_video_stats SET danmu_count=(SELECT COUNT(*) FROM pf_video_danmu WHERE video_id=?),"
                    + "danmu_revision=danmu_revision+1 WHERE video_id=?",videoId,videoId)!=1) {
                throw new IllegalStateException("video stats row missing");
            }
        });
    }
    /** The conditional insert wrote nothing; the video row is share-locked by now, so one plain read says why. */
    private ApiError refusal(DanmuSend send) {
        var rows=db.queryForList("SELECT source_version,status,duration_ms FROM pf_public_video WHERE id=?",send.videoId());
        if(rows.size()!=1||!"PUBLISHED".equals(rows.getFirst().get("status")))return ApiError.missing();
        var row=rows.getFirst();
        if(((Number)row.get("source_version")).longValue()!=send.version())return ApiError.conflict("video source version changed");
        if(send.playbackMs()<0||send.playbackMs()>((Number)row.get("duration_ms")).longValue())return ApiError.bad("invalid playback time");
        return ApiError.conflict("video changed during the send");
    }
    private static Map<String,Object> danmuItem(java.sql.ResultSet rs,String id,long version) throws java.sql.SQLException {
        var out = new LinkedHashMap<String,Object>();
        out.put("danmu_id",rs.getLong("id"));out.put("video_id",id);out.put("source_version",version);
        out.put("playback_ms",rs.getLong("playback_ms"));out.put("text",rs.getString("text_content"));
        out.put("color",rs.getString("color") == null ? "#FFFFFF" : rs.getString("color"));
        out.put("mode",rs.getString("mode") == null ? "scroll" : rs.getString("mode"));
        out.put("sender_id",rs.getLong("sender_id"));out.put("sent_at",rs.getTimestamp("created_at").toInstant().toString());
        out.put("event_id", "v" + version + ":" + out.get("playback_ms") + ":" + out.get("danmu_id"));
        return out;
    }
    /**
     * Legacy first screen: the first 500 rows of the timeline, no cursor.
     *
     * @deprecated PF-S3-02: rows after the 500th are unreachable here; use {@link #window}. Kept so an
     *     older client keeps rendering; the controller marks the response with a Deprecation header.
     */
    @Deprecated
    List<Map<String,Object>> danmu(String id,long version) {
        var video=videos.visible(id);
        if(video.version()!=version)throw ApiError.missing();
        long revision = danmuRevision(id);
        if (readCache != null) {
            return readCache.getOrLoadList("danmu_list", readCache.danmuListKey(id, version, revision, 500),
                    java.time.Duration.ofSeconds(15), () -> queryDanmuList(id, version));
        }
        return queryDanmuList(id, version);
    }

    private List<Map<String,Object>> queryDanmuList(String id, long version) {
        return db.query("SELECT id,playback_ms,text_content,color,mode,sender_id,created_at FROM pf_video_danmu WHERE video_id=? AND source_version=? ORDER BY playback_ms,id LIMIT 500",
                (rs,n)->danmuItem(rs,id,version),id,version);
    }
    /**
     * PF-S3-02: one page of the timeline after the (afterMs, afterId) cursor, in (playback_ms, id) order.
     *
     * <p>The composite cursor keeps rows that share one playback_ms from being repeated or dropped
     * across pages; one probe row beyond {@code limit} decides {@code has_more}. An out-of-range cursor
     * or limit is a 400 (never silently clamped); a version other than the current published one is a
     * 409. The revision and the rows come from one read-only snapshot.
     */
    public Map<String,Object> window(String id,long version,long afterMs,long afterId,int limit) {
        if(limit<1||limit>WINDOW_MAX)throw ApiError.bad("limit must be between 1 and "+WINDOW_MAX);
        if(afterMs<0||afterId<0)throw ApiError.bad("invalid danmu cursor");
        var video = videos.visible(id);
        if (video.version() != version) throw ApiError.conflict("video source version changed");
        long revision = danmuRevision(id);
        if (readCache != null) {
            String cacheKey = readCache.danmuWindowKey(id, version, revision, afterMs, afterId, limit);
            return readCache.getOrLoadMap("danmu_window", cacheKey, java.time.Duration.ofSeconds(15),
                    () -> queryDanmuWindow(id, version, afterMs, afterId, limit));
        }
        return queryDanmuWindow(id, version, afterMs, afterId, limit);
    }

    public long currentPublishedVersion(String id) {
        return videos.visible(id).version();
    }

    private Map<String,Object> queryDanmuWindow(
            String id,long version,long afterMs,long afterId,int limit) {
        return snapshot.execute(tx->{
            var video=videos.visible(id);
            if(video.version()!=version)throw ApiError.conflict("video source version changed");
            if(afterMs>video.durationMs())throw ApiError.bad("afterMs beyond video duration");
            long revision=db.queryForList("SELECT danmu_revision FROM pf_video_stats WHERE video_id=?",Long.class,id)
                    .stream().findFirst().orElse(0L);
            List<Map<String,Object>> rows=db.query("SELECT id,playback_ms,text_content,color,mode,sender_id,created_at FROM pf_video_danmu "
                    + "WHERE video_id=? AND source_version=? AND playback_ms>=? AND (playback_ms>? OR (playback_ms=? AND id>?)) "
                    + "ORDER BY playback_ms,id LIMIT ?",(rs,n)->danmuItem(rs,id,version),id,version,afterMs,afterMs,afterMs,afterId,limit+1);
            boolean more=rows.size()>limit;
            List<Map<String,Object>> items=more?List.copyOf(rows.subList(0,limit)):rows;
            var last=items.isEmpty()?null:items.getLast();
            var page=new LinkedHashMap<String,Object>();
            page.put("items",items);
            page.put("has_more",more);
            page.put("next_after_ms",last==null?afterMs:((Number)last.get("playback_ms")).longValue());
            page.put("next_after_id",last==null?afterId:((Number)last.get("danmu_id")).longValue());
            page.put("revision",revision);
            return page;
        });
    }

    private long danmuRevision(String id) {
        List<Long> revisions = db.queryForList("SELECT danmu_revision FROM pf_video_stats WHERE video_id=?", Long.class, id);
        return revisions.isEmpty() ? 0L : revisions.getFirst();
    }

    /** S14: keyword search inside published video danmaku for timestamped jump-to-moment discovery. */
    Map<String,Object> searchDanmu(String id,long version,String rawQuery,int rawLimit) {
        if(rawQuery==null||rawQuery.isBlank()||rawQuery.strip().length()>80)throw ApiError.bad("danmu search query must be 1..80 chars");
        int limit=Math.clamp(rawLimit<=0?50:rawLimit,1,100);
        var video=videos.visible(id);
        if(video.version()!=version)throw ApiError.missing();
        String escaped=rawQuery.strip().replace("\\","\\\\").replace("%","\\%").replace("_","\\_");
        List<Map<String,Object>> items=db.query(
                "SELECT id,playback_ms,text_content,color,mode,sender_id,created_at FROM pf_video_danmu "
                        + "WHERE video_id=? AND source_version=? AND text_content LIKE ? ESCAPE '\\\\' "
                        + "ORDER BY playback_ms ASC, id ASC LIMIT ?",
                (rs,n)->danmuItem(rs,id,version),id,version,"%"+escaped+"%",limit);
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("video_id",id);
        out.put("source_version",version);
        out.put("query",rawQuery.strip());
        out.put("count",items.size());
        out.put("items",items);
        return out;
    }

    /** S14: delete a danmu item (allowed strictly for its sender or the video owner) and heal stats/revision. */
    Map<String,Object> deleteDanmu(String id,long actorId,long danmuId) {
        if(danmuId<=0)throw ApiError.missing();
        Map<String,Object> result=java.util.Objects.requireNonNull(transaction.execute(tx->{
            var rows=db.queryForList("SELECT d.id,d.video_id,d.source_version,d.sender_id,v.owner_id "
                    + "FROM pf_video_danmu d JOIN pf_public_video v ON v.id=d.video_id WHERE d.id=? AND d.video_id=?",danmuId,id);
            if(rows.size()!=1)throw ApiError.missing();
            var row=rows.getFirst();
            long senderId=((Number)row.get("sender_id")).longValue();
            long ownerId=((Number)row.get("owner_id")).longValue();
            if(actorId!=senderId&&actorId!=ownerId)throw ApiError.forbidden("only danmu sender or video owner can delete");
            long ver=((Number)row.get("source_version")).longValue();
            if(db.queryForList("SELECT danmu_revision FROM pf_video_stats WHERE video_id=? FOR UPDATE",id).isEmpty()) {
                throw new IllegalStateException("video stats row missing");
            }
            int deleted=db.update("DELETE FROM pf_video_danmu WHERE id=? AND video_id=?",danmuId,id);
            if(deleted!=1)throw ApiError.missing();
            db.update("UPDATE pf_public_video SET feedback_revision=feedback_revision+1, updated_at=updated_at "
                    + "WHERE id=? AND source_version=?", id, ver);
            if (db.update("UPDATE pf_video_stats SET danmu_count=GREATEST(danmu_count,1)-1,danmu_revision=danmu_revision+1 WHERE video_id=?", id) != 1) {
                throw new IllegalStateException("video stats row missing");
            }
            Map<String,Object> out=new LinkedHashMap<>();
            out.put("video_id",id);
            out.put("danmu_id",danmuId);
            out.put("source_version",ver);
            out.put("status","DELETED");
            return out;
        }));
        if(readCache!=null){
            readCache.evictDanmuDensity(id,((Number)result.get("source_version")).longValue());
            readCache.evictFeedAndTrending();
        }
        return result;
    }

    /** S14: idempotent moderation report on a published video danmu (deduplicated per reporter). */
    Map<String,Object> reportDanmu(String id,long reporterId,long danmuId,String rawReason) {
        if(danmuId<=0)throw ApiError.missing();
        String reason=rawReason==null?"":rawReason.strip();
        if(reason.isEmpty()||reason.length()>120)throw ApiError.bad("report reason must be 1..120 chars");
        videos.visible(id);
        var rows=db.queryForList("SELECT id,sender_id FROM pf_video_danmu WHERE id=? AND video_id=?",danmuId,id);
        if(rows.size()!=1)throw ApiError.missing();
        long senderId=((Number)rows.getFirst().get("sender_id")).longValue();
        if(senderId==reporterId)throw ApiError.bad("cannot report your own danmu");
        db.update("INSERT INTO pf_video_danmu_report(danmu_id,video_id,reporter_id,reason,status) VALUES(?,?,?,?,'OPEN') "
                + "ON DUPLICATE KEY UPDATE reason=VALUES(reason)",danmuId,id,reporterId,reason);
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("video_id",id);
        out.put("danmu_id",danmuId);
        out.put("reason",reason);
        out.put("status","REPORTED");
        return out;
    }
    Map<String,Object> ask(String id,long version,String question) {
        if(question==null||question.isBlank()||question.strip().length()>200)throw ApiError.bad("invalid question");
        var video=videos.visible(id);
        if(video.version()!=version)throw ApiError.missing();
        var candidates=db.query("SELECT * FROM pf_video_segment WHERE video_id=? AND source_version=? ORDER BY start_ms,id",
                (rs,n)->segment(rs),id,version);
        String query=topic(question);
        boolean why=question.matches("(?s).*(为什么|为何|原因|缘由|为什么会|何故).*");
        boolean how=question.matches("(?s).*(怎么|如何|怎样|方法|步骤|流程).*");
        Segment best=null;
        for(var segment:candidates){
            if(!VideoSegmentOrigin.canQuote(segment.sourceType(),segment.origin()))continue; // audience opinions are never video facts
            String evidence=normalize(segment.text());
            boolean topicMatch=query.length()>=3&&evidence.contains(query);
            boolean answersWhy=!why||segment.text().matches("(?s).*(因为|由于|原因是|缘由是|为了|所以|因此|导致|造成|使得|目的在于|目的是).*");
            boolean answersHow=!how||segment.text().matches("(?s).*(步骤是|方法是|流程是|首先.{1,50}(然后|接着|其次)|先.{1,50}(再|然后|接着)|通过.{1,50}(实现|完成|解决)|使用.{1,30}(进行|完成|操作)|点击.{1,30}).*");
            if(topicMatch&&answersWhy&&answersHow){best=segment;break;}
        }
        // Recheck publication after retrieval; an older request cannot publish a stale citation.
        var current=videos.visible(id);
        if(current.version()!=version)throw ApiError.missing();
        if(best==null)return Map.of("status","UNANSWERABLE","message","无法回答／待核查","video_id",id,"source_version",version);
        return Map.of("status","SUPPORTED","answer",best.text(),"evidence",best.view(id,version),
                "video_id",id,"source_version",version,"method","DETERMINISTIC_SOURCE_TEXT");
    }
    private record Quote(long playbackMs,String sentAt,String text) {
        Map<String,Object> view(){return Map.of("playback_ms",playbackMs,"sent_at",sentAt,"text",text);}
    }
    private static final class QuestionBucket {
        final long startMs;int count;final Set<Long> participants=new java.util.HashSet<>();final List<Quote> samples=new java.util.ArrayList<>();final Set<String> seenQuotes=new LinkedHashSet<>();
        QuestionBucket(long startMs){this.startMs=startMs;}
    }
    Map<String,Object> authorFeedback(String id,long owner,long version) {
        var video=videos.owned(id,owner);
        if(!"PUBLISHED".equals(video.status())||video.version()!=version)throw ApiError.missing();
        var rows=db.query("SELECT playback_ms,sender_id,text_content,created_at FROM pf_video_danmu "
                        + "WHERE video_id=? AND source_version=? AND sender_id<>? AND playback_ms>=0 AND playback_ms<=? "
                        + "ORDER BY created_at DESC,id DESC LIMIT 500",
                (rs,n)->Map.of("playback_ms",rs.getLong("playback_ms"),"sender_id",rs.getLong("sender_id"),"text",rs.getString("text_content"),"sent_at",rs.getTimestamp("created_at").toInstant().toString()),
                id,version,owner,video.durationMs());
        var buckets=new TreeMap<Long,QuestionBucket>();
        for(var row:rows){
            String text=(String)row.get("text");if(!isQuestion(text))continue;
            long playback=((Number)row.get("playback_ms")).longValue();long start=(playback/10_000)*10_000;
            var bucket=buckets.computeIfAbsent(start,QuestionBucket::new);bucket.count++;
            bucket.participants.add(((Number)row.get("sender_id")).longValue());
            if(bucket.seenQuotes.add(text)&&bucket.samples.size()<3)bucket.samples.add(new Quote(playback,(String)row.get("sent_at"),text));
        }
        List<Map<String,Object>> groups=buckets.values().stream().map(bucket->Map.<String,Object>of(
                "start_ms",bucket.startMs,"end_ms",Math.min(bucket.startMs+10_000,video.durationMs()),"source_version",version,
                "question_count",bucket.count,"participant_count",bucket.participants.size(),
                "samples",bucket.samples.stream().sorted(java.util.Comparator.comparingLong(Quote::playbackMs).thenComparing(Quote::sentAt)).map(Quote::view).toList())).toList();
        return Map.of("video_id",id,"source_version",version,"sampling","当前已发布视频版本中按发送时间倒序取最近 500 条弹幕，再按 10 秒播放区间聚合",
                "rule","问号或明确疑问词：什么／为什么／为何／怎么／如何／吗／能否／是否／哪里／哪个",
                "disclaimer","这是观众疑问提示，原话仅供作者核对，不代表视频事实；不构成完整性或热度结论。",
                "groups",groups);
    }

    /** Self-contained, XSS-escaped HTML export of audience feedback report for creator review/sharing. */
    @SuppressWarnings("unchecked")
    String authorFeedbackHtml(String id, long owner, long version) {
        var video = videos.owned(id, owner);
        Map<String, Object> report = authorFeedback(id, owner, version);
        List<Map<String, Object>> groups = (List<Map<String, Object>>) report.getOrDefault("groups", List.of());
        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\">")
                .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
                .append("<title>观众反馈报告 · ").append(escapeHtml(video.title())).append("</title>")
                .append("<style>body{font-family:system-ui,-apple-system,sans-serif;max-width:860px;margin:28px auto;padding:0 18px;color:#18191C;background:#F6F7F8;line-height:1.6}")
                .append(".card{background:#fff;border:1px solid #E3E5E7;border-radius:10px;padding:18px 20px;margin-bottom:14px}")
                .append(".badge{display:inline-block;padding:2px 8px;border-radius:999px;background:#FFF0F4;color:#C84069;font-size:12px;font-weight:600}")
                .append(".meta{color:#61666D;font-size:13px}.quote{padding:6px 10px;margin:6px 0;background:#F6F7F8;border-left:3px solid #00AEEC;border-radius:4px}</style></head><body>");
        sb.append("<div class=\"card\"><h1>").append(escapeHtml(video.title())).append(" · 观众疑问反馈报告</h1>")
                .append("<p class=\"meta\">视频版本 v").append(version).append(" · ").append(escapeHtml(String.valueOf(report.get("sampling")))).append("</p>")
                .append("<p class=\"meta\"><strong>声明：</strong>").append(escapeHtml(String.valueOf(report.get("disclaimer")))).append("</p></div>");
        if (groups.isEmpty()) {
            sb.append("<div class=\"card\"><p>当前版本暂无匹配疑问规则的观众弹幕样本。</p></div>");
        } else {
            for (Map<String, Object> g : groups) {
                long s = ((Number) g.get("start_ms")).longValue();
                long e = ((Number) g.get("end_ms")).longValue();
                sb.append("<div class=\"card\"><span class=\"badge\">").append(formatMs(s)).append(" - ").append(formatMs(e))
                        .append("</span> · <strong>").append(g.get("question_count")).append(" 条疑问</strong>（")
                        .append(g.get("participant_count")).append(" 位观众）");
                List<Map<String, Object>> samples = (List<Map<String, Object>>) g.getOrDefault("samples", List.of());
                for (Map<String, Object> sample : samples) {
                    long pm = ((Number) sample.get("playback_ms")).longValue();
                    sb.append("<div class=\"quote\">[").append(formatMs(pm)).append("] ")
                            .append(escapeHtml(String.valueOf(sample.get("text")))).append("</div>");
                }
                sb.append("</div>");
            }
        }
        sb.append("</body></html>");
        return sb.toString();
    }

    private static String formatMs(long ms) {
        long sec = Math.max(0L, ms / 1000L);
        return String.format(Locale.ROOT, "%02d:%02d", sec / 60, sec % 60);
    }

    private static String escapeHtml(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
    private static boolean isQuestion(String text) {
        return text.contains("?")||text.contains("？")||text.matches("(?s).*(什么|为什么|为何|怎么|如何|能否|是否|哪里|哪个|吗|呢)[^。！？!?]*[。！？!?]?");
    }
    private static String normalize(String text) {return text.toLowerCase(java.util.Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]","");}
    private static String topic(String question) {
        String result=normalize(question);
        for(String stop:List.of("请问","这段视频","视频中","这段","视频","为什么","为何","怎么","如何","怎样","原因","缘由","是什么","吗","呢","请解释")) {
            result=result.replace(stop,"");
        }
        return result;
    }
}
