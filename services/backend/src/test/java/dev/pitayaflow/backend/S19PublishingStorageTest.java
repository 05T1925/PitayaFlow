package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.multimodal.TemporalVideoContextService;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore;
import dev.pitayaflow.backend.narration.SegmentedNarrationPlanner;
import dev.pitayaflow.backend.resilience.ArtifactCleanupService;
import dev.pitayaflow.backend.upload.ChunkUploadService;
import dev.pitayaflow.backend.visual.VideoFrameExtractor;
import dev.pitayaflow.backend.visual.VideoVisualPipelineService;
import dev.pitayaflow.backend.visual.VisualOcrProvider;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;

/** S19 real SQL + object storage + ffmpeg, with synthetic media and deterministic OCR only. */
@EnabledIfEnvironmentVariable(named="PF_MEDIA_INTEGRATION",matches="1")
class S19PublishingStorageTest {
    @TempDir Path dir;
    JdbcTemplate db;
    TransactionTemplate tx;
    ObjectStore objects;
    PublicVideoService videos;
    MediaService privateMedia;
    VideoLearningService learning;
    ChunkUploadService uploads;
    long owner;
    long viewer;

    @BeforeEach void setup() throws Exception {
        var source=new DriverManagerDataSource(System.getenv("PF_DB_URL"),"pf_s1",System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db=new JdbcTemplate(source);
        tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        objects=new ObjectStore(System.getenv("PF_MINIO_ENDPOINT"),System.getenv("PF_MINIO_ACCESS_KEY"),
                System.getenv("PF_MINIO_SECRET_KEY"),System.getenv("PF_MINIO_BUCKET"));
        var mapper=new ObjectMapper();
        var probe=new Probe(mapper,"ffprobe",12);
        var temps=new ProbeTempFiles(dir.resolve("probe").toString());
        videos=new PublicVideoService(db,objects,probe,temps,tx);
        privateMedia=new MediaService(db,objects,probe,tx,temps);
        uploads=new ChunkUploadService(db,tx,mapper,objects,privateMedia,null,dir.resolve("chunks"),
                MediaService.MAX_CHUNKED_UPLOAD_BYTES,true);
        learning=new VideoLearningService(db,videos,tx);
        owner=user();
        viewer=user();
    }

    private long user() {
        String name="s19_"+UUID.randomUUID().toString().substring(0,12);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,'test','USER')",name);
        return db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,name);
    }

    @AfterEach void cleanup() throws Exception {
        if(videos!=null)videos.stopHeartbeats();
        if(privateMedia!=null)privateMedia.stopHeartbeats();
        if(db==null||owner==0)return;
        for(var row:db.queryForList("SELECT id,object_key FROM pf_public_video WHERE owner_id=?",owner)){
            Object id=row.get("id");
            objects.remove((String)row.get("object_key"));
            for(String key:db.queryForList("SELECT thumbnail_object_key FROM pf_video_segment WHERE video_id=? "
                    +"AND thumbnail_object_key IS NOT NULL",String.class,id)) { objects.remove(key); }
            for(String key:db.queryForList("SELECT object_key FROM pf_artifact_write WHERE subject_id=? AND owner_id=?",
                    String.class,id,owner)) { objects.remove(key); }
            db.update("DELETE FROM pf_media_cleanup WHERE subject_kind='VIDEO_KEYFRAME' AND subject_id=?",id);
            db.update("DELETE FROM pf_artifact_write WHERE subject_id=? AND owner_id=?",id,owner);
            db.update("DELETE FROM pf_video_danmu WHERE video_id=?",id);
            db.update("DELETE FROM pf_video_segment WHERE video_id=?",id);
            db.update("DELETE FROM pf_video_stats WHERE video_id=?",id);
            db.update("DELETE FROM pf_public_video WHERE id=?",id);
        }
        for(String key:db.queryForList("SELECT b.object_key FROM pf_upload_chunk_binding b JOIN pf_upload_session s "
                +"ON s.upload_id=b.upload_id WHERE s.owner_id=?",String.class,owner)) { objects.remove(key); }
        db.update("DELETE b FROM pf_upload_chunk_binding b JOIN pf_upload_session s ON s.upload_id=b.upload_id WHERE s.owner_id=?",owner);
        db.update("DELETE FROM pf_upload_session WHERE owner_id=?",owner);
        db.update("DELETE FROM pf_user WHERE id IN (?,?)",owner,viewer);
    }

    private byte[] render(boolean audio) throws Exception {
        var file=dir.resolve("v.mp4");
        var args=new java.util.ArrayList<>(List.of("ffmpeg","-nostdin","-v","error","-f","lavfi","-i",
                "color=c=blue:s=160x90:r=12:d=2"));
        if(audio)args.addAll(List.of("-f","lavfi","-i","sine=frequency=620:duration=2","-c:a","aac"));
        args.addAll(List.of("-c:v","mpeg4","-y",file.toString()));
        return generate(file,args);
    }

    private byte[] generate(Path file, List<String> args) throws Exception {
        Process process=MediaProcessEnv.applyMinimal(new ProcessBuilder(args).redirectErrorStream(true)).start();
        try {
            assertTrue(process.waitFor(20,TimeUnit.SECONDS));
            assertEquals(0,process.exitValue());
            return Files.readAllBytes(file);
        } finally {
            if(process.isAlive())process.destroyForcibly();
        }
    }

    private String draft(boolean audio) throws Exception {
        var video=videos.upload(owner,"study",true,new MockMultipartFile("file","v.mp4","video/mp4",render(audio)));
        assertEquals(audio,video.get("has_audio"));
        return (String)video.get("video_id");
    }

    @Test void silentAndOriginalSoundCanPublishWithoutJobsOrSegments() throws Exception {
        for(boolean sound:List.of(false,true)) {
            String id=draft(sound);
            var api=new PublicVideoController(videos,learning);
            var req=new MockHttpServletRequest();
            req.setParameter("preview","true");
            req.setAttribute("pf_user_id",viewer);
            assertThrows(ApiError.class,()->api.play(id,1L,"bytes=0-3",req));
            req.setAttribute("pf_user_id",owner);
            var preview=api.play(id,1L,"bytes=0-3",req);
            var sink=new ByteArrayOutputStream();
            preview.getBody().writeTo(sink);
            assertEquals(4,sink.size());
            assertThrows(ApiError.class,()->api.play(id,1L,null));
            assertThrows(ApiError.class,()->videos.publish(id,viewer,1));
            assertThrows(ApiError.class,()->videos.publish(id,owner,2));
            videos.publish(id,owner,1);
            assertThrows(ApiError.class,()->api.play(id,1L,null,req));
            assertEquals(0L,videos.viewFor(videos.visible(id)).get("play_count"));
            assertTrue(learning.segments(id,1).isEmpty());
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_job WHERE media_id=?",Integer.class,id));
            assertEquals(206,api.play(id,1L,"bytes=0-3").getStatusCode().value());
            learning.sendDanmu(id,viewer,1,100,"test",UUID.randomUUID().toString());
            assertEquals("UNANSWERABLE",learning.ask(id,1,"unknown").get("status"));
            videos.withdraw(id,owner,1);
            assertThrows(ApiError.class,()->api.play(id,1L,null));
            assertThrows(ApiError.class,()->videos.publish(id,owner,1));
        }
    }

    // S20 public audio shares this real storage fixture and the same explicit publication boundaries.
    private byte[] renderAudio() throws Exception {
        Path file = dir.resolve("voice.mp3");
        return generate(file, List.of("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "sine=frequency=620:duration=2", "-c:a", "libmp3lame", "-y", file.toString()));
    }

    @Test void mp3DraftPreviewRequiresOwnerAndReturnsExactAudioRangesAfterPublish() throws Exception {
        byte[] bytes = renderAudio();
        var audio = new MockMultipartFile("file", "field.MP3", "audio/mpeg", bytes);
        assertThrows(ApiError.class, () -> videos.upload(owner, "voice", false, audio));
        var draft = videos.upload(owner, "voice", true, audio);
        String id = (String) draft.get("video_id");
        var api = new PublicVideoController(videos, learning);
        assertEquals("MP3", draft.get("media_kind"));
        assertEquals("MP3", videos.mine(owner).getFirst().get("media_kind"));
        assertEquals("DRAFT", draft.get("status"));
        assertThrows(ApiError.class, () -> api.play(id, 1L, null));
        var req = new MockHttpServletRequest();
        req.setParameter("preview", "true");
        req.setAttribute("pf_user_id", viewer);
        assertThrows(ApiError.class, () -> api.play(id, 1L, null, req));
        req.setAttribute("pf_user_id", owner);
        assertEquals("audio/mpeg", api.play(id, 1L, null, req).getHeaders().getContentType().toString());
        assertThrows(ApiError.class, () ->
                learning.addAuthoredSegment(id, owner, 1, 0, 100, "VISUAL", "frame", "MANUAL"));
        videos.publish(id, owner, 1);
        assertTrue(learning.segments(id, 1).isEmpty());
        assertNull(api.get(id).get("cover_url"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pf_media WHERE owner_id=?", Integer.class, owner));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pf_job WHERE media_id=?", Integer.class, id));
        var partial = api.play(id, 1L, "bytes=15-80");
        assertEquals(206, partial.getStatusCode().value());
        assertEquals("audio/mpeg", partial.getHeaders().getContentType().toString());
        assertEquals("bytes 15-80/" + bytes.length, partial.getHeaders().getFirst("Content-Range"));
        var sink = new ByteArrayOutputStream();
        partial.getBody().writeTo(sink);
        assertArrayEquals(Arrays.copyOfRange(bytes, 15, 81), sink.toByteArray());
        learning.sendDanmu(id, viewer, 1, 100, "listen", UUID.randomUUID().toString());
        assertEquals(1L, api.get(id).get("danmu_count"));
        videos.withdraw(id, owner, 1);
        assertThrows(ApiError.class, () -> api.play(id, 1L, null));
        assertThrows(ApiError.class, () -> partial.getBody().writeTo(sink));
    }

    @Test void publicAudioChecksContentBeforeWritingAnySource() throws Exception {
        byte[] sound = renderAudio();
        byte[] movie = render(true);
        for (var wrong : List.of(new MockMultipartFile("file", "field.mp3", "audio/mpeg", movie),
                new MockMultipartFile("file", "movie.mp4", "video/mp4", sound),
                new MockMultipartFile("file", "field.mp3", "audio/mpeg", new byte[]{1, 2, 3}))) {
            assertThrows(ApiError.class, () -> videos.upload(owner, "voice", true, wrong));
        }
        assertTrue(videos.mine(owner).isEmpty());
    }

    @Test void audioChunkCompletionCannotBeUsedByPrivateMedia() throws Exception {
        byte[] sound = renderAudio();
        var sha = MessageDigest.getInstance("SHA-256");
        String manifest = HexFormat.of().formatHex(sha.digest(sha.digest(sound)));
        var session = uploads.initPublicDraft(owner, "notes.mp3", "audio/mpeg", sound.length, sound.length,
                manifest, "notes", true);
        String uploadId = (String) session.get("upload_id");
        var last = uploads.uploadChunk(owner, uploadId, 0, sound);
        long fence = ((Number) last.get("fence_token")).longValue();
        assertThrows(ApiError.class, () -> uploads.completeSession(owner, uploadId, fence));
        var result = uploads.completeSession(owner, uploadId, fence, videos);
        String id = (String) result.get("video_id");
        assertNull(result.get("media_id"));
        assertEquals(id, uploads.completeSession(owner, uploadId, fence, videos).get("video_id"));
        assertEquals(PublicMediaKind.MP3, videos.owned(id, owner).mediaKind());
        learning.addAuthoredSegment(id, owner, 1, 0, 100, "NARRATION", "sample", "MANUAL");
        videos.publish(id, owner, 1);
        assertArrayEquals(sound, objects.get(videos.visible(id).objectKey()));
        assertEquals("NARRATION", learning.segments(id, 1).getFirst().get("source_type"));
    }

    @Test void replacementRetiresOldMimeAndAudioHistoryDoesNotCrossVersions() throws Exception {
        var community = new dev.pitayaflow.backend.community.CommunityService(db, tx);
        String id = draft(false);
        videos.publish(id, owner, 1);
        var api = new PublicVideoController(videos, learning);
        var old = api.play(id, 1L, null);
        assertEquals("video/mp4", old.getHeaders().getContentType().toString());
        videos.replace(id, owner, 1, "voice", true,
                new MockMultipartFile("file", "field.mp3", "audio/mpeg", renderAudio()));
        assertThrows(ApiError.class, () -> api.play(id, 2L, null));
        videos.publish(id, owner, 2);
        assertThrows(ApiError.class, () -> api.play(id, 1L, null));
        assertThrows(java.io.IOException.class, () -> old.getBody().writeTo(new ByteArrayOutputStream()));
        assertEquals("MP3", api.get(id).get("media_kind"));
        var items = (List<?>) community.feed(null, null, null, null, 10).get("items");
        assertTrue(items.stream().anyMatch(item -> item instanceof java.util.Map<?, ?> row
                && id.equals(row.get("video_id")) && "MP3".equals(row.get("media_kind"))));
        try {
            community.upsertWatchHistory(viewer, id, 2, 375, null, false);
            assertEquals("MP3", community.listWatchHistory(viewer).getFirst().get("media_kind"));
            videos.replace(id, owner, 2, "lecture", true,
                    new MockMultipartFile("file", "new.mp4", "video/mp4", render(true)));
            videos.publish(id, owner, 3);
            assertEquals("MP4", api.get(id).get("media_kind"));
            assertEquals("video/mp4", api.play(id, 3L, null).getHeaders().getContentType().toString());
            assertNull(community.listWatchHistory(viewer).getFirst().get("media_kind"));
        } finally {
            community.clearWatchHistory(viewer);
        }
    }

    @Test void albumCoverAndPrivateAudioAreNotVideoTracks() throws Exception {
        var file=dir.resolve("cover.mp4");
        byte[] audio=generate(file,List.of("ffmpeg","-nostdin","-v","error","-f","lavfi","-i",
                "sine=frequency=620:duration=2","-f","lavfi","-i","color=c=blue:s=160x90:r=1:d=1",
                "-c:a","aac","-c:v","mjpeg","-disposition:v:0","attached_pic","-y",file.toString()));
        var part=new MockMultipartFile("file","cover.mp4","video/mp4",audio);
        assertThrows(ApiError.class,()->videos.upload(owner,"v",true,part));
        assertTrue(videos.mine(owner).isEmpty());
    }

    @Test void courseAdmissionLimitsRemainSeparateFromPrivateAsrAndRejectSilentOrMultiTrack() throws Exception {
        String id=draft(false);
        var mapper=new ObjectMapper();
        var service=new PublicVideoNarration(db,tx,objects,null,null,null,
                new DeepgramAsr(mapper,"","","",false),mapper,null,"ffmpeg",
                null,null,null,null,new SegmentedNarrationPlanner(),new PipelineCheckpointStore(db),true);
        assertEquals(120L*60000,service.maxAllowedCourseDurationMs());
        assertEquals(40L*60000,DeepgramAsr.MAX_ASR_MILLIS);
        assertEquals("ASR_NO_AUDIO",assertThrows(ApiError.class,
                ()->service.accept(owner,id,1,UUID.randomUUID().toString())).getReason());
        db.update("UPDATE pf_public_video SET has_audio=1,audio_stream_count=2 WHERE id=?",id);
        assertEquals("ASR_MULTI_TRACK_UNSUPPORTED",assertThrows(ApiError.class,
                ()->service.accept(owner,id,1,UUID.randomUUID().toString())).getReason());
        db.update("UPDATE pf_public_video SET audio_stream_count=1,duration_ms=7200000 WHERE id=?",id);
        assertEquals("ASR_UNCONFIGURED",assertThrows(ApiError.class,
                ()->service.accept(owner,id,1,UUID.randomUUID().toString())).getReason());
        db.update("UPDATE pf_public_video SET duration_ms=7200001 WHERE id=?",id);
        assertEquals("ASR_DURATION_LIMIT",assertThrows(ApiError.class,
                ()->service.accept(owner,id,1,UUID.randomUUID().toString())).getReason());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_job WHERE media_id=?",Integer.class,id));
    }

    @Test void missingSourceBlocksPublication() throws Exception {
        String id=draft(false);
        objects.remove(videos.owned(id,owner).objectKey());
        assertThrows(ApiError.class,()->videos.publish(id,owner,1));
        assertEquals("DRAFT",videos.owned(id,owner).status());
    }

    @Test void publicChunkIntentCannotBeReassignedOrPromotePrivateSessions() throws Exception {
        byte[] bytes=render(true);
        int part=(bytes.length+1)/2;
        byte[] a=Arrays.copyOfRange(bytes,0,part), b=Arrays.copyOfRange(bytes,part,bytes.length);
        var sha=MessageDigest.getInstance("SHA-256");
        byte[] hashA=sha.digest(a),hashB=sha.digest(b);
        sha.update(hashA);
        String manifest=HexFormat.of().formatHex(sha.digest(hashB));
        assertThrows(ApiError.class,()->uploads.initPublicDraft(owner,"v.mp4","video/mp4",bytes.length,part,manifest,"title",false));
        long max=MediaService.MAX_CHUNKED_UPLOAD_BYTES;
        assertThrows(ApiError.class,()->uploads.initPublicDraft(owner,"v.mp4","video/mp4",max+1,null,manifest,"title",true));
        assertThrows(ApiError.class,()->uploads.initSession(owner,"v.mp4","video/mp4",max+1,null,manifest));
        var boundary=uploads.initPublicDraft(owner,"v.mp4","video/mp4",max,null,manifest,"title",true);
        assertEquals(max,boundary.get("total_size"));
        uploads.abortSession(owner,(String)boundary.get("upload_id"));
        var personal=uploads.initSession(owner,"v.mp4","video/mp4",bytes.length,part,manifest);
        String privateId=(String)personal.get("upload_id");
        assertThrows(ApiError.class,()->uploads.completeSession(owner,privateId,1,videos));
        uploads.abortSession(owner,privateId);
        var open=uploads.initPublicDraft(owner,"v.mp4","video/mp4",bytes.length,part,manifest,"title",true);
        String id=(String)open.get("upload_id");
        uploads.uploadChunk(owner,id,1,b);
        assertEquals(List.of(1),uploads.getSession(owner,id).get("received_chunks"));
        assertThrows(ApiError.class,()->uploads.getSession(viewer,id));
        var last=uploads.uploadChunk(owner,id,0,a);
        long fence=((Number)last.get("fence_token")).longValue();
        assertThrows(ApiError.class,()->uploads.completeSession(owner,id,fence));
        assertThrows(ApiError.class,()->uploads.completeSession(viewer,id,fence,videos));
        assertThrows(ApiError.class,()->uploads.completeSession(owner,id,fence-1,videos));
        db.update("UPDATE pf_upload_session SET status='MERGING',fence_token=fence_token+1,"
                +"merge_lease_until=DATE_SUB(NOW(3),INTERVAL 1 MINUTE) WHERE upload_id=?",id);
        assertThrows(ApiError.class,()->uploads.completeSession(owner,id,fence,videos));
        var done=uploads.completeSession(owner,id,fence+1,videos);
        String video=(String)done.get("video_id");
        assertEquals(video,uploads.completeSession(owner,id,fence+1,videos).get("video_id"));
        assertNull(done.get("media_id"));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_media WHERE owner_id=?",Integer.class,owner));
        assertEquals("DRAFT",videos.owned(video,owner).status());
        videos.publish(video,owner,1);
        assertArrayEquals(bytes,objects.get(videos.visible(video).objectKey()));
    }

    @Test void expiresOnlyDeadMergeAndRetainsBindingsUntilRemoteDeletionSucceeds() throws Exception {
        var flaky=spy(objects);
        var worker=new ChunkUploadService(db,tx,new ObjectMapper(),flaky,privateMedia,null,dir.resolve("chunks"),
                MediaService.MAX_CHUNKED_UPLOAD_BYTES,true);
        String id=(String)worker.initPublicDraft(owner,"v.mp4","video/mp4",4,4,"f".repeat(64),"v",true).get("upload_id");
        worker.uploadChunk(owner,id,0,new byte[]{1,2,3,4});
        String key=db.queryForObject("SELECT object_key FROM pf_upload_chunk_binding WHERE upload_id=?",String.class,id);
        var staging=Files.createDirectories(worker.sessionDirectory(id));
        Files.write(staging.resolve("unfinished"),new byte[]{1});
        db.update("UPDATE pf_upload_session SET status='MERGING',fence_token=3,merge_lease_until=DATE_SUB(NOW(3),INTERVAL 1 MINUTE) "
                +"WHERE upload_id=?",id);
        worker.cleanupExpiredSessions();
        assertEquals("MERGING",worker.getSession(owner,id).get("status"),"expired lease is reclaimable before total TTL");
        assertTrue(Files.exists(staging));
        db.update("UPDATE pf_upload_session SET expires_at=DATE_SUB(NOW(3),INTERVAL 1 MINUTE),"
                +"merge_lease_until=DATE_ADD(NOW(3),INTERVAL 1 MINUTE) WHERE upload_id=?",id);
        worker.cleanupExpiredSessions();
        assertEquals("MERGING",worker.getSession(owner,id).get("status"),"live worker is not reaped");
        assertEquals(4,objects.size(key));
        db.update("UPDATE pf_upload_session SET merge_lease_until=DATE_SUB(NOW(3),INTERVAL 1 MINUTE) WHERE upload_id=?",id);
        doThrow(new java.io.IOException("fixture network outage")).when(flaky).remove(key);
        worker.cleanupExpiredSessions();
        var terminal=worker.getSession(owner,id);
        assertEquals("FAILED",terminal.get("status"));
        assertEquals(4L,terminal.get("fence_token"));
        assertFalse(Files.exists(staging));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM pf_upload_chunk_binding WHERE upload_id=?",Integer.class,id));
        assertEquals(4,objects.size(key));
        uploads.cleanupExpiredSessions();
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_upload_chunk_binding WHERE upload_id=?",Integer.class,id));
        assertThrows(Exception.class,()->objects.size(key));
        assertEquals(4L,uploads.getSession(owner,id).get("fence_token"));
        assertThrows(ApiError.class,()->uploads.completeSession(owner,id,3,videos));
    }

    @Test void longStaticVideoCountsObservedOcrFramesWithoutNarrationOrCopiedStills() throws Exception {
        Path file=dir.resolve("long.mp4");
        byte[] video=generate(file,List.of("ffmpeg","-nostdin","-v","error","-f","lavfi","-i",
                "color=c=blue:s=160x90:r=1:d=48","-c:v","mpeg4","-g","10","-y",file.toString()));
        String id=(String)videos.upload(owner,"lecture",true,new MockMultipartFile("file","long.mp4","video/mp4",video)).get("video_id");
        var provider=new VisualOcrProvider(){
            public boolean isConfigured(){return true;}
            public Optional<String> extractText(Path image,long at){return Optional.of("板书");}
        };
        var visual=new VideoVisualPipelineService(db,provider,null,objects,new VideoFrameExtractor("ffmpeg",null),
                null,tx,new ArtifactCleanupService(db,tx,objects),null);
        var indexed=visual.extractAndIndexVideo(owner,id,1L,8);
        assertEquals(2,indexed.get("visual_units_persisted"));
        assertEquals(30_000L,indexed.get("actual_max_static_gap_ms"));
        db.update("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content,origin,"
                +"time_precision,unit_key) VALUES(?,1,20000,21000,'VISUAL','历史插值','OCR','KEYFRAME','ocr--1-20000')",id);
        videos.publish(id,owner,1);
        var context=new TemporalVideoContextService(db).assembleContext(id,viewer);
        assertEquals(2,context.units().size());
        assertEquals(2,context.coverage().get("keyframe_count"));
        assertEquals("SUCCEEDED",context.coverage().get("ocr_status"));
        assertEquals(30_000L,context.coverage().get("actual_max_static_gap_ms"));
        assertEquals(List.of(),context.coverage().get("unsampled_gaps"));
    }

    @Test void sweptThumbnailCannotReplaceCurrentEvidence() throws Exception {
        String id=draft(false);
        var cleanup=new ArtifactCleanupService(db,tx,objects);
        var provider=new VisualOcrProvider(){
            public boolean isConfigured(){return true;}
            public Optional<String> extractText(Path image,long at){return Optional.of("原文");}
        };
        var extractor=new VideoFrameExtractor("ffmpeg",null);
        new VideoVisualPipelineService(db,provider,null,objects,extractor,null,tx,cleanup,null)
                .extractAndIndexVideo(owner,id,1L,4);
        String prior=db.queryForObject("SELECT thumbnail_object_key FROM pf_video_segment WHERE video_id=?",String.class,id);
        long revision=db.queryForObject("SELECT evidence_revision FROM pf_public_video WHERE id=?",Long.class,id);
        var racing=spy(objects);
        doAnswer(call->{
            call.callRealMethod();
            String key=call.getArgument(0);
            assertEquals(1,db.update("UPDATE pf_artifact_write SET expires_at=DATE_SUB(NOW(3),INTERVAL 1 SECOND) "
                    +"WHERE subject_id=? AND object_key=? AND status='PENDING'",id,key));
            cleanup.sweepExpiredPendingWrites();
            cleanup.processDueCleanups();
            assertEquals("EXPIRED",db.queryForObject("SELECT status FROM pf_artifact_write WHERE object_key=?",String.class,key));
            assertThrows(Exception.class,()->objects.size(key));
            return null;
        }).when(racing).put(anyString(),any(Path.class));
        var visual=new VideoVisualPipelineService(db,provider,null,racing,extractor,null,tx,cleanup,null);
        assertEquals("keyframe write lease expired",assertThrows(ApiError.class,
                ()->visual.extractAndIndexVideo(owner,id,1L,4)).getReason());
        assertEquals(revision,db.queryForObject("SELECT evidence_revision FROM pf_public_video WHERE id=?",Long.class,id));
        assertEquals(prior,db.queryForObject("SELECT thumbnail_object_key FROM pf_video_segment WHERE video_id=?",String.class,id));
        assertTrue(objects.size(prior)>0);
    }

    @Test void sourceReplacementDuringOcrCannotAttachFramesToTheNewDraft() throws Exception {
        String id=draft(false);
        byte[] replacement=render(true);
        var provider=new VisualOcrProvider(){
            public boolean isConfigured(){return true;}
            public Optional<String> extractText(Path image,long at) throws Exception {
                videos.replace(id,owner,1,"new draft",true,new MockMultipartFile("file","v.mp4","video/mp4",replacement));
                return Optional.of("旧原片板书");
            }
        };
        var visual=new VideoVisualPipelineService(db,provider,null,objects,new VideoFrameExtractor("ffmpeg",null),
                null,tx,new ArtifactCleanupService(db,tx,objects),null);
        assertEquals(409,assertThrows(ApiError.class,()->visual.extractAndIndexVideo(owner,id,1L,4)).getStatusCode().value());
        assertEquals(2L,videos.owned(id,owner).version());
        assertTrue(learning.ownSegments(id,owner,2).isEmpty());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_video_segment WHERE video_id=?",Integer.class,id));
        assertEquals(List.of("PENDING"),db.queryForList("SELECT status FROM pf_artifact_write WHERE subject_id=?",String.class,id));
    }

    @Test void repeatedOcrFailuresAndNoTextAreReplacedByOneFreshEvidenceSet() throws Exception {
        String id=draft(false);
        learning.addAuthoredSegment(id,owner,1,100,400,"VISUAL","保留手写说明","MANUAL");
        videos.publish(id,owner,1);
        var timeline=new TemporalVideoContextService(db);
        assertEquals("MISSING",timeline.assembleContext(id,viewer).coverage().get("visual_sampling_status"));
        var attempt=new AtomicInteger();
        var provider=new VisualOcrProvider(){
            public boolean isConfigured(){return true;}
            public Optional<String> extractText(Path image,long at) throws Exception {
                if(attempt.get()<2)throw new java.io.IOException("fixture offline");
                return attempt.get()==2?Optional.empty():Optional.of("板书专属关键词");
            }
        };
        var extractor=new VideoFrameExtractor("ffmpeg",null);
        var visual=new VideoVisualPipelineService(db,provider,new PipelineCheckpointStore(db),objects,extractor,null,tx,null,null);
        var keys=new java.util.HashSet<String>();
        try {
            for(String expected:List.of("OCR_FAILED","OCR_FAILED","OCR_EMPTY","OCR")){
                visual.extractAndIndexVideo(owner,id,1L,4);
                assertEquals(List.of(expected),db.queryForList("SELECT origin FROM pf_video_segment WHERE video_id=? "
                        +"AND origin<>'MANUAL'",String.class,id));
                keys.addAll(db.queryForList("SELECT thumbnail_object_key FROM pf_video_segment WHERE video_id=? "
                        +"AND thumbnail_object_key IS NOT NULL",String.class,id));
                var context=timeline.assembleContext(id,viewer);
                var coverage=context.coverage();
                assertEquals(1,coverage.get("keyframe_count"));
                assertEquals("SAMPLED",coverage.get("visual_sampling_status"));
                assertEquals(switch(expected) {
                    case "OCR_FAILED" -> "FAILED";
                    case "OCR_EMPTY" -> "NO_TEXT";
                    default -> "SUCCEEDED";
                },coverage.get("ocr_status"));
                assertEquals("OCR".equals(expected)?1:0,context.units().size());
                attempt.incrementAndGet();
            }
            assertEquals(4,keys.size());
            var found=new VideoSearchService(db,videos).search(id,1,"板书专属","KEYWORD",VideoSearchService.Viewer.learner(viewer));
            var item=(Map<?,?>)((List<?>)found.get("items")).getFirst();
            assertEquals("OCR",item.get("origin"));
            assertEquals(2,learning.segments(id,1).size());
            assertTrue(learning.captions(id,null,null,null,20).isEmpty());
            assertEquals("OCR",((Map<?,?>)learning.ask(id,1,"板书专属").get("evidence")).get("origin"));
        } finally {
            for(String key:keys)objects.remove(key);
        }
    }
}
