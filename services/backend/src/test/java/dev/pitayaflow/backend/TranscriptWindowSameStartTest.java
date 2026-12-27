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

/**
 * PF-HARNESS-02 A: a start_ms cursor cannot advance inside one millisecond.
 *
 * <p>The fixture holds four segments that all start at {@code 0} with 12 000 characters each, so a
 * 24 000-character page ends inside that group. This test walks pages until {@code next_cursor} is
 * null and fails when the cursor stops moving.
 */
class TranscriptWindowSameStartTest {
    static List<Map<String,Object>> all;

    @BeforeAll static void loadFixture() throws Exception {
        Path file=Path.of("..","..","packages/contracts/fixtures/same-start-transcript.json");
        assertTrue(Files.isRegularFile(file),"same-start fixture missing: "+file.toAbsolutePath());
        JsonNode fixture=new ObjectMapper().readTree(file.toFile());
        assertEquals("synthetic-edge",fixture.path("scale").asText());
        all=new ArrayList<>();
        for(JsonNode item:fixture.path("segments")) {
            Map<String,Object> row=new LinkedHashMap<>();
            row.put("id",item.path("id").asText());row.put("start_ms",item.path("start_ms").asLong());
            row.put("text",item.path("text").asText());all.add(row);
        }
    }

    @Test void cursorAdvancesAcrossSameMillisecondSegments() {
        int budget=24_000;
        String cursor=null;
        Set<String> seen=new LinkedHashSet<>();
        int pages=0;
        while(true) {
            assertTrue(pages<10,"pagination did not terminate at cursor "+cursor);
            TranscriptWindow.Page page=TranscriptWindow.page(all,cursor,budget);
            pages++;
            assertFalse(page.segments().isEmpty(),"page "+pages+" returned no segments");
            for(Map<String,Object> row:page.segments())assertTrue(seen.add((String)row.get("id")),"segment repeated: "+row.get("id"));
            String next=page.nextCursor();
            if(next==null)break;
            assertNotEquals(cursor,next,"cursor must strictly advance at page "+pages);
            cursor=next;
        }
        assertTrue(pages>=3,"four same-millisecond segments need at least three pages, got "+pages);
        assertEquals(all.size(),seen.size(),"pages must cover every segment exactly once");
        assertEquals(all.stream().map(row->(String)row.get("id")).toList(),new ArrayList<>(seen),"page order must match the transcript order");
    }
}
