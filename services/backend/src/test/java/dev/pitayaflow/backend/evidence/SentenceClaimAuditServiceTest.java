package dev.pitayaflow.backend.evidence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.VideoSegmentOrigin;
import dev.pitayaflow.backend.evidence.SentenceClaimAuditService.CitedSegment;
import dev.pitayaflow.backend.evidence.SentenceClaimAuditService.EvidenceVersion;
import dev.pitayaflow.backend.evidence.SentenceClaimAuditService.SentenceClaim;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class SentenceClaimAuditServiceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final EvidenceVerificationService verifier = new EvidenceVerificationService();
    private final SentenceClaimAuditService audit = new SentenceClaimAuditService(verifier);

    @Test
    void verifiesBothSentencesOfEveryPairAgainstSharedExpectations() throws Exception {
        JsonNode pairs = manifest("sentence-audit-pairs-40.json").required("pairs");
        assertEquals(40, pairs.size());
        Set<String> ids = new HashSet<>();
        Set<String> sources = new HashSet<>();
        Map<String, Integer> categories = new HashMap<>();
        int multi = 0;
        for (JsonNode pair : pairs) {
            String id = pair.required("pair_id").asText();
            assertTrue(ids.add(id), id);
            categories.merge(pair.required("category").asText(), 1, Integer::sum);
            List<CitedSegment> cited = segments(pair.required("source_segment"));
            if (cited.size() > 1) multi++;
            cited.forEach(segment -> sources.add(segment.sourceType()));
            var valid = audit.audit(pair.required("valid_paraphrase").asText(), cited);
            assertEquals(1, valid.sentences().size(), id);
            assertEquals(1, valid.supportedCount(), id);
            assertEquals("SUPPORTED", valid.sentences().getFirst().status(), id);
            assertEquals("VERIFIED", valid.sentences().getFirst().reasonCode(), id);
            assertEquals("NONE", valid.sentences().getFirst().recommendedAction(), id);
            var drifted = audit.audit(pair.required("drifted_paraphrase").asText(), cited);
            assertEquals(1, drifted.sentences().size(), id);
            assertEquals(0, drifted.supportedCount(), id);
            var verdict = drifted.sentences().getFirst();
            assertEquals(cited.stream().map(CitedSegment::segmentId).toList(), verdict.citedSegmentIds(), id);
            assertEquals(pair.required("expected_drift_status").asText(), verdict.status(), id);
            assertEquals(pair.required("expected_drift_reason").asText(), verdict.reasonCode(), id);
            assertEquals(pair.required("expected_drift_action").asText(), verdict.recommendedAction(), id);
        }
        assertEquals(Map.of("condition", 10, "numeric", 10, "negation", 10, "attribution", 10), categories);
        assertEquals(4, multi);
        assertTrue(sources.containsAll(Set.of("PUBLISHER_ASR", "AUTHOR_FILE", "COMMUNITY_SUB", "LOCAL_ASR", "ASR", "OCR")));
    }

    @Test
    void targetedSearchRechecksNewEvidenceAndAbstainsWhenExhausted() throws Exception {
        Set<String> searched = new HashSet<>();
        for (JsonNode pair : manifest("sentence-audit-pairs-40.json").required("pairs")) {
            var cited = segments(pair.required("source_segment"));
            String answer = pair.required("drifted_paraphrase").asText();
            var initial = audit.audit(answer, cited);
            if (initial.targetedSearchQueries().isEmpty()) continue;
            String id = pair.required("pair_id").asText();
            searched.add(id);
            List<CitedSegment> snapshot = new ArrayList<>(cited);
            snapshot.addAll(segments(pair.required("targeted_evidence_pool")));
            var exhausted = audit.supplement(initial, snapshot, 0);
            assertEquals("ABSTAIN_INSUFFICIENT", exhausted.sentences().getFirst().recommendedAction());
            assertTrue(exhausted.targetedSearchQueries().isEmpty());
            var checked = audit.supplement(initial, snapshot, 1).sentences().getFirst();
            if (id.equals("NUM07")) {
                assertEquals("NUMERIC_MISMATCH", checked.reasonCode());
                assertEquals("REPLACE_WITH_VERIFIED_QUOTE", checked.recommendedAction());
                assertTrue(checked.citedSegmentIds().contains("buffer-limit"));
                var correct = audit.audit(answer.replace("64MB", "32MB"), cited);
                assertEquals(1, audit.supplement(correct, snapshot, 1).supportedCount());
            } else {
                assertEquals("ABSTAIN_INSUFFICIENT", checked.recommendedAction());
                assertEquals(initial.sentences().getFirst().citedSegmentIds(), checked.citedSegmentIds());
            }
        }
        assertEquals(Set.of("NUM07", "NUM10"), searched);
    }

    @Test
    void bindsSentencesIndividuallyAndPreservesExplicitServerIds() {
        var first = new CitedSegment("a", "AUTHOR_FILE", "开启缓存后，直接返回结果。", 0, 20);
        var second = new CitedSegment("b", "OCR", "延迟为2.5秒。", 20, 30);
        var report = audit.audit("启用缓存后，默认直接返回结果[a]。延迟为5秒[b]。延迟为2.5秒[b,missing]。",
                List.of(first, second));
        JsonNode json = MAPPER.valueToTree(report);
        assertEquals("SENTENCE_CLAIM_AUDIT", json.required("mode").asText());
        for (String counter : List.of("supported_count", "contradicted_count", "insufficient_count")) {
            assertEquals(1, json.required(counter).asInt(), counter);
        }
        assertEquals("NUMERIC_MISMATCH", json.at("/sentences/1/reason_code").asText());
        assertEquals("PARTIAL_CITATION_GAP", json.at("/sentences/2/reason_code").asText());
        assertEquals("missing", json.at("/sentences/2/cited_segment_ids/1").asText());
        assertEquals("TARGETED_EVIDENCE_SEARCH", json.at("/sentences/2/recommended_action").asText());
        assertTrue(json.at("/targeted_search_queries/0").asText().contains("延迟"));
        var bound = audit.auditClaims(List.of(new SentenceClaim("返回结果[b]。", List.of("a"))), List.of(first, second));
        assertEquals(List.of("a"), bound.sentences().getFirst().citedSegmentIds());
        assertEquals("CONDITION_OMITTED", bound.sentences().getFirst().reasonCode());
        assertEquals("SEGMENT_NOT_FOUND", audit.audit("返回结果[missing]。", List.of(first)).sentences().getFirst().reasonCode());
        assertThrows(IllegalArgumentException.class, () -> audit.audit("返回结果。", List.of(first,
                new CitedSegment("a", "OCR", "其他文本", 1, 2))));
    }

    @Test
    void rejectsEveryForbiddenSourceEvenInAMixedGroup() {
        assertEquals("evidence-rules-3", verifier.rulesVersion());
        assertEquals("UNKNOWN", VideoSegmentOrigin.wire(null));
        assertEquals("SYNTHETIC_SCRIPT", VideoSegmentOrigin.wire(" synthetic "));
        assertEquals("ASR", VideoSegmentOrigin.temporalKind("NARRATION", "MACHINE"));
        assertEquals("IMPORTED_CUE", VideoSegmentOrigin.resolveTimePrecision("LOCAL_ASR", " "));
        assertEquals("cue_custom", VideoSegmentOrigin.resolveTimePrecision("LOCAL_ASR", "cue_custom"));
        for (String origin : VideoSegmentOrigin.QUOTABLE_NARRATION_ORIGINS) {
            assertTrue(verifier.allowsSourceType(VideoSegmentOrigin.evidenceSourceType("NARRATION", origin)));
            assertFalse(VideoSegmentOrigin.canQuote("INTERACTION", origin));
        }
        var good = new CitedSegment("ok", "ASR", "返回结果。", 0, 1);
        for (String source : List.of("INTERACTION", "DANMU", "COMMENT", "KEYFRAME", "OCR_FAILED", "OCR_EMPTY", "UNKNOWN")) {
            assertFalse(VideoSegmentOrigin.canQuote("NARRATION", source));
            assertFalse(VideoSegmentOrigin.canQuote("VISUAL", source));
            var bad = new CitedSegment("bad", source, "返回结果。", 1, 2);
            var outcome = audit.audit("返回结果。", List.of(good, bad)).sentences().getFirst();
            assertEquals("FORBIDDEN_SOURCE_TYPE", outcome.reasonCode(), source);
            assertEquals("REJECT_PUBLISH", outcome.recommendedAction(), source);
        }
    }

    private record Diagnosis(String stage, String category, String action) {}

    @Test
    void diagnosesTenDistinctRunsUsingOnlySnapshotsAndActualClaims() throws Exception {
        JsonNode cases = manifest("failure-replay-cases-10.json").required("cases");
        assertEquals(10, cases.size());
        Set<String> casesSeen = new HashSet<>();
        Set<String> runs = new HashSet<>();
        Set<String> pairs = new HashSet<>();
        Map<String, Integer> counts = new HashMap<>();
        for (JsonNode item : cases) {
            String id = item.required("case_id").asText();
            assertTrue(casesSeen.add(id));
            assertTrue(runs.add(item.required("run_id").asText()));
            assertTrue(pairs.add(item.required("pair_id").asText()));
            Diagnosis result = diagnose(item);
            assertEquals(item.required("expected_failure_stage").asText(), result.stage(), id);
            assertEquals(item.required("expected_category").asText(), result.category(), id);
            assertEquals(item.required("expected_action").asText(), result.action(), id);
            counts.merge(result.category(), 1, Integer::sum);
        }
        assertEquals(Map.of("RECALL_MISS", 2, "WRONG_CITATION", 2, "CLAIM_DRIFT", 2,
                "VERSION_DRIFT", 2, "VALID_ABSTENTION", 2), counts);
    }

    private Diagnosis diagnose(JsonNode item) {
        var frozen = new EvidenceVersion(item.required("input_version").asLong(), item.required("evidence_revision").asLong());
        var current = new EvidenceVersion(item.required("current_input_version").asLong(),
                item.required("current_evidence_revision").asLong());
        var candidates = segments(item.required("retrieved_candidates"));
        Set<String> retrieved = candidates.stream().map(CitedSegment::segmentId).collect(Collectors.toSet());
        var served = strings(item.required("served_segments"));
        var cited = strings(item.required("cited_segments"));
        var required = strings(item.required("required_segment_ids"));
        String answer = item.required("answer").asText();
        var report = audit.auditClaims(List.of(new SentenceClaim(answer, cited)), candidates, frozen, current);
        if (!frozen.equals(current)) {
            var verdict = report.sentences().getFirst();
            return new Diagnosis("version", verdict.reasonCode(), verdict.recommendedAction());
        }
        if (!retrieved.containsAll(required) || !served.containsAll(required)) {
            return new Diagnosis("recall", "RECALL_MISS", "TARGETED_EVIDENCE_SEARCH");
        }
        if (!served.containsAll(cited) || !retrieved.containsAll(cited) || !cited.containsAll(required)) {
            return new Diagnosis("citation", "WRONG_CITATION", "REPLACE_WITH_VERIFIED_QUOTE");
        }
        if (required.isEmpty() && cited.isEmpty() && answer.isBlank()) {
            return new Diagnosis("abstention", "VALID_ABSTENTION", "ABSTAIN_INSUFFICIENT");
        }
        if (report.supportedCount() == report.sentences().size()) return new Diagnosis("verified", "SUPPORTED", "NONE");
        return new Diagnosis("claim", "CLAIM_DRIFT", report.sentences().getFirst().recommendedAction());
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(item -> values.add(item.asText()));
        return values;
    }

    private static List<CitedSegment> segments(JsonNode node) {
        List<CitedSegment> out = new ArrayList<>();
        if (node.isObject()) out.add(segment(node));
        else node.forEach(item -> out.add(segment(item)));
        return out;
    }

    private static CitedSegment segment(JsonNode item) {
        return new CitedSegment(item.required("segment_id").asText(), item.required("source_type").asText(),
                item.required("text").asText(), item.required("start_ms").asLong(), item.required("end_ms").asLong());
    }

    private static JsonNode manifest(String name) throws Exception {
        Path path = Path.of("../../evals/evidence", name);
        if (!Files.isRegularFile(path)) path = Path.of("evals/evidence", name);
        return MAPPER.readTree(path.toFile());
    }
}
