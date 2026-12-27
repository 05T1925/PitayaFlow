package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * PF-MR2-08 C: a draft the worker rejects leaves a specific failure code and exactly one
 * {@code review_draft_rejected} line that tells the four failure classes apart.
 *
 * <p>The frames come from {@code src/test/resources/diagnostics/draft-rejected-frames.json}, written by
 * the JS production path ({@code services/agent-runtime/tests/review-diagnostics.test.mjs}: parseDraft →
 * reviewValidation → AttemptHost.run → deliverBridgeResult), so this is a cross-language check. Each
 * frame goes through the production {@code QuestionReviewService.run} with mocked storage; the
 * code is the one {@code leases.fail} receives, i.e. what lands in {@code pf_job.failure_code}.
 */
class ReviewDraftRejectionTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    private static final ReviewExecutionPolicy POLICY=new ReviewExecutionPolicy(6,12,2_000_000,60000);
    private static final String MARKER="PF_SECRET_MARKER";

    private record Run(String code,List<String> lines,String storage) {
        List<String> rejected() {return lines.stream().filter(line->line.startsWith("review_draft_rejected ")).toList();}
        String only() {
            List<String> found=rejected();
            assertEquals(1,found.size(),String.join("\n",lines));
            return found.getFirst();
        }
    }

    private static JsonNode frame(String name) throws Exception {
        try(InputStream stream=ReviewDraftRejectionTest.class.getResourceAsStream("/diagnostics/draft-rejected-frames.json")) {
            assertNotNull(stream,"fixture missing");
            for(JsonNode item:MAPPER.readTree(stream).path("cases")) {
                if(name.equals(item.path("name").asText()))return item.path("frame");
            }
        }
        throw new AssertionError("no fixture case "+name);
    }

    /** One production run() over a bridge frame; returns the failure code, the service's log lines and every storage argument. */
    private static Run run(JsonNode frame) throws Exception {
        JdbcTemplate db=mock(JdbcTemplate.class);JobLease leases=mock(JobLease.class);AgentService bridge=mock(AgentService.class);
        var claim=new JobLease.Claim("task",1,"claim","key","sha",1,Duration.ofSeconds(60));
        when(leases.claim("task")).thenReturn(claim);
        Map<String,Object> input=new LinkedHashMap<>(Map.of("source_id","practice-source","source_revision",1L,"source_sha256","sha",
                "speaker_revision",1L,"outline_revision",1L,"outline_sha256","outline","selection_revision",0L,"materials_json","[]","practice_json","[]"));
        input.putAll(Map.of("rule_version",QuestionReviewService.RULE,"model_version",QuestionReviewService.MODEL,"tool_version",QuestionReviewService.TOOL,
                "media_id","media","media_version",1L,"owner_id",1L));
        when(db.queryForList(startsWith("SELECT i.source_id"),eq("task"))).thenReturn(List.of(input));
        PolicySnapshots snapshots=mock(PolicySnapshots.class);
        when(snapshots.review("task")).thenReturn(new PolicySnapshots.ReviewBound(POLICY,"hash","pf-scripted","pf-scripted",Instant.now().plusSeconds(60)));
        when(bridge.invoke(any(),eq(claim))).thenReturn(frame);
        var service=new QuestionReviewService(db,null,MAPPER,leases,bridge,null,null,"fixed","success","review",true,0,300,
                snapshots,new ReviewDraftContract(MAPPER,"../../packages/contracts"));
        var event=mock(org.springframework.boot.web.context.WebServerInitializedEvent.class,RETURNS_DEEP_STUBS);
        when(event.getWebServer().getPort()).thenReturn(8080);
        when(event.getApplicationContext().getEnvironment().getProperty("server.port",Integer.class,8080)).thenReturn(8080);
        service.onWebServerReady(event);
        Logger logger=(Logger)LoggerFactory.getLogger(QuestionReviewService.class);
        ListAppender<ILoggingEvent> appender=new ListAppender<>();appender.start();logger.addAppender(appender);
        try {service.run("task");}
        finally {logger.detachAppender(appender);}
        ArgumentCaptor<String> code=ArgumentCaptor.forClass(String.class);
        verify(leases).fail(eq(claim),code.capture());
        verify(db,never()).update(startsWith("INSERT INTO pf_review_result"),any(Object[].class));
        List<String> storage=new ArrayList<>();
        for(Object mockObject:List.of(db,leases)) {
            for(var invocation:mockingDetails(mockObject).getInvocations())storage.add(Arrays.deepToString(invocation.getArguments()));
        }
        return new Run(code.getValue(),appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList(),String.join("\n",storage));
    }

    @Test void d1EmptyReplyIsNamedWithItsUsage() throws Exception {
        Run run=run(frame("d1-empty-reply"));
        assertEquals("REVIEW_DRAFT_REJECTED",run.code());
        String line=run.only();
        for(String part:List.of("code=REVIEW_DRAFT_REJECTED","reason=invalid_draft_structure","parse_form=null","parse_error=empty_reply",
                "reply_bytes=0","missing_top_fields=*","question_count=0","outline_groups=3","model_calls=2","tool_calls=1",
                "requests_admitted=2","output_bytes=0","finish_reason=completed","terminal_error_kind=none",
                "usage_state=reported usage_input=1200 usage_output=0 usage_total=1200","fields=none field_count=0")) {
            assertTrue(line.contains(" "+part),part+" in "+line);
        }
        assertTrue(line.matches("review_draft_rejected task_id=task attempt_id=[0-9a-f-]{36} code=.*"),line);
    }

    @Test void d2TruncatedJsonCarriesTheMeasuredLengthFinish() throws Exception {
        String line=run(frame("d2-truncated-json")).only();
        assertTrue(line.contains(" parse_error=invalid_json "),line);
        assertTrue(line.contains(" finish_reason=max-tokens "),line);
        assertTrue(line.contains(" usage_state=not_reported "),line);
    }

    @Test void d3ProseIsNoObject() throws Exception {
        assertTrue(run(frame("d3-prose-not-json")).only().contains(" parse_error=no_object "));
    }

    @Test void d4ParsedDraftNamesTheMissingTopField() throws Exception {
        String line=run(frame("d4-missing-unassigned-refs")).only();
        assertTrue(line.contains(" parse_form=embedded parse_error=null "),line);
        assertTrue(line.contains(" missing_top_fields=unassigned_refs "),line);
    }

    @Test void d5EmptyQuestionsKeepsItsOwnCode() throws Exception {
        Run run=run(frame("d5-empty-questions"));
        assertEquals("EMPTY_QUESTIONS",run.code());
        assertTrue(run.only().contains(" code=EMPTY_QUESTIONS reason=EMPTY_QUESTIONS "),run.only());
    }

    @Test void d6CountMismatchKeepsItsOwnCode() throws Exception {
        Run run=run(frame("d6-question-count-mismatch"));
        assertEquals("QUESTION_COUNT_MISMATCH",run.code());
        assertTrue(run.only().contains(" code=QUESTION_COUNT_MISMATCH reason=QUESTION_COUNT_MISMATCH "),run.only());
    }

    @Test void d7BracketedFieldNameSurvives() throws Exception {
        JsonNode frame=frame("d7-material-background");
        assertEquals("REVIEW_DRAFT_REJECTED fields=q1:material_background[]",
                assertThrows(IllegalStateException.class,()->POLICY.requireDelivery(frame,"hash")).getMessage());
        Run run=run(frame);
        assertEquals("REVIEW_DRAFT_REJECTED",run.code());
        assertTrue(run.only().endsWith(" fields=q1:material_background[] field_count=1"),run.only());
    }

    @Test void d8QuestionFieldsAreUnchanged() throws Exception {
        JsonNode frame=frame("d8-question-fields");
        assertEquals("REVIEW_DRAFT_REJECTED fields=q2:practice_card,q3:gaps",
                assertThrows(IllegalStateException.class,()->POLICY.requireDelivery(frame,"hash")).getMessage());
        Run run=run(frame);
        assertEquals("REVIEW_DRAFT_REJECTED",run.code());
        assertTrue(run.only().endsWith(" fields=q2:practice_card,q3:gaps field_count=2"),run.only());
    }

    @Test void outlineMismatchFromTheWorkerKeepsItsCodeAndFieldSuffix() {
        ObjectNode frame=rejected("QUESTION_OUTLINE_MISMATCH");
        ((ObjectNode)frame.path("validation")).putArray("invalid_fields").addObject().put("question",3).put("field","question_refs");
        String message=assertThrows(IllegalStateException.class,()->POLICY.requireDelivery(frame,"hash")).getMessage();
        assertEquals("QUESTION_OUTLINE_MISMATCH fields=q3:question_refs",message);
        assertEquals("QUESTION_OUTLINE_MISMATCH",QuestionReviewService.reviewFailureCode(message));
    }

    @Test void evidenceNotReadStaysItsOwnCodeAndIsLogged() throws Exception {
        Run run=run(rejected("EVIDENCE_NOT_READ"));
        assertEquals("EVIDENCE_NOT_READ",run.code());
        assertTrue(run.only().contains(" code=EVIDENCE_NOT_READ reason=EVIDENCE_NOT_READ "),run.only());
    }

    @Test void otherExecutionOutcomesWriteNoRejectionLine() throws Exception {
        // With a signed policy and no tool call the host's audit decides first (execution_audit_missing).
        Run evidence=run(frame("evidence-not-read"));
        assertEquals("EXECUTION_AUDIT_MISSING",evidence.code());
        assertEquals(List.of(),evidence.rejected());
        Run provider=run(frame("terminal-error"));
        assertEquals("EXECUTION_REJECTED",provider.code());
        assertEquals(List.of(),provider.rejected());
    }

    @Test void partialAndAbsentUsageAreLabelledNotFilled() throws Exception {
        ObjectNode partial=rejected("invalid_draft_structure");partial.putObject("usage").put("input",10).put("total",10);
        String line=run(partial).only();
        assertTrue(line.contains(" usage_state=partial usage_input=10 usage_total=10 fields="),line);
        assertFalse(line.contains("usage_output"),line);
        assertTrue(run(rejected("invalid_draft_structure")).only().contains(" usage_state=not_reported fields="));
    }

    @Test void untrustedValuesBecomeEnumsOrNull() throws Exception {
        ObjectNode frame=rejected("在这里写回复原文 "+MARKER);
        ObjectNode validation=(ObjectNode)frame.path("validation");
        validation.put("parse_form",MARKER).put("parse_error",MARKER+" balanced object").put("reply_bytes","12 "+MARKER);
        validation.putArray("missing_top_fields").add("questions").add(MARKER+" text");
        validation.putArray("invalid_fields").addObject().put("question",1).put("field","gaps").put("expected",MARKER);
        frame.put("finish_reason",MARKER).put("terminal_error_kind",MARKER);
        Run run=run(frame);
        assertEquals("REVIEW_DRAFT_REJECTED",run.code());
        String line=run.only();
        assertTrue(line.contains(" reason=other parse_form=other parse_error=other reply_bytes=null missing_top_fields=questions,unnamed "),line);
        assertTrue(line.contains(" finish_reason=other terminal_error_kind=other "),line);
        assertFalse(line.contains(MARKER),line);
    }

    /** D9: markers in the reply (outside the parsed object) and in the provider message reach no log line and no storage call. */
    @Test void d9NoReplyTextReachesTheLogOrTheDatabase() throws Exception {
        for(String name:List.of("d1-empty-reply","d2-truncated-json","d3-prose-not-json","d4-missing-unassigned-refs","d5-empty-questions",
                "d6-question-count-mismatch","d7-material-background","d8-question-fields","evidence-not-read","terminal-error")) {
            JsonNode frame=frame(name);
            assertFalse(frame.toString().contains(MARKER),name+" frame");
            Run run=run(frame);
            for(String line:run.lines())assertFalse(line.contains(MARKER),name+": "+line);
            assertFalse(run.storage().contains(MARKER),name+" storage");
        }
    }

    private static ObjectNode rejected(String reason) {
        ObjectNode frame=MAPPER.createObjectNode();frame.put("delivery_usable",false);frame.put("delivery_reason","draft_rejected");
        frame.putObject("execution").put("requests_admitted",1).put("output_bytes",10).put("tool_calls",1);
        frame.putObject("validation").put("usable",false).put("reason",reason).put("model_calls",1).put("tool_calls",1);
        return frame;
    }
}
