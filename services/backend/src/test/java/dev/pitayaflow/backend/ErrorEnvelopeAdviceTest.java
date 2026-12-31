package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

/**
 * PF-LV-M1 M6: six real controllers with stubbed services; every refusal (400/404/409/429/503, plus 413,
 * an unregistered reason, a framework 405 and an event-stream request) is exactly {status, code, message},
 * the message is the table's Chinese text, and the English reason never appears in the body.
 */
class ErrorEnvelopeAdviceTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    private static final ErrorCodes CODES=IdentityFilterEnvelopeTest.CODES;
    private static final Pattern CJK=Pattern.compile("[\\u4e00-\\u9fff]");

    private final IdentityService identity=mock(IdentityService.class);
    private final MediaService media=mock(MediaService.class);
    private final TranscriptService transcripts=mock(TranscriptService.class);
    private final LearningCardService cards=mock(LearningCardService.class);
    private final QuestionReviewService reviews=mock(QuestionReviewService.class);
    private final JobService jobs=mock(JobService.class);
    private final MockMvc mvc=MockMvcBuilders.standaloneSetup(new IdentityController(identity),new MediaController(media),
            new TranscriptController(transcripts,mock(TranscriptEvents.class)),new LearningCardController(cards),
            new QuestionReviewController(reviews,mock(PracticeService.class)),new JobController(jobs))
            .setControllerAdvice(new ErrorEnvelopeAdvice(CODES)).build();

    /** One refusal and what its envelope must say. */
    private record Case(String name,RequestBuilder request,int status,String code,String reason) {}

    private JsonNode envelope(Case item) throws Exception {
        MvcResult result=mvc.perform(item.request()).andReturn();
        var response=result.getResponse();
        assertEquals(item.status(),response.getStatus(),item.name());
        assertTrue(String.valueOf(response.getContentType()).startsWith("application/json"),item.name()+" "+response.getContentType());
        String text=response.getContentAsString(StandardCharsets.UTF_8);
        JsonNode body=MAPPER.readTree(text);
        List<String> fields=new ArrayList<>();body.fieldNames().forEachRemaining(fields::add);
        assertEquals(List.of("status","code","message"),fields,item.name()+" "+text);
        assertEquals(item.status(),body.path("status").asInt(),item.name());
        assertEquals(item.code(),body.path("code").asText(),item.name());
        String message=body.path("message").asText();
        assertTrue(CJK.matcher(message).find(),item.name()+" message is Chinese: "+message);
        if(item.reason()!=null)assertFalse(text.contains(item.reason()),item.name()+" echoes its reason: "+text);
        assertFalse(text.contains("Exception")||text.contains("at dev.")||text.contains("trace"),item.name()+" leaks internals: "+text);
        return body;
    }

    @Test void m6SixEndpointsAnswerWithTheEnvelope() throws Exception {
        when(identity.login(any(),any(),anyString())).thenThrow(new ApiError(HttpStatus.TOO_MANY_REQUESTS,"too many attempts"));
        when(media.owned(eq("m-404"),anyLong())).thenThrow(ApiError.missing());
        when(transcripts.revise(anyLong(),eq("m-409"),any())).thenThrow(ApiError.conflict("TRANSCRIPT_REVISION_CONFLICT"));
        when(cards.create(anyLong(),any(),anyLong(),anyLong(),any(),any(),any())).thenThrow(ApiError.bad("invalid note"));
        when(reviews.accept(anyLong(),eq("m-503"),any())).thenThrow(new ApiError(HttpStatus.SERVICE_UNAVAILABLE,"REVIEW_MODEL_UNCONFIGURED"));
        when(jobs.view(eq("j-404"),anyLong())).thenThrow(ApiError.missing());
        var cases=List.of(
            new Case("login 429",post("/api/v1/login").contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"alice\",\"password\":\"x\"}"),429,"LOGIN_TOO_MANY_ATTEMPTS","too many attempts"),
            new Case("media 404",get("/api/v1/media/m-404").requestAttr("pf_user_id",7L),404,"NOT_FOUND","resource not found"),
            new Case("transcript 409",put("/api/v1/media/m-409/transcript").requestAttr("pf_user_id",7L).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"expectedRevision\":1,\"segments\":[]}"),409,"TRANSCRIPT_REVISION_CONFLICT",null),
            new Case("learning card 400",post("/api/v1/learning-cards").requestAttr("pf_user_id",7L).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"videoId\":\"v\",\"sourceVersion\":1,\"segmentId\":1,\"note\":\"\"}"),400,"NOTE_INVALID","invalid note"),
            new Case("review 503",post("/api/v1/media/m-503/review").requestAttr("pf_user_id",7L).header("Idempotency-Key","key-12345678"),503,"REVIEW_MODEL_UNCONFIGURED",null),
            new Case("job 404",get("/api/v1/jobs/j-404").requestAttr("pf_user_id",7L),404,"NOT_FOUND","resource not found"));
        for(Case item:cases) {
            JsonNode body=envelope(item);
            assertEquals(CODES.message(item.code()),body.path("message").asText(),item.name());
        }
    }

    @Test void closedPlaybackStreamNeverReceivesASecondBody() throws Exception {
        var advice = new ErrorEnvelopeAdvice(CODES);
        var response = new MockHttpServletResponse();
        response.setStatus(206);
        response.setContentType("audio/mpeg");
        byte[] bytes = {9, 8, 7};
        response.getOutputStream().write(bytes);
        response.flushBuffer();
        assertNull(advice.internal(new AsyncRequestNotUsableException("client disconnected"), response));
        assertNull(advice.internal(new IOException("Broken pipe"), response));
        assertNull(advice.internal(new IOException("storage read failed"), response));
        assertArrayEquals(bytes, response.getContentAsByteArray());
        assertEquals(206, response.getStatus());
        assertEquals("audio/mpeg", response.getContentType());
    }

    @Test void localizedIoFailureOnACommittedEventStreamPreservesTheDeliveredEvent() throws Exception {
        var response = new MockHttpServletResponse();
        response.setContentType("text/event-stream;charset=UTF-8");
        response.getWriter().write("data: connected\n\n");
        response.flushBuffer();
        assertNull(new ErrorEnvelopeAdvice(CODES).internal(new IOException("连接已中止"), response));
        assertEquals("data: connected\n\n", response.getContentAsString());
        assertEquals(200, response.getStatus());
    }

    @Test void openResponseStillGetsAJsonErrorOnStorageFailure() {
        var failure = new IOException("storage read failed");
        var response = new ErrorEnvelopeAdvice(CODES).internal(failure, new MockHttpServletResponse());
        assertNotNull(response);
        assertEquals(500, response.getStatusCode().value());
        assertEquals("INTERNAL_ERROR", response.getBody().get("code"));
    }

    @Test void unexpectedExceptionGetsInternal500Envelope() throws Exception {
        when(media.owned(eq("m-500"),anyLong())).thenThrow(new IllegalStateException("raw SQL must not escape"));
        JsonNode body=envelope(new Case("internal",get("/api/v1/media/m-500").requestAttr("pf_user_id",7L),500,"INTERNAL_ERROR","raw SQL"));
        assertEquals(CODES.message("INTERNAL_ERROR"),body.path("message").asText());
    }

    @Test void anUnregisteredReasonFallsBackToHttpStatusWithoutEchoingIt() throws Exception {
        when(media.owned(eq("m-new"),anyLong())).thenThrow(ApiError.conflict("brand new english reason"));
        JsonNode body=envelope(new Case("unregistered",get("/api/v1/media/m-new").requestAttr("pf_user_id",7L),409,"HTTP_409","brand new english reason"));
        assertEquals(CODES.message("CONFLICT"),body.path("message").asText());
    }

    @Test void uploadLimitIsMediaTooLarge() throws Exception {
        when(media.upload(anyLong(),any())).thenThrow(new MaxUploadSizeExceededException(32L*1024*1024));
        envelope(new Case("413",multipart("/api/v1/media").file(new MockMultipartFile("file","a.wav","audio/wav",new byte[]{1}))
                .requestAttr("pf_user_id",7L),413,"MEDIA_TOO_LARGE",null));
    }

    @Test void frameworkRefusalsUseTheSameEnvelope() throws Exception {
        envelope(new Case("405",get("/api/v1/login"),405,"HTTP_405",null));
        envelope(new Case("400 unreadable",post("/api/v1/login").contentType(MediaType.APPLICATION_JSON).content("{not json"),400,"HTTP_400",null));
        envelope(new Case("400 missing header",post("/api/v1/media/m/review").requestAttr("pf_user_id",7L),400,"HTTP_400",null));
    }

    @Test void anEventStreamRequestStillGetsAReadableJsonRefusal() throws Exception {
        envelope(new Case("events 400",get("/api/v1/media/m/transcript/jobs/t/events?after=-1").requestAttr("pf_user_id",7L)
                .accept(MediaType.TEXT_EVENT_STREAM),400,"INVALID_EVENT_CURSOR",null));
    }
}
