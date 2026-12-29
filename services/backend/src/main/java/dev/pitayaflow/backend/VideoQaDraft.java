package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * PF-LV-13 program gates for a video-qa draft. The model never decides what is published: it only names
 * unit ids, and this class decides which sentences survive and what they quote.
 *
 * <ol>
 *   <li>A sentence whose citations are empty, unknown, or not all in the attempt's served set is
 *       dropped and counted ({@code uncited_sentence_dropped}).</li>
 *   <li>A citation of a danmu ({@code d<id>}), an INTERACTION unit, another video or another version
 *       rejects the whole draft ({@code QA_CITATION_FOREIGN}); nothing is published.</li>
 *   <li>If nothing is left, or the model said NO_EVIDENCE, the result is NO_EVIDENCE.</li>
 *   <li>Each kept citation carries the unit's own start, end, source type, origin and text; any time
 *       or quote the model wrote is discarded.</li>
 *   <li>A draft that does not match {@code video-qa-draft.json} is {@code INVALID_DRAFT_STRUCTURE};
 *       there is no corrective re-prompt.</li>
 * </ol>
 * The limits are read from the same contract file the worker's structure check reads
 * ({@code packages/contracts/video-qa-draft.mjs}); both are on the video-qa protocol surface.
 */
@Component
final class VideoQaDraft {
    /** One unit as stored: the gate resolves citations against these, never against model text. */
    record Unit(String unitId,String videoId,long sourceVersion,String sourceType,long startMs,long endMs,String origin,String text) {}
    /** Looks up what a citation names; implemented over pf_video_segment and pf_video_danmu. */
    interface Resolver {
        Optional<Unit> unit(String unitId);
        boolean danmu(long danmuId);
    }
    record Gated(String status,ArrayNode sentences,int dropped) {}
    /** Gate 2. The message starts with the failure code so the job records it unchanged. */
    static final class ForeignCitation extends IllegalStateException {
        ForeignCitation(String kind) {super("QA_CITATION_FOREIGN kind="+kind);}
    }

    private static final Pattern UNIT=Pattern.compile("u([1-9][0-9]{0,17})");
    private static final Pattern DANMU=Pattern.compile("d([1-9][0-9]{0,17})");
    static final String INVALID="invalid_draft_structure";

    private final ObjectMapper mapper;
    private final Set<String> statuses=new HashSet<>();
    private final int maxSentences,maxTextChars,maxCites;
    private final Pattern cite;

    VideoQaDraft(ObjectMapper mapper,@Value("${pf.agent.contracts-dir:packages/contracts}") String directory) {
        this.mapper=mapper;
        try {
            JsonNode contract=mapper.readTree(Files.readString(Path.of(directory,"video-qa-draft.json"),StandardCharsets.UTF_8));
            contract.path("statuses").forEach(node->statuses.add(node.asText()));
            maxSentences=positive(contract,"max_sentences");maxTextChars=positive(contract,"max_text_chars");maxCites=positive(contract,"max_cites");
            cite=Pattern.compile(contract.path("cite_pattern").asText());
            if(statuses.isEmpty())throw new IllegalStateException("statuses missing");
        } catch(Exception failure) {throw new IllegalStateException("VIDEO_QA_DRAFT_CONTRACT_UNAVAILABLE",failure);}
    }
    private static int positive(JsonNode contract,String key) {
        int value=contract.path(key).asInt(0);
        if(value<1)throw new IllegalStateException(key+" must be positive");
        return value;
    }
    int maxSentences(){return maxSentences;}
    int maxTextChars(){return maxTextChars;}
    int maxCites(){return maxCites;}

    static String unitId(long segmentId){return "u"+segmentId;}
    static Optional<Long> segmentId(String unitId){return number(UNIT,unitId);}
    static Optional<Long> danmuId(String citeId){return number(DANMU,citeId);}
    private static Optional<Long> number(Pattern pattern,String value) {
        if(value==null)return Optional.empty();
        Matcher matcher=pattern.matcher(value);
        return matcher.matches()?Optional.of(Long.parseLong(matcher.group(1))):Optional.empty();
    }

    /** Gate 5: null when the draft has the contract's shape; unknown keys are allowed (gate 4 drops them). */
    String structureProblem(JsonNode draft) {
        if(draft==null||!draft.isObject())return INVALID;
        if(!draft.path("status").isTextual()||!statuses.contains(draft.path("status").asText()))return INVALID;
        JsonNode sentences=draft.path("sentences");
        if(!sentences.isArray()||sentences.size()>maxSentences)return INVALID;
        for(JsonNode sentence:sentences) {
            if(!sentence.isObject())return INVALID;
            JsonNode text=sentence.path("text");
            if(!text.isTextual()||text.asText().isBlank()||text.asText().codePointCount(0,text.asText().length())>maxTextChars)return INVALID;
            JsonNode cites=sentence.path("cites");
            if(!cites.isArray()||cites.size()>maxCites)return INVALID;
            for(JsonNode id:cites){if(!id.isTextual()||!cite.matcher(id.asText()).matches())return INVALID;}
        }
        return null;
    }

    /**
     * Applies gates 1–5 to one draft.
     *
     * @param served the unit ids this attempt was actually handed by {@code read_video_units}
     * @throws ForeignCitation gate 2
     * @throws IllegalStateException {@code INVALID_DRAFT_STRUCTURE} for gate 5
     */
    Gated gate(JsonNode draft,String videoId,long sourceVersion,Set<String> served,Resolver resolver) {
        if(structureProblem(draft)!=null)throw new IllegalStateException("INVALID_DRAFT_STRUCTURE");
        // Gate 2 first, over every sentence: one foreign citation voids the draft even if the rest is fine.
        for(JsonNode sentence:draft.path("sentences")) {
            for(JsonNode id:sentence.path("cites"))foreign(id.asText(),videoId,sourceVersion,resolver);
        }
        ArrayNode kept=mapper.createArrayNode();
        if("NO_EVIDENCE".equals(draft.path("status").asText()))return new Gated("NO_EVIDENCE",kept,0);
        int dropped=0;
        for(JsonNode sentence:draft.path("sentences")) {
            ArrayNode citations=citations(sentence.path("cites"),videoId,sourceVersion,served,resolver);
            if(citations==null){dropped++;continue;}
            ObjectNode out=kept.addObject();
            out.put("text",sentence.path("text").asText().strip());
            out.set("citations",citations);
        }
        return new Gated(kept.isEmpty()?"NO_EVIDENCE":"ANSWERED",kept,dropped);
    }

    private void foreign(String id,String videoId,long sourceVersion,Resolver resolver) {
        Optional<Long> danmu=danmuId(id);
        if(danmu.isPresent()&&resolver.danmu(danmu.get()))throw new ForeignCitation("danmu");
        if(segmentId(id).isEmpty())return;
        Optional<Unit> unit=resolver.unit(id);
        if(unit.isEmpty())return; // unknown units remain an uncited sentence; publication resolver preloads and rejects missing references
        if(!videoId.equals(unit.get().videoId()))throw new ForeignCitation("other_video");
        if(unit.get().sourceVersion()!=sourceVersion)throw new ForeignCitation("other_version");
        if("INTERACTION".equals(unit.get().sourceType()))throw new ForeignCitation("interaction");
    }

    /** Gate 1 and gate 4 for one sentence: null when it must be dropped. */
    private ArrayNode citations(JsonNode cites,String videoId,long sourceVersion,Set<String> served,Resolver resolver) {
        if(cites.isEmpty())return null;
        ArrayNode out=mapper.createArrayNode();
        Set<String> seen=new LinkedHashSet<>();
        for(JsonNode node:cites) {
            String id=node.asText();
            if(!served.contains(id))return null;
            Optional<Unit> unit=resolver.unit(id);
            if(unit.isEmpty()||!videoId.equals(unit.get().videoId())||unit.get().sourceVersion()!=sourceVersion)return null;
            Unit row=unit.get();
            boolean narration="NARRATION".equals(row.sourceType())
                    &&Set.of("ASR","SYNTHETIC","SYNTHETIC_SCRIPT","MANUAL","PUBLISHER_ASR","COMMUNITY_SUB","AUTHOR_FILE","LOCAL_ASR").contains(row.origin());
            boolean ocr="VISUAL".equals(row.sourceType())&&"OCR".equals(row.origin());
            if((!narration&&!ocr)||row.text().isBlank())return null;
            if(!seen.add(id))continue;
            ObjectNode citation=out.addObject();
            citation.put("unit_id",id);
            citation.put("start_ms",unit.get().startMs());
            citation.put("end_ms",unit.get().endMs());
            citation.put("source_type",unit.get().sourceType());
            // Same wire values as the segment view and LV-12 search.
            citation.put("origin",VideoSegmentOrigin.wire(row.origin()));
            citation.put("text",unit.get().text());
        }
        return out;
    }
}
