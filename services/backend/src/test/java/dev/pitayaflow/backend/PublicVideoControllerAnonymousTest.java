package dev.pitayaflow.backend;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PublicVideoControllerAnonymousTest {
    @Test
    void bothPublicVideoPrefixesReadPublishedVideosWithoutAUserAttribute() throws Exception {
        PublicVideoService videos = mock(PublicVideoService.class);
        VideoLearningService learning = mock(VideoLearningService.class);
        when(videos.publishedPage(null, null)).thenReturn(new PublicVideoService.Page(
                List.of(Map.of("video_id", "published")), false, Instant.EPOCH, ""));
        when(videos.publishedDetail("published")).thenReturn(Map.of("video_id", "published", "status", "PUBLISHED"));
        when(videos.publishedDetail("draft")).thenThrow(ApiError.missing());
        when(videos.publishedDetail("private")).thenThrow(ApiError.missing());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new PublicVideoController(videos, learning)).build();

        for (String prefix : List.of("/api/v1/videos", "/api/v1/public/videos")) {
            mvc.perform(get(prefix)).andExpect(status().isOk()).andExpect(jsonPath("$[0].video_id").value("published"));
            mvc.perform(get(prefix + "/published"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.video_id").value("published"));
            mvc.perform(get(prefix + "/draft")).andExpect(status().isNotFound());
            mvc.perform(get(prefix + "/private")).andExpect(status().isNotFound());
        }
        verify(videos, org.mockito.Mockito.times(2)).publishedPage(null, null);
        verify(videos, org.mockito.Mockito.times(2)).publishedDetail("published");
    }
}
