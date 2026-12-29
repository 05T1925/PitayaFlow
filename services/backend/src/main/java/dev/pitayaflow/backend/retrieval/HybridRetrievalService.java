package dev.pitayaflow.backend.retrieval;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Default {@link RetrievalPort} implementation combining lexical video-segment search,
 * optional vector search fused with RRF ({@code 1 / (k + rank)}, default {@code k = 60}),
 * {@link AnalysisModeRouter#computeRepairPlan} vector-index gating, and
 * {@link PersonalMemoryService#recallGuarded} personal memory protection.
 */
@Service
public final class HybridRetrievalService implements RetrievalPort {
    private static final Logger log = LoggerFactory.getLogger(HybridRetrievalService.class);
    private static final int MAX_QUERY_CHARS = 200;
    private static final int DEFAULT_TOP_K = 10;
    private static final int MAX_TOP_K = 50;
    private static final int DEFAULT_MEMORY_MAX_BYTES = 4096;
    private static final double BM25_K1 = 1.2;
    private static final double BM25_B = 0.75;
    private static final Pattern TOKEN_RUN = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final Set<String> STOPWORDS = Set.of(
            "请问", "为什么", "怎么样", "怎么办", "怎么", "怎样", "如何", "什么", "哪些", "哪个",
            "是否", "能否", "有没有", "是不是", "可以", "一下", "的", "了", "吗", "呢", "吧",
            "the", "and", "for", "with", "that", "this", "from", "what", "how", "why", "are", "was");

    @Nullable
    private final JdbcTemplate db;
    private final AnalysisModeRouter analysisModeRouter;
    private final PersonalMemoryService personalMemory;
    @Nullable
    private final LexicalRetriever lexicalRetriever;
    @Nullable
    private final VectorRetriever vectorRetriever;

    @Autowired
    public HybridRetrievalService(
            JdbcTemplate db,
            AnalysisModeRouter analysisModeRouter,
            PersonalMemoryService personalMemory,
            ObjectProvider<VectorRetriever> vectorRetrieverProvider) {
        this(db, analysisModeRouter, personalMemory, null,
                vectorRetrieverProvider == null ? null : vectorRetrieverProvider.getIfAvailable());
    }

    public HybridRetrievalService(
            @Nullable JdbcTemplate db,
            AnalysisModeRouter analysisModeRouter,
            PersonalMemoryService personalMemory,
            @Nullable LexicalRetriever lexicalRetriever,
            @Nullable VectorRetriever vectorRetriever) {
        this.db = db;
        this.analysisModeRouter = analysisModeRouter;
        this.personalMemory = personalMemory;
        this.lexicalRetriever = lexicalRetriever;
        this.vectorRetriever = vectorRetriever;
    }

    @Override
    public HybridSearchResult searchHybrid(HybridSearchRequest request) {
        if (request == null || request.ownerId() <= 0) {
            throw ApiError.unauthorized();
        }
        String videoId = request.videoId() == null ? "" : request.videoId().trim();
        if (videoId.isEmpty() || videoId.length() > 64) {
            throw ApiError.bad("video_id is required");
        }
        if (request.sourceVersion() < 1) {
            throw ApiError.bad("source_version must be >= 1");
        }
        String query = request.query() == null ? "" : request.query().trim();
        if (query.isEmpty() || query.codePointCount(0, query.length()) > MAX_QUERY_CHARS) {
            throw ApiError.bad("query must be 1 to " + MAX_QUERY_CHARS + " characters");
        }
        int topK = request.topK() <= 0 ? DEFAULT_TOP_K : Math.min(request.topK(), MAX_TOP_K);
        int memoryMaxBytes = request.memoryMaxBytes() <= 0 ? DEFAULT_MEMORY_MAX_BYTES : request.memoryMaxBytes();
        if (db != null) {
            requireVisibleVideoVersion(request.ownerId(), videoId, request.sourceVersion());
        }

        boolean vectorIndexAllowed = true;
        String vectorBlockedReason = null;
        if (request.branchCoverage() != null) {
            AnalysisModeRouter.RepairPlan repairPlan = analysisModeRouter.computeRepairPlan(request.branchCoverage());
            vectorIndexAllowed = repairPlan.vectorIndexAllowed();
            vectorBlockedReason = repairPlan.blockedReason();
        }

        List<LexicalCandidate> lexicalHits = executeLexicalSearch(
                request.ownerId(), videoId, request.sourceVersion(), query, topK * 2);

        List<VectorCandidate> vectorHits = List.of();
        String degradedMode;
        String retrievalMode;
        if (vectorRetriever == null || !vectorIndexAllowed) {
            degradedMode = DEGRADED_LEXICAL_ONLY;
            retrievalMode = MODE_LEXICAL_ONLY;
        } else {
            try {
                List<VectorCandidate> fetched = vectorRetriever.search(videoId, request.sourceVersion(), query, topK * 2);
                vectorHits = fetched == null ? List.of() : fetched;
                String reportedMode = vectorRetriever.retrievalMode();
                retrievalMode = (reportedMode == null || reportedMode.isBlank())
                        ? MODE_DENSE_VECTOR_HYBRID
                        : reportedMode;
                degradedMode = MODE_DENSE_VECTOR_HYBRID.equals(retrievalMode)
                        ? DEGRADED_NONE
                        : retrievalMode;
            } catch (RuntimeException providerFailure) {
                log.warn("hybrid_vector_retrieval_degraded video_id={} type={}",
                        videoId, providerFailure.getClass().getSimpleName());
                degradedMode = DEGRADED_LEXICAL_ONLY;
                retrievalMode = MODE_LEXICAL_ONLY;
            }
        }

        List<RankedHit> fused = fuseRrf(lexicalHits, vectorHits, DEFAULT_RRF_K, topK);

        List<PersonalMemoryService.RecalledMemory> guardedMemories = List.of();
        if (request.includePersonalMemory() && personalMemory != null) {
            guardedMemories = recallOwnerMemories(
                    request.ownerId(), query, request.memoryCandidates(), memoryMaxBytes);
        }

        return new HybridSearchResult(
                videoId,
                request.sourceVersion(),
                degradedMode,
                retrievalMode,
                fused,
                guardedMemories,
                vectorIndexAllowed,
                vectorBlockedReason);
    }

    @Override
    public IndexWriteResult indexVideoSegments(
            String videoId,
            long sourceVersion,
            AnalysisModeRouter.BranchCoverage coverage,
            List<IndexDocument> documents) {
        if (videoId == null || videoId.isBlank() || sourceVersion < 1) {
            throw ApiError.bad("valid videoId and sourceVersion are required");
        }
        AnalysisModeRouter.RepairPlan plan = analysisModeRouter.computeRepairPlan(coverage);
        if (!plan.vectorIndexAllowed()) {
            log.info("vector_index_write_blocked video_id={} source_version={} reason={}",
                    videoId.trim(), sourceVersion, plan.blockedReason());
            return new IndexWriteResult(false, plan.blockedReason(), plan.deferredBranches(), 0);
        }
        if (vectorRetriever == null) {
            return new IndexWriteResult(false, "VECTOR_PROVIDER_UNAVAILABLE", List.of("VECTOR"), 0);
        }
        List<IndexDocument> factualDocs = documents == null
                ? List.of()
                : documents.stream()
                        .filter(doc -> doc != null && !isNonFactualSource(doc.sourceType() == null ? "" : doc.sourceType()))
                        .toList();
        vectorRetriever.upsertDocuments(videoId.trim(), sourceVersion, factualDocs);
        return new IndexWriteResult(true, null, List.of(), factualDocs.size());
    }

    @Override
    public AuthoritativeVideoEvidence loadAuthoritativeVideoEvidence(
            long ownerId, String videoId, long sourceVersion) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        String cleanVideoId = videoId == null ? "" : videoId.trim();
        if (cleanVideoId.isEmpty() || cleanVideoId.length() > 64) {
            throw ApiError.bad("video_id is required");
        }
        if (sourceVersion < 1) {
            throw ApiError.bad("source_version must be >= 1");
        }
        if (db == null) {
            return new AuthoritativeVideoEvidence(cleanVideoId, sourceVersion, false, List.of(), List.of(), 0);
        }

        requireVisibleVideoVersion(ownerId, cleanVideoId, sourceVersion);

        List<Map<String, Object>> unitRows = db.queryForList(
                "SELECT modality, unit_key, start_ms, end_ms, status FROM pf_video_unit "
                        + "WHERE video_id=? AND source_version=? ORDER BY modality, unit_key",
                cleanVideoId, sourceVersion);
        List<AuthoritativeUnit> units = new ArrayList<>(unitRows.size());
        boolean narrationCovered = false;
        for (Map<String, Object> row : unitRows) {
            String modality = row.get("modality") == null ? "" : String.valueOf(row.get("modality"));
            String unitKey = row.get("unit_key") == null ? "" : String.valueOf(row.get("unit_key"));
            long startMs = row.get("start_ms") instanceof Number n ? n.longValue() : 0L;
            long endMs = row.get("end_ms") instanceof Number n ? n.longValue() : 0L;
            String status = row.get("status") == null ? "" : String.valueOf(row.get("status"));
            units.add(new AuthoritativeUnit(modality, unitKey, startMs, endMs, status));
            if ("NARRATION".equalsIgnoreCase(modality) && "SUCCEEDED".equalsIgnoreCase(status)) {
                narrationCovered = true;
            }
        }

        List<Map<String, Object>> segmentRows = db.queryForList(
                "SELECT id, start_ms, end_ms, source_type, text_content, unit_key FROM pf_video_segment "
                        + "WHERE video_id=? AND source_version=? AND source_type NOT IN ('INTERACTION','DANMU','COMMENT') "
                        + "AND COALESCE(origin, '') NOT IN ('KEYFRAME','OCR_FAILED','OCR_EMPTY') "
                        + "ORDER BY start_ms, id",
                cleanVideoId, sourceVersion);
        List<EvidenceVerificationService.SourceSegment> segments = new ArrayList<>(segmentRows.size());
        int excludedInteraction = 0;
        for (Map<String, Object> row : segmentRows) {
            String rawType = row.get("source_type") == null ? "" : String.valueOf(row.get("source_type")).trim();
            if (isNonFactualSource(rawType)) {
                excludedInteraction++;
                continue;
            }
            String mappedType = mapAuthoritativeSourceType(rawType);
            String segId = String.valueOf(row.get("id"));
            long startMs = row.get("start_ms") instanceof Number n ? n.longValue() : 0L;
            long endMs = row.get("end_ms") instanceof Number n ? n.longValue() : 0L;
            String text = row.get("text_content") == null ? "" : String.valueOf(row.get("text_content"));
            segments.add(new EvidenceVerificationService.SourceSegment(segId, mappedType, text, startMs, endMs));
            Object unitKeyObj = row.get("unit_key");
            if (unitKeyObj != null) {
                String unitKey = String.valueOf(unitKeyObj).trim();
                if (!unitKey.isEmpty() && !unitKey.equals(segId)) {
                    segments.add(new EvidenceVerificationService.SourceSegment(unitKey, mappedType, text, startMs, endMs));
                }
            }
        }

        return new AuthoritativeVideoEvidence(
                cleanVideoId,
                sourceVersion,
                narrationCovered,
                List.copyOf(units),
                List.copyOf(segments),
                excludedInteraction);
    }

    private void requireVisibleVideoVersion(long ownerId, String videoId, long sourceVersion) {
        List<Map<String, Object>> videos = db.queryForList(
                "SELECT owner_id, source_version, status FROM pf_public_video WHERE id=?",
                videoId);
        if (videos.size() != 1) {
            throw ApiError.missing();
        }
        Map<String, Object> video = videos.getFirst();
        long currentVersion = ((Number) video.get("source_version")).longValue();
        String status = String.valueOf(video.get("status"));
        long videoOwner = ((Number) video.get("owner_id")).longValue();
        boolean visible = "PUBLISHED".equals(status) || (videoOwner == ownerId && !"WITHDRAWN".equals(status));
        if (!visible || currentVersion != sourceVersion) {
            throw ApiError.missing();
        }
    }

    private static boolean isNonFactualSource(String sourceType) {
        String upper = sourceType.toUpperCase(Locale.ROOT);
        return "INTERACTION".equals(upper) || "DANMU".equals(upper) || "COMMENT".equals(upper);
    }

    private static String mapAuthoritativeSourceType(String rawType) {
        String upper = rawType.toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "NARRATION", "ASR" -> "ASR";
            case "VISUAL", "OCR" -> "OCR";
            case "ASR+OCR" -> "ASR+OCR";
            case "MATERIAL" -> "MATERIAL";
            default -> upper;
        };
    }

    /**
     * Pure Reciprocal Rank Fusion ({@code sum(1 / (k + rank))}) over lexical and vector hits.
     * Audience {@code INTERACTION} entries are always excluded from factual video hits.
     */
    public static List<RankedHit> fuseRrf(
            List<LexicalCandidate> lexical,
            List<VectorCandidate> vector,
            int k,
            int topK) {
        int safeK = Math.max(1, k);
        int limit = topK <= 0 ? DEFAULT_TOP_K : Math.min(topK, MAX_TOP_K);
        Map<String, MutableHit> merged = new LinkedHashMap<>();

        if (lexical != null) {
            int seq = 0;
            for (LexicalCandidate candidate : lexical) {
                if (candidate == null || candidate.documentId() == null || candidate.documentId().isBlank()) continue;
                if (isNonFactualSource(candidate.sourceType() == null ? "" : candidate.sourceType())) continue;
                seq++;
                int rank = candidate.rank() > 0 ? candidate.rank() : seq;
                MutableHit acc = merged.computeIfAbsent(candidate.documentId().trim(), id -> new MutableHit(
                        id, candidate.startMs(), candidate.endMs(), candidate.sourceType(), candidate.text()));
                if (acc.lexicalRank == null || rank < acc.lexicalRank) {
                    acc.lexicalRank = rank;
                }
                acc.rrfScore += 1.0 / (safeK + rank);
            }
        }

        if (vector != null) {
            int seq = 0;
            for (VectorCandidate candidate : vector) {
                if (candidate == null || candidate.documentId() == null || candidate.documentId().isBlank()) continue;
                if (isNonFactualSource(candidate.sourceType() == null ? "" : candidate.sourceType())) continue;
                seq++;
                int rank = candidate.rank() > 0 ? candidate.rank() : seq;
                MutableHit acc = merged.computeIfAbsent(candidate.documentId().trim(), id -> new MutableHit(
                        id, candidate.startMs(), candidate.endMs(), candidate.sourceType(), candidate.text()));
                if (acc.vectorRank == null || rank < acc.vectorRank) {
                    acc.vectorRank = rank;
                }
                acc.rrfScore += 1.0 / (safeK + rank);
            }
        }

        List<RankedHit> ranked = new ArrayList<>(merged.size());
        for (MutableHit hit : merged.values()) {
            String matchedBy;
            if (hit.lexicalRank != null && hit.vectorRank != null) {
                matchedBy = "HYBRID";
            } else if (hit.lexicalRank != null) {
                matchedBy = "LEXICAL";
            } else {
                matchedBy = "VECTOR";
            }
            ranked.add(new RankedHit(
                    hit.documentId,
                    hit.startMs,
                    hit.endMs,
                    hit.sourceType,
                    hit.text,
                    round6(hit.rrfScore),
                    hit.lexicalRank,
                    hit.vectorRank,
                    matchedBy));
        }

        ranked.sort(Comparator
                .comparingDouble(RankedHit::rrfScore).reversed()
                .thenComparingInt(h -> h.lexicalRank() == null ? Integer.MAX_VALUE : h.lexicalRank())
                .thenComparingInt(h -> h.vectorRank() == null ? Integer.MAX_VALUE : h.vectorRank())
                .thenComparingLong(RankedHit::startMs)
                .thenComparing(RankedHit::documentId));

        return ranked.size() > limit ? List.copyOf(ranked.subList(0, limit)) : List.copyOf(ranked);
    }

    private List<LexicalCandidate> executeLexicalSearch(
            long ownerId, String videoId, long sourceVersion, String query, int limit) {
        if (lexicalRetriever != null) {
            List<LexicalCandidate> hits = lexicalRetriever.search(videoId, sourceVersion, query, limit);
            return hits == null ? List.of() : hits;
        }
        if (db == null) {
            return List.of();
        }

        List<Map<String, Object>> segments = db.queryForList(
                "SELECT id, start_ms, end_ms, source_type, text_content FROM pf_video_segment "
                        + "WHERE video_id=? AND source_version=? AND source_type NOT IN ('INTERACTION','DANMU','COMMENT') "
                        + "AND COALESCE(origin, '') NOT IN ('KEYFRAME','OCR_FAILED','OCR_EMPTY') "
                        + "ORDER BY start_ms, id",
                videoId, sourceVersion);
        List<String> queryTerms = extractSearchTerms(query);
        if (queryTerms.isEmpty() || segments.isEmpty()) {
            return List.of();
        }
        List<ScoredSegment> scored = scoreBm25(segments, queryTerms);
        int capped = Math.min(limit, scored.size());
        List<LexicalCandidate> results = new ArrayList<>(capped);
        for (int i = 0; i < capped; i++) {
            ScoredSegment seg = scored.get(i);
            results.add(new LexicalCandidate(
                    seg.documentId(), seg.startMs(), seg.endMs(), seg.sourceType(), seg.text(), i + 1, seg.score()));
        }
        return List.copyOf(results);
    }

    /** Okapi BM25 (k1=1.2, b=0.75) over stopword-filtered CJK bigrams + ASCII word tokens. */
    static List<ScoredSegment> scoreBm25(List<Map<String, Object>> segments, List<String> queryTerms) {
        int docCount = segments.size();
        List<Map<String, Integer>> docTfs = new ArrayList<>(docCount);
        int[] docLengths = new int[docCount];
        Map<String, Integer> df = new HashMap<>();
        long totalLen = 0L;

        for (int i = 0; i < docCount; i++) {
            String rawText = segments.get(i).get("text_content") == null ? "" : String.valueOf(segments.get(i).get("text_content"));
            List<String> tokens = extractSearchTerms(rawText);
            Map<String, Integer> tf = new HashMap<>();
            for (String tok : tokens) {
                tf.merge(tok, 1, Integer::sum);
            }
            docTfs.add(tf);
            docLengths[i] = Math.max(1, tokens.size());
            totalLen += docLengths[i];
            for (String distinct : tf.keySet()) {
                df.merge(distinct, 1, Integer::sum);
            }
        }
        double avgdl = Math.max(1.0, (double) totalLen / Math.max(1, docCount));
        Set<String> distinctQuery = new LinkedHashSet<>(queryTerms);
        List<ScoredSegment> scored = new ArrayList<>();

        for (int i = 0; i < docCount; i++) {
            Map<String, Integer> tfMap = docTfs.get(i);
            double score = 0.0;
            for (String term : distinctQuery) {
                Integer tfObj = tfMap.get(term);
                if (tfObj == null) continue;
                int termDf = df.getOrDefault(term, 0);
                double idf = Math.log(1.0 + (docCount - termDf + 0.5) / (termDf + 0.5));
                double tf = tfObj;
                score += idf * (tf * (BM25_K1 + 1.0)) / (tf + BM25_K1 * (1.0 - BM25_B + BM25_B * docLengths[i] / avgdl));
            }
            if (score > 0.0) {
                Map<String, Object> row = segments.get(i);
                String rawText = row.get("text_content") == null ? "" : String.valueOf(row.get("text_content"));
                scored.add(new ScoredSegment(
                        String.valueOf(row.get("id")),
                        ((Number) row.get("start_ms")).longValue(),
                        ((Number) row.get("end_ms")).longValue(),
                        String.valueOf(row.get("source_type")),
                        rawText,
                        round6(score)));
            }
        }
        scored.sort(Comparator
                .comparingDouble(ScoredSegment::score).reversed()
                .thenComparingLong(ScoredSegment::startMs)
                .thenComparing(ScoredSegment::documentId));
        return scored;
    }

    private List<PersonalMemoryService.RecalledMemory> recallOwnerMemories(
            long ownerId, String query, @Nullable List<MemoryCandidate> explicitCandidates, int maxBytes) {
        List<String> ids = new ArrayList<>();
        Map<String, Long> expectedVersions = new LinkedHashMap<>();
        if (explicitCandidates != null && !explicitCandidates.isEmpty()) {
            for (MemoryCandidate candidate : explicitCandidates) {
                if (candidate == null || candidate.memoryId() == null || candidate.memoryId().isBlank()) continue;
                String id = candidate.memoryId().trim();
                ids.add(id);
                expectedVersions.put(id, candidate.expectedVersion());
            }
        } else if (db != null) {
            return personalMemory.recallActiveByQuery(ownerId, query, maxBytes);
        }
        if (ids.isEmpty()) {
            return List.of();
        }
        return personalMemory.recallGuarded(ownerId, ids, expectedVersions, maxBytes);
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text == null ? "" : text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    static List<String> extractSearchTerms(String text) {
        List<String> terms = new ArrayList<>();
        Matcher matcher = TOKEN_RUN.matcher(normalize(text));
        while (matcher.find()) {
            String run = matcher.group();
            if (STOPWORDS.contains(run)) continue;
            boolean ascii = run.chars().allMatch(c -> c <= 127);
            if (ascii) {
                if (run.length() >= 2) terms.add(run);
            } else {
                int[] points = run.codePoints().toArray();
                if (points.length == 1) {
                    terms.add(run);
                } else {
                    for (int i = 0; i + 1 < points.length; i++) {
                        String gram = new String(points, i, 2);
                        if (!STOPWORDS.contains(gram)) terms.add(gram);
                    }
                }
            }
            if (terms.size() >= 128) break;
        }
        return terms;
    }

    private static double round6(double value) {
        return Math.round(value * 1_000_000.0) / 1_000_000.0;
    }

    record ScoredSegment(
            String documentId, long startMs, long endMs, String sourceType, String text, double score) {}

    private static final class MutableHit {
        final String documentId;
        final long startMs;
        final long endMs;
        final String sourceType;
        final String text;
        double rrfScore;
        @Nullable
        Integer lexicalRank;
        @Nullable
        Integer vectorRank;

        MutableHit(String documentId, long startMs, long endMs, String sourceType, String text) {
            this.documentId = documentId;
            this.startMs = startMs;
            this.endMs = endMs;
            this.sourceType = sourceType;
            this.text = text;
        }
    }
}
