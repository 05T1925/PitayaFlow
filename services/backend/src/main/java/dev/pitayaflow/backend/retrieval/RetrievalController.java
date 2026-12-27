package dev.pitayaflow.backend.retrieval;

import com.fasterxml.jackson.annotation.JsonAlias;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import dev.pitayaflow.backend.evidence.HybridEvidenceVerifier;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Authenticated hybrid retrieval endpoint returning clearly domain-separated video evidence hits
 * and version-guarded personal learning memories.
 */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/retrieval")
public final class RetrievalController {
    public record MemoryCandidateInput(
            @JsonAlias({"id", "memory_id"}) String memoryId,
            @JsonAlias({"version", "expected_version"}) long expectedVersion) {}

    public record BranchCoverageInput(
            @JsonAlias("asr_complete") boolean asrComplete,
            @JsonAlias("ocr_complete") boolean ocrComplete,
            @JsonAlias("vector_complete") boolean vectorComplete,
            @JsonAlias("evidence_version") long evidenceVersion) {}

    public record HybridRequest(
            @JsonAlias("video_id") String videoId,
            @JsonAlias("source_version") long sourceVersion,
            String query,
            @JsonAlias("top_k") @Nullable Integer topK,
            @JsonAlias("include_personal_memory") @Nullable Boolean includePersonalMemory,
            @JsonAlias("memory_candidates") @Nullable List<MemoryCandidateInput> memoryCandidates,
            @JsonAlias("memory_max_bytes") @Nullable Integer memoryMaxBytes,
            @JsonAlias("branch_coverage") @Nullable BranchCoverageInput branchCoverage) {}

    public record VerifyAnswerRequest(
            @JsonAlias("video_id") String videoId,
            @JsonAlias("source_version") long sourceVersion,
            List<EvidenceVerificationService.ClaimAssertion> claims,
            @JsonAlias("verifier_mode") String mode) {
        public VerifyAnswerRequest(String videoId, long sourceVersion,
                List<EvidenceVerificationService.ClaimAssertion> claims) {
            this(videoId, sourceVersion, claims, null);
        }
    }

    private final RetrievalPort retrieval;
    private final HybridEvidenceVerifier evidenceVerification;

    public RetrievalController(RetrievalPort retrieval, EvidenceVerificationService evidenceVerification) {
        this(retrieval, new HybridEvidenceVerifier(evidenceVerification));
    }

    @Autowired
    public RetrievalController(RetrievalPort retrieval, HybridEvidenceVerifier evidenceVerification) {
        this.retrieval = retrieval;
        this.evidenceVerification = evidenceVerification;
    }

    public RetrievalController(RetrievalPort retrieval) {
        this(retrieval, new EvidenceVerificationService());
    }

    private static long owner(HttpServletRequest req) {
        Object value = req.getAttribute("pf_user_id");
        if (!(value instanceof Long id)) {
            throw ApiError.unauthorized();
        }
        return id;
    }

    @PostMapping("/hybrid")
    public Map<String, Object> hybrid(@RequestBody HybridRequest input, HttpServletRequest req) {
        long ownerId = owner(req);
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        List<RetrievalPort.MemoryCandidate> memoryCandidates = input.memoryCandidates() == null
                ? List.of()
                : input.memoryCandidates().stream()
                        .filter(item -> item != null && item.memoryId() != null)
                        .map(item -> new RetrievalPort.MemoryCandidate(item.memoryId(), item.expectedVersion()))
                        .toList();

        AnalysisModeRouter.BranchCoverage coverage = input.branchCoverage() == null
                ? null
                : new AnalysisModeRouter.BranchCoverage(
                        input.branchCoverage().asrComplete(),
                        input.branchCoverage().ocrComplete(),
                        input.branchCoverage().vectorComplete(),
                        input.branchCoverage().evidenceVersion());

        RetrievalPort.HybridSearchResult result = retrieval.searchHybrid(new RetrievalPort.HybridSearchRequest(
                ownerId,
                input.videoId(),
                input.sourceVersion(),
                input.query(),
                input.topK() == null ? 10 : input.topK(),
                input.includePersonalMemory() == null || input.includePersonalMemory(),
                memoryCandidates,
                input.memoryMaxBytes() == null ? 4096 : input.memoryMaxBytes(),
                coverage));

        List<Map<String, Object>> videoHits = result.videoHits().stream().map(hit -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("document_id", hit.documentId());
            item.put("start_ms", hit.startMs());
            item.put("end_ms", hit.endMs());
            item.put("source_type", hit.sourceType());
            item.put("text", hit.text());
            item.put("rrf_score", hit.rrfScore());
            item.put("lexical_rank", hit.lexicalRank());
            item.put("vector_rank", hit.vectorRank());
            item.put("matched_by", hit.matchedBy());
            return item;
        }).toList();

        List<Map<String, Object>> guardedMemories = result.guardedMemories().stream().map(
                RetrievalController::memoryView).toList();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("video_id", result.videoId());
        response.put("source_version", result.sourceVersion());
        response.put("degraded_mode", result.degradedMode());
        response.put("retrieval_mode", result.retrievalMode());
        response.put("vector_index_allowed", result.vectorIndexAllowed());
        if (result.vectorBlockedReason() != null) {
            response.put("vector_blocked_reason", result.vectorBlockedReason());
        }
        response.put("video_hits", videoHits);
        response.put("guarded_memories", guardedMemories);
        return response;
    }

    @PostMapping("/verify-answer")
    public Map<String, Object> verifyAnswer(@RequestBody VerifyAnswerRequest input, HttpServletRequest req) {
        long ownerId = owner(req);
        if (input == null || input.claims() == null || input.claims().isEmpty()) {
            throw ApiError.bad("claims list is required");
        }
        RetrievalPort.AuthoritativeVideoEvidence evidence = retrieval.loadAuthoritativeVideoEvidence(
                ownerId, input.videoId(), input.sourceVersion());
        HybridEvidenceVerifier.Result result = evidenceVerification.verify(
                ownerId, evidence.segments(), input.claims(), input.mode());

        List<Map<String, Object>> units = evidence.units().stream().map(unit -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("modality", unit.modality());
            item.put("unit_key", unit.unitKey());
            item.put("start_ms", unit.startMs());
            item.put("end_ms", unit.endMs());
            item.put("status", unit.status());
            return item;
        }).toList();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("video_id", evidence.videoId());
        response.put("source_version", evidence.sourceVersion());
        response.put("rules_version", evidenceVerification.rulesVersion());
        response.put("danmu_excluded", true);
        response.put("excluded_interaction_count", evidence.excludedInteractionCount());
        response.put("narration_covered", evidence.narrationCovered());
        response.put("authoritative_units", units);
        response.putAll(result.response());
        return response;
    }

    private static Map<String, Object> memoryView(PersonalMemoryService.RecalledMemory mem) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", mem.id());
        view.put("category", mem.category());
        view.put("fact_key", mem.factKey());
        view.put("content", mem.content());
        view.put("version", mem.version());
        view.put("source_kind", mem.sourceKind());
        return view;
    }
}
