package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** PF-TRACE-01 B: the 404 body itself must explain that no trace was recorded. */
class AttemptTraceControllerTest {
    @Test void missingTraceReturns404WithExplanationBody() throws Exception {
        AttemptTraceService service = mock(AttemptTraceService.class);
        when(service.read(anyString(), anyLong())).thenThrow(new ApiError(HttpStatus.NOT_FOUND, "该 attempt 未记录追踪"));
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getAttribute("pf_user_id")).thenReturn(7L);
        var response = new AttemptTraceController(service).trace("missing", request);
        assertEquals(404, response.getStatusCode().value());
        assertEquals("TRACE_NOT_RECORDED", response.getBody().get("error"));
        assertTrue(String.valueOf(response.getBody().get("message")).contains("未记录追踪"));
    }

    @Test void otherStatusesAreNotRewritten() throws Exception {
        AttemptTraceService service = mock(AttemptTraceService.class);
        when(service.read(anyString(), anyLong())).thenThrow(new ApiError(HttpStatus.CONFLICT, "trace conflict"));
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getAttribute("pf_user_id")).thenReturn(7L);
        ApiError error = assertThrows(ApiError.class, () -> new AttemptTraceController(service).trace("x", request));
        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
    }
}
