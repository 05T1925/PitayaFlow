package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PlaybackStreamsTest {
    private static final String URL = "/api/v1/videos/v/play";
    private static final long SIZE = 2 * 1024 * 1024;
    private final PlaybackStreams pools = new PlaybackStreams(1, 1);
    private final PublicVideoService videos = mock(PublicVideoService.class);
    private final MediaService media = mock(MediaService.class);

    @AfterEach
    void stopWorkers() {
        pools.close();
    }

    @Test
    void stalledStreamCannotBlockSeekOrQueueAnotherStream() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(
                new PublicVideoController(videos, mock(VideoLearningService.class), null, null, pools))
                .setControllerAdvice(new ErrorEnvelopeAdvice(IdentityFilterEnvelopeTest.CODES)).build();
        when(videos.visible("v")).thenReturn(new PublicVideoService.Video(
                "v", 11L, "key", "Published", "a".repeat(64), SIZE, 1_000L, 1L, "PUBLISHED", null, null));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(videos.openRange("key", 0, SIZE)).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(8, TimeUnit.SECONDS));
            return new ByteArrayInputStream(new byte[(int) SIZE]);
        });
        when(videos.openRange("key", 4, 2)).thenReturn(new ByteArrayInputStream(new byte[]{4, 5}));
        var first = mvc.perform(get(URL)).andExpect(request().asyncStarted()).andReturn();
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var busy = mvc.perform(get(URL).header("Range", "bytes=0-")).andReturn();
            // An immediate rejection bypasses the Callable preProcess hook that populates
            // MockMvc's asyncDispatch helper. Redispatch the actual stored MVC result.
            var rejected = busy.getRequest();
            assertTrue(org.springframework.web.context.request.async.WebAsyncUtils.getAsyncManager(rejected)
                    .getConcurrentResult() instanceof PlaybackStreams.Busy);
            rejected.setDispatcherType(jakarta.servlet.DispatcherType.ASYNC);
            rejected.setAsyncStarted(false);
            mvc.perform(context -> rejected).andExpect(status().isServiceUnavailable())
                    .andExpect(header().doesNotExist("Content-Range"))
                    .andExpect(header().string("Retry-After", "1"))
                    .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
            var seek = mvc.perform(get(URL).header("Range", "bytes=4-5")).andReturn();
            mvc.perform(asyncDispatch(seek)).andExpect(status().isPartialContent())
                    .andExpect(content().bytes(new byte[]{4, 5}));
            mvc.perform(get(URL).param("sourceVersion", "2")).andExpect(status().isNotFound());
            mvc.perform(head(URL).header("Range", "bytes=0-")).andExpect(status().isPartialContent())
                    .andExpect(header().longValue("Content-Length", SIZE))
                    .andExpect(request().asyncNotStarted());
        } finally {
            release.countDown();
        }
        mvc.perform(asyncDispatch(first)).andExpect(status().isOk());
        verify(videos).openRange("key", 0, SIZE);
    }

    @Test
    void anonymousHeadOnlyCoversPublishedPlaybackRoutesAndHonorsExplicitCredentials() throws Exception {
        var identity = mock(IdentityService.class);
        when(identity.resolve(null)).thenThrow(ApiError.unauthorized());
        when(identity.resolve("Bearer expired")).thenThrow(ApiError.unauthorized());
        var mvc = MockMvcBuilders.standaloneSetup(
                new PublicVideoController(videos, mock(VideoLearningService.class), null, null, pools),
                new MediaController(media, pools))
                .addFilters(new IdentityFilter(identity, IdentityFilterEnvelopeTest.CODES,
                        new com.fasterxml.jackson.databind.ObjectMapper())).build();
        when(videos.visible("v")).thenReturn(new PublicVideoService.Video(
                "v", 11L, "key", "Published", "a".repeat(64), SIZE, 1_000L, 1L, "PUBLISHED", null, null));
        when(videos.visible("draft")).thenThrow(ApiError.missing());
        for (String url : java.util.List.of(URL, "/api/v1/public/videos/v/playback")) {
            mvc.perform(head(url)).andExpect(status().isOk()).andExpect(header().longValue("Content-Length", SIZE));
            mvc.perform(head(url).param("sourceVersion", "2")).andExpect(status().isNotFound());
            mvc.perform(head(url).param("preview", "true")).andExpect(status().isNotFound());
            mvc.perform(head(url).header("Authorization", "Bearer expired")).andExpect(status().isUnauthorized());
        }
        mvc.perform(head("/api/v1/videos/draft/play")).andExpect(status().isNotFound());
        mvc.perform(head("/api/v1/videos/v/segments")).andExpect(status().isUnauthorized());
        mvc.perform(head("/api/v1/media/m/play")).andExpect(status().isUnauthorized());
        verify(videos, never()).openRange(anyString(), anyLong(), anyLong());
        verify(videos, never()).recordPlay(anyString(), anyLong());
    }

    @Test
    void aPreBodyFailureNeverDescribesTheErrorAsMedia() {
        var advice = new ErrorEnvelopeAdvice(IdentityFilterEnvelopeTest.CODES);
        for (int expected : new int[]{404, 500, 503}) {
            var response = new org.springframework.mock.web.MockHttpServletResponse();
            response.setHeader("Access-Control-Allow-Origin", "https://example.test");
            response.setHeader("Accept-Ranges", "bytes");
            response.setHeader("Content-Range", "bytes 0-4/30");
            response.setContentLength(5);
            response.setContentType("video/mp4");
            var error = switch (expected) {
                case 404 -> advice.refused(ApiError.missing(), response);
                case 500 -> advice.internal(new java.io.IOException("storage unavailable"), response);
                default -> advice.playbackBusy(new PlaybackStreams.Busy(), response);
            };
            org.junit.jupiter.api.Assertions.assertNotNull(error);
            org.junit.jupiter.api.Assertions.assertEquals(expected, error.getStatusCode().value());
            org.junit.jupiter.api.Assertions.assertEquals("https://example.test",
                    response.getHeader("Access-Control-Allow-Origin"));
            for (String name : java.util.List.of("Content-Range", "Content-Type", "Content-Length", "Accept-Ranges")) {
                org.junit.jupiter.api.Assertions.assertFalse(response.containsHeader(name), name);
            }
        }
    }

    @Test
    void privateHeadChecksOwnershipAndRangeWithoutReadingObject() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new MediaController(media, pools)).build();
        when(media.owned("m", 11L)).thenReturn(
                new MediaService.Media("m", 11L, "key", "m.wav", "a".repeat(64), SIZE, 1, "WAV", "READY", 500L));
        when(media.owned("m", 12L)).thenThrow(ApiError.missing());
        mvc.perform(head("/api/v1/media/m/play").requestAttr("pf_user_id", 11L).header("Range", "bytes=-2"))
                .andExpect(status().isPartialContent()).andExpect(header().longValue("Content-Length", 2))
                .andExpect(request().asyncNotStarted());
        mvc.perform(head("/api/v1/media/m/download").requestAttr("pf_user_id", 12L))
                .andExpect(status().isNotFound());
        verify(media, never()).openRange(anyString(), anyLong(), anyLong());
    }
}
