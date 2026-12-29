package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * PF-LV-M1 M8 (B5): the four controller-local error answers (narration, video questions, transcript, internal
 * tool) are unchanged by the global envelope.
 *
 * <p>Two checks per case. (1) Same JVM, same request, once without and once with {@link ErrorEnvelopeAdvice}:
 * status, content type and body bytes are identical, so the advice never reaches these answers. (2) The body,
 * with keys sorted, equals the value captured from the baseline code ({@code a948b64}); keys are sorted because
 * the transcript and internal-tool bodies are {@code Map.of}, whose iteration order changes from one JVM start to
 * the next (before and after this batch alike).
 */
class ErrorEnvelopeLocalHandlersTest {
    private static final ObjectMapper SORTED=new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS,true);

    private final PublicVideoNarration narration=mock(PublicVideoNarration.class);
    private final VideoQaService videoQa=mock(VideoQaService.class);
    private final TranscriptService transcripts=mock(TranscriptService.class);
    private final QuestionReviewService reviews=mock(QuestionReviewService.class);
    private final Object[] controllers={new VideoNarrationController(narration),new VideoQaController(videoQa),
            new TranscriptController(transcripts,mock(TranscriptEvents.class)),
            new AgentInternalController(mock(SyntheticSourceService.class),reviews,videoQa)};

    private MockHttpServletResponse perform(RequestBuilder request,boolean withAdvice) throws Exception {
        var builder=MockMvcBuilders.standaloneSetup(controllers);
        if(withAdvice)builder.setControllerAdvice(new ErrorEnvelopeAdvice(IdentityFilterEnvelopeTest.CODES));
        return builder.build().perform(request).andReturn().getResponse();
    }

    private record Case(String name,RequestBuilder request,int status,String baseline) {}

    @Test void m8LocalAnswersAreByteForByteUnchanged() throws Exception {
        when(narration.accept(anyLong(),eq("draft-gone"),anyLong(),any())).thenThrow(ApiError.conflict("video is not draft"));
        when(narration.accept(anyLong(),eq("too-long"),anyLong(),any())).thenThrow(ApiError.conflict("ASR_DURATION_LIMIT"));
        when(videoQa.accept(anyLong(),eq("busy"),anyLong(),any(),any(),any(),isNull())).thenThrow(new ApiError(HttpStatus.TOO_MANY_REQUESTS,"QA_BUSY"));
        when(videoQa.accept(anyLong(),eq("moved"),anyLong(),any(),any(),any(),isNull())).thenThrow(ApiError.conflict("video source version changed"));
        when(transcripts.accept(7L,"m-asr","idem-key-1")).thenThrow(new ApiError(HttpStatus.SERVICE_UNAVAILABLE,"ASR_UNCONFIGURED"));
        doThrow(new ApiError(HttpStatus.GONE,"GRANT_EXPIRED 已过期 3 秒")).when(reviews).ready(eq("a-expired"),any(),any(),any());
        when(videoQa.authorized(eq("a-budget"),any(),any(),any(),any(),any())).thenThrow(ApiError.conflict("QUERY_BUDGET_EXCEEDED at most 2 query calls per attempt"));
        String narrationBody="{\"sourceVersion\":1,\"idempotencyKey\":\"narration_0123456789\"}";
        String askBody="{\"sourceVersion\":1,\"question\":\"为什么\",\"idempotencyKey\":\"videoqa_0123456789\"}";
        var cases=List.of(
            new Case("narration not draft",post("/api/v1/videos/draft-gone/narration-jobs").requestAttr("pf_user_id",7L).contentType(MediaType.APPLICATION_JSON).content(narrationBody),
                    409,"{\"code\":\"video is not draft\",\"status\":409}"),
            new Case("narration too long",post("/api/v1/videos/too-long/narration-jobs").requestAttr("pf_user_id",7L).contentType(MediaType.APPLICATION_JSON).content(narrationBody),
                    409,"{\"code\":\"ASR_DURATION_LIMIT\",\"status\":409}"),
            new Case("qa busy",post("/api/v1/videos/busy/qa").requestAttr("pf_user_id",7L).contentType(MediaType.APPLICATION_JSON).content(askBody),
                    429,"{\"code\":\"QA_BUSY\",\"status\":429}"),
            new Case("qa version",post("/api/v1/videos/moved/qa").requestAttr("pf_user_id",7L).contentType(MediaType.APPLICATION_JSON).content(askBody),
                    409,"{\"code\":\"video source version changed\",\"status\":409}"),
            new Case("transcript asr",post("/api/v1/media/m-asr/transcript").requestAttr("pf_user_id",7L).header("Idempotency-Key","idem-key-1"),
                    409,"{\"code\":\"ASR_UNCONFIGURED\",\"message\":\"未配置转写服务：请设置 PF_ASR_ENDPOINT 与 PF_ASR_API_KEY\"}"),
            new Case("internal grant expired",post("/internal/agent/review/grants/a-expired/ready?case_id=m&owner_id=7"),
                    410,"{\"code\":\"GRANT_EXPIRED\",\"message\":\"GRANT_EXPIRED 已过期 3 秒\"}"),
            new Case("internal query budget",get("/internal/agent/video-qa/grants/a-budget/source?case_id=v&owner_id=7&query=x"),
                    409,"{\"code\":\"QUERY_BUDGET_EXCEEDED\",\"message\":\"QUERY_BUDGET_EXCEEDED at most 2 query calls per attempt\"}"));
        for(Case item:cases) {
            var before=perform(item.request(),false);
            var after=perform(item.request(),true);
            assertEquals(item.status(),before.getStatus(),item.name());
            assertEquals(before.getStatus(),after.getStatus(),item.name());
            assertEquals(before.getContentType(),after.getContentType(),item.name());
            assertArrayEquals(before.getContentAsByteArray(),after.getContentAsByteArray(),item.name()+" bytes");
            @SuppressWarnings("unchecked") Map<String,Object> parsed=SORTED.readValue(after.getContentAsByteArray(),Map.class);
            assertEquals(item.baseline(),SORTED.writeValueAsString(new TreeMap<>(parsed)),item.name()+" fields and values as on the baseline");
        }
    }

    @Test void whatTheLocalHandlersRethrowNowGetsTheEnvelope() throws Exception {
        doThrow(ApiError.missing()).when(reviews).ready(eq("a-missing"),any(),any(),any());
        var response=perform(post("/internal/agent/review/grants/a-missing/ready?case_id=m&owner_id=7"),true);
        assertEquals(404,response.getStatus());
        assertEquals("{\"status\":404,\"code\":\"NOT_FOUND\",\"message\":\""+IdentityFilterEnvelopeTest.CODES.message("NOT_FOUND")+"\"}",
                response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }
}
