package dev.pitayaflow.backend.notes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.VideoSegmentOrigin;
import dev.pitayaflow.backend.UtcTimestamps;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deterministic chapter-planned course notes service ({@code PF-LV-16} core closure).
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Strictly reads only {@code source_type='NARRATION'} units of the current published version;
 *       audience danmu/comments/interaction segments never enter course notes.</li>
 *   <li>Every key point, self-test item, and pitfall item is anchored to real stored segment IDs and
 *       database timestamps ({@code start_ms}, {@code end_ms}, {@code quote}) — never fabricated times.</li>
 *   <li>Single-chapter revision updates ONLY the target chapter row ({@code current_rev + 1}), leaving
 *       all sibling chapters untouched.</li>
 *   <li>Per-user isolation (non-owner receives 404), automatic read-only {@code STALE} detection on
 *       video version replacement, and honest {@code generation_mode = EXTRACTIVE_LOCAL} labeling.</li>
 * </ul>
 */
@Service
public final class CourseNotesService {
    public static final String MODE_EXTRACTIVE_LOCAL = "EXTRACTIVE_LOCAL";
    public static final String MODE_MODEL_GENERATED = "MODEL_GENERATED";
    public static final int MAX_CHAPTER_REVISIONS = 3;
    public static final int MAX_INSTRUCTION_CHARS = 200;

    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]");
    private static final Pattern MISTAKE_HINT = Pattern.compile("注意|易错|避免|不要|千万|陷阱|坑|区别|不能|禁止|超时|死锁|并发|边界|泄露");
    private static final Pattern QUESTION_HINT = Pattern.compile("为什么|如何|怎么|原理|机制|区别|流程|步骤|条件|算法|复杂度");

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final CourseNotesModelGateway modelGateway;

    @Autowired
    public CourseNotesService(JdbcTemplate db, TransactionTemplate tx, ObjectMapper mapper,
            CourseNotesModelGateway modelGateway) {
        this.db = db;
        this.tx = tx;
        this.mapper = mapper == null ? new ObjectMapper() : mapper;
        this.modelGateway = modelGateway;
    }

    public CourseNotesService(JdbcTemplate db, TransactionTemplate tx, ObjectMapper mapper) {
        this(db, tx, mapper, null);
    }

    public Map<String, Object> generate(long ownerId, String videoId, long expectedSourceVersion) {
        return generate(ownerId, videoId, expectedSourceVersion, MODE_EXTRACTIVE_LOCAL);
    }

    public Map<String, Object> generate(long ownerId, String videoId, long expectedSourceVersion,
            @Nullable String generationMode) {
        String mode = normalizeMode(generationMode);
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        String cleanVideoId = videoId == null ? "" : videoId.trim();
        if (cleanVideoId.isEmpty() || cleanVideoId.length() > 64) {
            throw ApiError.missing();
        }
        if (MODE_MODEL_GENERATED.equals(mode)) {
            return generateModel(ownerId, cleanVideoId, expectedSourceVersion);
        }
        var inserting = new AtomicReference<PlanKey>();
        try {
            return tx.execute(status -> generateLocked(ownerId, cleanVideoId, expectedSourceVersion, inserting));
        } catch (DuplicateKeyException race) {
            // Roll back the losing INSERT before reading the winner in a fresh MySQL snapshot.
            PlanKey key = inserting.get();
            if (key == null) throw race;
            return tx.execute(status -> {
                String id = findPlan(key).orElseThrow(() -> ApiError.conflict("NOTES_SOURCE_NOT_READY"));
                return buildNoteView(ownerId, id);
            });
        }
    }

    private record PlanKey(long ownerId, String videoId, long sourceVersion, String digest) {}

    static String evidenceDigest(String planDigest, long evidenceRevision) {
        return ChapterPlanner.sha256((planDigest == null ? "" : planDigest) + "|evidence_revision=" + evidenceRevision);
    }

    private Optional<String> findPlan(PlanKey key) {
        return db.queryForList("SELECT id FROM pf_course_note WHERE owner_id=? AND video_id=? AND source_version=? AND plan_digest=?",
                String.class, key.ownerId(), key.videoId(), key.sourceVersion(), key.digest()).stream().findFirst();
    }

    private Map<String, Object> generateLocked(long ownerId, String cleanVideoId, long expectedSourceVersion,
                                                AtomicReference<PlanKey> inserting) {
        List<Map<String, Object>> vrows = db.queryForList(
                "SELECT id, title, status, source_version, evidence_revision, content_sha256, duration_ms "
                        + "FROM pf_public_video WHERE id=? FOR SHARE",
                cleanVideoId);
        if (vrows.size() != 1 || !"PUBLISHED".equals(vrows.getFirst().get("status"))) {
            throw ApiError.missing();
        }
        Map<String, Object> video = vrows.getFirst();
        long currentVersion = ((Number) video.get("source_version")).longValue();
        if (expectedSourceVersion > 0 && currentVersion != expectedSourceVersion) {
            throw ApiError.conflict("video source version changed");
        }
        long durationMs = ((Number) video.get("duration_ms")).longValue();
        String contentSha = String.valueOf(video.get("content_sha256"));
        String videoTitle = String.valueOf(video.get("title"));
        long evidenceRevision = ((Number) video.getOrDefault("evidence_revision", 1L)).longValue();

        // A newly queued ASR job may not have written its coverage row yet.
        Boolean pending = db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM pf_video_unit
                               WHERE video_id=? AND source_version=? AND modality='NARRATION'
                                 AND status IN ('PENDING','RUNNING','FAILED'))
                    OR EXISTS (SELECT 1 FROM pf_job WHERE subject_kind='PUBLIC_VIDEO' AND operation='VIDEO_ASR'
                               AND media_id=? AND media_version=? AND status IN ('QUEUED','RUNNING'))
                """, Boolean.class, cleanVideoId, currentVersion, cleanVideoId, currentVersion);
        if (Boolean.TRUE.equals(pending)) throw ApiError.conflict("NOTES_SOURCE_NOT_READY");

        List<ChapterPlanner.NarrationUnit> units = loadNarrationUnits(cleanVideoId, currentVersion);
        ChapterPlanner.Plan plan = ChapterPlanner.plan(
                cleanVideoId, currentVersion, contentSha, durationMs, units);

        PlanKey key = new PlanKey(ownerId, cleanVideoId, currentVersion, evidenceDigest(plan.planDigest(), evidenceRevision));
        var existing = findPlan(key);
        if (existing.isPresent()) return buildNoteView(ownerId, existing.get());

        String notesId = UUID.randomUUID().toString();
        String noteStatus = plan.chapters().isEmpty() ? "NO_EVIDENCE" : "READY";
        inserting.set(key);
        db.update(
                "INSERT INTO pf_course_note("
                        + "id, owner_id, video_id, source_version, content_sha256, plan_rule, "
                        + "plan_digest, generation_mode, status, row_version, evidence_revision) "
                        + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)",
                notesId, ownerId, cleanVideoId, currentVersion, contentSha,
                plan.planRule(), key.digest(), MODE_EXTRACTIVE_LOCAL, noteStatus, evidenceRevision);
        inserting.set(null);

        for (ChapterPlanner.PlannedChapter chapter : plan.chapters()) {
            ChapterOutput output = synthesizeChapter(videoTitle, chapter, null);
            db.update(
                    "INSERT INTO pf_course_note_chapter("
                            + "notes_id, chapter_no, start_ms, end_ms, unit_count, units_digest, "
                            + "current_rev, revision_count, status, title, instruction_text, result_json, generation_mode, fallback_reason) "
                            + "VALUES(?, ?, ?, ?, ?, ?, 1, 0, ?, ?, NULL, ?, ?, NULL)",
                    notesId,
                    chapter.chapterNo(),
                    chapter.startMs(),
                    chapter.endMs(),
                    chapter.units().size(),
                    chapter.unitsDigest(),
                    output.status(),
                    output.title(),
                    writeJson(output.payload()),
                    MODE_EXTRACTIVE_LOCAL);
        }
        return buildNoteView(ownerId, notesId);
    }

    private record GenerationSnapshot(String videoId, long sourceVersion, String videoTitle, String contentSha,
            long durationMs, ChapterPlanner.Plan plan, long evidenceRevision) {}

    private record StoredChapter(ChapterPlanner.PlannedChapter chapter, String status, String title,
            Map<String, Object> payload, String mode, @Nullable String fallbackReason) {}

    private Map<String, Object> generateModel(long ownerId, String videoId, long expectedSourceVersion) {
        GenerationSnapshot snapshot = tx.execute(status -> readSnapshot(videoId, expectedSourceVersion));
        PlanKey existingKey = new PlanKey(ownerId, snapshot.videoId(), snapshot.sourceVersion(),
                evidenceDigest(snapshot.plan().planDigest(), snapshot.evidenceRevision()));
        Optional<Map<String, Object>> alreadyModel = tx.execute(status -> {
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT id, generation_mode FROM pf_course_note WHERE owner_id=? AND video_id=? AND source_version=? AND plan_digest=?",
                    existingKey.ownerId(), existingKey.videoId(), existingKey.sourceVersion(), existingKey.digest());
            if (rows.size() == 1 && MODE_MODEL_GENERATED.equals(rows.getFirst().get("generation_mode"))) {
                return Optional.of(buildNoteView(ownerId, String.valueOf(rows.getFirst().get("id"))));
            }
            return Optional.empty();
        });
        if (alreadyModel != null && alreadyModel.isPresent()) return alreadyModel.get();
        List<StoredChapter> chapters = new ArrayList<>();
        String noteFallback = null;
        boolean generated = false;
        for (ChapterPlanner.PlannedChapter chapter : snapshot.plan().chapters()) {
            if (chapter.units().isEmpty()) {
                ChapterOutput empty = synthesizeChapter(snapshot.videoTitle(), chapter, null);
                chapters.add(new StoredChapter(chapter, empty.status(), empty.title(), empty.payload(), MODE_EXTRACTIVE_LOCAL, null));
                continue;
            }
            CourseNotesModelGateway.ChapterResult result = modelGateway == null
                    ? new CourseNotesModelGateway.ChapterResult(false, "", Map.of(), CourseNotesModelGateway.REASON_UNCONFIGURED)
                    : modelGateway.generate(ownerId, snapshot.videoTitle(), chapter, null);
            if (result.generated()) {
                generated = true;
                chapters.add(new StoredChapter(chapter, "READY", result.title(), result.payload(), MODE_MODEL_GENERATED, null));
            } else {
                String reason = result.fallbackReason();
                if (noteFallback == null) noteFallback = reason;
                ChapterOutput local = synthesizeChapter(snapshot.videoTitle(), chapter, null);
                chapters.add(new StoredChapter(chapter, local.status(), local.title(), local.payload(), MODE_EXTRACTIVE_LOCAL, reason));
            }
        }
        final boolean anyGenerated = generated;
        final String noteFallbackReason = noteFallback;
        AtomicReference<PlanKey> inserting = new AtomicReference<>();
        try {
            return tx.execute(status -> saveGenerated(ownerId, snapshot, chapters, anyGenerated, noteFallbackReason, inserting));
        } catch (DuplicateKeyException race) {
            PlanKey key = inserting.get();
            if (key == null) throw race;
            return tx.execute(status -> {
                String id = findPlan(key).orElseThrow(() -> ApiError.conflict("NOTES_SOURCE_NOT_READY"));
                return buildNoteView(ownerId, id);
            });
        }
    }

    private GenerationSnapshot readSnapshot(String videoId, long expectedSourceVersion) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT title, status, source_version, evidence_revision, content_sha256, duration_ms FROM pf_public_video WHERE id=? FOR SHARE",
                videoId);
        if (rows.size() != 1 || !"PUBLISHED".equals(rows.getFirst().get("status"))) throw ApiError.missing();
        Map<String, Object> video = rows.getFirst();
        long version = ((Number) video.get("source_version")).longValue();
        if (expectedSourceVersion > 0 && version != expectedSourceVersion) throw ApiError.conflict("video source version changed");
        Boolean pending = db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM pf_video_unit WHERE video_id=? AND source_version=?
                               AND modality='NARRATION' AND status IN ('PENDING','RUNNING','FAILED'))
                    OR EXISTS (SELECT 1 FROM pf_job WHERE subject_kind='PUBLIC_VIDEO' AND operation='VIDEO_ASR'
                               AND media_id=? AND media_version=? AND status IN ('QUEUED','RUNNING'))
                """, Boolean.class, videoId, version, videoId, version);
        if (Boolean.TRUE.equals(pending)) throw ApiError.conflict("NOTES_SOURCE_NOT_READY");
        long evidenceRevision = ((Number) video.getOrDefault("evidence_revision", 1L)).longValue();
        List<ChapterPlanner.NarrationUnit> units = loadNarrationUnits(videoId, version);
        ChapterPlanner.Plan plan = ChapterPlanner.plan(videoId, version, String.valueOf(video.get("content_sha256")),
                ((Number) video.get("duration_ms")).longValue(), units);
        return new GenerationSnapshot(videoId, version, String.valueOf(video.get("title")),
                String.valueOf(video.get("content_sha256")), ((Number) video.get("duration_ms")).longValue(), plan, evidenceRevision);
    }

    private Map<String, Object> saveGenerated(long ownerId, GenerationSnapshot snapshot, List<StoredChapter> chapters,
            boolean generated, @Nullable String fallbackReason, AtomicReference<PlanKey> inserting) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT status, source_version FROM pf_public_video WHERE id=? FOR SHARE", snapshot.videoId());
        if (rows.size() != 1 || !"PUBLISHED".equals(rows.getFirst().get("status"))) throw ApiError.missing();
        long current = ((Number) rows.getFirst().get("source_version")).longValue();
        if (current != snapshot.sourceVersion()) throw ApiError.conflict("video source version changed");
        PlanKey key = new PlanKey(ownerId, snapshot.videoId(), snapshot.sourceVersion(),
                evidenceDigest(snapshot.plan().planDigest(), snapshot.evidenceRevision()));
        Optional<String> existing = findPlan(key);
        if (existing.isPresent()) {
            String existingId = existing.get();
            if (generated) {
                for (StoredChapter item : chapters) {
                    if (MODE_MODEL_GENERATED.equals(item.mode())) {
                        db.update("UPDATE pf_course_note_chapter SET status=?, title=?, result_json=?, generation_mode=?, fallback_reason=NULL, updated_at=NOW(3) "
                                        + "WHERE notes_id=? AND chapter_no=? AND revision_count=0 AND generation_mode='EXTRACTIVE_LOCAL'",
                                item.status(), item.title(), writeJson(item.payload()), MODE_MODEL_GENERATED, existingId, item.chapter().chapterNo());
                    }
                }
                db.update("UPDATE pf_course_note SET generation_mode=?, fallback_reason=?, row_version=row_version+1, updated_at=NOW(3) WHERE id=?",
                        MODE_MODEL_GENERATED, fallbackReason, existingId);
            }
            return buildNoteView(ownerId, existingId);
        }
        String notesId = UUID.randomUUID().toString();
        String mode = generated ? MODE_MODEL_GENERATED : MODE_EXTRACTIVE_LOCAL;
        String status = snapshot.plan().chapters().isEmpty() ? "NO_EVIDENCE" : "READY";
        inserting.set(key);
        db.update("INSERT INTO pf_course_note(id, owner_id, video_id, source_version, content_sha256, plan_rule, plan_digest, generation_mode, fallback_reason, status, row_version, evidence_revision) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)",
                notesId, ownerId, snapshot.videoId(), snapshot.sourceVersion(), snapshot.contentSha(), snapshot.plan().planRule(), key.digest(), mode, fallbackReason, status, snapshot.evidenceRevision());
        inserting.set(null);
        for (StoredChapter item : chapters) {
            Map<String, Object> storedPayload = new LinkedHashMap<>(item.payload());
            if (!storedPayload.containsKey("source_units")) {
                storedPayload.put("source_units", buildSourceUnitFingerprints(item.chapter().units()));
            }
            db.update("INSERT INTO pf_course_note_chapter(notes_id, chapter_no, start_ms, end_ms, unit_count, units_digest, current_rev, revision_count, status, title, instruction_text, result_json, generation_mode, fallback_reason) VALUES(?, ?, ?, ?, ?, ?, 1, 0, ?, ?, NULL, ?, ?, ?)",
                    notesId, item.chapter().chapterNo(), item.chapter().startMs(), item.chapter().endMs(), item.chapter().units().size(), item.chapter().unitsDigest(),
                    item.status(), item.title(), writeJson(storedPayload), item.mode(), item.fallbackReason());
        }
        return buildNoteView(ownerId, notesId);
    }

    @Nullable
    public Map<String, Object> latestForVideo(long ownerId, String videoId) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        String cleanVideoId = videoId == null ? "" : videoId.trim();
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT n.id FROM pf_course_note n "
                        + "JOIN pf_public_video v ON v.id = n.video_id "
                        + "WHERE n.owner_id=? AND n.video_id=? AND v.status='PUBLISHED' "
                        + "ORDER BY n.source_version DESC, n.updated_at DESC LIMIT 1",
                ownerId, cleanVideoId);
        if (rows.isEmpty()) {
            return null;
        }
        return buildNoteView(ownerId, String.valueOf(rows.getFirst().get("id")));
    }

    public Map<String, Object> detail(long ownerId, String notesId) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        return buildNoteView(ownerId, notesId);
    }

    /**
     * Local single-chapter revision: recalculates and updates ONLY {@code chapterNo} while keeping
     * every sibling chapter's {@code current_rev}, {@code revision_count}, and {@code result_json}
     * untouched.
     */
    public Map<String, Object> reviseChapter(
            long ownerId,
            String notesId,
            int chapterNo,
            @Nullable String instruction) {
        return reviseChapter(ownerId, notesId, chapterNo, instruction, MODE_EXTRACTIVE_LOCAL);
    }

    public Map<String, Object> reviseChapter(
            long ownerId,
            String notesId,
            int chapterNo,
            @Nullable String instruction,
            @Nullable String generationMode) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        String mode = normalizeMode(generationMode);
        if (chapterNo < 1 || chapterNo > ChapterPlanner.DEFAULT_MAX_CHAPTERS) {
            throw ApiError.bad("invalid chapter_no");
        }
        String cleanInstruction = instruction == null ? "" : instruction.strip();
        if (cleanInstruction.codePointCount(0, cleanInstruction.length()) > MAX_INSTRUCTION_CHARS
                || CONTROL_CHARS.matcher(cleanInstruction).find()) {
            throw ApiError.bad("invalid chapter instruction");
        }
        String effectiveInstruction = cleanInstruction.isEmpty() ? null : cleanInstruction;

        if (MODE_MODEL_GENERATED.equals(mode)) {
            return reviseModelChapter(ownerId, notesId, chapterNo, effectiveInstruction);
        }

        return tx.execute(status -> {
            List<Map<String, Object>> identity = db.queryForList(
                    "SELECT video_id FROM pf_course_note WHERE id=? AND owner_id=?", notesId, ownerId);
            if (identity.size() != 1) {
                throw ApiError.missing();
            }
            String videoId = String.valueOf(identity.getFirst().get("video_id"));
            List<Map<String, Object>> videoRows = db.queryForList(
                    "SELECT title, status AS video_status, source_version AS current_video_version, evidence_revision, duration_ms "
                            + "FROM pf_public_video WHERE id=? FOR SHARE", videoId);
            if (videoRows.size() != 1) {
                throw ApiError.missing();
            }
            List<Map<String, Object>> nrows = db.queryForList(
                    "SELECT id, owner_id, video_id, source_version, evidence_revision FROM pf_course_note WHERE id=? AND owner_id=? FOR UPDATE",
                    notesId, ownerId);
            if (nrows.size() != 1) {
                throw ApiError.missing();
            }
            Map<String, Object> note = nrows.getFirst();
            Map<String, Object> video = videoRows.getFirst();
            if (!"PUBLISHED".equals(video.get("video_status"))) {
                throw ApiError.missing();
            }
            long noteVersion = ((Number) note.get("source_version")).longValue();
            long currentVersion = ((Number) video.get("current_video_version")).longValue();
            long noteEvidenceRevision = ((Number) note.getOrDefault("evidence_revision", 1L)).longValue();
            long currentEvidenceRevision = ((Number) video.getOrDefault("evidence_revision", 1L)).longValue();
            if (noteVersion != currentVersion || noteEvidenceRevision != currentEvidenceRevision) {
                throw ApiError.conflict("NOTES_STALE");
            }
            String videoTitle = String.valueOf(video.get("title"));

            List<Map<String, Object>> crows = db.queryForList(
                    "SELECT chapter_no, start_ms, end_ms, units_digest, current_rev, revision_count "
                            + "FROM pf_course_note_chapter WHERE notes_id=? AND chapter_no=? FOR UPDATE",
                    notesId, chapterNo);
            if (crows.size() != 1) {
                throw ApiError.missing();
            }
            Map<String, Object> chRow = crows.getFirst();
            int revisionCount = ((Number) chRow.get("revision_count")).intValue();
            if (revisionCount >= MAX_CHAPTER_REVISIONS) {
                throw ApiError.conflict("NOTES_REVISION_LIMIT");
            }
            long cStart = ((Number) chRow.get("start_ms")).longValue();
            long cEnd = ((Number) chRow.get("end_ms")).longValue();
            String unitsDigest = String.valueOf(chRow.get("units_digest"));

            Integer totalChapters = db.queryForObject(
                    "SELECT COUNT(*) FROM pf_course_note_chapter WHERE notes_id=?",
                    Integer.class, notesId);
            boolean isLast = totalChapters != null && chapterNo == totalChapters;
            List<ChapterPlanner.NarrationUnit> allUnits = loadNarrationUnits(videoId, noteVersion);
            List<ChapterPlanner.NarrationUnit> chapterUnits = allUnits.stream()
                    .filter(u -> u.startMs() >= cStart && (isLast ? u.startMs() <= cEnd : u.startMs() < cEnd))
                    .toList();

            ChapterPlanner.PlannedChapter planned = new ChapterPlanner.PlannedChapter(
                    chapterNo, cStart, cEnd, chapterUnits, unitsDigest);
            ChapterOutput revised = synthesizeChapter(videoTitle, planned, effectiveInstruction);

            db.update(
                    "UPDATE pf_course_note_chapter SET current_rev=current_rev+1, revision_count=revision_count+1, "
                            + "status=?, title=?, instruction_text=?, result_json=?, generation_mode=?, fallback_reason=NULL, updated_at=NOW(3) "
                            + "WHERE notes_id=? AND chapter_no=?",
                    revised.status(),
                    revised.title(),
                    effectiveInstruction,
                    writeJson(revised.payload()),
                    MODE_EXTRACTIVE_LOCAL,
                    notesId,
                    chapterNo);
            db.update(
                    "UPDATE pf_course_note SET row_version=row_version+1, updated_at=NOW(3) WHERE id=?",
                    notesId);
            return buildNoteView(ownerId, notesId);
        });
    }

    private record RevisionSnapshot(String videoId, String videoTitle, long sourceVersion, long evidenceRevision,
            long startMs, long endMs, String unitsDigest, int currentRev, int revisionCount, ChapterPlanner.PlannedChapter chapter) {}

    private Map<String, Object> reviseModelChapter(long ownerId, String notesId, int chapterNo,
            @Nullable String instruction) {
        RevisionSnapshot snapshot = tx.execute(status -> readRevisionSnapshot(ownerId, notesId, chapterNo));
        CourseNotesModelGateway.ChapterResult result = modelGateway == null
                ? new CourseNotesModelGateway.ChapterResult(false, "", Map.of(), CourseNotesModelGateway.REASON_UNCONFIGURED)
                : modelGateway.generate(ownerId, snapshot.videoTitle(), snapshot.chapter(), instruction);
        if (!result.generated()) {
            throw ApiError.serviceUnavailable("course notes model revision failed");
        }
        return tx.execute(status -> {
            List<Map<String, Object>> identity = db.queryForList(
                    "SELECT video_id FROM pf_course_note WHERE id=? AND owner_id=?", notesId, ownerId);
            if (identity.size() != 1) throw ApiError.missing();
            String videoId = String.valueOf(identity.getFirst().get("video_id"));
            List<Map<String, Object>> videoRows = db.queryForList(
                    "SELECT source_version AS current_video_version, evidence_revision, status AS video_status FROM pf_public_video WHERE id=? FOR SHARE",
                    videoId);
            if (videoRows.size() != 1) throw ApiError.missing();
            List<Map<String, Object>> noteRows = db.queryForList(
                    "SELECT source_version, evidence_revision FROM pf_course_note WHERE id=? AND owner_id=? FOR UPDATE", notesId, ownerId);
            if (noteRows.size() != 1) throw ApiError.missing();
            Map<String, Object> note = noteRows.getFirst();
            Map<String, Object> video = videoRows.getFirst();
            if (!"PUBLISHED".equals(video.get("video_status"))) throw ApiError.missing();
            long noteEvidenceRevision = ((Number) note.getOrDefault("evidence_revision", 1L)).longValue();
            long currentEvidenceRevision = ((Number) video.getOrDefault("evidence_revision", 1L)).longValue();
            if (((Number) note.get("source_version")).longValue() != ((Number) video.get("current_video_version")).longValue()
                    || ((Number) note.get("source_version")).longValue() != snapshot.sourceVersion()
                    || noteEvidenceRevision != currentEvidenceRevision
                    || currentEvidenceRevision != snapshot.evidenceRevision()) {
                throw ApiError.conflict("NOTES_STALE");
            }
            List<Map<String, Object>> chapterRows = db.queryForList(
                    "SELECT current_rev, revision_count FROM pf_course_note_chapter WHERE notes_id=? AND chapter_no=? FOR UPDATE",
                    notesId, chapterNo);
            if (chapterRows.size() != 1) throw ApiError.missing();
            Map<String, Object> chapter = chapterRows.getFirst();
            if (((Number) chapter.get("current_rev")).intValue() != snapshot.currentRev()
                    || ((Number) chapter.get("revision_count")).intValue() != snapshot.revisionCount()) {
                throw ApiError.conflict("NOTES_REVISION_CONFLICT");
            }
            if (snapshot.revisionCount() >= MAX_CHAPTER_REVISIONS) throw ApiError.conflict("NOTES_REVISION_LIMIT");
            db.update("UPDATE pf_course_note_chapter SET current_rev=current_rev+1, revision_count=revision_count+1, status='READY', title=?, instruction_text=?, result_json=?, generation_mode=?, fallback_reason=NULL, updated_at=NOW(3) WHERE notes_id=? AND chapter_no=?",
                    result.title(), instruction, writeJson(result.payload()), MODE_MODEL_GENERATED, notesId, chapterNo);
            db.update("UPDATE pf_course_note SET generation_mode=?, fallback_reason=NULL, row_version=row_version+1, updated_at=NOW(3) WHERE id=?", MODE_MODEL_GENERATED, notesId);
            return buildNoteView(ownerId, notesId);
        });
    }

    private RevisionSnapshot readRevisionSnapshot(long ownerId, String notesId, int chapterNo) {
        List<Map<String, Object>> identity = db.queryForList(
                "SELECT video_id FROM pf_course_note WHERE id=? AND owner_id=?", notesId, ownerId);
        if (identity.size() != 1) throw ApiError.missing();
        String videoId = String.valueOf(identity.getFirst().get("video_id"));
        List<Map<String, Object>> videoRows = db.queryForList(
                "SELECT title, status AS video_status, source_version AS current_video_version, evidence_revision FROM pf_public_video WHERE id=? FOR SHARE",
                videoId);
        if (videoRows.size() != 1) throw ApiError.missing();
        List<Map<String, Object>> noteRows = db.queryForList(
                "SELECT video_id, source_version, evidence_revision FROM pf_course_note WHERE id=? AND owner_id=? FOR SHARE",
                notesId, ownerId);
        if (noteRows.size() != 1) throw ApiError.missing();
        Map<String, Object> note = noteRows.getFirst();
        Map<String, Object> video = videoRows.getFirst();
        if (!"PUBLISHED".equals(video.get("video_status"))) throw ApiError.missing();
        long version = ((Number) note.get("source_version")).longValue();
        if (version != ((Number) video.get("current_video_version")).longValue()) throw ApiError.conflict("NOTES_STALE");
        long noteEvidenceRevision = ((Number) note.getOrDefault("evidence_revision", 1L)).longValue();
        long currentEvidenceRevision = ((Number) video.getOrDefault("evidence_revision", 1L)).longValue();
        if (noteEvidenceRevision != currentEvidenceRevision) throw ApiError.conflict("NOTES_STALE");
        List<Map<String, Object>> crows = db.queryForList(
                "SELECT start_ms, end_ms, units_digest, current_rev, revision_count FROM pf_course_note_chapter WHERE notes_id=? AND chapter_no=? FOR SHARE",
                notesId, chapterNo);
        if (crows.size() != 1) throw ApiError.missing();
        Map<String, Object> chapter = crows.getFirst();
        int revisionCount = ((Number) chapter.get("revision_count")).intValue();
        if (revisionCount >= MAX_CHAPTER_REVISIONS) throw ApiError.conflict("NOTES_REVISION_LIMIT");
        long start = ((Number) chapter.get("start_ms")).longValue();
        long end = ((Number) chapter.get("end_ms")).longValue();
        Integer total = db.queryForObject("SELECT COUNT(*) FROM pf_course_note_chapter WHERE notes_id=?", Integer.class, notesId);
        List<ChapterPlanner.NarrationUnit> all = loadNarrationUnits(videoId, version);
        List<ChapterPlanner.NarrationUnit> units = all.stream()
                .filter(u -> u.startMs() >= start && (chapterNo == (total == null ? chapterNo : total) ? u.startMs() <= end : u.startMs() < end))
                .toList();
        ChapterPlanner.PlannedChapter planned = new ChapterPlanner.PlannedChapter(chapterNo, start, end, units, String.valueOf(chapter.get("units_digest")));
        return new RevisionSnapshot(videoId, String.valueOf(video.get("title")), version, currentEvidenceRevision,
                start, end, String.valueOf(chapter.get("units_digest")), ((Number) chapter.get("current_rev")).intValue(), revisionCount, planned);
    }

    List<ChapterPlanner.NarrationUnit> loadNarrationUnits(String videoId, long sourceVersion) {
        return db.query(
                "SELECT id, start_ms, end_ms, source_type, origin, time_precision, text_content, text_sha256 "
                        + "FROM pf_video_segment WHERE video_id=? AND source_version=? "
                        + "AND source_type IN ('NARRATION','VISUAL') "
                        + "AND text_content IS NOT NULL AND TRIM(text_content) <> '' "
                        + "ORDER BY start_ms ASC, id ASC",
                (rs, n) -> {
                    String sourceType = rs.getString("source_type");
                    String origin = VideoSegmentOrigin.wire(rs.getString("origin"));
                    if (!VideoSegmentOrigin.canQuote(sourceType, origin)) return null;
                    String text = rs.getString("text_content") == null ? "" : rs.getString("text_content");
                    String hash = rs.getString("text_sha256");
                    return new ChapterPlanner.NarrationUnit(
                            rs.getLong("id"),
                            rs.getLong("start_ms"),
                            rs.getLong("end_ms"),
                            origin,
                            text,
                            (hash == null || hash.isBlank()) ? ChapterPlanner.sha256(text) : hash,
                            VideoSegmentOrigin.resolveTimePrecision(origin, rs.getString("time_precision")));
                },
                videoId, sourceVersion).stream().filter(unit -> unit != null).toList();
    }

    Map<String, Object> buildNoteView(long ownerId, String notesId) {
        List<Map<String, Object>> nrows = db.queryForList(
                "SELECT n.id, n.owner_id, n.video_id, n.source_version, n.evidence_revision, n.plan_rule, n.plan_digest, "
                        + "n.generation_mode, n.fallback_reason, n.status, n.row_version, n.created_at, n.updated_at, "
                        + "v.title AS video_title, v.status AS video_status, v.source_version AS current_video_version, v.evidence_revision AS current_evidence_revision, "
                        + "v.duration_ms "
                        + "FROM pf_course_note n JOIN pf_public_video v ON v.id = n.video_id "
                        + "WHERE n.id=? AND n.owner_id=?",
                notesId, ownerId);
        if (nrows.size() != 1) {
            throw ApiError.missing();
        }
        Map<String, Object> row = nrows.getFirst();
        if (!"PUBLISHED".equals(row.get("video_status"))) {
            throw ApiError.missing();
        }
        long noteVersion = ((Number) row.get("source_version")).longValue();
        long currentVersion = ((Number) row.get("current_video_version")).longValue();
        long noteEvidenceRevision = ((Number) row.getOrDefault("evidence_revision", 1L)).longValue();
        long currentEvidenceRevision = ((Number) row.getOrDefault("current_evidence_revision", 1L)).longValue();
        boolean stale = noteVersion != currentVersion || noteEvidenceRevision != currentEvidenceRevision;

        List<Map<String, Object>> chapterRows = db.queryForList(
                "SELECT chapter_no, start_ms, end_ms, unit_count, current_rev, revision_count, "
                        + "status, title, instruction_text, result_json, generation_mode, fallback_reason, updated_at "
                        + "FROM pf_course_note_chapter WHERE notes_id=? ORDER BY chapter_no ASC",
                notesId);
        List<Map<String, Object>> chapters = new ArrayList<>(chapterRows.size());
        int readyCount = 0;
        for (Map<String, Object> ch : chapterRows) {
            String chStatus = String.valueOf(ch.get("status"));
            if ("READY".equals(chStatus)) {
                readyCount++;
            }
            JsonNode parsed = readJson(String.valueOf(ch.get("result_json")));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("chapter_no", ((Number) ch.get("chapter_no")).intValue());
            item.put("start_ms", ((Number) ch.get("start_ms")).longValue());
            item.put("end_ms", ((Number) ch.get("end_ms")).longValue());
            item.put("unit_count", ((Number) ch.get("unit_count")).intValue());
            item.put("rev", ((Number) ch.get("current_rev")).intValue());
            item.put("revision_count", ((Number) ch.get("revision_count")).intValue());
            item.put("max_revisions", MAX_CHAPTER_REVISIONS);
            item.put("status", chStatus);
            item.put("title", String.valueOf(ch.get("title")));
            item.put("generation_mode", String.valueOf(ch.get("generation_mode")));
            item.put("fallback_reason", ch.get("fallback_reason"));
            item.put("instruction", ch.get("instruction_text"));
            if (parsed.has("matched_unit_count")) item.put("matched_unit_count", parsed.get("matched_unit_count").asInt());
            if (parsed.path("manual_revision_preserved").asBoolean(false)) {
                item.put("manual_revision_preserved", true);
            }
            if (parsed.path("rebind_review_required").asBoolean(false)) {
                item.put("rebind_review_required", true);
            }
            item.put("key_points", mapper.convertValue(parsed.path("key_points"), List.class));
            item.put("self_test", mapper.convertValue(parsed.path("self_test"), List.class));
            item.put("mistakes", mapper.convertValue(parsed.path("mistakes"), List.class));
            item.put("updated_at", UtcTimestamps.format(ch.get("updated_at")));
            chapters.add(item);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("notes_id", String.valueOf(row.get("id")));
        out.put("video_id", String.valueOf(row.get("video_id")));
        out.put("video_title", String.valueOf(row.get("video_title")));
        out.put("source_version", noteVersion);
        out.put("evidence_revision", noteEvidenceRevision);
        out.put("current_evidence_revision", currentEvidenceRevision);
        out.put("current_version", currentVersion);
        out.put("duration_ms", ((Number) row.get("duration_ms")).longValue());
        out.put("plan_rule", String.valueOf(row.get("plan_rule")));
        out.put("plan_digest", String.valueOf(row.get("plan_digest")));
        out.put("generation_mode", String.valueOf(row.get("generation_mode")));
        out.put("fallback_reason", row.get("fallback_reason"));
        out.put("status", stale ? "STALE" : String.valueOf(row.get("status")));
        out.put("read_only", stale);
        out.put("notice", stale ? "视频已更新，旧版课程笔记已转为只读，可为新版本重新生成" : null);
        out.put("row_version", ((Number) row.get("row_version")).longValue());
        out.put("ready_chapters", readyCount);
        out.put("total_chapters", chapters.size());
        out.put("chapters", chapters);
        out.put("created_at", UtcTimestamps.format(row.get("created_at")));
        out.put("updated_at", UtcTimestamps.format(row.get("updated_at")));
        return out;
    }

    record ChapterOutput(String status, String title, Map<String, Object> payload) {}

    CourseNotesModelGateway.ChapterResult generateModelChapter(
            long ownerId,
            String videoTitle,
            ChapterPlanner.PlannedChapter chapter,
            @Nullable String instruction) {
        if (modelGateway == null) {
            return new CourseNotesModelGateway.ChapterResult(
                    false, "", Map.of(), CourseNotesModelGateway.REASON_UNCONFIGURED);
        }
        return modelGateway.generate(ownerId, videoTitle, chapter, instruction);
    }

    /**
     * Deterministic, citation-grounded chapter extraction strictly from this chapter's narration units.
     * Optional user revision instruction prioritizes units matching the learner's focus keywords.
     */
    ChapterOutput synthesizeChapter(
            String videoTitle,
            ChapterPlanner.PlannedChapter chapter,
            @Nullable String instruction) {
        List<ChapterPlanner.NarrationUnit> units = chapter.units();
        if (units.isEmpty()) {
            Map<String, Object> emptyPayload = new LinkedHashMap<>();
            emptyPayload.put("key_points", List.of());
            emptyPayload.put("self_test", List.of());
            emptyPayload.put("mistakes", List.of());
            return new ChapterOutput("NO_EVIDENCE", "第 " + chapter.chapterNo() + " 章（无讲解片段）", emptyPayload);
        }

        var focus = prioritizeUnits(units, instruction);
        List<ChapterPlanner.NarrationUnit> prioritized = focus.units();
        String headline = buildChapterTitle(chapter.chapterNo(), prioritized.getFirst().text(), videoTitle);

        List<Map<String, Object>> keyPoints = new ArrayList<>();
        int maxPoints = Math.min(6, prioritized.size());
        for (int i = 0; i < maxPoints; i++) {
            ChapterPlanner.NarrationUnit u = prioritized.get(i);
            String cleanText = clip(u.text().strip(), 220);
            if (cleanText.isEmpty()) {
                continue;
            }
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("text", focus.matched() > 0 && i == 0
                    ? "【聚焦：" + clip(instruction, 24) + "】" + cleanText
                    : cleanText);
            point.put("citations", List.of(citationView(u)));
            keyPoints.add(point);
        }

        List<Map<String, Object>> selfTests = new ArrayList<>();
        int maxTests = Math.min(3, prioritized.size());
        for (int i = 0; i < maxTests; i++) {
            ChapterPlanner.NarrationUnit u = prioritized.get(i);
            String clean = clip(u.text().strip(), 240);
            if (clean.isEmpty()) {
                continue;
            }
            String topic = extractTopicPhrase(clean);
            String question = QUESTION_HINT.matcher(clean).find()
                    ? "结合本段讲解，请梳理「" + topic + "」的核心逻辑与步骤。"
                    : "用自己的话复述「" + topic + "」在课程中的关键结论。";
            Map<String, Object> quiz = new LinkedHashMap<>();
            quiz.put("question", clip(question, 160));
            quiz.put("answer", clean);
            quiz.put("citations", List.of(citationView(u)));
            selfTests.add(quiz);
        }

        List<Map<String, Object>> mistakes = new ArrayList<>();
        for (ChapterPlanner.NarrationUnit u : prioritized) {
            if (mistakes.size() >= 3) {
                break;
            }
            String clean = u.text().strip();
            if (MISTAKE_HINT.matcher(clean).find()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("text", "易错核对：" + clip(clean, 200));
                m.put("citations", List.of(citationView(u)));
                mistakes.add(m);
            }
        }
        if (mistakes.isEmpty() && !prioritized.isEmpty()) {
            ChapterPlanner.NarrationUnit u = prioritized.getLast();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("text", "回听核对：确认「" + extractTopicPhrase(u.text()) + "」的适用前提与边界，勿脱离上下文记忆。");
            m.put("citations", List.of(citationView(u)));
            mistakes.add(m);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        if (instruction != null) payload.put("matched_unit_count", focus.matched());
        payload.put("key_points", keyPoints);
        payload.put("self_test", selfTests);
        payload.put("mistakes", mistakes);
        payload.put("source_units", buildSourceUnitFingerprints(units));
        return new ChapterOutput(keyPoints.isEmpty() ? "NO_EVIDENCE" : "READY", headline, payload);
    }

    static List<Map<String, Object>> buildSourceUnitFingerprints(List<ChapterPlanner.NarrationUnit> units) {
        List<Map<String, Object>> list = new ArrayList<>(units.size());
        for (ChapterPlanner.NarrationUnit u : units) {
            Map<String, Object> fp = new LinkedHashMap<>();
            fp.put("start_ms", u.startMs());
            fp.put("end_ms", u.endMs());
            fp.put("origin", VideoSegmentOrigin.wire(u.origin()));
            String rawText = u.text() == null ? "" : u.text();
            String rawSha = (u.textSha256() == null || u.textSha256().isBlank())
                    ? ChapterPlanner.sha256(rawText)
                    : u.textSha256();
            fp.put("text_sha256", rawSha);
            fp.put("normalized_text_sha256", ChapterPlanner.sha256(CourseNotesImpactService.normalizeText(rawText)));
            list.add(fp);
        }
        return list;
    }

    private static final Pattern STOP_WORDS = Pattern.compile("请(?!求)|帮我|一下|聚焦|总结|整理|梳理|重点|说明|关于|这个|本章|的|了|和|与");
    private static final Pattern FOCUS_TERM = Pattern.compile("[a-z0-9]{2,}|[\\p{IsHan}]{2,}");

    private record Focus(List<ChapterPlanner.NarrationUnit> units, int matched) {}

    private static Focus prioritizeUnits(List<ChapterPlanner.NarrationUnit> units, @Nullable String instruction) {
        if (instruction == null || instruction.isBlank()) return new Focus(units, 0);
        Set<String> terms = new HashSet<>();
        var tokens = FOCUS_TERM.matcher(STOP_WORDS.matcher(instruction.toLowerCase(Locale.ROOT)).replaceAll(" "));
        while (tokens.find()) {
            String term = tokens.group();
            terms.add(term);
            if (Character.isIdeographic(term.codePointAt(0))) {
                int[] chars = term.codePoints().toArray();
                for (int i = 1; i < chars.length; i++) terms.add(new String(chars, i - 1, 2));
            }
        }
        record RankedUnit(ChapterPlanner.NarrationUnit unit, long score) {}
        List<RankedUnit> ranked = new ArrayList<>(units.size());
        int matched = 0;
        for (var unit : units) {
            String text = unit.text().toLowerCase(Locale.ROOT);
            long score = terms.stream().filter(text::contains).count();
            if (score > 0) matched++;
            ranked.add(new RankedUnit(unit, score));
        }
        if (matched == 0) return new Focus(units, 0);
        ranked.sort(Comparator.comparingLong(RankedUnit::score).reversed());
        return new Focus(ranked.stream().map(RankedUnit::unit).toList(), matched);
    }

    private static Map<String, Object> citationView(ChapterPlanner.NarrationUnit u) {
        Map<String, Object> cite = new LinkedHashMap<>();
        cite.put("unit_id", "u" + u.segmentId());
        cite.put("segment_id", u.segmentId());
        cite.put("start_ms", u.startMs());
        cite.put("end_ms", u.endMs());
        String origin = VideoSegmentOrigin.wire(u.origin());
        String timePrecision = VideoSegmentOrigin.resolveTimePrecision(origin, u.timePrecision());
        cite.put("origin", origin);
        cite.put("time_precision", timePrecision);
        cite.put("quote", clip(u.text().strip(), 120));
        return cite;
    }

    private static String buildChapterTitle(int chapterNo, String firstText, String fallbackTitle) {
        String topic = extractTopicPhrase(firstText);
        if (topic.isEmpty()) {
            topic = clip(fallbackTitle, 24);
        }
        return clip("第 " + chapterNo + " 章 · " + topic, 64);
    }

    private static String extractTopicPhrase(String text) {
        if (text == null) {
            return "";
        }
        String clean = text.strip().replaceAll("^[合成讲解：:]+", "").strip();
        int cut = -1;
        for (char sep : new char[]{'。', '？', '?', '！', '!', '；', ';', '，', ','}) {
            int pos = clean.indexOf(sep);
            if (pos >= 4 && (cut < 0 || pos < cut)) {
                cut = pos;
            }
        }
        String slice = cut > 0 ? clean.substring(0, cut) : clean;
        return clip(slice, 26);
    }

    private static String clip(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        String clean = text.strip();
        return clean.length() <= maxChars ? clean : clean.substring(0, maxChars - 1) + "…";
    }

    String writeJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("failed to serialize course notes", ex);
        }
    }

    JsonNode readJson(String raw) {
        try {
            return mapper.readTree(raw == null || raw.isBlank() ? "{}" : raw);
        } catch (Exception ex) {
            throw new IllegalStateException("failed to deserialize course notes", ex);
        }
    }

    static String normalizeMode(@Nullable String raw) {
        String mode = raw == null || raw.isBlank() ? MODE_EXTRACTIVE_LOCAL : raw.trim().toUpperCase(Locale.ROOT);
        if (!MODE_EXTRACTIVE_LOCAL.equals(mode) && !MODE_MODEL_GENERATED.equals(mode)) {
            throw ApiError.bad("invalid generation_mode");
        }
        return mode;
    }
}
