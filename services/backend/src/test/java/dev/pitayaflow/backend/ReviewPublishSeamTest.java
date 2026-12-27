package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** Saved production bridge frames cross the Java delivery gate into a real MySQL publication. */
@EnabledIfEnvironmentVariable(named="PF_S1_R2_INTEGRATION",matches="1")
class ReviewPublishSeamTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    // Frozen copy of MR2-01's production bridge output for isolated runtime builds.
    private static final Path FRAMES=Path.of("src/test/resources/review-bridge-frames.json");
    private static final String SOURCE="practice-source",JOB="task",ATTEMPT="attempt",RUN="run";

    @Test void acceptedFramePublishesAndOutputLimitFrameFailsWithoutAResult() throws Exception {
        JsonNode frames=MAPPER.readTree(Files.readString(FRAMES));
        assertEquals(3,frames.size());
        assertEquals("accepted",frames.get(1).path("delivery_reason").asText());
        assertEquals("output_limit",frames.get(2).path("delivery_reason").asText());
        int exact=frames.get(1).path("execution").path("output_bytes").asInt();
        var policy=new ReviewExecutionPolicy(2,12,exact,300_000);
        var ds=new DriverManagerDataSource(System.getenv("PF_DB_URL"),"pf_s1",System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(ds).load().migrate();
        var db=new JdbcTemplate(ds);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        String mediaId=UUID.randomUUID().toString(),username="mr2seam_"+UUID.randomUUID().toString().substring(0,8);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_transcript_source WHERE id=?",Integer.class,SOURCE),
                "saved frame source id is already in use");
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_job WHERE id=?",Integer.class,JOB),
                "saved frame job id is already in use");
        Long owner=null;
        try {
            db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",username,"synthetic-test-only");
            owner=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,username);
            db.update("INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,kind,status) VALUES(?,?,?,?,?,1,'AUDIO','ACTIVE')",
                    mediaId,owner,"mr2-seam/"+mediaId,"synthetic.wav","0".repeat(64));
            db.update("INSERT INTO pf_transcript_source(id,owner_id,media_id,media_version,current_revision) VALUES(?,?,?,?,1)",SOURCE,owner,mediaId,1);
            db.update("INSERT INTO pf_transcript_revision(source_id,revision,origin,content_sha256,speaker_revision,provider,model,parameters_json) VALUES(?,1,'SYNTHETIC',?,1,'fixture','fixture','{}')",
                    SOURCE,"1".repeat(64));
            segment(db,"seg-q1",0,1000,"Synthetic question one","INTERVIEWER");
            segment(db,"seg-a1",1000,2000,"Synthetic answer one","ME");
            segment(db,"seg-q2",2000,3000,"Synthetic question two","INTERVIEWER");
            segment(db,"seg-a2",3000,4000,"Synthetic answer two","ME");
            String outline="""
                    {"groups":[{"id":"q-1","question_ids":["seg-q1"],"answer_ids":["seg-a1"]},
                               {"id":"q-2","question_ids":["seg-q2"],"answer_ids":["seg-a2"]}]}
                    """.trim();
            String outlineHash=sha(outline);
            db.update("INSERT INTO pf_review_outline(source_id,current_revision) VALUES(?,1)",SOURCE);
            db.update("INSERT INTO pf_review_outline_revision(source_id,revision,transcript_revision,content_sha256,content_json) VALUES(?,1,1,?,?)",
                    SOURCE,outlineHash,outline);
            var materials=new MaterialService(db,tx,MAPPER);
            var service=new QuestionReviewService(db,tx,MAPPER,new JobLease(db),null,materials,new PracticeService(db,tx,MAPPER,materials),
                    "fixed-dsh","success","review",true,0,300,new PolicySnapshots(db,MAPPER,"../../packages/contracts"),
                    new ReviewDraftContract(MAPPER,"../../packages/contracts"));
            var publish=QuestionReviewService.class.getDeclaredMethod("publish",JobLease.Claim.class,QuestionReviewService.Input.class,
                    String.class,String.class,JsonNode.class,QuestionReviewService.Observed.class,Instant.class);
            publish.setAccessible(true);
            var inputMethod=QuestionReviewService.class.getDeclaredMethod("input",String.class);
            inputMethod.setAccessible(true);
            for(int index:List.of(1,2)) {
                JsonNode frame=frames.get(index);
                assertEquals(JOB,frame.path("task_id").asText());
                assertEquals(ATTEMPT,frame.path("attempt_id").asText());
                assertEquals(RUN,frame.path("run_id").asText());
                insertJob(db,owner,mediaId,outlineHash);
                var deadline=db.queryForObject("SELECT deadline_at FROM pf_job WHERE id=?",Timestamp.class,JOB).toInstant();
                var claim=new JobLease.Claim(JOB,1,"mr2-seam-token","synthetic-key","0".repeat(64),1,Duration.ofSeconds(60));
                if(index==1) {
                    db.update("INSERT INTO pf_agent_grant(attempt_id,job_id,epoch,claim_token,token_sha256,run_id,expires_at,state) VALUES(?,?,?,?,?,?,DATE_ADD(NOW(3),INTERVAL 60 SECOND),'READY')",
                            ATTEMPT,JOB,1,claim.token(),sha("mr2-seam-grant"),RUN);
                    service.attemptServed.put(ATTEMPT,java.util.Set.of("seg-q1","seg-a1","seg-q2","seg-a2"));
                    assertDoesNotThrow(()->policy.requireDelivery(frame,"hash"));
                    var input=(QuestionReviewService.Input)inputMethod.invoke(service,JOB);
                    assertEquals(SOURCE,input.sourceId());
                    var observed=new QuestionReviewService.Observed(frame.path("provider").asText(),frame.path("model").asText(),
                            frame.path("execution").path("requests_admitted").asInt(),frame.path("response_model").asText());
                    try {
                        publish.invoke(service,claim,input,ATTEMPT,RUN,adaptFrozenDraftToCurrentContract(frame.path("draft")),observed,deadline);
                    } catch(InvocationTargetException error) {throw new AssertionError("accepted bridge frame did not publish",error.getCause());}
                    assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM pf_review_result WHERE job_id=?",Integer.class,JOB));
                    assertEquals("SUCCEEDED",db.queryForObject("SELECT status FROM pf_job WHERE id=?",String.class,JOB));
                    System.out.println("PF_MR2_SEAM accepted result_rows=1 status=SUCCEEDED deadline_from_db=true");
                } else {
                    String code=assertThrows(IllegalStateException.class,()->policy.requireDelivery(frame,"hash")).getMessage();
                    assertEquals("OUTPUT_LIMIT",code);
                    new JobLease(db).fail(claim,code);
                    assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_review_result WHERE job_id=?",Integer.class,JOB));
                    var failed=db.queryForMap("SELECT status,failure_code FROM pf_job WHERE id=?",JOB);
                    assertEquals("FAILED",failed.get("status"));assertEquals("OUTPUT_LIMIT",failed.get("failure_code"));
                    System.out.println("PF_MR2_SEAM output_limit result_rows=0 status=FAILED failure_code=OUTPUT_LIMIT");
                }
                deleteJob(db);
                service.attemptServed.clear();
            }
        } finally {
            deleteJob(db);
            db.update("DELETE FROM pf_review_outline_revision WHERE source_id=?",SOURCE);
            db.update("DELETE FROM pf_review_outline WHERE source_id=?",SOURCE);
            db.update("DELETE FROM pf_transcript_segment WHERE source_id=?",SOURCE);
            db.update("DELETE FROM pf_transcript_revision WHERE source_id=?",SOURCE);
            db.update("DELETE FROM pf_transcript_source WHERE id=?",SOURCE);
            db.update("DELETE FROM pf_media WHERE id=?",mediaId);
            if(owner!=null)db.update("DELETE FROM pf_user WHERE id=?",owner);
        }
    }

    private static void segment(JdbcTemplate db,String id,long start,long end,String text,String role) {
        db.update("INSERT INTO pf_transcript_segment(source_id,revision,segment_id,start_ms,end_ms,text_content,speaker_id,role_name,track_index) VALUES(?,1,?,?,?,?,?, ?,0)",
                SOURCE,id,start,end,text,role.equals("ME")?"speaker-1":"speaker-0",role);
    }
    private static void insertJob(JdbcTemplate db,long owner,String mediaId,String outlineHash) {
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,epoch,claim_token,lease_until,deadline_at) VALUES(?,?,?,1,'REVIEW',?,?,'RUNNING',1,?,DATE_ADD(NOW(3),INTERVAL 60 SECOND),DATE_ADD(NOW(3),INTERVAL 300 SECOND))",
                JOB,owner,mediaId,"mr2-seam-"+UUID.randomUUID(),"2".repeat(64),"mr2-seam-token");
        db.update("INSERT INTO pf_review_input(job_id,source_id,source_revision,source_sha256,speaker_revision,outline_revision,outline_sha256,rule_version,model_version,tool_version,materials_json,selection_revision,practice_json) VALUES(?,?,1,?,1,1,?,?,?,?,'[]',0,'[]')",
                JOB,SOURCE,"1".repeat(64),outlineHash,QuestionReviewService.RULE,QuestionReviewService.MODEL,QuestionReviewService.TOOL);
    }
    private static void deleteJob(JdbcTemplate db) {
        db.update("DELETE FROM pf_review_result WHERE job_id=?",JOB);
        db.update("DELETE FROM pf_agent_grant WHERE job_id=?",JOB);
        db.update("DELETE FROM pf_review_input WHERE job_id=?",JOB);
        db.update("DELETE FROM pf_job WHERE id=?",JOB);
    }
    /**
     * Frozen MR2-01 bridge frames predate question-review-15's practice_targets/follow_up_deeper fields;
     * keep the frozen bytes untouched for check-fixtures.mjs and backfill only those two fields on a copy.
     */
    private static JsonNode adaptFrozenDraftToCurrentContract(JsonNode frozenDraft) {
        JsonNode copy = frozenDraft.deepCopy();
        for (JsonNode q : copy.path("questions")) {
            JsonNode card = q.path("practice_card");
            if (card instanceof com.fasterxml.jackson.databind.node.ObjectNode cardObj) {
                if (!cardObj.has("follow_up_deeper")) {
                    cardObj.put("follow_up_deeper", "在极端并发故障下如何进一步核实该方案边界？");
                }
                if (!cardObj.has("practice_targets")) {
                    cardObj.set("practice_targets", MAPPER.createArrayNode());
                }
            }
        }
        return copy;
    }

    private static String sha(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
}
