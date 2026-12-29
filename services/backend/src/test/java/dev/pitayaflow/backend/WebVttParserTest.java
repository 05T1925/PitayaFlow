package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class WebVttParserTest {
    @Test
    void parsesLongAndShortClockFormsMultiLineEntitiesAndSkipsMetadata() {
        var result = WebVttParser.parse("WEBVTT\n\nNOTE generated\nignored\n\nSTYLE\n::cue { color: red }\n\n"
                + "cue-1\n00:01.250 --> 00:03.000\nhello &amp;\nworld\n\n"
                + "00:01:02.000 --> 01:02:03.005 align:start\nsecond");
        assertEquals(2, result.cues().size());
        assertEquals(1_250, result.cues().get(0).startMs());
        assertEquals("hello &\nworld", result.cues().get(0).text());
        assertEquals(3_723_005, result.cues().get(1).endMs());
        assertEquals(2, result.ignoredBlocks());
    }

    @Test
    void rejectsEmptyAndReversedCuesButKeepsOverlapsForTimelineReaders() {
        var result = WebVttParser.parse("WEBVTT\n\n00:03.000 --> 00:02.000\nbackwards\n\n"
                + "00:01.000 --> 00:02.000\n\n00:01.500 --> 00:03.000\noverlap");
        assertEquals(1, result.cues().size());
        assertEquals(2, result.rejected());
        assertTrue(result.cues().getFirst().startMs() < result.cues().getFirst().endMs());
    }

    @Test
    void preservesLongTextForTheExistingSixHundredCharacterSplitter() {
        String text = "x".repeat(601);
        var result = WebVttParser.parse("WEBVTT\n\n00:00.000 --> 00:10.000\n" + text);
        assertEquals(text, result.cues().getFirst().text());
        assertEquals(601, result.cues().getFirst().text().length());
    }
}
