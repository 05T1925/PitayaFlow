package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import jakarta.servlet.FilterChain;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * PF-LV-13 Q14: the question endpoints need a signed-in user. An anonymous request never reaches the
 * controller, so it can never start a job or a model call; the anonymous learner keeps LV-12 search and
 * the deterministic ask, which are untouched by this batch.
 */
class VideoQaAccessTest {
    @Test void q14AnonymousQuestionRequestsStopAtTheIdentityFilter() throws Exception {
        IdentityService identity=mock(IdentityService.class);
        when(identity.resolve(null)).thenThrow(ApiError.unauthorized());
        var filter=new IdentityFilter(identity);
        for(String[] call:List.of(new String[]{"POST","/api/v1/videos/v1/qa"},new String[]{"GET","/api/v1/videos/v1/qa/threads/t1"},
                new String[]{"PUT","/api/v1/videos/v1/qa/turns/u1/feedback"})) {
            var request=new MockHttpServletRequest(call[0],call[1]);var response=new MockHttpServletResponse();
            FilterChain chain=mock(FilterChain.class);
            filter.doFilter(request,response,chain);
            assertEquals(401,response.getStatus(),call[1]);
            verify(chain,never()).doFilter(any(),any());
        }
    }

    @Test void theQuestionControllerOnlyRunsInTheApiRole() {
        var condition=VideoQaController.class.getAnnotation(org.springframework.boot.autoconfigure.condition.ConditionalOnProperty.class);
        assertNotNull(condition,"the public question endpoints are api-role only");
        assertEquals("api",condition.havingValue());
        var mapping=VideoQaController.class.getAnnotation(org.springframework.web.bind.annotation.RequestMapping.class);
        assertEquals("/api/v1/videos",mapping.value()[0],"under /api/v1, so the identity filter always applies");
    }
}
