package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** PF-HARNESS-01 C: the page window must cover every segment with no loss, within the budget. */
class TranscriptWindowTest {
    static JsonNode fixture;
    static List<Map<String,Object>> all;

    @BeforeAll static void loadFixture() throws Exception {
        Path file=Path.of("..","..","packages/contracts/fixtures/scale-transcript.json");
        assertTrue(Files.isRegularFile(file),"scale fixture missing: "+file.toAbsolutePath());
        fixture=new ObjectMapper().readTree(file.toFile());
        all=new ArrayList<>();
        for(JsonNode item:fixture.path("segments")) {
            Map<String,Object> row=new LinkedHashMap<>();
            row.put("id",item.path("id").asText());row.put("start_ms",item.path("start_ms").asLong());
            row.put("text",item.path("text").asText());all.add(row);
        }
    }

    @Test void fixtureIsLabelledSyntheticScale() {
        assertEquals(720,fixture.path("segment_count").asInt());
        assertEquals(720,all.size());
        assertEquals(4_500_000,fixture.path("duration_ms").asLong());
        assertTrue(fixture.path("notice").asText().contains("不代表真实效果"));
        assertTrue(fixture.path("synthetic").asBoolean());
    }

    @Test void pagingCoversEverySegmentExactlyOnce() {
        int budget=8_000;
        String cursor=null;
        int pages=0,sumReturned=0;
        Set<String> seen=new LinkedHashSet<>();
        do {
            TranscriptWindow.Page page=TranscriptWindow.page(all,cursor,budget);
            pages++;
            int chars=page.segments().stream().mapToInt(row->String.valueOf(row.get("text")).length()).sum();
            assertTrue(chars<=budget||page.returnedSegments()==1,"page exceeded budget: "+chars);
            assertEquals(720,page.totalSegments());
            assertEquals(page.segments().size(),page.returnedSegments());
            sumReturned+=page.returnedSegments();
            for(Map<String,Object> row:page.segments())assertTrue(seen.add((String)row.get("id")),"segment repeated across pages: "+row.get("id"));
            cursor=page.nextCursor();
        } while(cursor!=null);
        assertEquals(720,sumReturned,"returned segment count must add up");
        assertEquals(720,seen.size(),"pages must yield the full set");
        assertTrue(pages>=5,"8k budget should require several pages, got "+pages);
        assertEquals(all.stream().map(row->(String)row.get("id")).toList(),new ArrayList<>(seen));
    }

    @Test void defaultBudgetAlsoCoversTheWholeFixture() {
        String cursor=null;
        Set<String> seen=new LinkedHashSet<>();
        do {
            TranscriptWindow.Page page=TranscriptWindow.page(all,cursor,TranscriptWindow.DEFAULT_CHAR_BUDGET);
            assertEquals(24_000,page.charBudget());
            for(Map<String,Object> row:page.segments())seen.add((String)row.get("id"));
            cursor=page.nextCursor();
        } while(cursor!=null);
        assertEquals(720,seen.size());
    }

    @Test void cursorAtTheLastSegmentReturnsOnlyThatSegmentAndEnds() {
        // With an id cursor "past the end" is represented by the final id: it returns the tail and
        // reports no next page, instead of restarting from the top.
        String lastId=(String)all.get(all.size()-1).get("id");
        TranscriptWindow.Page page=TranscriptWindow.page(all,lastId,24_000);
        assertEquals(1,page.returnedSegments());
        assertEquals(lastId,page.segments().get(0).get("id"));
        assertNull(page.nextCursor());
        assertFalse(page.truncated());
    }

    @Test void unknownCursorIsRejectedInsteadOfRestarting() {
        IllegalArgumentException error=assertThrows(IllegalArgumentException.class,
            ()->TranscriptWindow.page(all,"not-a-segment",24_000));
        assertTrue(error.getMessage().contains("unknown cursor"));
    }

    @Test void budgetComesFromTheEnvironmentWithAValidatedDefault() {
        assertEquals(24_000,TranscriptWindow.budget(null));
        assertEquals(24_000,TranscriptWindow.budget(""));
        assertEquals(12_000,TranscriptWindow.budget("12000"));
        assertThrows(IllegalArgumentException.class,()->TranscriptWindow.budget("0"));
        assertThrows(IllegalArgumentException.class,()->TranscriptWindow.budget("not-a-number"));
        assertThrows(IllegalArgumentException.class,()->TranscriptWindow.budget("2000000"));
    }
}
