package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class ReviewPolicyTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    @Test void admissionPersistsEffectiveLimitsAndOldReviewPolicyCannotBeResignedOnRead() throws Exception {
        for(String mode:List.of("review","review-live")) {
            JdbcTemplate db=mock(JdbcTemplate.class);
            AtomicReference<String> json=new AtomicReference<>(),hash=new AtomicReference<>();
            Instant accepted=Instant.parse("2026-11-13T00:00:00Z");
            long jobSeconds=mode.equals("review-live")?900:300;
            when(db.queryForList(startsWith("SELECT operation"),eq("task"))).thenReturn(List.of(Map.of("operation","REVIEW",
                    "created_at",Timestamp.from(accepted),"deadline_at",Timestamp.from(accepted.plusSeconds(jobSeconds)))));
            when(db.update(startsWith("INSERT INTO pf_job_policy"),eq("task"),anyString(),anyString())).thenAnswer(call->{
                json.set(call.getArgument(2));hash.set(call.getArgument(3));return 1;
            });
            when(db.queryForList(startsWith("SELECT snapshot_json"),eq("task"))).thenAnswer(call->List.of(Map.of("snapshot_json",json.get(),"content_hash",hash.get())));
            var policies=new PolicySnapshots(db,MAPPER,"../../packages/contracts");
            policies.record("task",mode);
            assertNull(policies.verify("task"));
            var bound=policies.review("task");
            assertEquals(8,bound.execution().maxModelRequests());assertEquals(12,bound.execution().maxToolCalls());
            assertEquals(2_000_000,bound.execution().outputLimitBytes());assertEquals(jobSeconds*1000,bound.execution().deadlineMillis());
            assertEquals(mode.equals("review")?"pf-scripted":"deepseek-official",bound.provider());
            assertEquals(hash.get(),policies.contentHashOf(json.get()));
            assertEquals(accepted.plusSeconds(jobSeconds),bound.effectiveDeadline());
            ObjectNode old=(ObjectNode)MAPPER.readTree(json.get());old.remove("reviewExecution");
            hash.set(policies.contentHashOf(old.toString()));old.put("contentHash",hash.get());json.set(old.toString());
            String before=json.get();
            assertThrows(IllegalStateException.class,()->policies.review("task"));
            assertEquals(before,json.get(),"reading an old job must not install fresh execution authority");
            verify(db,times(1)).update(startsWith("INSERT INTO pf_job_policy"),eq("task"),anyString(),anyString());
        }
    }
    /**
     * PF-MODEL-01 B: the live model id lives in two places by contract — the snapshot the server
     * writes and the request the worker sends. This reads the worker source and requires one value,
     * so a third hard-coded copy cannot drift, and a rename cannot land in only one of them.
     */
    @Test void liveModelMatchesTheWorkerSource() throws Exception {
        String worker=Files.readString(Path.of("../../services/agent-runtime/attempt-worker.mjs"));
        var match=java.util.regex.Pattern.compile("const model = live \\? '([^']+)' : '([^']+)'").matcher(worker);
        assertTrue(match.find(),"attempt-worker.mjs must still pick the live model with a string literal");
        assertEquals("pf-scripted",match.group(2));
        String workerLive=match.group(1);
        for(String mode:List.of("review","review-live")) {
            JdbcTemplate db=mock(JdbcTemplate.class);
            AtomicReference<String> json=new AtomicReference<>();
            when(db.queryForList(startsWith("SELECT operation"),eq("task"))).thenReturn(List.of(Map.of("operation","REVIEW",
                    "created_at",Timestamp.from(Instant.parse("2026-11-13T00:00:00Z")),
                    "deadline_at",Timestamp.from(Instant.parse("2026-11-13T00:15:00Z")))));
            when(db.update(startsWith("INSERT INTO pf_job_policy"),eq("task"),anyString(),anyString())).thenAnswer(call->{
                json.set(call.getArgument(2));return 1;
            });
            new PolicySnapshots(db,MAPPER,"../../packages/contracts").record("task",mode);
            String written=MAPPER.readTree(json.get()).path("model").path("id").asText();
            assertEquals(mode.equals("review")?"pf-scripted":workerLive,written,
                    "server and worker must agree on the live model id");
        }
        assertEquals("deepseek-flash",workerLive,"the retired id must not come back");
    }
    @Test void newReviewHashVectorMatchesJava() throws Exception {
        var vector=MAPPER.readTree(Files.readString(Path.of("../../packages/contracts/policy-review-vector.json"))).path("snapshot");
        var policies=new PolicySnapshots(null,MAPPER,"../../packages/contracts");
        assertEquals(vector.path("contentHash").asText(),policies.contentHashOf(vector.toString()));
        assertDoesNotThrow(()->ReviewExecutionPolicy.read(vector.path("reviewExecution")));
    }
    @Test void oversizedPersistedExecutionPolicyIsRejected() throws Exception {
        ObjectNode policy=(ObjectNode)MAPPER.readTree("""
                {"version":"review-execution-1","request_scope":"agent/request","max_model_requests":65,
                 "max_tool_calls":12,"output_limit_bytes":2000000,"deadline_ms":300000}
                """);
        assertEquals("EXECUTION_POLICY_INVALID",assertThrows(IllegalStateException.class,
                ()->ReviewExecutionPolicy.read(policy)).getMessage());
    }
    @Test void reviewExecutionDeadlineAllowsTwelveHundredSecondsAndRejectsMore() throws Exception {
        ObjectNode policy=(ObjectNode)MAPPER.readTree("""
                {"version":"review-execution-1","request_scope":"agent/request","max_model_requests":8,
                 "max_tool_calls":12,"output_limit_bytes":2000000,"deadline_ms":1200000}
                """);
        assertEquals(1_200_000,ReviewExecutionPolicy.read(policy).deadlineMillis());
        policy.put("deadline_ms",1_200_001);
        assertEquals("EXECUTION_POLICY_INVALID",assertThrows(IllegalStateException.class,
                ()->ReviewExecutionPolicy.read(policy)).getMessage());
    }
    @Test void liveReviewJobReceivesAtLeastFifteenMinutes() {
        assertEquals(900,QuestionReviewService.jobDeadlineSeconds("review-live",300));
        assertEquals(900,QuestionReviewService.jobDeadlineSeconds("review-live",1200));
        assertEquals(300,QuestionReviewService.jobDeadlineSeconds("review",300));
    }
}
