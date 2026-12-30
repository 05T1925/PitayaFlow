package dev.pitayaflow.backend.retrieval;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.VideoSegmentOrigin;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import dev.pitayaflow.backend.resilience.QueueAdmissionService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Read-only video index-gap diagnosis and idempotent Outbox/Worker repair service.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>{@link #diagnose} is strictly read-only and never triggers remote embedding calls.</li>
 *   <li>Only quotable factual segments ({@link VideoSegmentOrigin#canQuote}) are indexed;
 *       audience interaction/danmu/non-quotable units are never written.</li>
 *   <li>Repair computes missing-segment vectors outside database locks, then re-verifies
 *       {@code status}, {@code source_version}, and {@code evidence_revision} under
 *       {@code SELECT ... FOR SHARE} in a short transaction, guaranteeing zero stale writes.</li>
 * </ul>
 */
@Service
public final class VideoIndexRepairService {
    public static final String OPERATION = "VIDEO_INDEX";
    public static final String SUBJECT_KIND = "PUBLIC_VIDEO";
    public static final String ADMISSION_LANE = "VIDEO_ANALYZE";

    public static final String GAP_VIDEO_WITHDRAWN = "VIDEO_WITHDRAWN";
    public static final String GAP_NON_QUOTABLE_ONLY = "NON_QUOTABLE_ONLY";
    public static final String GAP_NOT_INDEXED = "NOT_INDEXED_AFTER_IMPORT_OR_EDIT";
    public static final String GAP_ORPHAN_EMBEDDINGS = "ORPHAN_EMBEDDINGS_PRESENT";
    public static final String GAP_STALE_VERSION = "STALE_VERSION_EMBEDDINGS_PRESENT";
    public static final String GAP_NAMESPACE_MISMATCH = "NAMESPACE_MISMATCH";
    public static final String GAP_HEALTHY = "HEALTHY";

    private static final Logger log = LoggerFactory.getLogger(VideoIndexRepairService.class);
    private static final int MAX_EMBED_BATCH_SIZE = 32;
    private static final int MAX_TEXT_CHARS = 600;
    private static final long EMBED_BUDGET_UNITS = 1_000_000L;
    private static final Pattern IDEMPOTENCY_PATTERN = Pattern.compile("[A-Za-z0-9_:-]{8,100}");
    private static final Pattern DERIVED_EVIDENCE_REV = Pattern.compile(":v\\d+:e(\\d+):[0-9a-f]{12}$");
    private static final Pattern ASCII_WORD = Pattern.compile("[a-z0-9][a-z0-9_.-]{1,31}");
    private static final Pattern CJK_RUN = Pattern.compile("[\\p{IsHan}]+");

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final LocalHybridVectorRetriever vectorRetriever;
    private final ObjectMapper mapper;
    @Nullable
    private final DenseEmbeddingProvider denseProvider;
    @Nullable
    private final QueueAdmissionService queueAdmission;
    @Nullable
    private final DurableCallLedgerService ledger;
    @Nullable
    private volatile Consumer<String> policyRecorder;
    @Nullable
    private volatile Runnable beforeCommitHook;

    @Autowired
    public VideoIndexRepairService(
            JdbcTemplate db,
            TransactionTemplate tx,
            LocalHybridVectorRetriever vectorRetriever,
            ObjectMapper mapper,
            @Nullable DenseEmbeddingProvider denseProvider,
            @Nullable QueueAdmissionService queueAdmission,
            @Nullable DurableCallLedgerService ledger) {
        this.db = db;
        this.tx = tx;
        this.vectorRetriever = vectorRetriever;
        this.mapper = mapper == null ? new ObjectMapper() : mapper;
        this.denseProvider = denseProvider;
        this.queueAdmission = queueAdmission;
        this.ledger = ledger;
    }

    public VideoIndexRepairService(
            JdbcTemplate db,
            TransactionTemplate tx,
            LocalHybridVectorRetriever vectorRetriever,
            ObjectMapper mapper) {
        this(db, tx, vectorRetriever, mapper, null, null, null);
    }

    public void bindPolicyRecorder(@Nullable Consumer<String> recorder) {
        this.policyRecorder = recorder;
    }

    /** Test seam executed after lock-free vector computation and immediately before commit transaction. */
    void setBeforeCommitHook(@Nullable Runnable hook) {
        this.beforeCommitHook = hook;
    }

    public boolean isAdminUser(long callerId) {
        if (callerId <= 0) {
            return false;
        }
        List<String> roles = db.queryForList("SELECT role FROM pf_user WHERE id=?", String.class, callerId);
        return roles.size() == 1 && "ADMIN".equalsIgnoreCase(roles.getFirst());
    }

    /**
     * Strictly read-only diagnosis of index gaps for the video's current {@code source_version}.
     * Never performs remote embedding calls or database mutations.
     */
    public Map<String, Object> diagnose(long callerId, boolean isAdmin, String videoId) {
        DiagnosisSnapshot snapshot = inspectSnapshot(callerId, isAdmin, videoId);
        return snapshot.toView();
    }

    /**
     * Enqueues a deduplicated asynchronous {@code VIDEO_INDEX} repair job through {@code pf_job},
     * {@code pf_outbox}, and existing queue admission lane {@code VIDEO_ANALYZE}.
     */
    public Map<String, Object> enqueueRepairJob(
            long callerId,
            boolean isAdmin,
            String videoId,
            @Nullable String idempotencyKey) {
        if (callerId <= 0) {
            throw ApiError.unauthorized();
        }
        String cleanKey = idempotencyKey == null ? "" : idempotencyKey.trim();
        if (!cleanKey.isEmpty() && !IDEMPOTENCY_PATTERN.matcher(cleanKey).matches()) {
            throw ApiError.bad("invalid idempotency key");
        }
        DiagnosisSnapshot snapshot = inspectSnapshot(callerId, isAdmin, videoId);
        if ("WITHDRAWN".equalsIgnoreCase(snapshot.videoStatus())) {
            Map<String, Object> skipped = new LinkedHashMap<>();
            skipped.put("mode", "ASYNC");
            skipped.put("status", "SKIPPED_WITHDRAWN");
            skipped.put("video_id", snapshot.videoId());
            skipped.put("source_version", snapshot.sourceVersion());
            skipped.put("evidence_revision", snapshot.evidenceRevision());
            skipped.put("queued", false);
            skipped.put("active_namespace", snapshot.activeNamespace());
            return skipped;
        }
        if (!snapshot.needsRepair()) {
            Map<String, Object> noop = new LinkedHashMap<>();
            noop.put("mode", "ASYNC");
            noop.put("status", "NOOP");
            noop.put("video_id", snapshot.videoId());
            noop.put("source_version", snapshot.sourceVersion());
            noop.put("evidence_revision", snapshot.evidenceRevision());
            noop.put("queued", false);
            noop.put("active_namespace", snapshot.activeNamespace());
            return noop;
        }
        try {
            return tx.execute(status -> enqueueLocked(callerId, isAdmin, snapshot, cleanKey));
        } catch (DuplicateKeyException race) {
            throw ApiError.conflict("concurrent idempotency request");
        }
    }

    private Map<String, Object> enqueueLocked(
            long callerId,
            boolean isAdmin,
            DiagnosisSnapshot initial,
            String requestedKey) {
        if (queueAdmission != null) {
            queueAdmission.lockLane(ADMISSION_LANE);
        }
        List<Map<String, Object>> vrows = db.queryForList(
                "SELECT owner_id, status, source_version, evidence_revision FROM pf_public_video WHERE id=? FOR SHARE",
                initial.videoId());
        if (vrows.size() != 1) {
            throw ApiError.missing();
        }
        Map<String, Object> video = vrows.getFirst();
        long ownerId = ((Number) video.get("owner_id")).longValue();
        if (!isAdmin && ownerId != callerId) {
            throw ApiError.missing();
        }
        String videoStatus = String.valueOf(video.get("status"));
        long currentVersion = ((Number) video.get("source_version")).longValue();
        long currentEvidenceRev = ((Number) video.getOrDefault("evidence_revision", 1L)).longValue();
        if ("WITHDRAWN".equalsIgnoreCase(videoStatus)) {
            Map<String, Object> skipped = new LinkedHashMap<>();
            skipped.put("mode", "ASYNC");
            skipped.put("status", "SKIPPED_WITHDRAWN");
            skipped.put("video_id", initial.videoId());
            skipped.put("source_version", currentVersion);
            skipped.put("evidence_revision", currentEvidenceRev);
            skipped.put("queued", false);
            skipped.put("active_namespace", initial.activeNamespace());
            return skipped;
        }
        String effectiveKey = requestedKey.isEmpty()
                ? deriveIdempotencyKey(initial.videoId(), currentVersion, currentEvidenceRev, initial.activeNamespace())
                : requestedKey;
        String requestDigest = sha256(
                initial.videoId() + "|v" + currentVersion + "|e" + currentEvidenceRev + "|" + initial.activeNamespace());

        List<Map<String, Object>> prior = db.queryForList(
                "SELECT id, request_digest, status FROM pf_job "
                        + "WHERE owner_id=? AND operation=? AND media_id=? AND media_version=? "
                        + "AND idempotency_key=? AND subject_kind=?",
                callerId, OPERATION, initial.videoId(), currentVersion, effectiveKey, SUBJECT_KIND);
        if (!prior.isEmpty()) {
            Map<String, Object> existing = prior.getFirst();
            if (!requestDigest.equals(existing.get("request_digest"))) {
                throw ApiError.conflict("idempotency key changed input");
            }
            if (queueAdmission != null) {
                queueAdmission.admitOrReplay(callerId, ADMISSION_LANE, true, true);
            }
            return queuedResponse(
                    String.valueOf(existing.get("id")),
                    String.valueOf(existing.get("status")),
                    initial.videoId(),
                    currentVersion,
                    currentEvidenceRev,
                    effectiveKey,
                    initial.activeNamespace(),
                    true);
        }

        List<Map<String, Object>> active = db.queryForList(
                "SELECT id, status, idempotency_key FROM pf_job "
                        + "WHERE operation=? AND subject_kind=? AND media_id=? AND media_version=? "
                        + "AND request_digest=? AND status IN ('QUEUED','RUNNING') "
                        + "ORDER BY created_at ASC, id ASC LIMIT 1",
                OPERATION, SUBJECT_KIND, initial.videoId(), currentVersion, requestDigest);
        if (!active.isEmpty()) {
            Map<String, Object> running = active.getFirst();
            if (queueAdmission != null) {
                queueAdmission.admitOrReplay(callerId, ADMISSION_LANE, true, true);
            }
            return queuedResponse(
                    String.valueOf(running.get("id")),
                    String.valueOf(running.get("status")),
                    initial.videoId(),
                    currentVersion,
                    currentEvidenceRev,
                    String.valueOf(running.get("idempotency_key")),
                    initial.activeNamespace(),
                    true);
        }

        if (queueAdmission != null) {
            queueAdmission.admitOrReplay(callerId, ADMISSION_LANE, false, true);
        }

        String jobId = UUID.randomUUID().toString();
        db.update(
                "INSERT INTO pf_job("
                        + "id, owner_id, media_id, media_version, operation, idempotency_key, "
                        + "request_digest, status, deadline_at, subject_kind) "
                        + "VALUES(?, ?, ?, ?, ?, ?, ?, 'QUEUED', DATE_ADD(NOW(3), INTERVAL 300 SECOND), ?)",
                jobId, callerId, initial.videoId(), currentVersion, OPERATION,
                effectiveKey, requestDigest, SUBJECT_KIND);
        Consumer<String> recorder = this.policyRecorder;
        if (recorder != null) {
            recorder.accept(jobId);
        }
        db.update("INSERT INTO pf_outbox(job_id) VALUES(?)", jobId);
        return queuedResponse(
                jobId, "QUEUED", initial.videoId(), currentVersion, currentEvidenceRev,
                effectiveKey, initial.activeNamespace(), false);
    }

    /** Synchronously repairs index gaps for the video's current version and evidence revision. */
    public Map<String, Object> repairNow(long callerId, boolean isAdmin, String videoId) {
        DiagnosisSnapshot snapshot = inspectSnapshot(callerId, isAdmin, videoId);
        if ("WITHDRAWN".equalsIgnoreCase(snapshot.videoStatus())) {
            Map<String, Object> skipped = new LinkedHashMap<>();
            skipped.put("mode", "SYNC");
            skipped.put("status", "SKIPPED_WITHDRAWN");
            skipped.put("video_id", snapshot.videoId());
            skipped.put("source_version", snapshot.sourceVersion());
            skipped.put("evidence_revision", snapshot.evidenceRevision());
            skipped.put("repaired_segments", 0);
            skipped.put("removed_orphans", 0);
            skipped.put("removed_stale_versions", 0);
            skipped.put("external_calls", 0);
            skipped.put("active_namespace", snapshot.activeNamespace());
            return skipped;
        }
        return executeRepairInternal(
                null,
                callerId,
                snapshot.videoId(),
                snapshot.sourceVersion(),
                snapshot.evidenceRevision(),
                "SYNC",
                null,
                null);
    }

    /**
     * Executes idempotent diff-based index repair for a leased worker job.
     * Computes missing vectors lock-free, then re-verifies video version, evidence revision,
     * status, and lease inside a short {@code FOR SHARE} transaction.
     */
    public Map<String, Object> executeRepairJob(
            String jobId,
            String videoId,
            long expectedSourceVersion,
            long expectedEvidenceRevision,
            @Nullable Runnable heartbeat) {
        return executeRepairJob(jobId, videoId, expectedSourceVersion, expectedEvidenceRevision, 0L, heartbeat, null);
    }

    public Map<String, Object> executeRepairJob(
            String jobId,
            String videoId,
            long expectedSourceVersion,
            long expectedEvidenceRevision,
            long callerId,
            @Nullable Runnable heartbeat,
            @Nullable BooleanSupplier leaseChecker) {
        String cleanVideoId = validateVideoId(videoId);
        return executeRepairInternal(
                jobId,
                callerId,
                cleanVideoId,
                expectedSourceVersion,
                expectedEvidenceRevision,
                "ASYNC",
                heartbeat,
                leaseChecker);
    }

    /** Extracts the evidence revision encoded in a deterministic repair idempotency key when present. */
    public long extractExpectedEvidenceRevision(@Nullable String idempotencyKey, long fallbackEvidenceRevision) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return fallbackEvidenceRevision;
        }
        Matcher matcher = DERIVED_EVIDENCE_REV.matcher(idempotencyKey.trim());
        if (matcher.find()) {
            try {
                long parsed = Long.parseLong(matcher.group(1));
                if (parsed >= 1L) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                return fallbackEvidenceRevision;
            }
        }
        return fallbackEvidenceRevision;
    }

    private Map<String, Object> executeRepairInternal(
            @Nullable String jobId,
            long callerId,
            String cleanVideoId,
            long expectedSourceVersion,
            long expectedEvidenceRevision,
            String mode,
            @Nullable Runnable heartbeat,
            @Nullable BooleanSupplier leaseChecker) {
        // Step 1: Lock-free snapshot load & diff computation.
        List<Map<String, Object>> vrows = db.queryForList(
                "SELECT owner_id, status, source_version, evidence_revision FROM pf_public_video WHERE id=?",
                cleanVideoId);
        String defaultNamespace = isDenseActive() ? denseBasePrefix() + ":d*" : LocalHybridVectorRetriever.LOCAL_NGRAM_NAMESPACE;
        if (vrows.size() != 1) {
            return staleAborted(mode, cleanVideoId, expectedSourceVersion, expectedEvidenceRevision, defaultNamespace, 0);
        }
        Map<String, Object> video = vrows.getFirst();
        long videoOwnerId = ((Number) video.get("owner_id")).longValue();
        long effectiveOwnerId = callerId > 0 ? callerId : videoOwnerId;
        String videoStatus = String.valueOf(video.get("status"));
        long curVersion = ((Number) video.get("source_version")).longValue();
        long curEvidenceRev = ((Number) video.getOrDefault("evidence_revision", 1L)).longValue();
        if ("WITHDRAWN".equalsIgnoreCase(videoStatus)
                || curVersion != expectedSourceVersion
                || curEvidenceRev != expectedEvidenceRevision) {
            return staleAborted(mode, cleanVideoId, expectedSourceVersion, expectedEvidenceRevision, defaultNamespace, 0);
        }

        IndexDiff diff = computeDiff(cleanVideoId, expectedSourceVersion);
        if (diff.missingSegments().isEmpty()
                && diff.orphanUnitIds().isEmpty()
                && diff.staleVersionCount() == 0
                && !diff.namespaceMismatch()) {
            Map<String, Object> noop = new LinkedHashMap<>();
            noop.put("mode", mode);
            noop.put("status", "NOOP");
            noop.put("video_id", cleanVideoId);
            noop.put("source_version", expectedSourceVersion);
            noop.put("evidence_revision", expectedEvidenceRevision);
            noop.put("repaired_segments", 0);
            noop.put("removed_orphans", 0);
            noop.put("removed_stale_versions", 0);
            noop.put("external_calls", 0);
            noop.put("active_namespace", diff.activeNamespace());
            return noop;
        }

        if (!pulseHeartbeat(heartbeat, leaseChecker)) {
            return staleAborted(mode, cleanVideoId, expectedSourceVersion, expectedEvidenceRevision, diff.activeNamespace(), 0);
        }

        // Step 2: Lock-free vector calculation for missing/changed segments only.
        List<PreparedEmbedding> prepared = new ArrayList<>(diff.missingSegments().size());
        String targetNamespace = diff.activeNamespace();
        int externalCalls = 0;

        if (!diff.missingSegments().isEmpty()) {
            if (isDenseActive()) {
                DenseComputation denseResult = computeDenseEmbeddings(
                        effectiveOwnerId, jobId, diff.missingSegments(), heartbeat, leaseChecker);
                if (denseResult.aborted()) {
                    return staleAborted(
                            mode, cleanVideoId, expectedSourceVersion, expectedEvidenceRevision,
                            targetNamespace, denseResult.externalCalls());
                }
                targetNamespace = denseResult.namespace();
                externalCalls = denseResult.externalCalls();
                prepared.addAll(denseResult.embeddings());
            } else {
                targetNamespace = LocalHybridVectorRetriever.LOCAL_NGRAM_NAMESPACE;
                List<String> allEligibleTexts = diff.allEligibleSegments().stream()
                        .map(SegmentRow::cleanText)
                        .toList();
                Map<String, Integer> df = buildDocumentFrequency(allEligibleTexts);
                int docCount = Math.max(1, allEligibleTexts.size());
                for (SegmentRow seg : diff.missingSegments()) {
                    float[] vec = LocalHybridVectorRetriever.projectNgramTfIdf(seg.cleanText(), df, docCount);
                    prepared.add(new PreparedEmbedding(
                            seg.unitId(), seg.startMs(), seg.endMs(), seg.sourceType(),
                            seg.cleanText(), vec.length, serializeVector(vec)));
                }
            }
        }

        Runnable hook = this.beforeCommitHook;
        if (hook != null) {
            hook.run();
        }

        final String finalNamespace = targetNamespace;
        final int finalExternalCalls = externalCalls;

        // Step 3: Short transaction with FOR SHARE version + evidence_revision + lease check.
        return tx.execute(status -> {
            List<Map<String, Object>> locked = db.queryForList(
                    "SELECT status, source_version, evidence_revision FROM pf_public_video WHERE id=? FOR SHARE",
                    cleanVideoId);
            if (locked.size() != 1) {
                return staleAborted(
                        mode, cleanVideoId, expectedSourceVersion, expectedEvidenceRevision,
                        finalNamespace, finalExternalCalls);
            }
            Map<String, Object> row = locked.getFirst();
            String lockedStatus = String.valueOf(row.get("status"));
            long lockedVersion = ((Number) row.get("source_version")).longValue();
            long lockedEvidenceRev = ((Number) row.getOrDefault("evidence_revision", 1L)).longValue();
            if ("WITHDRAWN".equalsIgnoreCase(lockedStatus)
                    || lockedVersion != expectedSourceVersion
                    || lockedEvidenceRev != expectedEvidenceRevision) {
                return staleAborted(
                        mode, cleanVideoId, expectedSourceVersion, expectedEvidenceRevision,
                        finalNamespace, finalExternalCalls);
            }
            if (leaseChecker != null && !leaseChecker.getAsBoolean()) {
                return staleAborted(
                        mode, cleanVideoId, expectedSourceVersion, expectedEvidenceRevision,
                        finalNamespace, finalExternalCalls);
            }
            if (jobId != null && !jobId.isBlank() && leaseChecker == null) {
                List<Map<String, Object>> jobRows = db.queryForList(
                        "SELECT status FROM pf_job WHERE id=? AND status='RUNNING' "
                                + "AND cancel_requested=FALSE AND lease_until>NOW(3) AND deadline_at>NOW(3)",
                        jobId);
                if (jobRows.size() != 1) {
                    return staleAborted(
                            mode, cleanVideoId, expectedSourceVersion, expectedEvidenceRevision,
                            finalNamespace, finalExternalCalls);
                }
            }

            int repairedCount = 0;
            for (PreparedEmbedding item : prepared) {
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
                        cleanVideoId,
                        expectedSourceVersion,
                        item.unitId(),
                        finalNamespace,
                        item.startMs(),
                        item.endMs(),
                        item.sourceType(),
                        item.textContent(),
                        item.dimensions(),
                        item.vectorJson());
                repairedCount++;
            }

            int removedOrphans = 0;
            for (String orphanId : diff.orphanUnitIds()) {
                removedOrphans += db.update(
                        "DELETE FROM pf_video_embedding "
                                + "WHERE video_id=? AND source_version=? AND model_namespace=? AND unit_id=?",
                        cleanVideoId, expectedSourceVersion, finalNamespace, orphanId);
            }
            int removedNamespaceMismatches = 0;
            if (!finalNamespace.endsWith(":d*")) {
                removedNamespaceMismatches = db.update(
                        "DELETE FROM pf_video_embedding "
                                + "WHERE video_id=? AND source_version=? AND model_namespace<>?",
                        cleanVideoId, expectedSourceVersion, finalNamespace);
            } else if (diff.eligibleCount() == 0 && diff.namespaceMismatch()) {
                removedNamespaceMismatches = db.update(
                        "DELETE FROM pf_video_embedding WHERE video_id=? AND source_version=?",
                        cleanVideoId, expectedSourceVersion);
            }
            int removedStaleVersions = db.update(
                    "DELETE FROM pf_video_embedding WHERE video_id=? AND source_version<>?",
                    cleanVideoId, expectedSourceVersion);

            int totalOrphansRemoved = removedOrphans + removedNamespaceMismatches;
            boolean changed = repairedCount > 0 || totalOrphansRemoved > 0 || removedStaleVersions > 0;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("mode", mode);
            out.put("status", changed ? "REPAIRED" : "NOOP");
            out.put("video_id", cleanVideoId);
            out.put("source_version", expectedSourceVersion);
            out.put("evidence_revision", expectedEvidenceRevision);
            out.put("repaired_segments", repairedCount);
            out.put("removed_orphans", totalOrphansRemoved);
            out.put("removed_stale_versions", removedStaleVersions);
            out.put("external_calls", finalExternalCalls);
            out.put("active_namespace", finalNamespace);
            return out;
        });
    }

    private DenseComputation computeDenseEmbeddings(
            long ownerId,
            @Nullable String jobId,
            List<SegmentRow> missing,
            @Nullable Runnable heartbeat,
            @Nullable BooleanSupplier leaseChecker) {
        if (denseProvider == null || !denseProvider.isConfigured()) {
            throw new DenseEmbeddingProvider.EmbeddingException(
                    "EMBED_UNCONFIGURED", "dense embedding provider is not configured");
        }
        List<PreparedEmbedding> prepared = new ArrayList<>(missing.size());
        String resolvedNamespace = denseBasePrefix() + ":d*";
        int calls = 0;
        boolean providerSelfBilled = denseProvider instanceof OpenAiCompatibleEmbeddingProvider;

        for (int offset = 0; offset < missing.size(); offset += MAX_EMBED_BATCH_SIZE) {
            if (!pulseHeartbeat(heartbeat, leaseChecker)) {
                return new DenseComputation(true, resolvedNamespace, calls, List.of());
            }
            List<SegmentRow> batch = missing.subList(offset, Math.min(offset + MAX_EMBED_BATCH_SIZE, missing.size()));
            List<String> texts = batch.stream().map(SegmentRow::cleanText).toList();
            List<float[]> vectors = embedBatchWithLedger(ownerId, jobId, texts, providerSelfBilled);
            calls++;
            if (vectors == null || vectors.size() != batch.size() || vectors.isEmpty()) {
                throw new DenseEmbeddingProvider.EmbeddingException(
                        "EMBED_COUNT_MISMATCH", "embedding batch count mismatch");
            }
            int dim = vectors.getFirst().length;
            if (dim <= 0) {
                throw new DenseEmbeddingProvider.EmbeddingException(
                        "EMBED_EMPTY_RESPONSE", "embedding vector dimension must be positive");
            }
            resolvedNamespace = denseProvider.modelNamespace(dim);
            for (int i = 0; i < batch.size(); i++) {
                float[] vec = vectors.get(i);
                if (vec == null || vec.length != dim) {
                    throw new DenseEmbeddingProvider.EmbeddingException(
                            "EMBED_DIMENSION_MISMATCH", "inconsistent vector dimensionality");
                }
                SegmentRow seg = batch.get(i);
                prepared.add(new PreparedEmbedding(
                        seg.unitId(), seg.startMs(), seg.endMs(), seg.sourceType(),
                        seg.cleanText(), vec.length, serializeVector(vec)));
            }
        }
        return new DenseComputation(false, resolvedNamespace, calls, prepared);
    }

    private List<float[]> embedBatchWithLedger(
            long ownerId,
            @Nullable String jobId,
            List<String> texts,
            boolean providerSelfBilled) {
        if (providerSelfBilled) {
            OpenAiCompatibleEmbeddingProvider openAi = (OpenAiCompatibleEmbeddingProvider) denseProvider;
            return openAi.embedBatch(ownerId, texts);
        }
        if (ledger == null) {
            return denseProvider.embedBatch(texts);
        }
        long effectiveOwner = Math.max(0L, ownerId);
        ledger.ensureBudget(effectiveOwner, "EMBEDDING", EMBED_BUDGET_UNITS);
        String attemptId = UUID.randomUUID().toString();
        String requestSha = sha256(denseProvider.modelNamespace() + "|" + String.join("\n", texts));
        String callId = ledger.prepareCall(
                effectiveOwner, "EMBEDDING", jobId, attemptId, 1L, 1L,
                requestSha, "embedding", denseProvider.modelNamespace());
        if (!ledger.markDispatching(callId, attemptId, 1L, Duration.ofSeconds(60))) {
            ledger.releasePreparedOrFailedBeforeDispatch(callId, attemptId, 1L, "DISPATCH_NOT_GRANTED");
            throw new IllegalStateException("embedding dispatch not granted");
        }
        long started = System.nanoTime();
        try {
            List<float[]> vectors = denseProvider.embedBatch(texts);
            int elapsedMs = (int) Math.min(Integer.MAX_VALUE, (System.nanoTime() - started) / 1_000_000L);
            ledger.stageAndCommitCall(
                    callId, attemptId, 1L, "UNKNOWN", null, null, null,
                    denseProvider.modelNamespace(), null, elapsedMs, 1L);
            return vectors;
        } catch (RuntimeException ex) {
            String code = ex instanceof DenseEmbeddingProvider.EmbeddingException embedEx
                    ? embedEx.errorCode()
                    : "EMBED_FAILED";
            ledger.markUnknown(callId, attemptId, 1L, code);
            throw ex;
        }
    }

    private DiagnosisSnapshot inspectSnapshot(long callerId, boolean isAdmin, String videoId) {
        if (callerId <= 0) {
            throw ApiError.unauthorized();
        }
        String cleanVideoId = validateVideoId(videoId);
        List<Map<String, Object>> vrows = db.queryForList(
                "SELECT id, owner_id, status, source_version, evidence_revision FROM pf_public_video WHERE id=?",
                cleanVideoId);
        if (vrows.size() != 1) {
            throw ApiError.missing();
        }
        Map<String, Object> video = vrows.getFirst();
        long ownerId = ((Number) video.get("owner_id")).longValue();
        if (!isAdmin && ownerId != callerId) {
            throw ApiError.missing();
        }
        String videoStatus = String.valueOf(video.get("status"));
        long sourceVersion = ((Number) video.get("source_version")).longValue();
        long evidenceRevision = ((Number) video.getOrDefault("evidence_revision", 1L)).longValue();

        IndexDiff diff = computeDiff(cleanVideoId, sourceVersion);
        List<String> gapReasons = new ArrayList<>();
        boolean needsRepair;
        if ("WITHDRAWN".equalsIgnoreCase(videoStatus)) {
            gapReasons.add(GAP_VIDEO_WITHDRAWN);
            needsRepair = false;
        } else {
            if (diff.eligibleCount() == 0 && diff.nonQuotableCount() > 0) {
                gapReasons.add(GAP_NON_QUOTABLE_ONLY);
            }
            if (!diff.missingSegments().isEmpty()) {
                gapReasons.add(GAP_NOT_INDEXED);
            }
            if (!diff.orphanUnitIds().isEmpty()) {
                gapReasons.add(GAP_ORPHAN_EMBEDDINGS);
            }
            if (diff.staleVersionCount() > 0) {
                gapReasons.add(GAP_STALE_VERSION);
            }
            if (diff.namespaceMismatch()) {
                gapReasons.add(GAP_NAMESPACE_MISMATCH);
            }
            needsRepair = !diff.missingSegments().isEmpty()
                    || !diff.orphanUnitIds().isEmpty()
                    || diff.staleVersionCount() > 0
                    || diff.namespaceMismatch();
            if (gapReasons.isEmpty()) {
                gapReasons.add(GAP_HEALTHY);
            }
        }
        return new DiagnosisSnapshot(
                cleanVideoId,
                sourceVersion,
                evidenceRevision,
                videoStatus,
                retrievalMode(),
                diff.activeNamespace(),
                diff.indexedNamespaces(),
                diff.eligibleCount(),
                diff.nonQuotableCount(),
                diff.indexedCount(),
                diff.missingSegments().size(),
                diff.orphanUnitIds().size(),
                diff.staleVersionCount(),
                needsRepair,
                List.copyOf(gapReasons));
    }

    private IndexDiff computeDiff(String videoId, long sourceVersion) {
        List<Map<String, Object>> segmentRows = db.queryForList(
                "SELECT id, start_ms, end_ms, source_type, origin, text_content "
                        + "FROM pf_video_segment WHERE video_id=? AND source_version=? "
                        + "ORDER BY start_ms ASC, id ASC",
                videoId, sourceVersion);
        Map<String, SegmentRow> eligibleByUnitId = new LinkedHashMap<>();
        int nonQuotableCount = 0;
        for (Map<String, Object> row : segmentRows) {
            String sourceType = row.get("source_type") == null ? "" : String.valueOf(row.get("source_type")).trim();
            String origin = VideoSegmentOrigin.wire(row.get("origin") == null ? "" : String.valueOf(row.get("origin")));
            String cleanText = truncateText(safeText(row.get("text_content") == null ? "" : String.valueOf(row.get("text_content"))), MAX_TEXT_CHARS);
            if (!VideoSegmentOrigin.canQuote(sourceType, origin) || cleanText.isEmpty()) {
                nonQuotableCount++;
                continue;
            }
            String unitId = String.valueOf(row.get("id")).trim();
            if (unitId.isEmpty()) {
                nonQuotableCount++;
                continue;
            }
            long startMs = row.get("start_ms") instanceof Number n ? n.longValue() : 0L;
            long endMs = row.get("end_ms") instanceof Number n ? n.longValue() : 0L;
            String normalizedType = sourceType.toUpperCase(Locale.ROOT);
            eligibleByUnitId.put(unitId, new SegmentRow(unitId, startMs, endMs, normalizedType, cleanText));
        }

        List<String> indexedNamespaces = db.queryForList(
                "SELECT DISTINCT model_namespace FROM pf_video_embedding "
                        + "WHERE video_id=? AND source_version=? ORDER BY model_namespace ASC",
                String.class, videoId, sourceVersion);

        boolean dense = isDenseActive();
        String activeNamespace;
        List<Map<String, Object>> activeRows;
        if (!dense) {
            activeNamespace = LocalHybridVectorRetriever.LOCAL_NGRAM_NAMESPACE;
            activeRows = db.queryForList(
                    "SELECT unit_id, text_content, model_namespace FROM pf_video_embedding "
                            + "WHERE video_id=? AND source_version=? AND model_namespace=?",
                    videoId, sourceVersion, activeNamespace);
        } else {
            String prefix = denseBasePrefix() + ":d";
            List<Map<String, Object>> candidateRows = db.queryForList(
                    "SELECT unit_id, text_content, model_namespace FROM pf_video_embedding "
                            + "WHERE video_id=? AND source_version=? AND model_namespace LIKE ?",
                    videoId, sourceVersion, prefix + "%");
            activeNamespace = pickActiveDenseNamespace(prefix, candidateRows);
            final String chosen = activeNamespace;
            activeRows = candidateRows.stream()
                    .filter(r -> chosen.equals(String.valueOf(r.get("model_namespace"))))
                    .toList();
        }

        Map<String, String> existingTextByUnitId = new LinkedHashMap<>();
        for (Map<String, Object> row : activeRows) {
            String unitId = String.valueOf(row.get("unit_id")).trim();
            String text = safeText(row.get("text_content") == null ? "" : String.valueOf(row.get("text_content")));
            existingTextByUnitId.put(unitId, text);
        }

        int indexedCount = 0;
        List<SegmentRow> missing = new ArrayList<>();
        for (SegmentRow seg : eligibleByUnitId.values()) {
            String existingText = existingTextByUnitId.get(seg.unitId());
            if (existingText != null && existingText.equals(seg.cleanText())) {
                indexedCount++;
            } else {
                missing.add(seg);
            }
        }

        List<String> orphans = new ArrayList<>();
        for (String unitId : existingTextByUnitId.keySet()) {
            if (!eligibleByUnitId.containsKey(unitId)) {
                orphans.add(unitId);
            }
        }

        Integer staleObj = db.queryForObject(
                "SELECT COUNT(*) FROM pf_video_embedding WHERE video_id=? AND source_version<>?",
                Integer.class, videoId, sourceVersion);
        int staleVersionCount = staleObj == null ? 0 : staleObj;

        boolean namespaceMismatch = false;
        for (String ns : indexedNamespaces) {
            if (!ns.equals(activeNamespace)) {
                namespaceMismatch = true;
                break;
            }
        }

        return new IndexDiff(
                activeNamespace,
                List.copyOf(indexedNamespaces),
                List.copyOf(eligibleByUnitId.values()),
                eligibleByUnitId.size(),
                nonQuotableCount,
                indexedCount,
                List.copyOf(missing),
                List.copyOf(orphans),
                staleVersionCount,
                namespaceMismatch);
    }

    private String pickActiveDenseNamespace(String prefix, List<Map<String, Object>> rows) {
        if (rows.isEmpty()) {
            return prefix + "*";
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String ns = String.valueOf(row.get("model_namespace"));
            if (isDenseDimensionNamespace(ns, prefix)) {
                counts.merge(ns, 1, Integer::sum);
            }
        }
        if (counts.isEmpty()) {
            return prefix + "*";
        }
        String best = null;
        int bestCount = -1;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (entry.getValue() > bestCount
                    || (entry.getValue() == bestCount && (best == null || entry.getKey().compareTo(best) > 0))) {
                best = entry.getKey();
                bestCount = entry.getValue();
            }
        }
        return best;
    }

    private static boolean isDenseDimensionNamespace(String namespace, String prefix) {
        if (!namespace.startsWith(prefix) || namespace.length() <= prefix.length()) {
            return false;
        }
        for (int i = prefix.length(); i < namespace.length(); i++) {
            if (!Character.isDigit(namespace.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private boolean isDenseActive() {
        return (denseProvider != null && denseProvider.isConfigured())
                || (vectorRetriever != null && vectorRetriever.isDenseActive());
    }

    private String retrievalMode() {
        return isDenseActive()
                ? RetrievalPort.MODE_DENSE_VECTOR_HYBRID
                : RetrievalPort.MODE_LEXICAL_NGRAM_HYBRID;
    }

    private String denseBasePrefix() {
        if (denseProvider != null && denseProvider.isConfigured()) {
            return denseProvider.modelNamespace();
        }
        return "dense:configured";
    }

    private static boolean pulseHeartbeat(@Nullable Runnable heartbeat, @Nullable BooleanSupplier leaseChecker) {
        if (heartbeat != null) {
            try {
                heartbeat.run();
            } catch (RuntimeException leaseLost) {
                log.info("video_index_heartbeat_aborted type={}", leaseLost.getClass().getSimpleName());
                return false;
            }
        }
        return leaseChecker == null || leaseChecker.getAsBoolean();
    }

    private static String deriveIdempotencyKey(
            String videoId, long sourceVersion, long evidenceRevision, String activeNamespace) {
        String nsHash = sha256(activeNamespace).substring(0, 12);
        String candidate = "index:" + videoId + ":v" + sourceVersion + ":e" + evidenceRevision + ":" + nsHash;
        if (candidate.length() <= 100) {
            return candidate;
        }
        String shortVideo = sha256(videoId).substring(0, 24);
        return "index:" + shortVideo + ":v" + sourceVersion + ":e" + evidenceRevision + ":" + nsHash;
    }

    private static Map<String, Object> queuedResponse(
            String jobId,
            String status,
            String videoId,
            long sourceVersion,
            long evidenceRevision,
            String idempotencyKey,
            String activeNamespace,
            boolean deduplicated) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", "ASYNC");
        out.put("status", status);
        out.put("task_id", jobId);
        out.put("job_id", jobId);
        out.put("video_id", videoId);
        out.put("source_version", sourceVersion);
        out.put("evidence_revision", evidenceRevision);
        out.put("idempotency_key", idempotencyKey);
        out.put("deduplicated", deduplicated);
        out.put("queued", true);
        out.put("active_namespace", activeNamespace);
        return out;
    }

    private static Map<String, Object> staleAborted(
            String mode,
            String videoId,
            long sourceVersion,
            long evidenceRevision,
            String activeNamespace,
            int externalCalls) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", mode);
        out.put("status", "STALE_ABORTED");
        out.put("video_id", videoId);
        out.put("source_version", sourceVersion);
        out.put("evidence_revision", evidenceRevision);
        out.put("repaired_segments", 0);
        out.put("removed_orphans", 0);
        out.put("removed_stale_versions", 0);
        out.put("external_calls", externalCalls);
        out.put("active_namespace", activeNamespace);
        return out;
    }

    private String serializeVector(float[] vector) {
        try {
            return mapper.writeValueAsString(vector);
        } catch (Exception ex) {
            throw new IllegalStateException("failed to serialize embedding vector", ex);
        }
    }

    private static String validateVideoId(@Nullable String videoId) {
        String clean = videoId == null ? "" : videoId.trim();
        if (clean.isEmpty() || clean.length() > 64) {
            throw ApiError.missing();
        }
        return clean;
    }

    private static String safeText(@Nullable String text) {
        return text == null ? "" : text.strip();
    }

    private static String truncateText(String text, int maxChars) {
        return text.length() <= maxChars ? text : text.substring(0, maxChars);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static Map<String, Integer> buildDocumentFrequency(List<String> docs) {
        Map<String, Integer> df = new HashMap<>();
        for (String doc : docs) {
            Set<String> seen = extractFeatures(doc);
            for (String feat : seen) {
                df.merge(feat, 1, Integer::sum);
            }
        }
        return df;
    }

    private static Set<String> extractFeatures(String rawText) {
        String norm = Normalizer.normalize(rawText == null ? "" : rawText, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT);
        Set<String> features = new LinkedHashSet<>();
        Matcher wordMatcher = ASCII_WORD.matcher(norm);
        while (wordMatcher.find()) {
            String word = wordMatcher.group();
            features.add("w:" + word);
            if (word.length() >= 3) {
                for (int i = 0; i + 3 <= word.length(); i++) {
                    features.add("a3:" + word.substring(i, i + 3));
                }
            }
        }
        Matcher cjkMatcher = CJK_RUN.matcher(norm);
        while (cjkMatcher.find()) {
            String run = cjkMatcher.group();
            int[] cp = run.codePoints().toArray();
            if (cp.length == 1) {
                features.add("c1:" + new String(cp, 0, 1));
            }
            for (int i = 0; i + 2 <= cp.length; i++) {
                features.add("c2:" + new String(cp, i, 2));
            }
            for (int i = 0; i + 3 <= cp.length; i++) {
                features.add("c3:" + new String(cp, i, 3));
            }
        }
        return features;
    }

    private record SegmentRow(String unitId, long startMs, long endMs, String sourceType, String cleanText) {}

    private record PreparedEmbedding(
            String unitId,
            long startMs,
            long endMs,
            String sourceType,
            String textContent,
            int dimensions,
            String vectorJson) {}

    private record DenseComputation(
            boolean aborted,
            String namespace,
            int externalCalls,
            List<PreparedEmbedding> embeddings) {}

    private record IndexDiff(
            String activeNamespace,
            List<String> indexedNamespaces,
            List<SegmentRow> allEligibleSegments,
            int eligibleCount,
            int nonQuotableCount,
            int indexedCount,
            List<SegmentRow> missingSegments,
            List<String> orphanUnitIds,
            int staleVersionCount,
            boolean namespaceMismatch) {}

    private record DiagnosisSnapshot(
            String videoId,
            long sourceVersion,
            long evidenceRevision,
            String videoStatus,
            String retrievalMode,
            String activeNamespace,
            List<String> indexedNamespaces,
            int eligibleSegments,
            int nonQuotableSegments,
            int indexedSegments,
            int missingSegments,
            int orphanEmbeddings,
            int staleVersionEmbeddings,
            boolean needsRepair,
            List<String> gapReasons) {
        Map<String, Object> toView() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("video_id", videoId);
            out.put("source_version", sourceVersion);
            out.put("evidence_revision", evidenceRevision);
            out.put("video_status", videoStatus);
            out.put("retrieval_mode", retrievalMode);
            out.put("active_namespace", activeNamespace);
            out.put("indexed_namespaces", indexedNamespaces);
            out.put("eligible_segments", eligibleSegments);
            out.put("non_quotable_segments", nonQuotableSegments);
            out.put("indexed_segments", indexedSegments);
            out.put("missing_segments", missingSegments);
            out.put("orphan_embeddings", orphanEmbeddings);
            out.put("stale_version_embeddings", staleVersionEmbeddings);
            out.put("needs_repair", needsRepair);
            out.put("gap_reasons", gapReasons);
            return out;
        }
    }
}
