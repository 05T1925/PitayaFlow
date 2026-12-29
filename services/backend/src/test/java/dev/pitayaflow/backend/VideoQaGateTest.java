package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * PF-LV-13 program gates on the draft, without a database. The model only ever names unit ids; the
 * server decides which sentences survive, what counts as foreign, and where text and time come from.
 *
 * <ul>
 *   <li>gate 1 (Q1): a sentence with an empty, unserved or unknown citation is dropped and counted;</li>
 *   <li>gate 2 (Q2): a danmu, an INTERACTION unit, another video or another version rejects the whole draft;</li>
 *   <li>gate 3 (Q3): nothing left, or the model's own NO_EVIDENCE, publishes NO_EVIDENCE;</li>
 *   <li>gate 4: quote and time are copied from the unit; whatever the model wrote there is ignored;</li>
 *   <li>gate 5: a malformed draft is {@code invalid_draft_structure}, with no retry.</li>
 * </ul>
 */
class VideoQaGateTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    private static final String VIDEO="video-a",OTHER="video-b";
    private static final VideoQaDraft CONTRACT=new VideoQaDraft(MAPPER,"../../packages/contracts");

    private static VideoQaDraft.Unit unit(long id,String video,long version,String type,long start,long end,String text) {
        return new VideoQaDraft.Unit(VideoQaDraft.unitId(id),video,version,type,start,end,"SYNTHETIC",text);
    }
    private static final Map<String,VideoQaDraft.Unit> UNITS=Map.of(
            "u11",unit(11,VIDEO,2,"NARRATION",1000,4000,"分片上传把大文件拆成多块并行发送。"),
            "u12",unit(12,VIDEO,2,"NARRATION",4000,7000,"每块独立校验，失败只重传那一块。"),
            "u13",unit(13,VIDEO,2,"NARRATION",7000,9000,"服务端最后按序号合并分片。"),
            "u14",unit(14,VIDEO,2,"INTERACTION",9000,9500,"互动提问：大家觉得呢？"),
            "u15",unit(15,OTHER,2,"NARRATION",1000,2000,"另一个视频的讲解。"),
            "u16",unit(16,VIDEO,1,"NARRATION",1000,2000,"旧版本的讲解。"));
    private static final Set<Long> DANMU=Set.of(77L);
    private static final VideoQaDraft.Resolver RESOLVER=new VideoQaDraft.Resolver() {
        @Override public Optional<VideoQaDraft.Unit> unit(String unitId) {return Optional.ofNullable(UNITS.get(unitId));}
        @Override public boolean danmu(long danmuId) {return DANMU.contains(danmuId);}
    };
    private static final Set<String> SERVED=Set.of("u11","u12");

    private static JsonNode json(String text) {
        try {return MAPPER.readTree(text);} catch(Exception error) {throw new IllegalStateException(error);}
    }
    private static VideoQaDraft.Gated gate(String draft) {return CONTRACT.gate(json(draft),VIDEO,2,SERVED,RESOLVER);}

    @Test void unitIdsCarryTheirOwnNamespace() {
        assertEquals("u42",VideoQaDraft.unitId(42));
        assertEquals(42L,VideoQaDraft.segmentId("u42").orElseThrow());
        assertTrue(VideoQaDraft.segmentId("42").isEmpty(),"a bare number is not a unit id");
        assertTrue(VideoQaDraft.segmentId("d42").isEmpty());
        assertEquals(42L,VideoQaDraft.danmuId("d42").orElseThrow());
    }

    @Test void q1UnservedOrUncitedSentencesAreDroppedAndCounted() {
        var gated=gate("""
            {"status":"ANSWERED","sentences":[
              {"text":"分片上传会拆成多块。","cites":["u11"]},
              {"text":"服务端按序号合并。","cites":["u13"]},
              {"text":"这一句没有引用。","cites":[]},
              {"text":"引用了不存在的单元。","cites":["u999"]},
              {"text":"一半下发一半没有。","cites":["u12","u13"]}]}""");
        assertEquals("ANSWERED",gated.status());
        assertEquals(1,gated.sentences().size(),"only the fully served sentence survives");
        assertEquals("分片上传会拆成多块。",gated.sentences().path(0).path("text").asText());
        assertEquals(4,gated.dropped(),"uncited_sentence_dropped counts every removed sentence");
    }

    @Test void q2ForeignCitationsRejectTheWholeDraft() {
        for(String cite:new String[]{"d77","u14","u15","u16"}) {
            var failure=assertThrows(VideoQaDraft.ForeignCitation.class,()->gate("""
                {"status":"ANSWERED","sentences":[{"text":"合法的一句。","cites":["u11"]},{"text":"越界的一句。","cites":["%s"]}]}""".formatted(cite)));
            assertTrue(failure.getMessage().startsWith("QA_CITATION_FOREIGN"),cite+": "+failure.getMessage());
        }
    }

    @Test void q3AnsweredWithoutAnyLegalCitationIsNoEvidence() {
        var gated=gate("""
            {"status":"ANSWERED","sentences":[{"text":"看起来答了。","cites":["u13"]},{"text":"其实没有证据。","cites":[]}]}""");
        assertEquals("NO_EVIDENCE",gated.status());
        assertEquals(0,gated.sentences().size());
        assertEquals(2,gated.dropped());
        var declared=gate("""
            {"status":"NO_EVIDENCE","sentences":[]}""");
        assertEquals("NO_EVIDENCE",declared.status());
        assertEquals(0,declared.dropped());
    }

    @Test void gate4QuoteAndTimeComeFromTheUnitNotTheModel() {
        var gated=gate("""
            {"status":"ANSWERED","sentences":[{"text":"拆块发送。","cites":["u11","u12"],"start_ms":1,"end_ms":2,"quote":"模型编的原文"}]}""");
        JsonNode sentence=gated.sentences().path(0);
        assertFalse(sentence.has("quote"),"model-written fields are not carried");
        assertFalse(sentence.has("start_ms"));
        JsonNode first=sentence.path("citations").path(0);
        assertEquals("u11",first.path("unit_id").asText());
        assertEquals(1000,first.path("start_ms").asLong());
        assertEquals(4000,first.path("end_ms").asLong());
        assertEquals("分片上传把大文件拆成多块并行发送。",first.path("text").asText());
        assertEquals("NARRATION",first.path("source_type").asText());
        assertEquals("SYNTHETIC_SCRIPT",first.path("origin").asText());
        assertEquals(2,sentence.path("citations").size());
    }

    @Test void visualCitationRequiresSuccessfulOcrAndCannotInheritModelOrigin() {
        JsonNode answer = json("""
                {"status":"ANSWERED","sentences":[{"text":"板书标注 MDC","origin":"ASR","cites":["u20"]}]}
                """);
        for (String origin : List.of("OCR", "KEYFRAME", "OCR_FAILED", "OCR_EMPTY", "ASR", "UNKNOWN")) {
            VideoQaDraft.Resolver resolver = new VideoQaDraft.Resolver() {
                @Override public Optional<VideoQaDraft.Unit> unit(String id) {
                    return Optional.of(new VideoQaDraft.Unit(id, VIDEO, 2, "VISUAL", 50L, 60L, origin, "MDC"));
                }
                @Override public boolean danmu(long id) {return false;}
            };
            VideoQaDraft.Gated result = CONTRACT.gate(answer, VIDEO, 2, Set.of("u20"), resolver);
            if ("OCR".equals(origin)) {
                assertEquals("ANSWERED", result.status());
                assertEquals("OCR", result.sentences().at("/0/citations/0/origin").asText());
                assertEquals(50L, result.sentences().at("/0/citations/0/start_ms").asLong());
            } else {
                assertEquals("NO_EVIDENCE", result.status(), origin);
            }
        }
    }

    @Test void gate5MalformedDraftIsInvalidStructure() {
        String tooMany="{\"status\":\"ANSWERED\",\"sentences\":["+"{\"text\":\"一句\",\"cites\":[\"u11\"]},".repeat(CONTRACT.maxSentences())+"{\"text\":\"一句\",\"cites\":[\"u11\"]}]}";
        for(String bad:new String[]{"[]","{}","{\"status\":\"MAYBE\",\"sentences\":[]}","{\"status\":\"ANSWERED\"}",
                "{\"status\":\"ANSWERED\",\"sentences\":{}}","{\"status\":\"ANSWERED\",\"sentences\":[{\"text\":\"\",\"cites\":[\"u11\"]}]}",
                "{\"status\":\"ANSWERED\",\"sentences\":[{\"text\":\"一句\",\"cites\":\"u11\"}]}",
                "{\"status\":\"ANSWERED\",\"sentences\":[{\"text\":\"一句\",\"cites\":[11]}]}",
                "{\"status\":\"ANSWERED\",\"sentences\":[{\"text\":\""+"长".repeat(CONTRACT.maxTextChars()+1)+"\",\"cites\":[\"u11\"]}]}",
                tooMany}) {
            assertEquals("invalid_draft_structure",CONTRACT.structureProblem(json(bad)),bad.length()>120?bad.substring(0,120):bad);
        }
        assertNull(CONTRACT.structureProblem(json("{\"status\":\"ANSWERED\",\"sentences\":[{\"text\":\"一句\",\"cites\":[\"u11\"],\"extra\":1}],\"note\":\"x\"}")),
                "unknown keys are ignored, not rejected (gate 4 discards them)");
        var failure=assertThrows(IllegalStateException.class,()->gate("{\"status\":\"ANSWERED\"}"));
        assertTrue(failure.getMessage().startsWith("INVALID_DRAFT_STRUCTURE"),failure.getMessage());
    }

    @Test void limitsComeFromTheSharedContractFile() {
        JsonNode file=json(readContract("video-qa-draft.json"));
        assertEquals(file.path("max_sentences").asInt(),CONTRACT.maxSentences());
        assertEquals(file.path("max_text_chars").asInt(),CONTRACT.maxTextChars());
        assertEquals(file.path("max_cites").asInt(),CONTRACT.maxCites());
    }

    private static String readContract(String name) {
        try {return java.nio.file.Files.readString(java.nio.file.Path.of("../../packages/contracts",name));}
        catch(Exception error) {throw new IllegalStateException(error);}
    }
}
