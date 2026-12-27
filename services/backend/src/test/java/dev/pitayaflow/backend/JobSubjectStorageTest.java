package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PF-LV-10 R13 and R11 on real MySQL: each of the six JobLease statements that join the job's
 * subject keeps filtering an interview (MEDIA) job by pf_media status and version, and the
 * PUBLIC_VIDEO statements filter by pf_public_video DRAFT and source_version. The subject is moved
 * with direct UPDATEs and no cancel flag, so every statement is checked on its own filter.
 */
@EnabledIfEnvironmentVariable(named="PF_S1_R2_INTEGRATION",matches="1")
class JobSubjectStorageTest {
    static JdbcTemplate db;static TransactionTemplate tx;static PolicySnapshots policies;static ObjectStore store;
    static long owner;static HttpServer fixture;static final AtomicInteger sampleRate=new AtomicInteger(),channels=new AtomicInteger();
    static final String prefix="lv10s_"+UUID.randomUUID().toString().replace("-","").substring(0,8);
    static final List<String> media=new ArrayList<>(),videos=new ArrayList<>(),uploaded=new ArrayList<>();

    @BeforeAll static void setup() throws Exception {
        var source=new DriverManagerDataSource(System.getenv("PF_DB_URL"),"pf_s1",System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db=new JdbcTemplate(source);tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        policies=new PolicySnapshots(db,new ObjectMapper(),"../../packages/contracts");
        store=new ObjectStore(System.getenv("PF_MINIO_ENDPOINT"),System.getenv("PF_MINIO_ACCESS_KEY"),System.getenv("PF_MINIO_SECRET_KEY"),System.getenv("PF_MINIO_BUCKET"));
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",prefix,"synthetic-test-only");
        owner=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix);
        fixture=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        fixture.createContext("/v1/listen",exchange->{
            byte[] body=exchange.getRequestBody().readAllBytes();
            if(body.length>=28){var header=ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);channels.set(header.getShort(22));sampleRate.set(header.getInt(24));}
            byte[] out="{\"results\":{\"utterances\":[{\"start\":0.1,\"end\":0.9,\"transcript\":\"synthetic interview line\",\"speaker\":0,\"channel\":0}]}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            try{exchange.sendResponseHeaders(200,out.length);try(var stream=exchange.getResponseBody()){stream.write(out);}}catch(Exception ignored){exchange.close();}
        });
        fixture.start();
    }
    @AfterAll static void cleanup() throws Exception {
        if(fixture!=null)fixture.stop(0);
        if(db==null)return;
        for(String id:media){
            for(String source:db.queryForList("SELECT id FROM pf_transcript_source WHERE media_id=?",String.class,id)){
                db.update("DELETE FROM pf_transcript_segment WHERE source_id=?",source);db.update("DELETE FROM pf_transcript_revision WHERE source_id=?",source);
                db.update("DELETE FROM pf_transcript_machine WHERE source_id=?",source);db.update("DELETE FROM pf_transcript_source WHERE id=?",source);
            }
            for(String job:db.queryForList("SELECT id FROM pf_job WHERE media_id=?",String.class,id)){
                db.update("DELETE FROM pf_transcript_event WHERE job_id=?",job);db.update("DELETE FROM pf_transcribe_input WHERE job_id=?",job);
                db.update("DELETE FROM pf_outbox WHERE job_id=?",job);db.update("DELETE FROM pf_job WHERE id=?",job);
            }
            for(String key:db.queryForList("SELECT object_key FROM pf_media WHERE id=?",String.class,id))uploaded.add(key);
            db.update("DELETE FROM pf_media WHERE id=?",id);
        }
        for(String id:videos){
            for(String job:db.queryForList("SELECT id FROM pf_job WHERE media_id=?",String.class,id))db.update("DELETE FROM pf_job WHERE id=?",job);
            db.update("DELETE FROM pf_public_video WHERE id=?",id);
        }
        for(String key:uploaded)try{store.remove(key);}catch(Exception ignored){/* already gone */}
        db.update("DELETE FROM pf_user WHERE id=?",owner);
    }

    // ---- fixtures: subjects are rows, jobs are QUEUED rows with a signed policy snapshot ----
    static String mediaRow() {
        String id=UUID.randomUUID().toString();media.add(id);
        db.update("INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,kind,status,duration_ms) VALUES(?,?,?,?,?,3,'MP4','ACTIVE',2000)",
                id,owner,"media/"+id,"synthetic.mp4","a".repeat(64));
        return id;
    }
    static String videoRow() {
        String id=UUID.randomUUID().toString();videos.add(id);
        db.update("INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at) VALUES(?,?,?,?,?,3,2000,1,'DRAFT',NOW(3))",
                id,owner,"public-video/"+id+"/1","synthetic subject","b".repeat(64));
        return id;
    }
    static String mediaJob(String subject) {
        String id=UUID.randomUUID().toString();
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,deadline_at) VALUES(?,?,?,1,'PROBE',?,?,'QUEUED',DATE_ADD(NOW(3),INTERVAL 120 SECOND))",
                id,owner,subject,"subject_"+UUID.randomUUID(),"0".repeat(64));
        policies.record(id);return id;
    }
    static String videoJob(String subject) {
        String id=UUID.randomUUID().toString();
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,deadline_at,subject_kind) VALUES(?,?,?,1,'VIDEO_ASR',?,?,'QUEUED',DATE_ADD(NOW(3),INTERVAL 120 SECOND),'PUBLIC_VIDEO')",
                id,owner,subject,"subject_"+UUID.randomUUID(),"0".repeat(64));
        policies.record(id);return id;
    }
    static void driftMedia(String id){db.update("UPDATE pf_media SET content_version=content_version+1 WHERE id=?",id);}
    static void restoreMedia(String id){db.update("UPDATE pf_media SET content_version=1,status='ACTIVE' WHERE id=?",id);}
    static void driftVideo(String id){db.update("UPDATE pf_public_video SET source_version=source_version+1 WHERE id=?",id);}
    static void restoreVideo(String id){db.update("UPDATE pf_public_video SET source_version=1,status='DRAFT' WHERE id=?",id);}
    static Map<String,Object> row(String job){return db.queryForMap("SELECT status,failure_code,epoch,claim_token FROM pf_job WHERE id=?",job);}
    static JobLease lease(){return new JobLease(db,policies,()->{});}

    // ---- R13: MEDIA (interview) paths, one case per statement ----
    @Test void mediaClaimUpdateFiltersStatusAndVersion() {
        String subject=mediaRow();String job=mediaJob(subject);
        driftMedia(subject);
        assertNull(lease().claim(job));
        assertEquals("QUEUED",row(job).get("status"),"the claim UPDATE itself must not take a drifted subject");
        assertEquals(0L,((Number)row(job).get("epoch")).longValue());
        db.update("UPDATE pf_media SET content_version=1,status='DELETING' WHERE id=?",subject);
        assertNull(lease().claim(job));assertEquals("QUEUED",row(job).get("status"));
        restoreMedia(subject);
        var claim=lease().claim(job);
        assertNotNull(claim);assertEquals(1L,claim.epoch());assertEquals("media/"+subject,claim.objectKey());assertEquals(1L,claim.mediaVersion());
    }
    @Test void mediaReadAfterClaimFiltersStatusAndVersion() {
        String subject=mediaRow();String job=mediaJob(subject);
        assertNull(new JobLease(db,policies,()->driftMedia(subject)).claim(job),"read-back after the claim must re-check the subject");
        restoreMedia(subject);
        db.update("UPDATE pf_job SET lease_until=DATE_SUB(NOW(3),INTERVAL 1 SECOND) WHERE id=?",job);
        assertNotNull(lease().claim(job));
    }
    @Test void mediaRenewFiltersStatusAndVersion() {
        String subject=mediaRow();String job=mediaJob(subject);var leases=lease();var claim=leases.claim(job);assertNotNull(claim);
        driftMedia(subject);assertFalse(leases.renew(claim));
        restoreMedia(subject);assertTrue(leases.renew(claim));
    }
    @Test void mediaPublishFiltersStatusAndVersion() {
        String subject=mediaRow();String job=mediaJob(subject);var leases=lease();var claim=leases.claim(job);assertNotNull(claim);
        driftMedia(subject);assertFalse(leases.publishProbe(claim,"{}"));assertEquals("RUNNING",row(job).get("status"));
        restoreMedia(subject);assertTrue(leases.publishProbe(claim,"{}"));assertEquals("SUCCEEDED",row(job).get("status"));
    }
    @Test void mediaCancelBranchTakesADriftedSubject() {
        String subject=mediaRow();String job=mediaJob(subject);var leases=lease();var claim=leases.claim(job);assertNotNull(claim);
        driftMedia(subject);leases.fail(claim,"SYNTHETIC_FAIL");
        assertEquals("CANCELLED",row(job).get("status"));assertEquals("CANCELLED",row(job).get("failure_code"));
    }
    @Test void mediaFailBranchFiltersStatusAndVersion() {
        String subject=mediaRow();String job=mediaJob(subject);var leases=lease();var claim=leases.claim(job);assertNotNull(claim);
        driftMedia(subject);
        assertEquals(0,leases.failBranch(claim,"SYNTHETIC_FAIL",JobLease.Subject.MEDIA),"the fail branch alone must not fail a drifted subject");
        assertEquals("RUNNING",row(job).get("status"));
        restoreMedia(subject);leases.fail(claim,"SYNTHETIC_FAIL");
        assertEquals("FAILED",row(job).get("status"));assertEquals("SYNTHETIC_FAIL",row(job).get("failure_code"));
    }
    @Test void subjectsNeverCrossPaths() {
        String video=videoRow();String videoJob=videoJob(video);
        assertNull(lease().claim(videoJob),"a public-video job is never claimed through the interview path");
        assertEquals("QUEUED",row(videoJob).get("status"));
        String subject=mediaRow();String mediaJob=mediaJob(subject);
        assertNull(lease().claim(mediaJob,JobLease.Subject.PUBLIC_VIDEO));assertEquals("QUEUED",row(mediaJob).get("status"));
        // Even a pf_media row that shares the video's id cannot pull the job onto the interview path.
        db.update("INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,kind,status,duration_ms) VALUES(?,?,?,?,?,3,'MP4','ACTIVE',2000)",
                video,owner,"media/shadow-"+video,"shadow.mp4","c".repeat(64));media.add(video);
        assertNull(lease().claim(videoJob));assertEquals("QUEUED",row(videoJob).get("status"));
    }

    // ---- B: the PUBLIC_VIDEO mirror of the same six statements ----
    @Test void videoClaimAndReadRequireDraftAndCurrentVersion() {
        String subject=videoRow();String job=videoJob(subject);
        driftVideo(subject);assertNull(lease().claim(job,JobLease.Subject.PUBLIC_VIDEO));assertEquals("QUEUED",row(job).get("status"));
        restoreVideo(subject);db.update("UPDATE pf_public_video SET status='PUBLISHED' WHERE id=?",subject);
        assertNull(lease().claim(job,JobLease.Subject.PUBLIC_VIDEO));assertEquals("QUEUED",row(job).get("status"));
        restoreVideo(subject);
        assertNull(new JobLease(db,policies,()->driftVideo(subject)).claim(job,JobLease.Subject.PUBLIC_VIDEO));
        restoreVideo(subject);db.update("UPDATE pf_job SET lease_until=DATE_SUB(NOW(3),INTERVAL 1 SECOND) WHERE id=?",job);
        var claim=lease().claim(job,JobLease.Subject.PUBLIC_VIDEO);
        assertNotNull(claim);assertEquals("public-video/"+subject+"/1",claim.objectKey());assertEquals("b".repeat(64),claim.contentHash());
    }
    @Test void videoRenewPublishCancelAndFailMirrorTheInterviewPaths() {
        String subject=videoRow();String job=videoJob(subject);var leases=lease();
        var claim=leases.claim(job,JobLease.Subject.PUBLIC_VIDEO);assertNotNull(claim);
        driftVideo(subject);
        assertFalse(leases.renew(claim,JobLease.Subject.PUBLIC_VIDEO));
        assertFalse(leases.publish(claim,"{}",JobLease.Subject.PUBLIC_VIDEO));
        assertEquals(0,leases.failBranch(claim,"SYNTHETIC_FAIL",JobLease.Subject.PUBLIC_VIDEO));
        assertEquals("RUNNING",row(job).get("status"));
        restoreVideo(subject);
        assertTrue(leases.renew(claim,JobLease.Subject.PUBLIC_VIDEO));
        assertFalse(leases.renew(claim),"the interview renew never touches a public-video job");
        db.update("UPDATE pf_public_video SET status='PUBLISHED' WHERE id=?",subject);
        leases.fail(claim,"SYNTHETIC_FAIL",JobLease.Subject.PUBLIC_VIDEO);
        assertEquals("CANCELLED",row(job).get("status"),"a subject that left DRAFT takes the cancel branch");

        String second=videoRow();String other=videoJob(second);var claim2=leases.claim(other,JobLease.Subject.PUBLIC_VIDEO);assertNotNull(claim2);
        leases.fail(claim2,"SYNTHETIC_FAIL",JobLease.Subject.PUBLIC_VIDEO);
        assertEquals("FAILED",row(other).get("status"));assertEquals("SYNTHETIC_FAIL",row(other).get("failure_code"));
        String third=videoRow();String done=videoJob(third);var claim3=leases.claim(done,JobLease.Subject.PUBLIC_VIDEO);assertNotNull(claim3);
        assertTrue(leases.publish(claim3,"{}",JobLease.Subject.PUBLIC_VIDEO));assertEquals("SUCCEEDED",row(done).get("status"));
    }
    @Test void deletingMediaCancelsOnlyItsOwnSubjectJobs() throws Exception {
        String subject=mediaRow();String mediaJob=mediaJob(subject);
        String video=videoRow();
        String videoJob=UUID.randomUUID().toString();
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,deadline_at,subject_kind) VALUES(?,?,?,1,'VIDEO_ASR',?,?,'QUEUED',DATE_ADD(NOW(3),INTERVAL 120 SECOND),'PUBLIC_VIDEO')",
                videoJob,owner,subject,"subject_"+UUID.randomUUID(),"0".repeat(64));
        var service=new MediaService(db,store,new Probe(new ObjectMapper(),"ffprobe",12),tx,new ProbeTempFiles(Files.createTempDirectory("pf-lv10-media-").toString()));
        try {service.delete(subject,owner);} finally {service.stopHeartbeats();}
        assertEquals("CANCELLED",row(mediaJob).get("status"));
        assertEquals("QUEUED",row(videoJob).get("status"),"a job of another subject kind is not the deleted media's job");
        db.update("DELETE FROM pf_job WHERE id=?",videoJob);
    }

    // ---- R11: the interview MP4 path still extracts 16 kHz PCM through the shared extract ----
    @Test void interviewMp4StillTranscribesThroughTheSharedExtract() throws Exception {
        Path dir=Files.createTempDirectory("pf-lv10-interview-");Path mp4=dir.resolve("interview.mp4");
        try {
            var process=new ProcessBuilder("ffmpeg","-nostdin","-v","error","-f","lavfi","-i","color=c=black:s=64x64:r=8:d=2",
                    "-f","lavfi","-i","sine=frequency=330:duration=2","-c:v","mpeg4","-c:a","aac","-ac","2","-shortest","-y",mp4.toString())
                    .redirectErrorStream(true).start();
            assertTrue(process.waitFor(20,TimeUnit.SECONDS));assertEquals(0,process.exitValue());
            var mapper=new ObjectMapper();var probe=new Probe(mapper,"ffprobe",12);var temps=new ProbeTempFiles(dir.resolve("probe").toString());
            var mediaService=new MediaService(db,store,probe,tx,temps);
            try {
                var view=mediaService.upload(owner,new MockMultipartFile("file","interview.mp4","video/mp4",Files.readAllBytes(mp4)));
                String id=(String)view.get("media_id");media.add(id);
                var asr=new DeepgramAsr(mapper,"http://127.0.0.1:"+fixture.getAddress().getPort()+"/v1/listen","fixture-only","nova-3",true);
                var transcripts=new TranscriptService(db,tx,mediaService,store,probe,temps,new JobLease(db,policies,()->{}),asr,mapper,new TranscriptEvents(db,tx,mapper),"ffmpeg",policies);
                String task=(String)transcripts.accept(owner,id,"interview_"+UUID.randomUUID()).get("task_id");
                transcripts.run(task);
                assertEquals("SUCCEEDED",row(task).get("status"),String.valueOf(row(task).get("failure_code")));
                assertEquals(16000,sampleRate.get(),"16 kHz PCM as before");assertEquals(2,channels.get(),"channels are kept as before");
            } finally {mediaService.stopHeartbeats();}
        } finally {try(var paths=Files.walk(dir)){for(Path path:paths.sorted(java.util.Comparator.reverseOrder()).toList())Files.deleteIfExists(path);}}
    }
}
