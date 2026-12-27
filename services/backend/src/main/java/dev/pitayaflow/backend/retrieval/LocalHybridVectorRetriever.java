package dev.pitayaflow.backend.retrieval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * Pluggable hybrid vector retriever and writer backed by {@code pf_video_embedding} (when MySQL is
 * wired) with namespace isolation by {@code (video_id, source_version, unit_id, model_namespace)}.
 *
 * <p>Engineering honesty contract:
 * <ul>
 *   <li>When a {@link DenseEmbeddingProvider} is configured, uses real remote dense vectors and
 *       reports {@link RetrievalPort#MODE_DENSE_VECTOR_HYBRID}.</li>
 *   <li>When no remote embedding provider is configured, falls back to a deterministic local
 *       character N-gram + Chinese bigram TF-IDF projection retriever and explicitly reports
 *       {@link RetrievalPort#MODE_LEXICAL_NGRAM_HYBRID} — never impersonating a dense model.</li>
 *   <li>Audience interaction sources ({@code INTERACTION}, {@code DANMU}, {@code COMMENT}) are
 *       strictly filtered out on write and search.</li>
 * </ul>
 */
@Component
public final class LocalHybridVectorRetriever implements RetrievalPort.VectorRetriever, RetrievalPort.VectorWriter {
    public static final int LOCAL_NGRAM_DIM = 256;
    public static final String LOCAL_NGRAM_NAMESPACE = "local-ngram-tfidf:v1:d" + LOCAL_NGRAM_DIM;

    private static final Logger log = LoggerFactory.getLogger(LocalHybridVectorRetriever.class);
    private static final Set<String> FORBIDDEN_SOURCES = Set.of("INTERACTION", "DANMU", "COMMENT");
    private static final Pattern ASCII_WORD = Pattern.compile("[a-z0-9][a-z0-9_.-]{1,31}");
    private static final Pattern CJK_RUN = Pattern.compile("[\\p{IsHan}]+");

    @Nullable
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final AnalysisModeRouter analysisModeRouter;
    @Nullable
    private final DenseEmbeddingProvider denseProvider;

    private final Map<PartitionKey, Map<String, StoredChunk>> inMemoryStore = new ConcurrentHashMap<>();

    @Autowired
    public LocalHybridVectorRetriever(
            @Nullable JdbcTemplate db,
            ObjectMapper mapper,
            AnalysisModeRouter analysisModeRouter,
            @Nullable DenseEmbeddingProvider denseProvider) {
        this.db = db;
        this.mapper = mapper == null ? new ObjectMapper() : mapper;
        this.analysisModeRouter = analysisModeRouter == null ? new AnalysisModeRouter() : analysisModeRouter;
        this.denseProvider = denseProvider;
    }

    public LocalHybridVectorRetriever(
            AnalysisModeRouter analysisModeRouter,
            @Nullable DenseEmbeddingProvider denseProvider) {
        this(null, new ObjectMapper(), analysisModeRouter, denseProvider);
    }

    public LocalHybridVectorRetriever(
            @Nullable JdbcTemplate db,
            ObjectMapper mapper,
            AnalysisModeRouter analysisModeRouter) {
        this(db, mapper, analysisModeRouter, null);
    }

    public boolean isDenseActive() {
        return denseProvider != null && denseProvider.isConfigured();
    }

    @Override
    public String retrievalMode() {
        return isDenseActive()
                ? RetrievalPort.MODE_DENSE_VECTOR_HYBRID
                : RetrievalPort.MODE_LEXICAL_NGRAM_HYBRID;
    }

    /**
     * Coverage-gated indexing entrypoint: refuses to write any vectors whenever
     * {@link AnalysisModeRouter#computeRepairPlan(AnalysisModeRouter.BranchCoverage)} reports
     * {@code vectorIndexAllowed == false}.
     */
    public RetrievalPort.IndexWriteResult upsertWithCoverageGate(
            String videoId,
            long sourceVersion,
            AnalysisModeRouter.BranchCoverage coverage,
            List<RetrievalPort.IndexDocument> documents) {
        return prepareWithCoverageGate(videoId, sourceVersion, coverage, documents).persist();
    }

    /** Expensive embedding is complete. Call persist under the source lock for asynchronous indexing. */
    @FunctionalInterface
    public interface PreparedIndex {
        RetrievalPort.IndexWriteResult persist();
    }

    public PreparedIndex prepareWithCoverageGate(
            String videoId, long sourceVersion, AnalysisModeRouter.BranchCoverage coverage,
            List<RetrievalPort.IndexDocument> documents) {
        if (videoId == null || videoId.isBlank() || sourceVersion < 1) {
            throw ApiError.bad("valid videoId and sourceVersion are required");
        }
        AnalysisModeRouter.RepairPlan plan = analysisModeRouter.computeRepairPlan(coverage);
        if (!plan.vectorIndexAllowed()) {
            log.info("local_vector_write_blocked video_id={} source_version={} reason={}",
                    videoId.trim(), sourceVersion, plan.blockedReason());
            return () -> new RetrievalPort.IndexWriteResult(false, plan.blockedReason(), plan.deferredBranches(), 0);
        }
        return prepareDocuments(videoId.trim(), sourceVersion, filterFactualDocuments(documents));
    }

    @Override
    public void upsertDocuments(String videoId, long sourceVersion, List<RetrievalPort.IndexDocument> documents) {
        if (videoId == null || videoId.isBlank() || sourceVersion < 1) {
            return;
        }
        prepareDocuments(videoId.trim(), sourceVersion, filterFactualDocuments(documents)).persist();
    }

    private PreparedIndex prepareDocuments(String videoId, long sourceVersion, List<RetrievalPort.IndexDocument> factual) {
        if (factual.isEmpty()) {
            return () -> new RetrievalPort.IndexWriteResult(true, null, List.of(), 0);
        }

        List<float[]> vectors;
        String namespace;
        List<String> texts = factual.stream().map(doc -> safeText(doc.text())).toList();
        if (isDenseActive()) {
            vectors = denseProvider.embedBatch(texts);
            if (vectors.size() != factual.size() || vectors.isEmpty()) {
                throw new DenseEmbeddingProvider.EmbeddingException(
                        "EMBED_COUNT_MISMATCH", "embedding batch count mismatch");
            }
            int dim = vectors.getFirst().length;
            namespace = denseProvider.modelNamespace(dim);
        } else {
            Map<String, Integer> df = buildDocumentFrequency(texts);
            vectors = new ArrayList<>(factual.size());
            for (String text : texts) {
                vectors.add(projectNgramTfIdf(text, df, texts.size()));
            }
            namespace = LOCAL_NGRAM_NAMESPACE;
        }

        List<StoredChunk> chunks = new ArrayList<>(factual.size());
        for (int i = 0; i < factual.size(); i++) {
            RetrievalPort.IndexDocument doc = factual.get(i);
            float[] vector = vectors.get(i);
            String unitId = doc.documentId().trim();
            String text = truncateText(safeText(doc.text()), 600);
            String sourceType = doc.sourceType() == null || doc.sourceType().isBlank()
                    ? "NARRATION"
                    : doc.sourceType().trim().toUpperCase(Locale.ROOT);
            chunks.add(new StoredChunk(unitId, doc.startMs(), doc.endMs(), sourceType, text, namespace, vector));
        }
        return () -> {
            if (db != null) {
                for (StoredChunk chunk : chunks) persistChunk(videoId, sourceVersion, chunk);
            } else {
                var bucket = inMemoryStore.computeIfAbsent(new PartitionKey(videoId, sourceVersion, namespace),
                        ignored -> new ConcurrentHashMap<>());
                for (StoredChunk chunk : chunks) bucket.put(chunk.unitId(), chunk);
            }
            return new RetrievalPort.IndexWriteResult(true, null, List.of(), chunks.size());
        };
    }

    @Override
    public void deleteByVideoVersion(String videoId, long sourceVersion) {
        if (videoId == null || videoId.isBlank() || sourceVersion < 1) {
            return;
        }
        String cleanVideoId = videoId.trim();
        if (db != null) {
            db.update("DELETE FROM pf_video_embedding WHERE video_id=? AND source_version=?",
                    cleanVideoId, sourceVersion);
        } else {
            inMemoryStore.keySet().removeIf(key ->
                    key.videoId().equals(cleanVideoId) && key.sourceVersion() == sourceVersion);
        }
    }

    @Override
    public List<RetrievalPort.VectorCandidate> search(String videoId, long sourceVersion, String query, int limit) {
        if (videoId == null || videoId.isBlank() || sourceVersion < 1 || query == null || query.isBlank()) {
            return List.of();
        }
        String cleanVideoId = videoId.trim();
        int safeLimit = limit <= 0 ? 10 : Math.min(limit, 100);

        float[] queryVector;
        String namespace;
        List<StoredChunk> chunks;
        if (isDenseActive()) {
            queryVector = denseProvider.embed(query.trim());
            namespace = denseProvider.modelNamespace(queryVector.length);
            chunks = loadPartition(cleanVideoId, sourceVersion, namespace);
        } else {
            namespace = LOCAL_NGRAM_NAMESPACE;
            chunks = loadPartition(cleanVideoId, sourceVersion, namespace);
            if (chunks.isEmpty()) {
                return List.of();
            }
            List<String> corpus = chunks.stream().map(StoredChunk::text).toList();
            Map<String, Integer> df = buildDocumentFrequency(corpus);
            queryVector = projectNgramTfIdf(query.trim(), df, corpus.size());
        }

        if (chunks.isEmpty()) {
            return List.of();
        }

        record ScoredChunk(StoredChunk chunk, double similarity) {}
        List<ScoredChunk> scored = new ArrayList<>();
        for (StoredChunk chunk : chunks) {
            if (isForbiddenSource(chunk.sourceType())) {
                continue;
            }
            if (chunk.vector().length != queryVector.length) {
                continue;
            }
            double sim = dotProduct(queryVector, chunk.vector());
            if (sim > 1e-6) {
                scored.add(new ScoredChunk(chunk, round6(sim)));
            }
        }
        scored.sort(Comparator
                .comparingDouble(ScoredChunk::similarity).reversed()
                .thenComparingLong(sc -> sc.chunk().startMs())
                .thenComparing(sc -> sc.chunk().unitId()));

        int capped = Math.min(safeLimit, scored.size());
        List<RetrievalPort.VectorCandidate> hits = new ArrayList<>(capped);
        for (int i = 0; i < capped; i++) {
            ScoredChunk entry = scored.get(i);
            StoredChunk c = entry.chunk();
            hits.add(new RetrievalPort.VectorCandidate(
                    c.unitId(), c.startMs(), c.endMs(), c.sourceType(), c.text(), i + 1, entry.similarity()));
        }
        return List.copyOf(hits);
    }

    /** Returns indexed namespaces for a video version (MySQL when db is wired, inMemoryStore only in DB-less test mode). */
    public Set<String> indexedNamespaces(String videoId, long sourceVersion) {
        if (db != null) {
            List<String> rows = db.queryForList(
                    "SELECT DISTINCT model_namespace FROM pf_video_embedding WHERE video_id=? AND source_version=?",
                    String.class, videoId, sourceVersion);
            return Set.copyOf(rows);
        }
        Set<String> result = new HashSet<>();
        for (PartitionKey key : inMemoryStore.keySet()) {
            if (key.videoId().equals(videoId) && key.sourceVersion() == sourceVersion) {
                result.add(key.modelNamespace());
            }
        }
        return Set.copyOf(result);
    }

    private void persistChunk(String videoId, long sourceVersion, StoredChunk chunk) {
        String vectorJson;
        try {
            vectorJson = mapper.writeValueAsString(chunk.vector());
        } catch (Exception ex) {
            throw new IllegalStateException("failed to serialize embedding vector", ex);
        }
        db.update(
                "INSERT INTO pf_video_embedding("
                        + "video_id, source_version, unit_id, model_namespace, start_ms, end_ms, "
                        + "source_type, text_content, dimensions, vector_json) "
                        + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE "
                        + "start_ms=VALUES(start_ms), end_ms=VALUES(end_ms), "
                        + "source_type=VALUES(source_type), text_content=VALUES(text_content), "
                        + "dimensions=VALUES(dimensions), vector_json=VALUES(vector_json), "
                        + "updated_at=CURRENT_TIMESTAMP(3)",
                videoId,
                sourceVersion,
                chunk.unitId(),
                chunk.modelNamespace(),
                chunk.startMs(),
                chunk.endMs(),
                chunk.sourceType(),
                chunk.text(),
                chunk.vector().length,
                vectorJson);
    }

    private List<StoredChunk> loadPartition(String videoId, long sourceVersion, String namespace) {
        if (db != null) {
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT unit_id, start_ms, end_ms, source_type, text_content, vector_json "
                            + "FROM pf_video_embedding "
                            + "WHERE video_id=? AND source_version=? AND model_namespace=? "
                            + "ORDER BY start_ms ASC, unit_id ASC",
                    videoId, sourceVersion, namespace);
            if (rows.isEmpty()) {
                return List.of();
            }
            List<StoredChunk> loaded = new ArrayList<>(rows.size());
            for (Map<String, Object> row : rows) {
                float[] vec = parseVector(row.get("vector_json"));
                if (vec.length == 0) {
                    continue;
                }
                loaded.add(new StoredChunk(
                        String.valueOf(row.get("unit_id")),
                        ((Number) row.get("start_ms")).longValue(),
                        ((Number) row.get("end_ms")).longValue(),
                        String.valueOf(row.get("source_type")),
                        row.get("text_content") == null ? "" : String.valueOf(row.get("text_content")),
                        namespace,
                        vec));
            }
            return loaded;
        }
        Map<String, StoredChunk> bucket = inMemoryStore.get(new PartitionKey(videoId, sourceVersion, namespace));
        if (bucket == null || bucket.isEmpty()) {
            return List.of();
        }
        return List.copyOf(bucket.values());
    }

    private float[] parseVector(@Nullable Object rawJson) {
        if (rawJson == null) return new float[0];
        String text = String.valueOf(rawJson);
        if (text.isBlank()) return new float[0];
        try {
            JsonNode arr = mapper.readTree(text);
            if (!arr.isArray() || arr.isEmpty()) return new float[0];
            float[] values = new float[arr.size()];
            for (int i = 0; i < arr.size(); i++) {
                values[i] = (float) arr.get(i).asDouble(0.0);
            }
            return values;
        } catch (Exception ex) {
            log.warn("embedding_vector_parse_skipped type={}", ex.getClass().getSimpleName());
            return new float[0];
        }
    }

    private static List<RetrievalPort.IndexDocument> filterFactualDocuments(
            @Nullable List<RetrievalPort.IndexDocument> documents) {
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        List<RetrievalPort.IndexDocument> filtered = new ArrayList<>(documents.size());
        for (RetrievalPort.IndexDocument doc : documents) {
            if (doc == null || doc.documentId() == null || doc.documentId().isBlank()) continue;
            if (isForbiddenSource(doc.sourceType())) continue;
            filtered.add(doc);
        }
        return List.copyOf(filtered);
    }

    private static boolean isForbiddenSource(@Nullable String sourceType) {
        if (sourceType == null) return false;
        return FORBIDDEN_SOURCES.contains(sourceType.trim().toUpperCase(Locale.ROOT));
    }

    /**
     * Deterministic signed feature-hashing TF-IDF projection over character N-grams, Chinese
     * bigrams, and ASCII technical tokens. Strictly local and transparently labeled.
     */
    static float[] projectNgramTfIdf(String rawText, Map<String, Integer> corpusDf, int docCount) {
        Map<String, Integer> tf = extractFeatures(rawText);
        float[] vec = new float[LOCAL_NGRAM_DIM];
        if (tf.isEmpty()) {
            return vec;
        }
        int safeDocCount = Math.max(1, docCount);
        for (Map.Entry<String, Integer> entry : tf.entrySet()) {
            String feature = entry.getKey();
            int count = entry.getValue();
            int df = corpusDf.getOrDefault(feature, 0);
            double idf = 1.0 + Math.log((safeDocCount + 1.0) / (df + 1.0));
            double typeBoost = feature.startsWith("w:") ? 1.5 : (feature.startsWith("c2:") ? 1.2 : 0.85);
            double weight = (1.0 + Math.log(count)) * idf * typeBoost;

            long h1 = fnv1a64(feature);
            long h2 = fnv1a64(feature + "#sign");
            int bucket = Math.floorMod((int) (h1 ^ (h1 >>> 32)), LOCAL_NGRAM_DIM);
            float sign = (h2 & 1L) == 0L ? 1.0f : -1.0f;
            vec[bucket] += (float) (sign * weight);
        }
        l2Normalize(vec);
        return vec;
    }

    private static Map<String, Integer> buildDocumentFrequency(List<String> docs) {
        Map<String, Integer> df = new HashMap<>();
        for (String doc : docs) {
            Set<String> seen = extractFeatures(doc).keySet();
            for (String feat : seen) {
                df.merge(feat, 1, Integer::sum);
            }
        }
        return df;
    }

    private static Map<String, Integer> extractFeatures(String rawText) {
        String norm = Normalizer.normalize(rawText == null ? "" : rawText, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT);
        Map<String, Integer> counts = new LinkedHashMap<>();

        Matcher wordMatcher = ASCII_WORD.matcher(norm);
        while (wordMatcher.find()) {
            String word = wordMatcher.group();
            counts.merge("w:" + word, 1, Integer::sum);
            if (word.length() >= 3) {
                for (int i = 0; i + 3 <= word.length(); i++) {
                    counts.merge("a3:" + word.substring(i, i + 3), 1, Integer::sum);
                }
            }
        }

        Matcher cjkMatcher = CJK_RUN.matcher(norm);
        while (cjkMatcher.find()) {
            String run = cjkMatcher.group();
            int[] cp = run.codePoints().toArray();
            if (cp.length == 1) {
                counts.merge("c1:" + new String(cp, 0, 1), 1, Integer::sum);
            }
            for (int i = 0; i + 2 <= cp.length; i++) {
                counts.merge("c2:" + new String(cp, i, 2), 1, Integer::sum);
            }
            for (int i = 0; i + 3 <= cp.length; i++) {
                counts.merge("c3:" + new String(cp, i, 3), 1, Integer::sum);
            }
        }
        return counts;
    }

    private static long fnv1a64(String text) {
        long hash = 0xcbf29ce484222325L;
        for (int i = 0; i < text.length(); i++) {
            hash ^= text.charAt(i);
            hash *= 0x100000001b3L;
        }
        return hash;
    }

    private static void l2Normalize(float[] vec) {
        double sumSq = 0.0;
        for (float v : vec) {
            sumSq += (double) v * v;
        }
        if (sumSq <= 0.0) return;
        float inv = (float) (1.0 / Math.sqrt(sumSq));
        for (int i = 0; i < vec.length; i++) {
            vec[i] *= inv;
        }
    }

    private static double dotProduct(float[] a, float[] b) {
        double sum = 0.0;
        int len = Math.min(a.length, b.length);
        for (int i = 0; i < len; i++) {
            sum += (double) a[i] * b[i];
        }
        return sum;
    }

    private static double round6(double value) {
        return Math.round(value * 1_000_000.0) / 1_000_000.0;
    }

    private static String safeText(@Nullable String text) {
        return text == null ? "" : text.strip();
    }

    private static String truncateText(String text, int maxChars) {
        return text.length() <= maxChars ? text : text.substring(0, maxChars);
    }

    private record PartitionKey(String videoId, long sourceVersion, String modelNamespace) {}

    private record StoredChunk(
            String unitId,
            long startMs,
            long endMs,
            String sourceType,
            String text,
            String modelNamespace,
            float[] vector) {}
}
