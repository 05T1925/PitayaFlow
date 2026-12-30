package dev.pitayaflow.backend.notes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.VideoSegmentOrigin;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Chapter-level impact preview and manual-revision-preserving partial recomputation for course
 * notes after subtitle edits or full re-imports.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Never depends on volatile auto-increment {@code segment_id} to judge textual identity.</li>
 *   <li>Boundary shifts beyond {@link #BOUNDARY_DRIFT_TOLERANCE_MS} mark both the shifted chapter
 *       and affected neighbors as {@link #IMPACT_BOUNDARY_CHANGED} (zero missed chapters).</li>
 *   <li>Ambiguous duplicate-text citations shifted beyond {@link #AMBIGUOUS_OFFSET_MS} or missing
 *       candidates are surfaced as {@link #IMPACT_REBIND_REVIEW} rather than silently rebound.</li>
 *   <li>Manual revisions ({@code revision_count > 0}) default to {@link #ACTION_PRESERVE_MANUAL}
 *       and are never silently overwritten during partial recomputation.</li>
 * </ul>
 */
@Service
public final class CourseNotesImpactService {
    public static final String IMPACT_REUSABLE_REBIND = "REUSABLE_REBIND";
    public static final String IMPACT_TEXT_CHANGED = "TEXT_CHANGED";
    public static final String IMPACT_BOUNDARY_CHANGED = "BOUNDARY_CHANGED";
    public static final String IMPACT_REBIND_REVIEW = "REBIND_REVIEW";

    public static final String ACTION_REBIND_ONLY = "REBIND_ONLY";
    public static final String ACTION_RECOMPUTE = "RECOMPUTE";
    public static final String ACTION_REVIEW_REQUIRED = "REVIEW_REQUIRED";
    public static final String ACTION_PRESERVE_MANUAL = "PRESERVE_MANUAL";

    public static final long BOUNDARY_DRIFT_TOLERANCE_MS = 1_000L;
    public static final long AMBIGUOUS_OFFSET_MS = 2_000L;

    private static final List<String> CITATION_SECTIONS = List.of("key_points", "self_test", "mistakes");

    public record ExistingChapter(
            int chapterNo,
            String title,
            long startMs,
            long endMs,
            int unitCount,
            int currentRev,
            int revisionCount,
            @Nullable String instructionText,
            String status,
            String generationMode,
            @Nullable String fallbackReason,
            String resultJson) {}

    public record CitationRef(
            long segmentId,
            @Nullable String unitId,
            long startMs,
            long endMs,
            @Nullable String origin,
            @Nullable String timePrecision,
            String quote) {
        String key() {
            return segmentId + "|" + startMs + "|" + endMs + "|" + normalizeOrigin(origin) + "|" + normalizeText(quote);
        }
    }

    public record UnitFingerprint(
            long startMs,
            long endMs,
            String origin,
            String textSha256,
            @Nullable String normalizedTextSha256) {}

    public record ChapterImpact(
            int chapterNo,
            String title,
            long startMs,
            long endMs,
            String impactStatus,
            boolean hasManualRevision,
            int revisionCount,
            String defaultAction,
            String reason,
            int rebindableCitations,
            int ambiguousCitations,
            @Nullable Integer matchedNewChapterNo,
            boolean segmentIdsChanged,
            Map<String, ChapterPlanner.NarrationUnit> citationRebindMap) {
        public Map<String, Object> toView() {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("chapter_no", chapterNo);
            view.put("title", title);
            view.put("start_ms", startMs);
            view.put("end_ms", endMs);
            view.put("impact_status", impactStatus);
            view.put("has_manual_revision", hasManualRevision);
            view.put("revision_count", revisionCount);
            view.put("default_action", defaultAction);
            view.put("reason", reason);
            view.put("rebindable_citations", rebindableCitations);
            view.put("ambiguous_citations", ambiguousCitations);
            return view;
        }
    }

    public record ImpactAnalysis(
            List<ChapterImpact> chapters,
            ChapterPlanner.Plan latestPlan,
            int totalChapters,
            int reusableChapters,
            int recomputeChapters,
            int reviewChapters,
            int manualRevisionChapters,
            double reusableRatio,
            boolean hasContentOrBindingChanges) {
        public Map<String, Object> summaryView() {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("total_chapters", totalChapters);
            summary.put("reusable_chapters", reusableChapters);
            summary.put("recompute_chapters", recomputeChapters);
            summary.put("review_chapters", reviewChapters);
            summary.put("manual_revision_chapters", manualRevisionChapters);
            summary.put("reusable_ratio", reusableRatio);
            return summary;
        }
    }

    private record NoteContext(
            String notesId,
            long ownerId,
            String videoId,
            String videoTitle,
            String contentSha256,
            long durationMs,
            long noteSourceVersion,
            long currentSourceVersion,
            long noteEvidenceRevision,
            long currentEvidenceRevision,
            String noteGenerationMode,
            List<ExistingChapter> oldChapters,
            ChapterPlanner.Plan latestPlan,
            ImpactAnalysis analysis) {}

    private record PreparedChapterRow(
            int chapterNo,
            long startMs,
            long endMs,
            int unitCount,
            String unitsDigest,
            int currentRev,
            int revisionCount,
            String status,
            String title,
            @Nullable String instructionText,
            String resultJson,
            String generationMode,
            @Nullable String fallbackReason) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final CourseNotesService courseNotes;
    @Nullable
    private volatile Runnable beforeCommitHook;

    @Autowired
    public CourseNotesImpactService(
            JdbcTemplate db,
            TransactionTemplate tx,
            ObjectMapper mapper,
            CourseNotesService courseNotes) {
        this.db = db;
        this.tx = tx;
        this.mapper = mapper == null ? new ObjectMapper() : mapper;
        this.courseNotes = courseNotes;
    }

    /** Test seam executed after lock-free recomputation and immediately before commit transaction. */
    void setBeforeCommitHook(@Nullable Runnable hook) {
        this.beforeCommitHook = hook;
    }

    /**
     * Read-only impact preview for an existing course note against the video's latest authoritative
     * quotable subtitle units. Strictly isolates by {@code owner_id} (404 for non-owners).
     */
    public Map<String, Object> previewImpact(long ownerId, String notesId) {
        NoteContext ctx = loadContext(ownerId, notesId, false);
        boolean versionChanged = ctx.noteSourceVersion() != ctx.currentSourceVersion();
        boolean hasChanges = versionChanged
                || ctx.noteEvidenceRevision() != ctx.currentEvidenceRevision()
                || ctx.analysis().hasContentOrBindingChanges();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("notes_id", ctx.notesId());
        out.put("video_id", ctx.videoId());
        out.put("note_source_version", ctx.noteSourceVersion());
        out.put("current_source_version", ctx.currentSourceVersion());
        out.put("note_evidence_revision", ctx.noteEvidenceRevision());
        out.put("current_evidence_revision", ctx.currentEvidenceRevision());
        out.put("source_version_changed", versionChanged);
        out.put("has_changes", hasChanges);
        out.put("summary", ctx.analysis().summaryView());
        out.put("chapters", ctx.analysis().chapters().stream().map(ChapterImpact::toView).toList());
        return out;
    }

    /**
     * Partially recomputes only affected chapters while rebinding reusable chapters and preserving
     * manual revisions unless explicitly listed in {@code overwriteChapterNos}.
     */
    public Map<String, Object> recomputeAffected(
            long ownerId,
            String notesId,
            boolean preserveManualRevisions,
            @Nullable List<Integer> overwriteChapterNos,
            @Nullable String generationMode) {
        String mode = CourseNotesService.normalizeMode(generationMode);
        Set<Integer> overwriteSet = overwriteChapterNos == null ? Set.of() : new HashSet<>(overwriteChapterNos);
        NoteContext ctx = loadContext(ownerId, notesId, true);

        Map<Integer, ExistingChapter> oldByNo = new LinkedHashMap<>();
        for (ExistingChapter ch : ctx.oldChapters()) {
            oldByNo.put(ch.chapterNo(), ch);
        }
        Map<Integer, ChapterImpact> impactByOldNo = new LinkedHashMap<>();
        Map<Integer, ChapterImpact> impactByMatchedNewNo = new LinkedHashMap<>();
        for (ChapterImpact imp : ctx.analysis().chapters()) {
            impactByOldNo.put(imp.chapterNo(), imp);
            if (imp.matchedNewChapterNo() != null) {
                impactByMatchedNewNo.put(imp.matchedNewChapterNo(), imp);
            }
        }

        // Map unaligned manual-revision chapters to their maximum-overlap new chapter so manual work is never dropped.
        Map<Integer, ExistingChapter> fallbackManualByNewNo = mapUnalignedManualChapters(
                ctx.oldChapters(), impactByOldNo, ctx.latestPlan().chapters(), impactByMatchedNewNo);

        List<PreparedChapterRow> preparedChapters = new ArrayList<>();
        int reusedCount = 0;
        int recomputedCount = 0;
        int preservedManualCount = 0;
        int overwrittenManualCount = 0;
        int reviewCount = 0;
        boolean anyModelGenerated = false;
        String noteFallbackReason = null;

        for (ChapterPlanner.PlannedChapter newCh : ctx.latestPlan().chapters()) {
            ChapterImpact matchedImpact = impactByMatchedNewNo.get(newCh.chapterNo());
            ExistingChapter oldCh = matchedImpact != null
                    ? oldByNo.get(matchedImpact.chapterNo())
                    : fallbackManualByNewNo.get(newCh.chapterNo());
            if (matchedImpact == null && oldCh != null) {
                matchedImpact = impactByOldNo.get(oldCh.chapterNo());
            }

            boolean hasManual = oldCh != null && oldCh.revisionCount() > 0;
            boolean explicitOverwrite = oldCh != null && overwriteSet.contains(oldCh.chapterNo());

            if (hasManual && preserveManualRevisions && !explicitOverwrite) {
                String preservedJson = markPayloadMetadata(oldCh.resultJson(), "manual_revision_preserved", true);
                preparedChapters.add(new PreparedChapterRow(
                        newCh.chapterNo(),
                        oldCh.startMs(),
                        oldCh.endMs(),
                        newCh.units().size(),
                        newCh.unitsDigest(),
                        oldCh.currentRev(),
                        oldCh.revisionCount(),
                        oldCh.status(),
                        oldCh.title(),
                        oldCh.instructionText(),
                        preservedJson,
                        oldCh.generationMode(),
                        oldCh.fallbackReason()));
                if (CourseNotesService.MODE_MODEL_GENERATED.equals(oldCh.generationMode())) {
                    anyModelGenerated = true;
                }
                preservedManualCount++;
                continue;
            }

            if (oldCh != null && matchedImpact != null
                    && IMPACT_REUSABLE_REBIND.equals(matchedImpact.impactStatus())
                    && !explicitOverwrite) {
                String reboundJson = rebindChapterPayload(
                        oldCh.resultJson(), matchedImpact.citationRebindMap(), newCh.units(), mapper);
                preparedChapters.add(new PreparedChapterRow(
                        newCh.chapterNo(),
                        newCh.startMs(),
                        newCh.endMs(),
                        newCh.units().size(),
                        newCh.unitsDigest(),
                        oldCh.currentRev(),
                        oldCh.revisionCount(),
                        oldCh.status(),
                        oldCh.title(),
                        oldCh.instructionText(),
                        reboundJson,
                        oldCh.generationMode(),
                        oldCh.fallbackReason()));
                if (CourseNotesService.MODE_MODEL_GENERATED.equals(oldCh.generationMode())) {
                    anyModelGenerated = true;
                }
                reusedCount++;
                continue;
            }

            if (oldCh != null && matchedImpact != null
                    && IMPACT_REBIND_REVIEW.equals(matchedImpact.impactStatus())
                    && !explicitOverwrite) {
                String reviewJson = markPayloadMetadata(oldCh.resultJson(), "rebind_review_required", true);
                preparedChapters.add(new PreparedChapterRow(
                        newCh.chapterNo(),
                        newCh.startMs(),
                        newCh.endMs(),
                        newCh.units().size(),
                        newCh.unitsDigest(),
                        oldCh.currentRev(),
                        oldCh.revisionCount(),
                        oldCh.status(),
                        oldCh.title(),
                        oldCh.instructionText(),
                        reviewJson,
                        oldCh.generationMode(),
                        oldCh.fallbackReason()));
                if (CourseNotesService.MODE_MODEL_GENERATED.equals(oldCh.generationMode())) {
                    anyModelGenerated = true;
                }
                reviewCount++;
                continue;
            }

            // Recompute this affected chapter outside database locks.
            if (hasManual) {
                overwrittenManualCount++;
            }
            PreparedChapterRow recomputed = recomputeSingleChapter(ownerId, ctx.videoTitle(), newCh, mode);
            if (CourseNotesService.MODE_MODEL_GENERATED.equals(recomputed.generationMode())) {
                anyModelGenerated = true;
            } else if (recomputed.fallbackReason() != null && noteFallbackReason == null) {
                noteFallbackReason = recomputed.fallbackReason();
            }
            preparedChapters.add(recomputed);
            recomputedCount++;
        }

        Runnable hook = this.beforeCommitHook;
        if (hook != null) {
            hook.run();
        }

        final String finalNoteMode = anyModelGenerated
                ? CourseNotesService.MODE_MODEL_GENERATED
                : CourseNotesService.MODE_EXTRACTIVE_LOCAL;
        final String finalFallback = noteFallbackReason;
        final String finalNoteStatus = preparedChapters.isEmpty() ? "NO_EVIDENCE" : "READY";
        final String targetDigest = CourseNotesService.evidenceDigest(
                ctx.latestPlan().planDigest(), ctx.currentEvidenceRevision());

        String savedNotesId = tx.execute(status -> {
            List<Map<String, Object>> vrows = db.queryForList(
                    "SELECT status, source_version, evidence_revision FROM pf_public_video WHERE id=? FOR SHARE",
                    ctx.videoId());
            if (vrows.size() != 1 || !"PUBLISHED".equals(vrows.getFirst().get("status"))) {
                throw ApiError.missing();
            }
            Map<String, Object> vrow = vrows.getFirst();
            long lockedVersion = ((Number) vrow.get("source_version")).longValue();
            long lockedEvidenceRev = ((Number) vrow.getOrDefault("evidence_revision", 1L)).longValue();
            if (lockedVersion != ctx.currentSourceVersion() || lockedEvidenceRev != ctx.currentEvidenceRevision()) {
                throw ApiError.conflict("video source version changed");
            }

            List<String> existingIds = db.queryForList(
                    "SELECT id FROM pf_course_note WHERE owner_id=? AND video_id=? AND source_version=? AND plan_digest=?",
                    String.class, ownerId, ctx.videoId(), ctx.currentSourceVersion(), targetDigest);

            String targetNotesId;
            if (!existingIds.isEmpty()) {
                targetNotesId = existingIds.getFirst();
                db.update(
                        "UPDATE pf_course_note SET content_sha256=?, plan_rule=?, generation_mode=?, "
                                + "fallback_reason=?, status=?, evidence_revision=?, row_version=row_version+1, "
                                + "updated_at=NOW(3) WHERE id=?",
                        ctx.contentSha256(),
                        ctx.latestPlan().planRule(),
                        finalNoteMode,
                        finalFallback,
                        finalNoteStatus,
                        ctx.currentEvidenceRevision(),
                        targetNotesId);
                db.update("DELETE FROM pf_course_note_chapter WHERE notes_id=?", targetNotesId);
            } else {
                targetNotesId = UUID.randomUUID().toString();
                db.update(
                        "INSERT INTO pf_course_note("
                                + "id, owner_id, video_id, source_version, content_sha256, plan_rule, "
                                + "plan_digest, generation_mode, fallback_reason, status, row_version, evidence_revision) "
                                + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)",
                        targetNotesId,
                        ownerId,
                        ctx.videoId(),
                        ctx.currentSourceVersion(),
                        ctx.contentSha256(),
                        ctx.latestPlan().planRule(),
                        targetDigest,
                        finalNoteMode,
                        finalFallback,
                        finalNoteStatus,
                        ctx.currentEvidenceRevision());
            }

            for (PreparedChapterRow row : preparedChapters) {
                db.update(
                        "INSERT INTO pf_course_note_chapter("
                                + "notes_id, chapter_no, start_ms, end_ms, unit_count, units_digest, "
                                + "current_rev, revision_count, status, title, instruction_text, result_json, "
                                + "generation_mode, fallback_reason) "
                                + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        targetNotesId,
                        row.chapterNo(),
                        row.startMs(),
                        row.endMs(),
                        row.unitCount(),
                        row.unitsDigest(),
                        row.currentRev(),
                        row.revisionCount(),
                        row.status(),
                        row.title(),
                        row.instructionText(),
                        row.resultJson(),
                        row.generationMode(),
                        row.fallbackReason());
            }
            return targetNotesId;
        });

        Map<String, Object> view = courseNotes.buildNoteView(ownerId, savedNotesId);
        Map<String, Object> recomputeSummary = new LinkedHashMap<>();
        recomputeSummary.put("reused_chapters", reusedCount);
        recomputeSummary.put("recomputed_chapters", recomputedCount);
        recomputeSummary.put("preserved_manual_chapters", preservedManualCount);
        recomputeSummary.put("overwritten_manual_chapters", overwrittenManualCount);
        recomputeSummary.put("review_chapters", reviewCount);
        view.put("recompute_summary", recomputeSummary);
        return view;
    }

    /**
     * Pure deterministic impact analysis over existing chapters and the latest planned chapters.
     * Does not depend on volatile auto-increment {@code segment_id}.
     */
    public static ImpactAnalysis analyzeImpact(
            List<ExistingChapter> oldChapters,
            ChapterPlanner.Plan newPlan,
            ObjectMapper mapper) {
        return analyzeImpact(oldChapters, null, newPlan, mapper);
    }

    public static ImpactAnalysis analyzeImpact(
            List<ExistingChapter> oldChapters,
            @Nullable List<ChapterPlanner.NarrationUnit> oldUnits,
            ChapterPlanner.Plan newPlan,
            ObjectMapper mapper) {
        ObjectMapper effectiveMapper = mapper == null ? new ObjectMapper() : mapper;
        List<ExistingChapter> sortedOld = new ArrayList<>(oldChapters == null ? List.of() : oldChapters);
        sortedOld.sort(Comparator.comparingInt(ExistingChapter::chapterNo));
        List<ChapterPlanner.PlannedChapter> newChapters = newPlan == null ? List.of() : newPlan.chapters();

        int oldCount = sortedOld.size();
        boolean[] boundaryChanged = new boolean[oldCount];
        ChapterPlanner.PlannedChapter[] matchedNew = new ChapterPlanner.PlannedChapter[oldCount];

        // Collect all internal cut points of the new plan.
        List<Long> newInternalCuts = new ArrayList<>();
        for (int i = 0; i < newChapters.size() - 1; i++) {
            newInternalCuts.add(newChapters.get(i).endMs());
        }

        // Phase 1: Boundary alignment check (<= 1000ms tolerance on both start and end).
        Set<Integer> claimedNewChapters = new HashSet<>();
        for (int i = 0; i < oldCount; i++) {
            ExistingChapter oldCh = sortedOld.get(i);
            ChapterPlanner.PlannedChapter candidate = findBoundaryMatch(oldCh, newChapters);
            if (candidate == null || !claimedNewChapters.add(candidate.chapterNo())) {
                boundaryChanged[i] = true;
            } else {
                matchedNew[i] = candidate;
            }
            for (long cut : newInternalCuts) {
                if (cut > oldCh.startMs() + BOUNDARY_DRIFT_TOLERANCE_MS
                        && cut < oldCh.endMs() - BOUNDARY_DRIFT_TOLERANCE_MS) {
                    boundaryChanged[i] = true;
                }
            }
        }

        // Propagate shifted shared cut points to BOTH adjacent chapters (zero missed neighbors).
        for (int i = 0; i < oldCount - 1; i++) {
            long oldBoundary = sortedOld.get(i).endMs();
            boolean boundaryPresent = false;
            for (long cut : newInternalCuts) {
                if (Math.abs(cut - oldBoundary) <= BOUNDARY_DRIFT_TOLERANCE_MS) {
                    boundaryPresent = true;
                    break;
                }
            }
            if (!boundaryPresent) {
                boundaryChanged[i] = true;
                boundaryChanged[i + 1] = true;
            }
        }

        // Phase 2 & 3: Sequence diff & unambiguous citation rebind verification.
        List<ChapterImpact> impacts = new ArrayList<>(oldCount);
        int reusable = 0;
        int recompute = 0;
        int review = 0;
        int manualCount = 0;
        boolean anyContentOrBindingChanges = oldCount != newChapters.size();

        for (int i = 0; i < oldCount; i++) {
            ExistingChapter oldCh = sortedOld.get(i);
            boolean hasManual = oldCh.revisionCount() > 0;
            if (hasManual) {
                manualCount++;
            }

            List<CitationRef> citations = extractCitations(oldCh.resultJson(), effectiveMapper);
            ChapterPlanner.PlannedChapter newCh = matchedNew[i];

            if (boundaryChanged[i] || newCh == null) {
                recompute++;
                anyContentOrBindingChanges = true;
                String action = hasManual ? ACTION_PRESERVE_MANUAL : ACTION_RECOMPUTE;
                impacts.add(new ChapterImpact(
                        oldCh.chapterNo(),
                        oldCh.title(),
                        oldCh.startMs(),
                        oldCh.endMs(),
                        IMPACT_BOUNDARY_CHANGED,
                        hasManual,
                        oldCh.revisionCount(),
                        action,
                        "章节时间边界漂移超过 1000ms 或切分归属变更",
                        0,
                        citations.size(),
                        null,
                        true,
                        Map.of()));
                continue;
            }

            List<ChapterPlanner.NarrationUnit> newUnits = newCh.units();
            List<UnitFingerprint> oldFingerprints = resolveOldFingerprints(
                    oldCh, i == oldCount - 1, oldUnits, effectiveMapper);

            String textDiffReason = detectTextOrSequenceChange(oldCh, oldFingerprints, citations, newUnits);
            if (textDiffReason != null) {
                recompute++;
                anyContentOrBindingChanges = true;
                String action = hasManual ? ACTION_PRESERVE_MANUAL : ACTION_RECOMPUTE;
                impacts.add(new ChapterImpact(
                        oldCh.chapterNo(),
                        oldCh.title(),
                        oldCh.startMs(),
                        oldCh.endMs(),
                        IMPACT_TEXT_CHANGED,
                        hasManual,
                        oldCh.revisionCount(),
                        action,
                        textDiffReason,
                        0,
                        citations.size(),
                        newCh.chapterNo(),
                        true,
                        Map.of()));
                continue;
            }

            RebindOutcome rebind = evaluateCitationRebind(citations, newUnits);
            if (rebind.ambiguousCount() > 0) {
                review++;
                anyContentOrBindingChanges = true;
                String action = hasManual ? ACTION_PRESERVE_MANUAL : ACTION_REVIEW_REQUIRED;
                impacts.add(new ChapterImpact(
                        oldCh.chapterNo(),
                        oldCh.title(),
                        oldCh.startMs(),
                        oldCh.endMs(),
                        IMPACT_REBIND_REVIEW,
                        hasManual,
                        oldCh.revisionCount(),
                        action,
                        "存在多条相同文本且时间偏移超过 2000ms 或引文无法唯一重绑定，需人工复核",
                        rebind.rebindableCount(),
                        rebind.ambiguousCount(),
                        newCh.chapterNo(),
                        true,
                        rebind.rebindMap()));
            } else {
                reusable++;
                if (rebind.segmentIdsChanged()) {
                    anyContentOrBindingChanges = true;
                }
                String action = hasManual ? ACTION_PRESERVE_MANUAL : ACTION_REBIND_ONLY;
                String reason = rebind.segmentIdsChanged()
                        ? "章节边界与字幕正文未变，引文已全部唯一无歧义重绑定到新版 segment_id"
                        : "章节边界、字幕正文与引文锚点均未变化，可直接复用";
                impacts.add(new ChapterImpact(
                        oldCh.chapterNo(),
                        oldCh.title(),
                        oldCh.startMs(),
                        oldCh.endMs(),
                        IMPACT_REUSABLE_REBIND,
                        hasManual,
                        oldCh.revisionCount(),
                        action,
                        reason,
                        rebind.rebindableCount(),
                        0,
                        newCh.chapterNo(),
                        rebind.segmentIdsChanged(),
                        rebind.rebindMap()));
            }
        }

        double ratio = oldCount == 0 ? 1.0 : round4((double) reusable / oldCount);
        return new ImpactAnalysis(
                List.copyOf(impacts),
                newPlan,
                oldCount,
                reusable,
                recompute,
                review,
                manualCount,
                ratio,
                anyContentOrBindingChanges);
    }

    /** Rebinds citation {@code segment_id} / {@code unit_id} inside a reusable chapter payload. */
    public static String rebindChapterPayload(
            String rawResultJson,
            Map<String, ChapterPlanner.NarrationUnit> rebindMap,
            List<ChapterPlanner.NarrationUnit> newUnits,
            ObjectMapper mapper) {
        ObjectMapper effectiveMapper = mapper == null ? new ObjectMapper() : mapper;
        try {
            JsonNode tree = effectiveMapper.readTree(rawResultJson == null || rawResultJson.isBlank() ? "{}" : rawResultJson);
            ObjectNode root = tree.isObject() ? (ObjectNode) tree : effectiveMapper.createObjectNode();
            for (String section : CITATION_SECTIONS) {
                JsonNode items = root.path(section);
                if (!items.isArray()) {
                    continue;
                }
                for (JsonNode item : items) {
                    JsonNode cites = item.path("citations");
                    if (!cites.isArray()) {
                        continue;
                    }
                    ArrayNode citeArr = (ArrayNode) cites;
                    for (int idx = 0; idx < citeArr.size(); idx++) {
                        JsonNode node = citeArr.get(idx);
                        if (!node.isObject()) {
                            continue;
                        }
                        CitationRef ref = parseCitationNode(node);
                        ChapterPlanner.NarrationUnit rebound = rebindMap.get(ref.key());
                        if (rebound == null) {
                            continue;
                        }
                        ObjectNode citeObj = (ObjectNode) node;
                        citeObj.put("segment_id", rebound.segmentId());
                        citeObj.put("unit_id", "u" + rebound.segmentId());
                        citeObj.put("start_ms", rebound.startMs());
                        citeObj.put("end_ms", rebound.endMs());
                        String origin = VideoSegmentOrigin.wire(rebound.origin());
                        citeObj.put("origin", origin);
                        citeObj.put("time_precision", VideoSegmentOrigin.resolveTimePrecision(origin, rebound.timePrecision()));
                    }
                }
            }
            root.set("source_units", effectiveMapper.valueToTree(CourseNotesService.buildSourceUnitFingerprints(newUnits)));
            return effectiveMapper.writeValueAsString(root);
        } catch (Exception ex) {
            throw new IllegalStateException("failed to rebind course note chapter citations", ex);
        }
    }

    private NoteContext loadContext(long ownerId, String notesId, boolean checkSourceReady) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        String cleanNotesId = notesId == null ? "" : notesId.trim();
        if (cleanNotesId.isEmpty() || cleanNotesId.length() > 64) {
            throw ApiError.missing();
        }
        List<Map<String, Object>> noteRows = db.queryForList(
                "SELECT id, owner_id, video_id, source_version, evidence_revision, generation_mode "
                        + "FROM pf_course_note WHERE id=? AND owner_id=?",
                cleanNotesId, ownerId);
        if (noteRows.size() != 1) {
            throw ApiError.missing();
        }
        Map<String, Object> note = noteRows.getFirst();
        String videoId = String.valueOf(note.get("video_id"));
        long noteSourceVersion = ((Number) note.get("source_version")).longValue();
        long noteEvidenceRevision = ((Number) note.getOrDefault("evidence_revision", 1L)).longValue();
        String noteMode = String.valueOf(note.getOrDefault("generation_mode", CourseNotesService.MODE_EXTRACTIVE_LOCAL));

        List<Map<String, Object>> videoRows = db.queryForList(
                "SELECT id, title, status, source_version, evidence_revision, content_sha256, duration_ms "
                        + "FROM pf_public_video WHERE id=?",
                videoId);
        if (videoRows.size() != 1 || !"PUBLISHED".equals(videoRows.getFirst().get("status"))) {
            throw ApiError.missing();
        }
        Map<String, Object> video = videoRows.getFirst();
        long currentSourceVersion = ((Number) video.get("source_version")).longValue();
        long currentEvidenceRevision = ((Number) video.getOrDefault("evidence_revision", 1L)).longValue();
        long durationMs = ((Number) video.get("duration_ms")).longValue();
        String videoTitle = String.valueOf(video.get("title"));
        String contentSha = String.valueOf(video.get("content_sha256"));

        if (checkSourceReady) {
            Boolean pending = db.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM pf_video_unit
                                   WHERE video_id=? AND source_version=? AND modality='NARRATION'
                                     AND status IN ('PENDING','RUNNING','FAILED'))
                        OR EXISTS (SELECT 1 FROM pf_job WHERE subject_kind='PUBLIC_VIDEO' AND operation='VIDEO_ASR'
                                   AND media_id=? AND media_version=? AND status IN ('QUEUED','RUNNING'))
                    """, Boolean.class, videoId, currentSourceVersion, videoId, currentSourceVersion);
            if (Boolean.TRUE.equals(pending)) {
                throw ApiError.conflict("NOTES_SOURCE_NOT_READY");
            }
        }

        List<Map<String, Object>> chapterRows = db.queryForList(
                "SELECT chapter_no, title, start_ms, end_ms, unit_count, current_rev, revision_count, "
                        + "instruction_text, status, generation_mode, fallback_reason, result_json "
                        + "FROM pf_course_note_chapter WHERE notes_id=? ORDER BY chapter_no ASC",
                cleanNotesId);
        List<ExistingChapter> oldChapters = new ArrayList<>(chapterRows.size());
        for (Map<String, Object> row : chapterRows) {
            oldChapters.add(new ExistingChapter(
                    ((Number) row.get("chapter_no")).intValue(),
                    String.valueOf(row.get("title")),
                    ((Number) row.get("start_ms")).longValue(),
                    ((Number) row.get("end_ms")).longValue(),
                    row.get("unit_count") instanceof Number n ? n.intValue() : -1,
                    ((Number) row.get("current_rev")).intValue(),
                    ((Number) row.get("revision_count")).intValue(),
                    row.get("instruction_text") == null ? null : String.valueOf(row.get("instruction_text")),
                    String.valueOf(row.get("status")),
                    String.valueOf(row.getOrDefault("generation_mode", CourseNotesService.MODE_EXTRACTIVE_LOCAL)),
                    row.get("fallback_reason") == null ? null : String.valueOf(row.get("fallback_reason")),
                    row.get("result_json") == null ? "{}" : String.valueOf(row.get("result_json"))));
        }

        List<ChapterPlanner.NarrationUnit> latestUnits = courseNotes.loadNarrationUnits(videoId, currentSourceVersion);
        ChapterPlanner.Plan latestPlan = ChapterPlanner.plan(
                videoId, currentSourceVersion, contentSha, durationMs, latestUnits);
        ImpactAnalysis analysis = analyzeImpact(oldChapters, null, latestPlan, mapper);

        return new NoteContext(
                cleanNotesId,
                ownerId,
                videoId,
                videoTitle,
                contentSha,
                durationMs,
                noteSourceVersion,
                currentSourceVersion,
                noteEvidenceRevision,
                currentEvidenceRevision,
                noteMode,
                List.copyOf(oldChapters),
                latestPlan,
                analysis);
    }

    private PreparedChapterRow recomputeSingleChapter(
            long ownerId,
            String videoTitle,
            ChapterPlanner.PlannedChapter chapter,
            String requestedMode) {
        if (CourseNotesService.MODE_MODEL_GENERATED.equals(requestedMode) && !chapter.units().isEmpty()) {
            CourseNotesModelGateway.ChapterResult modelRes = courseNotes.generateModelChapter(
                    ownerId, videoTitle, chapter, null);
            if (modelRes.generated()) {
                Map<String, Object> payload = new LinkedHashMap<>(modelRes.payload());
                payload.put("source_units", CourseNotesService.buildSourceUnitFingerprints(chapter.units()));
                return new PreparedChapterRow(
                        chapter.chapterNo(),
                        chapter.startMs(),
                        chapter.endMs(),
                        chapter.units().size(),
                        chapter.unitsDigest(),
                        1,
                        0,
                        "READY",
                        modelRes.title(),
                        null,
                        courseNotes.writeJson(payload),
                        CourseNotesService.MODE_MODEL_GENERATED,
                        null);
            }
            CourseNotesService.ChapterOutput fallback = courseNotes.synthesizeChapter(videoTitle, chapter, null);
            return new PreparedChapterRow(
                    chapter.chapterNo(),
                    chapter.startMs(),
                    chapter.endMs(),
                    chapter.units().size(),
                    chapter.unitsDigest(),
                    1,
                    0,
                    fallback.status(),
                    fallback.title(),
                    null,
                    courseNotes.writeJson(fallback.payload()),
                    CourseNotesService.MODE_EXTRACTIVE_LOCAL,
                    modelRes.fallbackReason());
        }
        CourseNotesService.ChapterOutput local = courseNotes.synthesizeChapter(videoTitle, chapter, null);
        return new PreparedChapterRow(
                chapter.chapterNo(),
                chapter.startMs(),
                chapter.endMs(),
                chapter.units().size(),
                chapter.unitsDigest(),
                1,
                0,
                local.status(),
                local.title(),
                null,
                courseNotes.writeJson(local.payload()),
                CourseNotesService.MODE_EXTRACTIVE_LOCAL,
                null);
    }

    private Map<Integer, ExistingChapter> mapUnalignedManualChapters(
            List<ExistingChapter> oldChapters,
            Map<Integer, ChapterImpact> impactByOldNo,
            List<ChapterPlanner.PlannedChapter> newChapters,
            Map<Integer, ChapterImpact> impactByMatchedNewNo) {
        Map<Integer, ExistingChapter> result = new HashMap<>();
        Set<Integer> reservedNewNos = new HashSet<>(impactByMatchedNewNo.keySet());
        for (ExistingChapter oldCh : oldChapters) {
            if (oldCh.revisionCount() <= 0) {
                continue;
            }
            ChapterImpact imp = impactByOldNo.get(oldCh.chapterNo());
            if (imp != null && imp.matchedNewChapterNo() != null) {
                continue;
            }
            ChapterPlanner.PlannedChapter best = null;
            long bestOverlap = -1L;
            for (ChapterPlanner.PlannedChapter candidate : newChapters) {
                if (reservedNewNos.contains(candidate.chapterNo())) {
                    continue;
                }
                long overlap = Math.max(0L,
                        Math.min(oldCh.endMs(), candidate.endMs()) - Math.max(oldCh.startMs(), candidate.startMs()));
                if (overlap > bestOverlap) {
                    bestOverlap = overlap;
                    best = candidate;
                }
            }
            if (best != null) {
                reservedNewNos.add(best.chapterNo());
                result.put(best.chapterNo(), oldCh);
            }
        }
        return result;
    }

    private String markPayloadMetadata(String rawJson, String field, boolean value) {
        try {
            JsonNode tree = mapper.readTree(rawJson == null || rawJson.isBlank() ? "{}" : rawJson);
            ObjectNode root = tree.isObject() ? (ObjectNode) tree : mapper.createObjectNode();
            root.put(field, value);
            return mapper.writeValueAsString(root);
        } catch (Exception ex) {
            throw new IllegalStateException("failed to mark chapter metadata", ex);
        }
    }

    @Nullable
    private static ChapterPlanner.PlannedChapter findBoundaryMatch(
            ExistingChapter oldCh,
            List<ChapterPlanner.PlannedChapter> newChapters) {
        ChapterPlanner.PlannedChapter best = null;
        long bestDelta = Long.MAX_VALUE;
        for (ChapterPlanner.PlannedChapter candidate : newChapters) {
            long startDelta = Math.abs(candidate.startMs() - oldCh.startMs());
            long endDelta = Math.abs(candidate.endMs() - oldCh.endMs());
            if (startDelta <= BOUNDARY_DRIFT_TOLERANCE_MS && endDelta <= BOUNDARY_DRIFT_TOLERANCE_MS) {
                long totalDelta = startDelta + endDelta;
                if (totalDelta < bestDelta) {
                    bestDelta = totalDelta;
                    best = candidate;
                }
            }
        }
        return best;
    }

    private static List<UnitFingerprint> resolveOldFingerprints(
            ExistingChapter oldCh,
            boolean isLastChapter,
            @Nullable List<ChapterPlanner.NarrationUnit> oldUnits,
            ObjectMapper mapper) {
        if (oldUnits != null) {
            List<ChapterPlanner.NarrationUnit> slice = new ArrayList<>();
            for (ChapterPlanner.NarrationUnit u : oldUnits) {
                if (u.startMs() >= oldCh.startMs()
                        && (isLastChapter ? u.startMs() <= oldCh.endMs() : u.startMs() < oldCh.endMs())) {
                    slice.add(u);
                }
            }
            slice.sort(Comparator.comparingLong(ChapterPlanner.NarrationUnit::startMs)
                    .thenComparingLong(ChapterPlanner.NarrationUnit::segmentId));
            List<UnitFingerprint> fps = new ArrayList<>(slice.size());
            for (ChapterPlanner.NarrationUnit u : slice) {
                String rawText = u.text() == null ? "" : u.text();
                String rawSha = (u.textSha256() == null || u.textSha256().isBlank())
                        ? ChapterPlanner.sha256(rawText)
                        : u.textSha256();
                fps.add(new UnitFingerprint(
                        u.startMs(),
                        u.endMs(),
                        normalizeOrigin(u.origin()),
                        rawSha,
                        ChapterPlanner.sha256(normalizeText(rawText))));
            }
            return fps;
        }
        return extractStoredFingerprints(oldCh.resultJson(), mapper);
    }

    private static List<UnitFingerprint> extractStoredFingerprints(String rawJson, ObjectMapper mapper) {
        if (rawJson == null || rawJson.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = mapper.readTree(rawJson);
            JsonNode arr = root.path("source_units");
            if (!arr.isArray() || arr.isEmpty()) {
                return List.of();
            }
            List<UnitFingerprint> fps = new ArrayList<>(arr.size());
            for (JsonNode item : arr) {
                if (!item.isObject()) {
                    continue;
                }
                String normSha = item.hasNonNull("normalized_text_sha256")
                        ? item.path("normalized_text_sha256").asText()
                        : null;
                fps.add(new UnitFingerprint(
                        item.path("start_ms").asLong(0L),
                        item.path("end_ms").asLong(0L),
                        normalizeOrigin(item.path("origin").asText("UNKNOWN")),
                        item.path("text_sha256").asText(""),
                        normSha));
            }
            return fps;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    @Nullable
    private static String detectTextOrSequenceChange(
            ExistingChapter oldCh,
            List<UnitFingerprint> oldFingerprints,
            List<CitationRef> citations,
            List<ChapterPlanner.NarrationUnit> newUnits) {
        if (oldCh.unitCount() >= 0 && oldCh.unitCount() != newUnits.size()) {
            return "章内字幕数量由 " + oldCh.unitCount() + " 条变更为 " + newUnits.size() + " 条";
        }
        if (!oldFingerprints.isEmpty()) {
            if (oldFingerprints.size() != newUnits.size()) {
                return "章内字幕序列长度发生变化";
            }
            for (int i = 0; i < oldFingerprints.size(); i++) {
                UnitFingerprint oldFp = oldFingerprints.get(i);
                ChapterPlanner.NarrationUnit newUnit = newUnits.get(i);
                String newOrigin = normalizeOrigin(newUnit.origin());
                if (!oldFp.origin().equals(newOrigin)) {
                    return "第 " + (i + 1) + " 条字幕来源由 " + oldFp.origin() + " 变更为 " + newOrigin;
                }
                String newNormSha = ChapterPlanner.sha256(normalizeText(newUnit.text()));
                if (oldFp.normalizedTextSha256() != null && !oldFp.normalizedTextSha256().isBlank()) {
                    if (!oldFp.normalizedTextSha256().equals(newNormSha)) {
                        return "章内第 " + (i + 1) + " 条字幕文字发生修订";
                    }
                } else {
                    String newRawSha = (newUnit.textSha256() == null || newUnit.textSha256().isBlank())
                            ? ChapterPlanner.sha256(newUnit.text())
                            : newUnit.textSha256();
                    if (!oldFp.textSha256().equals(newRawSha)) {
                        return "章内第 " + (i + 1) + " 条字幕文字发生修订";
                    }
                }
            }
            return null;
        }
        // Fallback for legacy notes without stored source_units: check every stored citation against new units.
        for (CitationRef cite : citations) {
            boolean hasExactMatch = false;
            boolean hasNearbyDifferentText = false;
            for (ChapterPlanner.NarrationUnit u : newUnits) {
                if (originMatches(cite, u) && quoteMatches(cite, u)) {
                    hasExactMatch = true;
                    break;
                }
                if (Math.abs(u.startMs() - cite.startMs()) <= BOUNDARY_DRIFT_TOLERANCE_MS) {
                    hasNearbyDifferentText = true;
                }
            }
            if (!hasExactMatch && hasNearbyDifferentText) {
                return "原引文对应时间窗内的字幕文本或来源已变更";
            }
        }
        return null;
    }

    private record RebindOutcome(
            int rebindableCount,
            int ambiguousCount,
            boolean segmentIdsChanged,
            Map<String, ChapterPlanner.NarrationUnit> rebindMap) {}

    private static RebindOutcome evaluateCitationRebind(
            List<CitationRef> citations,
            List<ChapterPlanner.NarrationUnit> newUnits) {
        int rebindable = 0;
        int ambiguous = 0;
        boolean segmentIdsChanged = false;
        Map<String, ChapterPlanner.NarrationUnit> rebindMap = new LinkedHashMap<>();

        for (CitationRef cite : citations) {
            List<ChapterPlanner.NarrationUnit> matches = new ArrayList<>();
            for (ChapterPlanner.NarrationUnit u : newUnits) {
                if (originMatches(cite, u) && quoteMatches(cite, u)) {
                    matches.add(u);
                }
            }
            if (matches.isEmpty()) {
                ambiguous++;
                continue;
            }
            matches.sort(Comparator
                    .comparingLong((ChapterPlanner.NarrationUnit u) -> Math.abs(u.startMs() - cite.startMs()))
                    .thenComparingLong(ChapterPlanner.NarrationUnit::startMs)
                    .thenComparingLong(ChapterPlanner.NarrationUnit::segmentId));
            ChapterPlanner.NarrationUnit best = matches.getFirst();
            long bestOffset = Math.abs(best.startMs() - cite.startMs());

            if (matches.size() == 1) {
                if (bestOffset > AMBIGUOUS_OFFSET_MS) {
                    ambiguous++;
                } else {
                    rebindable++;
                    rebindMap.put(cite.key(), best);
                    if (best.segmentId() != cite.segmentId()) {
                        segmentIdsChanged = true;
                    }
                }
            } else {
                ChapterPlanner.NarrationUnit second = matches.get(1);
                long secondOffset = Math.abs(second.startMs() - cite.startMs());
                if (bestOffset > AMBIGUOUS_OFFSET_MS || bestOffset == secondOffset) {
                    ambiguous++;
                } else {
                    rebindable++;
                    rebindMap.put(cite.key(), best);
                    if (best.segmentId() != cite.segmentId()) {
                        segmentIdsChanged = true;
                    }
                }
            }
        }
        return new RebindOutcome(rebindable, ambiguous, segmentIdsChanged, Map.copyOf(rebindMap));
    }

    public static List<CitationRef> extractCitations(String rawResultJson, ObjectMapper mapper) {
        if (rawResultJson == null || rawResultJson.isBlank()) {
            return List.of();
        }
        ObjectMapper effectiveMapper = mapper == null ? new ObjectMapper() : mapper;
        try {
            JsonNode root = effectiveMapper.readTree(rawResultJson);
            List<CitationRef> refs = new ArrayList<>();
            for (String section : CITATION_SECTIONS) {
                JsonNode items = root.path(section);
                if (!items.isArray()) {
                    continue;
                }
                for (JsonNode item : items) {
                    JsonNode cites = item.path("citations");
                    if (!cites.isArray()) {
                        continue;
                    }
                    for (JsonNode c : cites) {
                        if (c.isObject()) {
                            refs.add(parseCitationNode(c));
                        }
                    }
                }
            }
            return List.copyOf(refs);
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private static CitationRef parseCitationNode(JsonNode node) {
        return new CitationRef(
                node.path("segment_id").asLong(-1L),
                node.hasNonNull("unit_id") ? node.path("unit_id").asText() : null,
                node.path("start_ms").asLong(0L),
                node.path("end_ms").asLong(0L),
                node.hasNonNull("origin") ? node.path("origin").asText() : null,
                node.hasNonNull("time_precision") ? node.path("time_precision").asText() : null,
                node.path("quote").asText(""));
    }

    private static boolean originMatches(CitationRef cite, ChapterPlanner.NarrationUnit unit) {
        String citeOrigin = normalizeOrigin(cite.origin());
        if ("UNKNOWN".equals(citeOrigin)) {
            return true;
        }
        return citeOrigin.equals(normalizeOrigin(unit.origin()));
    }

    private static boolean quoteMatches(CitationRef cite, ChapterPlanner.NarrationUnit unit) {
        String normQuote = normalizeText(cite.quote());
        if (normQuote.isEmpty()) {
            return false;
        }
        String clippedNew = normalizeText(clipText(unit.text(), 120));
        if (normQuote.equals(clippedNew)) {
            return true;
        }
        String fullNew = normalizeText(unit.text());
        return normQuote.equals(fullNew);
    }

    public static String normalizeText(@Nullable String text) {
        if (text == null) {
            return "";
        }
        return Normalizer.normalize(text, Normalizer.Form.NFKC)
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static String normalizeOrigin(@Nullable String origin) {
        return VideoSegmentOrigin.wire(origin == null ? "" : origin);
    }

    private static String clipText(@Nullable String text, int maxChars) {
        if (text == null) {
            return "";
        }
        String clean = text.strip();
        return clean.length() <= maxChars ? clean : clean.substring(0, maxChars - 1) + "…";
    }

    private static double round4(double value) {
        return Math.round(value * 10_000.0) / 10_000.0;
    }
}
