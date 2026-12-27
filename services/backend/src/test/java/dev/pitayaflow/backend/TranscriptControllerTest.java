package dev.pitayaflow.backend;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class TranscriptControllerTest {
    @Test void unconfiguredAsrReturnsConflictCodeAndChineseMessage() throws Exception {
        TranscriptService service=mock(TranscriptService.class);
        when(service.accept(7L,"media","idem-key"))
                .thenThrow(new ApiError(HttpStatus.SERVICE_UNAVAILABLE,"ASR_UNCONFIGURED"));
        var mvc=MockMvcBuilders.standaloneSetup(new TranscriptController(service,mock(TranscriptEvents.class))).build();
        mvc.perform(post("/api/v1/media/media/transcript").header("Idempotency-Key","idem-key").requestAttr("pf_user_id",7L))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ASR_UNCONFIGURED"))
                .andExpect(jsonPath("$.message").value("未配置转写服务：请设置 PF_ASR_ENDPOINT 与 PF_ASR_API_KEY"));
    }
}
