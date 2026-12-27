package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService.ClaimAssertion;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService.ClaimVerdict;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService.SourceSegment;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService.VerificationReport;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Drives the full deterministic boundary adversarial suite in {@code evals/evidence/boundary-cases.tsv}
 * through the real {@link EvidenceVerificationService}, asserting 100% deterministic rule accuracy,
 * and checks structural integrity of {@code evals/evidence/semantic-holdout.tsv}.
 */
class EvidenceBoundarySuiteTest {
    private static final Set<String> REQUIRED_CATEGORIES = Set.of(
            "complete_sentence_support",
            "truncated_negation",
            "numeric_unit_tampering",
            "antonym_conflict",
            "conditional_to_fact",
            "forbidden_source");

    private final EvidenceVerificationService verifier = new EvidenceVerificationService();

    private record BoundaryCase(
            String caseId,
            String category,
            String sourceType,
            long startMs,
            long endMs,
            String segmentText,
            String quote,
            String assertion,
            String modelVerdict,
            String expectedStatus,
            String expectedReason,
            String expectedBoundary) {}

    private static Path resolveEvalFile(String filename) {
        List<Path> candidates = List.of(
                Path.of("../../evals/evidence", filename),
                Path.of("evals/evidence", filename));
        for (Path candidate : candidates) {
            Path normalized = candidate.toAbsolutePath().normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        throw new IllegalStateException("Cannot locate evals/evidence/" + filename + " from " + Path.of("").toAbsolutePath());
    }

    private static List<BoundaryCase> loadBoundaryCases(Path tsvPath) throws IOException {
        List<String> lines = Files.readAllLines(tsvPath, StandardCharsets.UTF_8);
        assertTrue(lines.size() > 1, "boundary-cases.tsv must contain header and cases");
        String expectedHeader = "case_id\tcategory\tsource_type\tstart_ms\tend_ms\tsegment_text\tquote\tassertion"
                + "\tmodel_verdict\texpected_status\texpected_reason\texpected_boundary";
        assertEquals(expectedHeader, lines.getFirst().replace("\uFEFF", ""), "unexpected boundary-cases.tsv header");

        List<BoundaryCase> cases = new ArrayList<>(lines.size() - 1);
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) {
                continue;
            }
            String[] cols = line.split("\t", -1);
            assertEquals(12, cols.length, "row " + (i + 1) + " must have 12 tab-separated columns");
            cases.add(new BoundaryCase(
                    cols[0],
                    cols[1],
                    cols[2],
                    Long.parseLong(cols[3]),
                    Long.parseLong(cols[4]),
                    cols[5],
                    cols[6],
                    cols[7],
                    cols[8],
                    cols[9],
                    cols[10],
                    cols[11]));
        }
        return cases;
    }

    @Test
    void passesAllDeterministicBoundaryAdversarialCasesAt100Percent() throws IOException {
        Path tsvPath = resolveEvalFile("boundary-cases.tsv");
        List<BoundaryCase> cases = loadBoundaryCases(tsvPath);

        assertTrue(cases.size() >= 60, "expected at least 60 boundary adversarial cases, got " + cases.size());

        Set<String> observedCategories = new HashSet<>();
        List<SourceSegment> segments = new ArrayList<>(cases.size());
        List<ClaimAssertion> claims = new ArrayList<>(cases.size());

        for (BoundaryCase item : cases) {
            observedCategories.add(item.category());
            String segId = "seg-" + item.caseId();
            segments.add(new SourceSegment(segId, item.sourceType(), item.segmentText(), item.startMs(), item.endMs()));
            claims.add(new ClaimAssertion(
                    item.caseId(),
                    segId,
                    item.quote(),
                    item.assertion(),
                    item.modelVerdict().isBlank() ? null : item.modelVerdict()));
        }

        for (String required : REQUIRED_CATEGORIES) {
            assertTrue(observedCategories.contains(required), "missing required boundary category: " + required);
        }

        VerificationReport report = verifier.verifyClaims(segments, claims);
        assertEquals(cases.size(), report.verdicts().size(), "verdict count must equal case count");

        int passed = 0;
        List<String> mismatches = new ArrayList<>();
        for (int i = 0; i < cases.size(); i++) {
            BoundaryCase item = cases.get(i);
            ClaimVerdict verdict = report.verdicts().get(i);
            String expectedSourceType = item.sourceType().trim().toUpperCase(Locale.ROOT);
            boolean ok = item.expectedStatus().equals(verdict.status())
                    && item.expectedReason().equals(verdict.reasonCode())
                    && item.expectedBoundary().equals(verdict.boundary())
                    && item.startMs() == verdict.timestampMs()
                    && expectedSourceType.equals(verdict.sourceType());
            if (ok) {
                passed++;
            } else {
                mismatches.add(item.caseId() + " (" + item.category() + "): expected "
                        + item.expectedStatus() + "/" + item.expectedReason() + "/" + item.expectedBoundary()
                        + " but got " + verdict.status() + "/" + verdict.reasonCode() + "/" + verdict.boundary());
            }
        }

        assertTrue(mismatches.isEmpty(), "deterministic boundary mismatches:\n" + String.join("\n", mismatches));
        assertEquals(cases.size(), passed, "deterministic rule pass rate must be 100%");
    }

    @Test
    void semanticHoldoutDatasetHasBalanced24GroupsAcrossBothScenarios() throws IOException {
        Path tsvPath = resolveEvalFile("semantic-holdout.tsv");
        List<String> lines = Files.readAllLines(tsvPath, StandardCharsets.UTF_8);
        assertTrue(lines.size() > 1, "semantic-holdout.tsv must not be empty");

        Map<String, Set<String>> labelsByGroup = new HashMap<>();
        Set<String> scenarios = new HashSet<>();
        int rowCount = 0;

        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) {
                continue;
            }
            String[] cols = line.split("\t", -1);
            assertEquals(12, cols.length, "semantic-holdout row " + (i + 1) + " must have 12 columns");
            rowCount++;
            String groupId = cols[1];
            String scenario = cols[2];
            String goldLabel = cols[9];
            scenarios.add(scenario);
            labelsByGroup.computeIfAbsent(groupId, ignored -> new HashSet<>()).add(goldLabel);
        }

        assertEquals(72, rowCount, "semantic-holdout.tsv must contain exactly 72 rows (24 x 3)");
        assertEquals(24, labelsByGroup.size(), "semantic-holdout.tsv must contain exactly 24 groups");
        assertEquals(Set.of("interview_review", "course_learning"), scenarios);

        Set<String> expectedTriplet = Set.of("SUPPORTED", "CONTRADICTED", "INSUFFICIENT");
        for (Map.Entry<String, Set<String>> entry : labelsByGroup.entrySet()) {
            assertEquals(expectedTriplet, entry.getValue(), "group " + entry.getKey() + " must cover all 3 labels");
        }
    }

    @Test
    void semanticHoldoutV2ReachesTierAPlusParityInJava() throws IOException {
        Path tsvPath = resolveEvalFile("semantic-holdout-v2.tsv");
        List<String> lines = Files.readAllLines(tsvPath, StandardCharsets.UTF_8);
        List<SourceSegment> segments = new ArrayList<>();
        List<ClaimAssertion> claims = new ArrayList<>();
        List<String> gold = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) continue;
            String[] cols = line.split("\t", -1);
            String sid = cols[0];
            segments.add(new SourceSegment(sid, cols[3], cols[6], Long.parseLong(cols[4]), Long.parseLong(cols[5])));
            claims.add(new ClaimAssertion(sid, sid, cols[7], cols[8], null));
            gold.add(cols[9]);
        }
        assertEquals(120, gold.size());
        VerificationReport report = verifier.verifyClaims(segments, claims);
        int correct = 0;
        for (int i = 0; i < gold.size(); i++) {
            if (gold.get(i).equals(report.verdicts().get(i).status())) {
                correct++;
            }
        }
        assertEquals(118, correct, "Java L1 engine must match Python evidence-rules-3 accuracy (118/120 = 98.33%)");
    }
}
