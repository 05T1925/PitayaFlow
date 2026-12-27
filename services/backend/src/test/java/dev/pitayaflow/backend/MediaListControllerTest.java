package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** PF-LV-M1 D1 (M12, offline half): the cursor travels in headers and the body stays an array. */
class MediaListControllerTest {
    @Test void m12HeadersCarryTheCursorAndTheBodyIsAnArray() throws Exception {
        MediaService media=mock(MediaService.class);
        Instant at=Instant.parse("2026-11-23T01:02:03.456Z");
        when(media.page(7L,null,null)).thenReturn(new ListCursor.Page(List.of(Map.of("media_id","b")),true,at,"b"));
        when(media.page(7L,at,"b")).thenReturn(new ListCursor.Page(List.of(Map.of("media_id","a")),false,null,null));
        var mvc=MockMvcBuilders.standaloneSetup(new MediaController(media)).setControllerAdvice(new ErrorEnvelopeAdvice(IdentityFilterEnvelopeTest.CODES)).build();
        var first=mvc.perform(get("/api/v1/media").requestAttr("pf_user_id",7L)).andReturn().getResponse();
        assertEquals("[{\"media_id\":\"b\"}]",first.getContentAsString());
        assertEquals("true",first.getHeader("X-Has-More"));
        assertEquals("2026-11-23T01:02:03.456Z",first.getHeader("X-Next-Before-Created-At"));
        assertEquals("b",first.getHeader("X-Next-Before-Id"));
        var second=mvc.perform(get("/api/v1/media").param("beforeCreatedAt","2026-11-23T01:02:03.456Z").param("beforeId","b")
                .requestAttr("pf_user_id",7L)).andReturn().getResponse();
        assertEquals("[{\"media_id\":\"a\"}]",second.getContentAsString());
        assertEquals("false",second.getHeader("X-Has-More"));
        assertNull(second.getHeader("X-Next-Before-Id"));
        var bad=mvc.perform(get("/api/v1/media").param("beforeCreatedAt","yesterday").param("beforeId","b").requestAttr("pf_user_id",7L)).andReturn().getResponse();
        assertEquals(400,bad.getStatus());
        assertTrue(bad.getContentAsString(java.nio.charset.StandardCharsets.UTF_8).contains("\"code\":\"LIST_CURSOR_INVALID\""));
        verify(media,never()).page(eq(7L),isNull(),eq("b"));
    }

    @Test void pageSizeIsOneHundred() {assertEquals(100,MediaService.LIST_PAGE);}
}
