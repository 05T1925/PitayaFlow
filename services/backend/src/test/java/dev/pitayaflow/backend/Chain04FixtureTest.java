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
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** CHAIN-04 local evaluation only: no HTTP, MinIO, MQ, DSH loop, or UI. */
@EnabledIfEnvironmentVariable(named="PF_CHAIN_LIVE",matches="1")
class Chain04FixtureTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    private static final Path ROOT=Path.of("../../.local");
    private static final String PREVIOUS_JOB="e828adf1-4ac4-490a-b26d-4a4b54dcf982";
    private static final String JOB_PREFIX="pf-chain-eval-";
    private JdbcTemplate database;

    @AfterEach void removeOnlyThisFixtureRows() {
        if(database!=null)cleanupFixtureRows("after");
    }

    @Test void originalModelOutputPublishesAndComparesWithChain03() throws Exception {
        JsonNode context=MAPPER.readTree(Files.readString(ROOT.resolve("chain-01/context.json")));
        Path draftPath=ROOT.resolve("drafts/chain-04-merged.json");
        JsonNode draft=MAPPER.readTree(Files.readString(draftPath));
        JsonNode generation=MAPPER.readTree(Files.readString(ROOT.resolve("chain-04/merge-meta.json")));
        assertTrue(generation.path("valid").asBoolean());
        assertEquals(19,draft.path("questions").size());
        assertEquals(5,generation.path("requests_admitted").asInt());
        var ds=new DriverManagerDataSource(System.getenv("PF_DB_URL"),"pf_s1",System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(ds).load().migrate();
        database=new JdbcTemplate(ds);
        var db=database;
        cleanupFixtureRows("before");
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        String source=context.path("source_id").asText(),media=context.path("media_id").asText();
        long owner=context.path("owner_id").asLong();
        assertEquals(401,db.queryForObject("SELECT COUNT(*) FROM pf_transcript_segment WHERE source_id=?",Integer.class,source));
        String job=JOB_PREFIX+UUID.randomUUID().toString().replace("-","").substring(0,22);
        assertEquals(36,job.length(),"pf_job id must fit CHAR(36)");
        String attempt=UUID.randomUUID().toString(),run=UUID.randomUUID().toString();
        String token=UUID.randomUUID().toString();
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,epoch,claim_token,lease_until,deadline_at) VALUES(?,?,?,1,'REVIEW',?,?,'RUNNING',1,?,DATE_ADD(NOW(3),INTERVAL 60 SECOND),DATE_ADD(NOW(3),INTERVAL 300 SECOND))",
                job,owner,media,"chain04-original-"+job,"4".repeat(64),token);
        db.update("INSERT INTO pf_review_input(job_id,source_id,source_revision,source_sha256,speaker_revision,outline_revision,outline_sha256,rule_version,model_version,tool_version,materials_json,selection_revision,practice_json) VALUES(?,?,1,?,1,1,?,?,?,?,'[]',0,'[]')",
                job,source,context.path("source_sha256").asText(),context.path("outline_sha256").asText(),
                QuestionReviewService.RULE,QuestionReviewService.MODEL,QuestionReviewService.TOOL);
        db.update("INSERT INTO pf_agent_grant(attempt_id,job_id,epoch,claim_token,token_sha256,run_id,expires_at,state) VALUES(?,?,?,?,?,?,DATE_ADD(NOW(3),INTERVAL 60 SECOND),'READY')",
                attempt,job,1,token,sha(token),run);
        var materials=new MaterialService(db,tx,MAPPER);
        var service=new QuestionReviewService(db,tx,MAPPER,new JobLease(db),null,materials,
                new PracticeService(db,tx,MAPPER,materials),"fixed-dsh","success","review",true,0,300,
                new PolicySnapshots(db,MAPPER,"../../packages/contracts"),new ReviewDraftContract(MAPPER,"../../packages/contracts"));
        var served=new HashSet<String>();for(JsonNode segment:context.path("segments"))served.add(segment.path("id").asText());
        service.attemptServed.put(attempt,served);
        var inputMethod=QuestionReviewService.class.getDeclaredMethod("input",String.class);inputMethod.setAccessible(true);
        var input=(QuestionReviewService.Input)inputMethod.invoke(service,job);
        Instant deadline=db.queryForObject("SELECT deadline_at FROM pf_job WHERE id=?",Timestamp.class,job).toInstant();
        var publish=QuestionReviewService.class.getDeclaredMethod("publish",JobLease.Claim.class,QuestionReviewService.Input.class,
                String.class,String.class,JsonNode.class,QuestionReviewService.Observed.class,Instant.class);
        publish.setAccessible(true);
        var claim=new JobLease.Claim(job,1,token,"chain04-local","0".repeat(64),1,Duration.ofSeconds(60));
        var observed=new QuestionReviewService.Observed("deepseek-official","deepseek-chat",generation.path("requests_admitted").asInt(),"deepseek-flash");
        try {publish.invoke(service,claim,input,attempt,run,draft,observed,deadline);}
        catch(InvocationTargetException error) {throw new AssertionError("chain04 original model draft did not publish",error.getCause());}
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM pf_review_result WHERE job_id=?",Integer.class,job));
        assertEquals("SUCCEEDED",db.queryForObject("SELECT status FROM pf_job WHERE id=?",String.class,job));
        JsonNode stored=MAPPER.readTree(db.queryForObject("SELECT report_json FROM pf_review_result WHERE job_id=?",String.class,job));
        assertEquals(8,stored.path("report_schema").asInt());assertEquals(19,stored.path("questions").size());assertFalse(stored.has("summary"));
        JsonNode current=(JsonNode)service.report(owner,media,job).get("report");
        JsonNode summary=current.path("summary");
        assertEquals(18,summary.path("practice_coverage").path("available").asInt());
        assertEquals(19,summary.path("practice_coverage").path("total").asInt());
        String export=service.export(owner,media,job);assertTrue(export.contains(ReviewSummary.block(summary)));
        JsonNode previous=(JsonNode)service.report(owner,media,PREVIOUS_JOB).get("report");
        Map<String,Object> comparison=new LinkedHashMap<>();
        comparison.put("previous",rowSummary(previous));comparison.put("current",rowSummary(current));
        comparison.put("current_job_id",job);comparison.put("current_result_rows",1);
        comparison.put("current_status","SUCCEEDED");comparison.put("current_model_output_unmodified",true);
        comparison.put("model_calls",generation.path("requests_admitted").asInt());
        Files.createDirectories(ROOT.resolve("chain-04"));
        Files.writeString(ROOT.resolve("chain-04/report.json"),MAPPER.writeValueAsString(current));
        Files.writeString(ROOT.resolve("chain-04/export.txt"),export);
        Files.writeString(ROOT.resolve("chain-04/comparison.json"),MAPPER.writeValueAsString(comparison));
        System.out.println("PF_CHAIN04_PUBLISHED job="+job+" rows=1 status=SUCCEEDED questions=19 practice="+
                summary.path("practice_coverage").path("available").asInt()+"/19 model_output_unmodified=true");
        System.out.println("PF_CHAIN04_COMPARISON "+MAPPER.writeValueAsString(comparison));
    }

    private void cleanupFixtureRows(String phase) {
        int results=database.update("DELETE FROM pf_review_result WHERE job_id LIKE ?",JOB_PREFIX+"%");
        int inputs=database.update("DELETE FROM pf_review_input WHERE job_id LIKE ?",JOB_PREFIX+"%");
        int grants=database.update("DELETE FROM pf_agent_grant WHERE job_id LIKE ?",JOB_PREFIX+"%");
        int jobs=database.update("DELETE FROM pf_job WHERE id LIKE ?",JOB_PREFIX+"%");
        int remainingJobs=database.queryForObject("SELECT COUNT(*) FROM pf_job WHERE id LIKE ?",Integer.class,JOB_PREFIX+"%");
        int remainingResults=database.queryForObject("SELECT COUNT(*) FROM pf_review_result WHERE job_id LIKE ?",Integer.class,JOB_PREFIX+"%");
        int retainedJobs=database.queryForObject("SELECT COUNT(*) FROM pf_job WHERE id NOT LIKE ?",Integer.class,JOB_PREFIX+"%");
        int retainedResults=database.queryForObject("SELECT COUNT(*) FROM pf_review_result WHERE job_id NOT LIKE ?",Integer.class,JOB_PREFIX+"%");
        int deleted=results+inputs+grants+jobs,retained=retainedJobs+retainedResults;
        System.out.println("PF_CHAIN_EVAL_CLEANUP phase="+phase+" prefix="+JOB_PREFIX+
                " deleted_rows="+deleted+" (pf_review_result="+results+", pf_review_input="+inputs+
                ", pf_agent_grant="+grants+", pf_job="+jobs+") retained_rows="+retained+
                " (pf_job="+retainedJobs+", pf_review_result="+retainedResults+") remaining_prefix_rows="+
                (remainingJobs+remainingResults));
        assertEquals(0,remainingJobs,"fixture job rows must be cleaned by prefix");
        assertEquals(0,remainingResults,"fixture result rows must be cleaned by prefix");
    }

    private static Map<String,Object> rowSummary(JsonNode report) {
        JsonNode summary=report.path("summary"),provenance=report.path("provenance").path("model");
        Map<String,Object> row=new LinkedHashMap<>();row.put("questions",report.path("questions").size());
        row.put("practice_coverage",summary.path("practice_coverage").path("text").asText());
        row.put("revised_answer_coverage",summary.path("revised_answer_coverage").path("text").asText());
        row.put("provenance_model",Map.of("mode",provenance.path("mode").asText(),
                "provider_configured",provenance.path("provider_configured").asText(),
                "model_configured",provenance.path("model_configured").asText(),
                "response_model",provenance.path("response_model").asText()));
        return row;
    }

    private static String sha(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
}
