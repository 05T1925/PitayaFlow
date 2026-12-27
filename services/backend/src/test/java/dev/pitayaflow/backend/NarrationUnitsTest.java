package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

/** PF-LV-10 R10 (pure part) and the NO_SPEECH parse: no database, no network. */
class NarrationUnitsTest {
    static DeepgramAsr.Segment segment(String id,long start,long end,String text) {return new DeepgramAsr.Segment(id,start,end,text,"speaker-0",0,0.9);}

    @Test void shortUtterancesKeepDeepgramMillisecondsAndAddTheAudioOffset() throws Exception {
        var units=PublicVideoNarration.toUnits(List.of(segment("seg-00001",200,1200,"第一句。"),segment("seg-00002",1400,2600,"第二句。")),50,3000);
        assertEquals(2,units.size());
        assertEquals(new PublicVideoNarration.Unit("asr:seg-00001",250,1250,"第一句。"),units.getFirst());
        assertEquals(new PublicVideoNarration.Unit("asr:seg-00002",1450,2650,"第二句。"),units.get(1));
    }

    @Test void longUtteranceSplitsAtSentenceEndsWithEqualSubRangesAndNoTruncation() throws Exception {
        String text="甲".repeat(399)+"。"+"乙".repeat(299)+"！"+"丙".repeat(700);
        var units=PublicVideoNarration.toUnits(List.of(segment("seg-00001",100,2900,text)),0,3000);
        assertEquals(List.of("asr:seg-00001#1","asr:seg-00001#2","asr:seg-00001#3","asr:seg-00001#4"),units.stream().map(PublicVideoNarration.Unit::key).toList());
        assertEquals(List.of(400,300,600,100),units.stream().map(unit->unit.text().length()).toList());
        assertEquals(text,String.join("",units.stream().map(PublicVideoNarration.Unit::text).toList()));
        assertEquals(List.of(100L,800L,1500L,2200L),units.stream().map(PublicVideoNarration.Unit::startMs).toList());
        assertEquals(List.of(800L,1500L,2200L,2900L),units.stream().map(PublicVideoNarration.Unit::endMs).toList());
    }

    @Test void exactlySixHundredCharactersStaysOneUnit() throws Exception {
        String text="丁".repeat(600);
        var units=PublicVideoNarration.toUnits(List.of(segment("seg-00007",0,1000,text)),0,1000);
        assertEquals(1,units.size());assertEquals("asr:seg-00007",units.getFirst().key());assertEquals(600,units.getFirst().text().length());
    }

    @Test void timesOutsideTheVideoAreRejectedNotInvented() {
        assertEquals("ASR_TIME_INVALID",assertThrows(DeepgramAsr.Failure.class,()->PublicVideoNarration.toUnits(
                List.of(segment("seg-00001",3000,3200,"越界。")),0,3000)).code);
        assertEquals("ASR_TIME_INVALID",assertThrows(DeepgramAsr.Failure.class,()->PublicVideoNarration.toUnits(
                List.of(segment("seg-00001",0,2,"甲".repeat(1500))),0,3000)).code,"a range too short to split is not invented");
        var clamped=assertDoesNotThrow(()->PublicVideoNarration.toUnits(List.of(segment("seg-00001",2900,3100,"尾句。")),0,3000));
        assertEquals(3000,clamped.getFirst().endMs(),"the provider's 250 ms rounding tolerance is clamped to the duration");
    }

    @Test void emptyUtterancesAreNoSpeechOnlyWhenTheCallerAllowsIt() throws Exception {
        var adapter=new DeepgramAsr(new ObjectMapper(),"https://api.deepgram.com/v1/listen","test","nova-3",false);
        String empty="{\"results\":{\"utterances\":[]}}";
        assertEquals("ASR_UNTIMED",assertThrows(DeepgramAsr.Failure.class,()->adapter.parse(empty,3000)).code,"interview behaviour unchanged");
        assertTrue(adapter.parse(empty,3000,true).segments().isEmpty());
        assertEquals("ASR_UNTIMED",assertThrows(DeepgramAsr.Failure.class,()->adapter.parse("{\"results\":{}}",3000,true)).code,
                "a response without utterances is still untimed, not silence");
    }
}
