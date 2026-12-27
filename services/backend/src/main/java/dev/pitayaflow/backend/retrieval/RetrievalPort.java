package dev.pitayaflow.backend.retrieval;

import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import java.util.List;
import org.springframework.lang.Nullable;

/**
 * Pluggable hybrid retrieval port fusing lexical video-evidence hits with optional vector
 * retrieval via Reciprocal Rank Fusion (RRF), enforced evidence-coverage indexing gates, and
 * version-guarded personal memory recall.
 */
public interface RetrievalPort {
    int DEFAULT_RRF_K = 60;
    String DEGRADED_NONE = "NONE";
    String DEGRADED_LEXICAL_ONLY = "LEXICAL_ONLY";
    String DEGRADED_LEXICAL_NGRAM_HYBRID = "LEXICAL_NGRAM_HYBRID";

    String MODE_DENSE_VECTOR_HYBRID = "DENSE_VECTOR_HYBRID";
    String MODE_LEXICAL_NGRAM_HYBRID = "LEXICAL_NGRAM_HYBRID";
    String MODE_LEXICAL_ONLY = "LEXICAL_ONLY";

    record LexicalCandidate(
            String documentId,
            long startMs,
            long endMs,
            String sourceType,
            String text,
            int rank,
            double lexicalScore) {}

    record VectorCandidate(
            String documentId,
            long startMs,
            long endMs,
            String sourceType,
            String text,
            int rank,
            double similarity) {}

    record RankedHit(
            String documentId,
            long startMs,
            long endMs,
            String sourceType,
            String text,
            double rrfScore,
            @Nullable Integer lexicalRank,
            @Nullable Integer vectorRank,
            String matchedBy) {}

    record MemoryCandidate(String memoryId, long expectedVersion) {}

    record IndexDocument(
            String documentId,
            String videoId,
            long sourceVersion,
            long startMs,
            long endMs,
            String sourceType,
            String text) {}

    record IndexWriteResult(
            boolean indexed,
            @Nullable String blockedReason,
            List<String> deferredBranches,
            int documentCount) {}

    record HybridSearchRequest(
            long ownerId,
            String videoId,
            long sourceVersion,
            String query,
            int topK,
            boolean includePersonalMemory,
            List<MemoryCandidate> memoryCandidates,
            int memoryMaxBytes,
            @Nullable AnalysisModeRouter.BranchCoverage branchCoverage) {}

    record HybridSearchResult(
            String videoId,
            long sourceVersion,
            String degradedMode,
            String retrievalMode,
            List<RankedHit> videoHits,
            List<PersonalMemoryService.RecalledMemory> guardedMemories,
            boolean vectorIndexAllowed,
            @Nullable String vectorBlockedReason) {
        public HybridSearchResult(
                String videoId,
                long sourceVersion,
                String degradedMode,
                List<RankedHit> videoHits,
                List<PersonalMemoryService.RecalledMemory> guardedMemories,
                boolean vectorIndexAllowed,
                @Nullable String vectorBlockedReason) {
            this(videoId, sourceVersion, degradedMode,
                    DEGRADED_NONE.equals(degradedMode) ? MODE_DENSE_VECTOR_HYBRID : degradedMode,
                    videoHits, guardedMemories, vectorIndexAllowed, vectorBlockedReason);
        }
    }

    record AuthoritativeUnit(
            String modality,
            String unitKey,
            long startMs,
            long endMs,
            String status) {}

    record AuthoritativeVideoEvidence(
            String videoId,
            long sourceVersion,
            boolean narrationCovered,
            List<AuthoritativeUnit> units,
            List<EvidenceVerificationService.SourceSegment> segments,
            int excludedInteractionCount) {}

    @FunctionalInterface
    interface LexicalRetriever {
        List<LexicalCandidate> search(String videoId, long sourceVersion, String query, int limit);
    }

    interface VectorWriter {
        void upsertDocuments(String videoId, long sourceVersion, List<IndexDocument> documents);

        default void deleteByVideoVersion(String videoId, long sourceVersion) {}
    }

    interface VectorRetriever {
        List<VectorCandidate> search(String videoId, long sourceVersion, String query, int limit);

        default void upsertDocuments(String videoId, long sourceVersion, List<IndexDocument> documents) {}

        /** Transparent retrieval mode reported by this retriever (never impersonates dense vectors). */
        default String retrievalMode() {
            return MODE_DENSE_VECTOR_HYBRID;
        }
    }

    HybridSearchResult searchHybrid(HybridSearchRequest request);

    IndexWriteResult indexVideoSegments(
            String videoId,
            long sourceVersion,
            AnalysisModeRouter.BranchCoverage coverage,
            List<IndexDocument> documents);

    default AuthoritativeVideoEvidence loadAuthoritativeVideoEvidence(
            long ownerId, String videoId, long sourceVersion) {
        return new AuthoritativeVideoEvidence(videoId, sourceVersion, false, List.of(), List.of(), 0);
    }
}
