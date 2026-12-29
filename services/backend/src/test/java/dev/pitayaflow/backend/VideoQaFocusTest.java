package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class VideoQaFocusTest {
    @Test void onlyExplicitIntegralBoundsAreAccepted() throws Exception {
        var mapper=new ObjectMapper();
        assertNull(VideoQaFocus.parse(null));
        assertNull(VideoQaFocus.parse(mapper.readTree("null")));
        assertEquals(new VideoQaFocus(100,300_100),VideoQaFocus.parse(mapper.readTree("{\"startMs\":100,\"endMs\":300100}")));
        for (var invalid : List.of("{}", "[]", "false", "{\"startMs\":1}", "{\"startMs\":-1,\"endMs\":200}",
                "{\"startMs\":1.2,\"endMs\":100}", "{\"startMs\":\"1\",\"endMs\":100}",
                "{\"startMs\":0,\"endMs\":300001}", "{\"startMs\":100,\"endMs\":100}",
                "{\"startMs\":2,\"endMs\":1}", "{\"startMs\":0,\"endMs\":9223372036854775808}",
                "{\"startMs\":0,\"endMs\":1,\"owner\":1}")) {
            var node=mapper.readTree(invalid);
            assertEquals("SOURCE_RANGE_INVALID",assertThrows(ApiError.class,()->VideoQaFocus.parse(node)).getReason());
        }
    }

    @Test void halfOpenFocusIncludesPointOcrAndIntersectingSpeech() {
        var scope=new VideoQaFocus(100,200);
        assertFalse(scope.overlaps("NARRATION",91,100));
        assertTrue(scope.overlaps("NARRATION",99,101));
        assertTrue(scope.overlaps("VISUAL",100,100));
        assertTrue(scope.overlaps("VISUAL",125,125));
        assertFalse(scope.overlaps("VISUAL",200,200));
        assertFalse(scope.overlaps("NARRATION",200,301));
        assertFalse(scope.overlaps("VISUAL",99,301));
    }

    @Test void openQuestionsUseEvenAnchorsWithoutInventingHitsOrBroadeningARewrite() {
        var items=new ArrayList<Map<String,Object>>();
        for(int i=1;i<=100;i++)items.add(Map.of("id","u"+i,"text","本页第"+i+"句"));
        var selected=VideoQaFocus.window(items,"概括这段",true,3,0);
        assertTrue(selected.hits().isEmpty());
        assertEquals(List.of("u1","u50","u100"),selected.units().stream().map(item->item.get("id")).toList());
        assertTrue(VideoQaFocus.window(items,"概括这段",false,3,0).units().isEmpty());
        assertTrue(VideoQaFocus.window(List.of(),"概括这段",true,3,0).units().isEmpty());
        assertEquals(List.of("u91"),VideoQaFocus.window(items,"第91句",true,1,0).hits());
    }
}
