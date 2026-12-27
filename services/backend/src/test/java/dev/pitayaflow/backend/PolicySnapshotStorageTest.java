package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Policy snapshot persistence and tamper refusal against real MySQL. Synthetic rows only. */
@EnabledIfEnvironmentVariable(named="PF_S1_R2_INTEGRATION",matches="1")
class PolicySnapshotStorageTest {
    static JdbcTemplate db;
    static PolicySnapshots policies;
    static TransactionTemplate tx;
    static long owner;
    static String media;
    static final String prefix="pf_policy_"+UUID.randomUUID().toString().replace("-","").substring(0,8);
    static final java.util.List<String> jobs=new java.util.ArrayList<>();

    @BeforeAll static void setup() {
        var source=new DriverManagerDataSource(System.getenv().getOrDefault("PF_DB_URL","jdbc:mysql://127.0.0.1:33761/pitayaflow?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"),"pf_s1",System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db=new JdbcTemplate(source);tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        policies=new PolicySnapshots(db,new ObjectMapper(),"../../packages/contracts");
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",prefix,"synthetic-test-only");
        owner=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix);
        media=UUID.randomUUID().toString();
        db.update("INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,kind,status,duration_ms) VALUES(?,?,?,?,?,3,'MP4','ACTIVE',2000)",
                media,owner,"media/"+media,"synthetic.mp4","0".repeat(64));
    }

    @AfterAll static void cleanup() {
        if(db==null) return;
        for(String id:jobs){db.update("DELETE FROM pf_transcribe_input WHERE job_id=?",id);db.update("DELETE FROM pf_outbox WHERE job_id=?",id);db.update("DELETE FROM pf_job WHERE id=?",id);} // pf_job_policy cascades
        db.update("DELETE FROM pf_media WHERE id=?",media);
        db.update("DELETE FROM pf_user WHERE id=?",owner);
    }

    /**
     * PF-LV-13 Q12: adding the VIDEO_QA execution policy must not move a single byte of the review
     * snapshot. A REVIEW job with fixed admission and deadline instants is signed and its content hash is
     * compared with the value the pre-LV-13 code (main 3befd43) produced for the same row.
     */
    @Test void reviewSnapshotHashIsTheSameAsBeforeVideoQa() {
        var expected=java.util.Map.of("review","56bcff7cd9ac0a59ff7830460cccd3888f9b195bd0e1eaa7c04873bf9fd09d66","review-live","4f521f250597e6c012735db3c7fa03c7d3c0db42c1ba296c9c2d977546358c90");
        for(var entry:expected.entrySet()) {
            String id=UUID.randomUUID().toString();jobs.add(id);
            db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,deadline_at,created_at) VALUES(?,?,?,1,'REVIEW',?,?,'QUEUED','2026-11-09 02:05:00.000','2026-11-09 02:00:00.000')",
                    id,owner,media,"policy_"+UUID.randomUUID(),"0".repeat(64));
            policies.record(id,entry.getKey());
            assertEquals(entry.getValue(),db.queryForObject("SELECT content_hash FROM pf_job_policy WHERE job_id=?",String.class,id),entry.getKey());
        }
    }

    static String job() {
        String id=UUID.randomUUID().toString();jobs.add(id);
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,deadline_at) VALUES(?,?,?,1,'PROBE',?,?,'QUEUED',DATE_ADD(NOW(3),INTERVAL 120 SECOND))",
                id,owner,media,"policy_"+UUID.randomUUID(),"0".repeat(64));
        policies.record(id);
        return id;
    }

    @Test void normalSnapshotIsWrittenAndVerified() {
        String id=job();
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM pf_job_policy WHERE job_id=?",Integer.class,id));
        assertNull(policies.verify(id),"fresh snapshot must verify");
        assertTrue(policies.allow(id),"fresh snapshot must allow the claim");
        assertNotNull(new JobLease(db).claim(id),"claim must succeed");
    }

    @Test void tamperedMaxCallsIsRefusedAndFailsTheJob() {
        String id=job();
        db.update("UPDATE pf_job_policy SET snapshot_json=JSON_SET(snapshot_json,'$.foreground.maxCalls',9) WHERE job_id=?",id);
        assertEquals("content hash mismatch",policies.verify(id));
        assertFalse(policies.allow(id));
        var row=db.queryForMap("SELECT status,failure_code FROM pf_job WHERE id=?",id);
        assertEquals("FAILED",row.get("status"));
        assertEquals(PolicySnapshots.INVALID,row.get("failure_code"));
        assertNull(new JobLease(db).claim(id),"claim must be refused");
    }

    @Test void jobCreationWritesTheSnapshot() throws Exception {
        var asr=mock(DeepgramAsr.class);
        when(asr.configured()).thenReturn(true);
        when(asr.configVersion()).thenReturn("cfg-1");
        var transcripts=new TranscriptService(db,tx,null,null,null,null,new JobLease(db),asr,new ObjectMapper(),
                new TranscriptEvents(db,tx,new ObjectMapper()),"ffmpeg",policies);
        var task=transcripts.accept(owner,media,"policy_"+UUID.randomUUID());
        String jobId=(String)task.get("task_id");jobs.add(jobId);
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM pf_job_policy WHERE job_id=?",Integer.class,jobId),
                "job admission must persist the policy snapshot");
        assertNull(policies.verify(jobId));
    }

    @Test void finalizedSnapshotReSignsAndOldHashIsRejected() throws Exception {
        String id=job();
        String stored=db.queryForObject("SELECT snapshot_json FROM pf_job_policy WHERE job_id=?",String.class,id);
        Instant accepted=Instant.parse(new ObjectMapper().readTree(stored).path("acceptedAt").asText());
        String finalized=policies.finalizeSnapshot(stored,accepted.plusSeconds(3600),"FEEDBACK");
        String newHash=new ObjectMapper().readTree(finalized).path("contentHash").asText();
        assertNotEquals(newHash,new ObjectMapper().readTree(stored).path("contentHash").asText());
        db.update("UPDATE pf_job_policy SET snapshot_json=?,content_hash=? WHERE job_id=?",finalized,newHash,id);
        assertNull(policies.verify(id),"re-signed snapshot must verify");
        db.update("UPDATE pf_job_policy SET content_hash=? WHERE job_id=?",new ObjectMapper().readTree(stored).path("contentHash").asText(),id);
        assertEquals("content hash column mismatch",policies.verify(id),"old hash must be rejected");
    }
}
