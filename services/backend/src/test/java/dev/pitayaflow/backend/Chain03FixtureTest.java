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
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** Local evaluation fixture only: no HTTP, MinIO, MQ, DSH loop, or UI. Draft and export stay in .local. */
@EnabledIfEnvironmentVariable(named="PF_CHAIN_LIVE",matches="1")
class Chain03FixtureTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    private static final Path ROOT=Path.of("../../.local");

    @Test void savedDraftPublishesThroughTheRealDatabase() throws Exception {
        String variant=System.getProperty("pf.chain.variant","repaired");
        String draftName=switch(variant) {
            case "repaired" -> "chain-03-deterministic-repair.json";
            case "generated" -> "chain-03-merged.json";
            default -> throw new IllegalArgumentException("unknown fixture variant");
        };
        JsonNode context=MAPPER.readTree(Files.readString(ROOT.resolve("chain-01/context.json")));
        JsonNode draft=MAPPER.readTree(Files.readString(ROOT.resolve("drafts").resolve(draftName)));
        assertEquals(19,draft.path("questions").size());
        var ds=new DriverManagerDataSource(System.getenv("PF_DB_URL"),"pf_s1",System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(ds).load().migrate();
        var db=new JdbcTemplate(ds);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        String source=context.path("source_id").asText(),media=context.path("media_id").asText();
        long owner=context.path("owner_id").asLong();
        assertEquals(401,db.queryForObject("SELECT COUNT(*) FROM pf_transcript_segment WHERE source_id=?",Integer.class,source));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM pf_review_outline_revision WHERE source_id=?",Integer.class,source));
        String job=UUID.randomUUID().toString(),attempt=UUID.randomUUID().toString(),run=UUID.randomUUID().toString();
        String token=UUID.randomUUID().toString();
        db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,epoch,claim_token,lease_until,deadline_at) VALUES(?,?,?,1,'REVIEW',?,?,'RUNNING',1,?,DATE_ADD(NOW(3),INTERVAL 60 SECOND),DATE_ADD(NOW(3),INTERVAL 300 SECOND))",
                job,owner,media,"chain03-"+variant+"-"+job,"3".repeat(64),token);
        db.update("INSERT INTO pf_review_input(job_id,source_id,source_revision,source_sha256,speaker_revision,outline_revision,outline_sha256,rule_version,model_version,tool_version,materials_json,selection_revision,practice_json) VALUES(?,?,1,?,1,1,?,?,?,?,'[]',0,'[]')",
                job,source,context.path("source_sha256").asText(),context.path("outline_sha256").asText(),
                QuestionReviewService.RULE,QuestionReviewService.MODEL,QuestionReviewService.TOOL);
        db.update("INSERT INTO pf_agent_grant(attempt_id,job_id,epoch,claim_token,token_sha256,run_id,expires_at,state) VALUES(?,?,?,?,?,?,DATE_ADD(NOW(3),INTERVAL 60 SECOND),'READY')",
                attempt,job,1,token,sha(token),run);
        var materials=new MaterialService(db,tx,MAPPER);
        var service=new QuestionReviewService(db,tx,MAPPER,new JobLease(db),null,materials,
                new PracticeService(db,tx,MAPPER,materials),"fixed-dsh","success","review",true,0,300,
                new PolicySnapshots(db,MAPPER,"../../packages/contracts"),new ReviewDraftContract(MAPPER,"../../packages/contracts"));
        var served=new HashSet<String>();
        for(JsonNode segment:context.path("segments"))served.add(segment.path("id").asText());
        service.attemptServed.put(attempt,served);
        var inputMethod=QuestionReviewService.class.getDeclaredMethod("input",String.class);
        inputMethod.setAccessible(true);
        var input=(QuestionReviewService.Input)inputMethod.invoke(service,job);
        var deadline=db.queryForObject("SELECT deadline_at FROM pf_job WHERE id=?",Timestamp.class,job).toInstant();
        var publish=QuestionReviewService.class.getDeclaredMethod("publish",JobLease.Claim.class,QuestionReviewService.Input.class,
                String.class,String.class,JsonNode.class,QuestionReviewService.Observed.class,Instant.class);
        publish.setAccessible(true);
        int admitted=variant.equals("repaired")?5:MAPPER.readTree(Files.readString(ROOT.resolve("chain-03/merge-meta.json"))).path("requests_admitted").asInt();
        var observed=new QuestionReviewService.Observed("deepseek-official","deepseek-chat",admitted,"deepseek-flash");
        var claim=new JobLease.Claim(job,1,token,"chain03-local", "0".repeat(64),1,Duration.ofSeconds(60));
        try {
            publish.invoke(service,claim,input,attempt,run,draft,observed,deadline);
        } catch(InvocationTargetException error) {throw new AssertionError("chain03 publish rejected",error.getCause());}
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM pf_review_result WHERE job_id=?",Integer.class,job));
        assertEquals("SUCCEEDED",db.queryForObject("SELECT status FROM pf_job WHERE id=?",String.class,job));
        String stored=db.queryForObject("SELECT report_json FROM pf_review_result WHERE job_id=?",String.class,job);
        JsonNode storedReport=MAPPER.readTree(stored);
        assertEquals(8,storedReport.path("report_schema").asInt());
        assertEquals(19,storedReport.path("questions").size());
        assertFalse(storedReport.has("summary"),"summary is read-only and must not be stored");
        Map<String,Object> view=service.report(owner,media,job);
        JsonNode report=(JsonNode)view.get("report"),summary=report.path("summary");
        assertEquals(19,summary.path("practice_coverage").path("available").asInt());
        if(variant.equals("repaired"))assertEquals(0,summary.path("revised_answer_coverage").path("with_text").asInt());
        assertEquals(19,summary.path("revised_answer_coverage").path("total").asInt());
        String export=service.export(owner,media,job);
        assertTrue(export.contains(ReviewSummary.block(summary)));
        assertTrue(export.contains("PitayaFlow 逐题复盘"));
        assertTrue(export.contains("材料背景"));
        assertTrue(export.contains("未分配／待确认原文"));
        assertTrue(export.contains("文字新版回答 "+summary.path("revised_answer_coverage").path("with_text").asInt()+"/19 题"));
        Path output=ROOT.resolve("chain-03");Files.createDirectories(output);
        Files.writeString(output.resolve(variant+"-export.txt"),export);
        Files.writeString(output.resolve(variant+"-report.json"),MAPPER.writeValueAsString(report));
        Files.writeString(output.resolve(variant+"-publication.json"),MAPPER.writeValueAsString(Map.of(
                "job_id",job,"result_rows",1,"status","SUCCEEDED","report_schema",8,"questions",19,
                "practice_available",summary.path("practice_coverage").path("available").asInt(),
                "revised_with_text",summary.path("revised_answer_coverage").path("with_text").asInt(),
                "model_calls",admitted,"deadline_from_db",true)));
        System.out.printf("PF_CHAIN03_PUBLISHED variant=%s job=%s rows=1 status=SUCCEEDED questions=19 practice=%d/19 revised=%d/19 model_calls=%d deadline_from_db=true%n",
                variant,job,summary.path("practice_coverage").path("available").asInt(),
                summary.path("revised_answer_coverage").path("with_text").asInt(),admitted);
    }

    private static String sha(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
}
