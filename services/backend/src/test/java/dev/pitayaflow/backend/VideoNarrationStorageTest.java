package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PF-LV-10 R1–R10 on real MySQL/MinIO: a generated MP4, a local HTTP ASR fixture, three synthetic
 * accounts. No supplier call; every transcript line below is synthetic.
 */
@EnabledIfEnvironmentVariable(named="PF_S3_INTEGRATION",matches="1")
class VideoNarrationStorageTest {
    static JdbcTemplate db;static TransactionTemplate tx;static ObjectStore store;
    static PublicVideoService videos;static VideoLearningService learning;static LearningCardService cards;
    static JobLease leases;static PolicySnapshots policies;static PublicVideoNarration narration;static JobService jobs;
    static HttpServer fixture;static Path tempDir,mp4;
    static long author,viewer;
    static final String prefix="lv10_"+UUID.randomUUID().toString().replace("-","").substring(0,8);
    static final List<String> ids=new ArrayList<>();
    static final AtomicReference<String> mode=new AtomicReference<>("OK");
    static final AtomicInteger requests=new AtomicInteger();
    static final AtomicInteger lastSampleRate=new AtomicInteger();
    static final AtomicReference<Runnable> beforeCommit=new AtomicReference<>();
    static volatile CountDownLatch entered,release;

    /** Two synthetic utterances; the request number is in the text so a late worker's units are recognisable. */
    static String twoUtterances(int request) {
        return "{\"results\":{\"utterances\":[{\"start\":0.2,\"end\":1.2,\"transcript\":\"合成讲解 第"+request+"次请求：队列先排队再执行。\",\"speaker\":0,\"channel\":0,\"confidence\":0.9},"
                +"{\"start\":1.4,\"end\":2.6,\"transcript\":\"合成讲解 第"+request+"次请求：限流保护下游。\",\"speaker\":1,\"channel\":0}]}}";
    }
    static final String LONG_TEXT="甲".repeat(399)+"。"+"乙".repeat(299)+"！"+"丙".repeat(700);
    static String longUtterance() {
        return "{\"results\":{\"utterances\":[{\"start\":0.1,\"end\":2.9,\"transcript\":\""+LONG_TEXT+"\",\"speaker\":0,\"channel\":0}]}}";
    }

    @BeforeAll static void setup() throws Exception {
        var source=new DriverManagerDataSource(System.getenv("PF_DB_URL"),"pf_s1",System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db=new JdbcTemplate(source);tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        store=new ObjectStore(System.getenv("PF_MINIO_ENDPOINT"),System.getenv("PF_MINIO_ACCESS_KEY"),System.getenv("PF_MINIO_SECRET_KEY"),System.getenv("PF_MINIO_BUCKET"));
        tempDir=Files.createTempDirectory("pf-lv10-");
        mp4=tempDir.resolve("synthetic.mp4");
        Process process=new ProcessBuilder("ffmpeg","-nostdin","-v","error","-f","lavfi","-i","color=c=blue:s=160x90:r=12:d=3",
                "-f","lavfi","-i","sine=frequency=440:duration=3","-c:v","mpeg4","-c:a","aac","-shortest","-y",mp4.toString())
                .redirectErrorStream(true).start();
        assertTrue(process.waitFor(20,TimeUnit.SECONDS));
        assertEquals(0,process.exitValue(),new String(process.getInputStream().readAllBytes()));
        for(String name:List.of(prefix+"a",prefix+"b"))db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",name,"synthetic-test-only");
        author=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix+"a");
        viewer=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix+"b");
        fixture=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        fixture.createContext("/v1/listen",exchange->{
            byte[] body=exchange.getRequestBody().readAllBytes();
            int request=requests.incrementAndGet();
            if(body.length>=28)lastSampleRate.set(ByteBuffer.wrap(body,24,4).order(ByteOrder.LITTLE_ENDIAN).getInt());
            String current=mode.get();
            if("SLOW".equals(current)){entered.countDown();try{release.await(10,TimeUnit.SECONDS);}catch(InterruptedException error){Thread.currentThread().interrupt();}}
            if("ERROR500".equals(current)){try{exchange.sendResponseHeaders(500,-1);}finally{exchange.close();}return;}
            String json="EMPTY".equals(current)?"{\"results\":{\"utterances\":[]}}":"LONG".equals(current)?longUtterance():twoUtterances(request);
            byte[] out=json.getBytes(StandardCharsets.UTF_8);
            try{exchange.sendResponseHeaders(200,out.length);try(var stream=exchange.getResponseBody()){stream.write(out);}}catch(Exception ignored){exchange.close();}
        });
        fixture.start();
        var mapper=new ObjectMapper();var probe=new Probe(mapper,"ffprobe",12);
        var temps=new ProbeTempFiles(tempDir.resolve("probe").toString());
        videos=new PublicVideoService(db,store,probe,temps,tx);
        learning=new VideoLearningService(db,videos,tx);
        cards=new LearningCardService(db,videos,tx);
        policies=new PolicySnapshots(db,mapper,"../../packages/contracts");
        leases=new JobLease(db,policies,()->{});
        var asr=new DeepgramAsr(mapper,"http://127.0.0.1:"+fixture.getAddress().getPort()+"/v1/listen","fixture-only","nova-3",true);
        narration=new PublicVideoNarration(db,tx,store,probe,temps,leases,asr,mapper,policies,"ffmpeg",()->{
            Runnable hook=beforeCommit.get();if(hook!=null)hook.run();
        });
        jobs=new JobService(db,tx,null,store,probe,mapper,temps,leases,null,null,null,policies,narration);
    }
    @AfterEach void reset() {mode.set("OK");beforeCommit.set(null);if(release!=null)release.countDown();}
    @AfterAll static void cleanup() throws Exception {
        if(fixture!=null)fixture.stop(0);
        if(db!=null){
            for(String id:ids){
                for(String job:db.queryForList("SELECT id FROM pf_job WHERE media_id=?",String.class,id)){
                    db.update("DELETE FROM pf_outbox WHERE job_id=?",job);db.update("DELETE FROM pf_job WHERE id=?",job);
                }
                db.update("DELETE FROM pf_learning_card WHERE video_id=?",id);
                db.update("DELETE FROM pf_video_unit WHERE video_id=?",id);
                db.update("DELETE FROM pf_video_segment WHERE video_id=?",id);
                var keys=db.queryForList("SELECT object_key FROM pf_public_video WHERE id=?",String.class,id);
                db.update("DELETE FROM pf_video_stats WHERE video_id=?",id);
                db.update("DELETE FROM pf_public_video WHERE id=?",id);
                for(String key:keys)try{store.remove(key);}catch(Exception ignored){/* never uploaded */}
            }
            for(String key:db.queryForList("SELECT object_key FROM pf_video_retired_object WHERE object_key LIKE 'public-video/%'",String.class)){
                if(ids.stream().anyMatch(id->key.startsWith("public-video/"+id+"/"))){store.remove(key);db.update("DELETE FROM pf_video_retired_object WHERE object_key=?",key);}
            }
            if(author>0)db.update("DELETE FROM pf_user WHERE id IN (?,?)",author,viewer);
        }
        if(videos!=null)videos.stopHeartbeats();
        if(tempDir!=null)try(var paths=Files.walk(tempDir)){for(Path path:paths.sorted(java.util.Comparator.reverseOrder()).toList())Files.deleteIfExists(path);}
    }

    static MockMultipartFile file() throws Exception {return new MockMultipartFile("file","synthetic.mp4","video/mp4",Files.readAllBytes(mp4));}
    static String draft() throws Exception {
        String id=(String)videos.upload(author,"合成讲解草稿",true,file()).get("video_id");ids.add(id);return id;
    }
    static String key() {return "lv10_"+UUID.randomUUID().toString().replace("-","");}
    static String accept(String id,long version) {return (String)narration.accept(author,id,version,key()).get("task_id");}
    static Map<String,Object> job(String id) {return db.queryForMap("SELECT status,failure_code,epoch,subject_kind,operation FROM pf_job WHERE id=?",id);}
    static int asrUnits(String video,long version) {
        return db.queryForObject("SELECT COUNT(*) FROM pf_video_segment WHERE video_id=? AND source_version=? AND origin='ASR'",Integer.class,video,version);
    }
    static int unitsOfJob(String job) {return db.queryForObject("SELECT COUNT(*) FROM pf_video_segment WHERE job_id=?",Integer.class,job);}
    static Map<String,Object> coverage(String video,long version) {
        var rows=db.queryForList("SELECT status,failure_code,start_ms,end_ms,job_id,modality,unit_key FROM pf_video_unit WHERE video_id=? AND source_version=?",video,version);
        return rows.isEmpty()?null:rows.getFirst();
    }

    @Test void happyPathWritesUtteranceUnitsCoverageAndASourceLabelledView() throws Exception {
        String id=draft();String task=accept(id,1);
        assertEquals("PUBLIC_VIDEO",job(task).get("subject_kind"));assertEquals("VIDEO_ASR",job(task).get("operation"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM pf_job_policy WHERE job_id=?",Integer.class,task));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM pf_outbox WHERE job_id=?",Integer.class,task));
        jobs.run(task);
        assertEquals("SUCCEEDED",job(task).get("status"));
        assertEquals(16000,lastSampleRate.get(),"the shared extract produces 16 kHz PCM for videos too");
        @SuppressWarnings("unchecked") var own=(List<Map<String,Object>>)(List<?>)learning.ownSegments(id,author,1);
        assertEquals(2,own.size());
        for(var segment:own){
            assertEquals("ASR",segment.get("origin"));assertEquals("UTTERANCE",segment.get("time_precision"));
            assertEquals("NARRATION",segment.get("source_type"));
        }
        assertEquals(200L,((Number)own.getFirst().get("start_ms")).longValue());assertEquals(1200L,((Number)own.getFirst().get("end_ms")).longValue());
        var rows=db.queryForList("SELECT unit_key,job_id,text_sha256,text_content FROM pf_video_segment WHERE video_id=? ORDER BY start_ms",id);
        assertEquals("asr:seg-00001",rows.getFirst().get("unit_key"));assertEquals(task,rows.getFirst().get("job_id"));
        assertEquals(TranscriptService.hash((String)rows.getFirst().get("text_content")),rows.getFirst().get("text_sha256"));
        var cover=coverage(id,1);
        assertEquals("SUCCEEDED",cover.get("status"));assertEquals("NARRATION",cover.get("modality"));assertEquals("audio-0",cover.get("unit_key"));
        assertEquals(0L,((Number)cover.get("start_ms")).longValue());
        assertEquals(videos.owned(id,author).durationMs(),((Number)cover.get("end_ms")).longValue());
        var view=jobs.view(task,author);
        assertEquals("PUBLIC_VIDEO",view.get("subject_kind"));assertEquals(id,view.get("video_id"));assertEquals("SUCCEEDED",view.get("status"));
        var units=narration.units(id,author,1);
        assertEquals("SUCCEEDED",((List<Map<String,Object>>)units.get("units")).getFirst().get("status"));
        // A handwritten segment keeps the old origin wording; only time_precision is new.
        var written=learning.addSegment(id,author,1,0,100,"NARRATION","手写合成讲解",true);
        assertEquals("SYNTHETIC_SCRIPT",written.get("origin"));assertEquals("AUTHORED",written.get("time_precision"));
        // Learning cards can cite an ASR unit once the version is published (no card code changed).
        videos.publish(id,author,1);
        long asrSegment=((Number)own.getFirst().get("segment_id")).longValue();
        var card=cards.create(viewer,id,1,asrSegment,null,"合成笔记");
        assertEquals("AVAILABLE",card.get("source_status"));
        assertTrue(learning.segments(id,1).stream().anyMatch(segment->"ASR".equals(segment.get("origin"))),"learners see published ASR units");
    }

    @Test void r1VersionReplacedBeforeCommitLeavesNoUnitsOnEitherVersion() throws Exception {
        String id=draft();String task=accept(id,1);
        beforeCommit.set(()->{try{videos.replace(id,author,1,"合成讲解草稿 v2",true,file());}catch(Exception error){throw new IllegalStateException(error);}});
        narration.run(task);
        assertEquals("FAILED",job(task).get("status"));assertEquals("VIDEO_VERSION_CHANGED",job(task).get("failure_code"));
        assertEquals(0,unitsOfJob(task));assertEquals(0,asrUnits(id,1));assertEquals(0,asrUnits(id,2));
        assertNull(coverage(id,1));assertNull(coverage(id,2));
    }

    @Test void r1VersionReplacedDuringTheHttpCallUsesTheSameCode() throws Exception {
        String id=draft();String task=accept(id,1);
        entered=new CountDownLatch(1);release=new CountDownLatch(1);mode.set("SLOW");
        var pool=Executors.newSingleThreadExecutor();
        try {
            var work=pool.submit(()->narration.run(task));
            assertTrue(entered.await(10,TimeUnit.SECONDS));
            videos.replace(id,author,1,"合成讲解草稿 v2",true,file());
            release.countDown();work.get(20,TimeUnit.SECONDS);
        } finally {release.countDown();pool.shutdownNow();}
        assertEquals("FAILED",job(task).get("status"));assertEquals("VIDEO_VERSION_CHANGED",job(task).get("failure_code"));
        assertEquals(0,unitsOfJob(task));assertNull(coverage(id,1));
    }

    @Test void r2PublishedOrWithdrawnBeforeCommitIsRefused() throws Exception {
        String published=draft();
        learning.addSegment(published,author,1,0,1000,"NARRATION","手写合成讲解",true);
        String first=accept(published,1);
        beforeCommit.set(()->videos.publish(published,author,1));
        narration.run(first);
        assertEquals("FAILED",job(first).get("status"));assertEquals("VIDEO_STATE_CHANGED",job(first).get("failure_code"));
        assertEquals(1,learning.segments(published,1).size(),"the published version keeps only its handwritten segment");
        assertEquals(0,asrUnits(published,1));assertNull(coverage(published,1));

        String withdrawn=draft();
        learning.addSegment(withdrawn,author,1,0,1000,"NARRATION","手写合成讲解",true);
        String second=accept(withdrawn,1);
        beforeCommit.set(()->{videos.publish(withdrawn,author,1);videos.withdraw(withdrawn,author,1);});
        narration.run(second);
        assertEquals("VIDEO_STATE_CHANGED",job(second).get("failure_code"));assertEquals(0,asrUnits(withdrawn,1));
    }

    @Test void r3LateWorkerIsRefusedAfterReclaim() throws Exception {
        String id=draft();String task=accept(id,1);
        var claimA=leases.claim(task,JobLease.Subject.PUBLIC_VIDEO);assertNotNull(claimA);
        var claimB=new AtomicReference<JobLease.Claim>();
        int requestA=requests.get()+1;
        beforeCommit.set(()->{
            db.update("UPDATE pf_job SET lease_until=DATE_SUB(NOW(3),INTERVAL 1 SECOND) WHERE id=?",task);
            claimB.set(leases.claim(task,JobLease.Subject.PUBLIC_VIDEO));
        });
        narration.execute(claimA);
        assertNotNull(claimB.get());assertTrue(claimB.get().epoch()>claimA.epoch());
        assertEquals("RUNNING",job(task).get("status"),"worker A must not settle a job worker B owns");
        assertEquals(0,unitsOfJob(task),"worker A wrote nothing");
        beforeCommit.set(null);
        int requestB=requests.get()+1;
        narration.execute(claimB.get());
        assertEquals("SUCCEEDED",job(task).get("status"));
        assertEquals(claimB.get().epoch(),((Number)job(task).get("epoch")).longValue());
        var texts=db.queryForList("SELECT text_content FROM pf_video_segment WHERE video_id=? AND origin='ASR'",String.class,id);
        assertEquals(2,texts.size(),"one set of units");
        assertTrue(texts.stream().allMatch(text->text.contains("第"+requestB+"次")),"units come from worker B");
        assertTrue(texts.stream().noneMatch(text->text.contains("第"+requestA+"次")),"worker A's units never landed");
    }

    @Test void r4SecondAcceptWhileActiveReturnsTheSameJobAndCallsAsrOnce() throws Exception {
        String id=draft();int before=requests.get();
        String first=accept(id,1);String second=accept(id,1);
        String sameKey=key();
        String third=(String)narration.accept(author,id,1,sameKey).get("task_id");
        String fourth=(String)narration.accept(author,id,1,sameKey).get("task_id");
        // Run every job the admissions created; the provider call count is the observable cost.
        for(String job:db.queryForList("SELECT id FROM pf_job WHERE media_id=?",String.class,id))jobs.run(job);
        assertEquals(before+1,requests.get(),"the fixture is called exactly once");
        assertEquals(first,second);assertEquals(first,third);assertEquals(first,fourth);
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM pf_job WHERE media_id=? AND operation='VIDEO_ASR'",Integer.class,id));
        assertEquals("SUCCEEDED",job(first).get("status"));
    }

    @Test void r5EmptyOutputSucceedsAsNoSpeechAndPublishStaysBlocked() throws Exception {
        String id=draft();mode.set("EMPTY");String task=accept(id,1);
        narration.run(task);
        assertEquals("SUCCEEDED",job(task).get("status"));assertNull(job(task).get("failure_code"));
        assertEquals("NO_SPEECH",coverage(id,1).get("status"));assertEquals(0,asrUnits(id,1));
        var refused=assertThrows(ApiError.class,()->videos.publish(id,author,1));
        assertEquals(400,refused.getStatusCode().value());assertEquals("source segment required",refused.getReason());
    }

    @Test void r6PersistentProviderErrorIsFailedNotNoSpeech() throws Exception {
        String id=draft();mode.set("ERROR500");int before=requests.get();String task=accept(id,1);
        narration.run(task);
        assertEquals("FAILED",job(task).get("status"));assertEquals("ASR_RETRY_EXHAUSTED",job(task).get("failure_code"));
        assertEquals("FAILED",coverage(id,1).get("status"));assertEquals("ASR_RETRY_EXHAUSTED",coverage(id,1).get("failure_code"));
        assertEquals(before+3,requests.get(),"bounded retries");
        // A failed version can be retried with a new key and then succeeds.
        mode.set("OK");String retry=accept(id,1);assertNotEquals(task,retry);narration.run(retry);
        assertEquals("SUCCEEDED",coverage(id,1).get("status"));assertNull(coverage(id,1).get("failure_code"));
    }

    @Test void r7OverFortyMinutesIsRefusedWithoutAJob() {
        String id=UUID.randomUUID().toString();ids.add(id);
        db.update("INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at) VALUES(?,?,?,?,?,?,?,1,'DRAFT',NOW(3))",
                id,author,"public-video/"+id+"/1","四十一分钟合成","0".repeat(64),1L,41L*60_000);
        var refused=assertThrows(ApiError.class,()->narration.accept(author,id,1,key()));
        assertEquals(409,refused.getStatusCode().value());assertEquals("ASR_DURATION_LIMIT",refused.getReason());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_job WHERE media_id=?",Integer.class,id));
        db.update("UPDATE pf_public_video SET duration_ms=? WHERE id=?",DeepgramAsr.MAX_ASR_MILLIS,id);
        String task=accept(id,1);assertNotNull(task);jobs.cancel(task,author);
        assertEquals("CANCELLED",job(task).get("status"));
    }

    @Test void r8OnlyTheOwnerSeesOrStartsDraftNarration() throws Exception {
        String id=draft();
        assertEquals(404,assertThrows(ApiError.class,()->narration.accept(viewer,id,1,key())).getStatusCode().value());
        assertEquals(404,assertThrows(ApiError.class,()->narration.units(id,viewer,1)).getStatusCode().value());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_job WHERE media_id=?",Integer.class,id));
        String task=accept(id,1);narration.run(task);
        assertEquals(404,assertThrows(ApiError.class,()->jobs.view(task,viewer)).getStatusCode().value());
        assertEquals(404,assertThrows(ApiError.class,()->learning.segments(id,1)).getStatusCode().value(),"learners cannot read draft units");
        assertEquals(404,assertThrows(ApiError.class,()->learning.ownSegments(id,viewer,1)).getStatusCode().value());
        assertEquals(409,assertThrows(ApiError.class,()->narration.accept(author,id,2,key())).getStatusCode().value(),"stale version");
        assertEquals(404,assertThrows(ApiError.class,()->narration.accept(author,UUID.randomUUID().toString(),1,key())).getStatusCode().value());
        videos.publish(id,author,1);
        assertEquals(409,assertThrows(ApiError.class,()->narration.accept(author,id,1,key())).getStatusCode().value(),"only drafts");
    }

    @Test void r9AbandonedVideoJobIsRecoveredAndAnExpiredOneFailsWithDeadline() throws Exception {
        String id=draft();String task=accept(id,1);
        assertNotNull(leases.claim(task,JobLease.Subject.PUBLIC_VIDEO),"a worker claims and crashes");
        db.update("UPDATE pf_job SET lease_until=DATE_SUB(NOW(3),INTERVAL 1 SECOND),created_at='2000-01-01 00:00:00.000' WHERE id=?",task);
        assertTrue(jobs.recoverable().contains(task));
        jobs.run(task);
        assertEquals("SUCCEEDED",job(task).get("status"));assertEquals(2,asrUnits(id,1));

        String late=draft();String expired=accept(late,1);
        assertNotNull(leases.claim(expired,JobLease.Subject.PUBLIC_VIDEO));
        db.update("UPDATE pf_job SET lease_until=DATE_SUB(NOW(3),INTERVAL 2 SECOND),deadline_at=DATE_SUB(NOW(3),INTERVAL 1 SECOND) WHERE id=?",expired);
        jobs.expireTerminated();
        assertEquals("FAILED",job(expired).get("status"));assertEquals("DEADLINE",job(expired).get("failure_code"));
    }

    @Test void r10LongUtterancesAreSplitInsideTheirRangeAndUnitKeysAreUnique() throws Exception {
        String id=draft();mode.set("LONG");String task=accept(id,1);
        narration.run(task);
        assertEquals("SUCCEEDED",job(task).get("status"));
        var rows=db.queryForList("SELECT unit_key,start_ms,end_ms,text_content,time_precision FROM pf_video_segment WHERE video_id=? AND origin='ASR' ORDER BY start_ms",id);
        assertEquals(4,rows.size());
        long previous=100;StringBuilder joined=new StringBuilder();
        for(var row:rows){
            long start=((Number)row.get("start_ms")).longValue(),end=((Number)row.get("end_ms")).longValue();
            assertEquals(previous,start);assertTrue(end>start);previous=end;
            assertTrue(((String)row.get("text_content")).length()<=600);joined.append(row.get("text_content"));
            assertEquals("UTTERANCE",row.get("time_precision"));
        }
        assertEquals(2900,previous);assertEquals(LONG_TEXT,joined.toString(),"split, never truncated");
        assertEquals("asr:seg-00001#1",rows.getFirst().get("unit_key"));
        assertThrows(DuplicateKeyException.class,()->db.update("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content,origin,time_precision,unit_key,job_id) VALUES(?,1,0,10,'NARRATION','dup','ASR','UTTERANCE','asr:seg-00001#1',?)",id,task));
    }

    @Test void cancellingAVideoJobWhileQueuedOrRunningEndsCancelled() throws Exception {
        String id=draft();String queued=accept(id,1);
        jobs.cancel(queued,author);
        assertEquals("CANCELLED",jobs.view(queued,author).get("status"));
        String running=accept(id,1);assertNotEquals(queued,running);
        entered=new CountDownLatch(1);release=new CountDownLatch(1);mode.set("SLOW");
        var pool=Executors.newSingleThreadExecutor();
        try {
            var work=pool.submit(()->narration.run(running));
            assertTrue(entered.await(10,TimeUnit.SECONDS));
            jobs.cancel(running,author);
            release.countDown();work.get(20,TimeUnit.SECONDS);
        } finally {release.countDown();pool.shutdownNow();}
        assertEquals("CANCELLED",job(running).get("status"));assertEquals("CANCELLED",job(running).get("failure_code"));
        assertEquals(0,asrUnits(id,1));assertNull(coverage(id,1));
    }
}
