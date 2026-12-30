package dev.pitayaflow.backend.notes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.lang.Nullable;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Unit tests for {@link CourseNotesImpactService}, {@link CourseNotesController} impact routes,
 * and cross-language parity against {@code evals/notes/chapter-impact-10.json}.
 */
class CourseNotesImpactServiceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void javaImpactMatchesAllThirtyPairedCasesInChapterImpactDataset() throws Exception {
        Path datasetPath = resolveDatasetPath();
        JsonNode root = MAPPER.readTree(Files.readString(datasetPath));
        JsonNode courses = root.path("courses");
        assertEquals(10, courses.size(), "dataset must contain 10 multi-chapter courses");

        int totalCases = 0;
        int missedAffected = 0;
        int expectedAffectedTotal = 0;
        int detectedAffectedTotal = 0;
        int manualOverwritten = 0;
        int fullReimportReusable = 0;
        int fullReimportTotal = 0;

        CourseNotesService synthHelper = new CourseNotesService(null, null, MAPPER);

        for (JsonNode course : courses) {
            String courseId = course.path("course_id").asText();
            String title = course.path("title").asText();
            long durationMs = course.path("duration_ms").asLong();
            int expectedChapterCount = course.path("expected_chapter_count").asInt();
            assertTrue(expectedChapterCount >= 3 && expectedChapterCount <= 6, courseId);

            List<ChapterPlanner.NarrationUnit> baseUnits = parseUnits(course.path("baseline_segments"));
            ChapterPlanner.Plan oldPlan = ChapterPlanner.plan(courseId, 1L, "a".repeat(64), durationMs, baseUnits);
            assertEquals(expectedChapterCount, oldPlan.chapters().size(), courseId + " baseline chapter count");

            for (JsonNode change : course.path("changes")) {
                totalCases++;
                String caseId = change.path("case_id").asText();
                String changeType = change.path("change_type").asText();
                Set<Integer> manualChapters = new HashSet<>();
                for (JsonNode m : change.path("manual_revision_chapters")) {
                    manualChapters.add(m.asInt());
                }
                assertFalse(manualChapters.isEmpty(), caseId + " must specify at least one manual revision chapter");

                List<CourseNotesImpactService.ExistingChapter> oldChapters = new ArrayList<>();
                for (ChapterPlanner.PlannedChapter ch : oldPlan.chapters()) {
                    boolean manual = manualChapters.contains(ch.chapterNo());
                    CourseNotesService.ChapterOutput out = synthHelper.synthesizeChapter(title, ch, manual ? "人工精修" : null);
                    oldChapters.add(new CourseNotesImpactService.ExistingChapter(
                            ch.chapterNo(),
                            out.title(),
                            ch.startMs(),
                            ch.endMs(),
                            ch.units().size(),
                            manual ? 2 : 1,
                            manual ? 1 : 0,
                            manual ? "人工精修" : null,
                            out.status(),
                            CourseNotesService.MODE_EXTRACTIVE_LOCAL,
                            null,
                            MAPPER.writeValueAsString(out.payload())));
                }

                List<ChapterPlanner.NarrationUnit> newUnits = parseUnits(change.path("new_segments"));
                ChapterPlanner.Plan newPlan = ChapterPlanner.plan(courseId, 1L, "a".repeat(64), durationMs, newUnits);
                CourseNotesImpactService.ImpactAnalysis analysis = CourseNotesImpactService.analyzeImpact(
                        oldChapters, newPlan, MAPPER);

                Map<Integer, String> expectedStatuses = new LinkedHashMap<>();
                change.path("expected_statuses").fields().forEachRemaining(
                        entry -> expectedStatuses.put(Integer.parseInt(entry.getKey()), entry.getValue().asText()));
                Map<Integer, String> actualStatuses = new LinkedHashMap<>();
                for (CourseNotesImpactService.ChapterImpact imp : analysis.chapters()) {
                    actualStatuses.put(imp.chapterNo(), imp.impactStatus());
                    if (manualChapters.contains(imp.chapterNo())) {
                        assertTrue(imp.hasManualRevision(), caseId + " manual flag");
                        assertEquals(CourseNotesImpactService.ACTION_PRESERVE_MANUAL, imp.defaultAction(),
                                caseId + " manual revision must default to PRESERVE_MANUAL");
                    } else {
                        assertFalse(imp.hasManualRevision(), caseId + " non-manual flag");
                    }
                    if (!CourseNotesImpactService.ACTION_PRESERVE_MANUAL.equals(imp.defaultAction())
                            && manualChapters.contains(imp.chapterNo())) {
                        manualOverwritten++;
                    }
                }
                assertEquals(expectedStatuses, actualStatuses, caseId + " status mismatch");

                for (Map.Entry<Integer, String> entry : expectedStatuses.entrySet()) {
                    boolean expAffected = !CourseNotesImpactService.IMPACT_REUSABLE_REBIND.equals(entry.getValue());
                    boolean actAffected = !CourseNotesImpactService.IMPACT_REUSABLE_REBIND.equals(actualStatuses.get(entry.getKey()));
                    if (expAffected) {
                        expectedAffectedTotal++;
                        if (actAffected) {
                            detectedAffectedTotal++;
                        } else {
                            missedAffected++;
                        }
                    }
                }

                if ("FULL_REIMPORT_SAME_CONTENT".equals(changeType)) {
                    fullReimportReusable += analysis.reusableChapters();
                    fullReimportTotal += analysis.totalChapters();
                    assertEquals(1.0, analysis.reusableRatio(), 1e-9, caseId + " full reimport must be 100% reusable");
                    // Verify every citation rebinds cleanly to new segment_ids
                    for (int i = 0; i < analysis.chapters().size(); i++) {
                        CourseNotesImpactService.ChapterImpact imp = analysis.chapters().get(i);
                        CourseNotesImpactService.ExistingChapter oldCh = oldChapters.get(i);
                        ChapterPlanner.PlannedChapter matchedNew = newPlan.chapters().get(imp.matchedNewChapterNo() - 1);
                        String reboundJson = CourseNotesImpactService.rebindChapterPayload(
                                oldCh.resultJson(), imp.citationRebindMap(), matchedNew.units(), MAPPER);
                        Set<Long> newSegIds = new HashSet<>();
                        for (ChapterPlanner.NarrationUnit u : matchedNew.units()) {
                            newSegIds.add(u.segmentId());
                        }
                        List<CourseNotesImpactService.CitationRef> reboundCites = CourseNotesImpactService.extractCitations(
                                reboundJson, MAPPER);
                        assertFalse(reboundCites.isEmpty(), caseId + " rebound citations non-empty");
                        for (CourseNotesImpactService.CitationRef cite : reboundCites) {
                            assertTrue(newSegIds.contains(cite.segmentId()), caseId + " citation must bind new segment_id");
                            assertEquals("u" + cite.segmentId(), cite.unitId());
                        }
                    }
                }
            }
        }

        assertEquals(30, totalCases, "must evaluate all 30 paired cases");
        assertEquals(0, missedAffected, "missed affected chapters must be 0");
        assertEquals(0, manualOverwritten, "manual revisions overwritten must be 0");
        assertEquals(expectedAffectedTotal, detectedAffectedTotal, "affected chapter recall must be 100%");
        assertEquals(fullReimportTotal, fullReimportReusable, "full reimport reusable ratio must be 100%");
    }

    @Test
    void ambiguousDuplicateTextShiftedBeyond2000msMarksRebindReview() throws Exception {
        long durationMs = 480_000L;
        List<ChapterPlanner.NarrationUnit> oldUnits = List.of(
                unit(1L, 5_000L, 100_000L, "ASR", "接下来对照实验结果"),
                unit(2L, 101_000L, 200_000L, "ASR", "接下来对照实验结果"),
                unit(3L, 201_000L, 470_000L, "ASR", "总结关键边界条件"));
        ChapterPlanner.Plan oldPlan = ChapterPlanner.plan("v-amb", 1L, "b".repeat(64), durationMs, oldUnits);
        CourseNotesService synthHelper = new CourseNotesService(null, null, MAPPER);
        ChapterPlanner.PlannedChapter ch = oldPlan.chapters().getFirst();
        CourseNotesService.ChapterOutput out = synthHelper.synthesizeChapter("测试课程", ch, null);
        CourseNotesImpactService.ExistingChapter oldCh = new CourseNotesImpactService.ExistingChapter(
                1, out.title(), ch.startMs(), ch.endMs(), ch.units().size(), 1, 0, null,
                out.status(), CourseNotesService.MODE_EXTRACTIVE_LOCAL, null, MAPPER.writeValueAsString(out.payload()));

        List<ChapterPlanner.NarrationUnit> shiftedUnits = List.of(
                unit(501L, 8_500L, 103_500L, "ASR", "接下来对照实验结果"),
                unit(502L, 104_500L, 203_500L, "ASR", "接下来对照实验结果"),
                unit(503L, 204_500L, 473_500L, "ASR", "总结关键边界条件"));
        ChapterPlanner.Plan newPlan = ChapterPlanner.plan("v-amb", 1L, "b".repeat(64), durationMs, shiftedUnits);
        CourseNotesImpactService.ImpactAnalysis analysis = CourseNotesImpactService.analyzeImpact(
                List.of(oldCh), newPlan, MAPPER);

        assertEquals(1, analysis.reviewChapters());
        CourseNotesImpactService.ChapterImpact imp = analysis.chapters().getFirst();
        assertEquals(CourseNotesImpactService.IMPACT_REBIND_REVIEW, imp.impactStatus());
        assertEquals(CourseNotesImpactService.ACTION_REVIEW_REQUIRED, imp.defaultAction());
        assertTrue(imp.ambiguousCitations() > 0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void previewRecomputeAndControllerPreserveManualRevisionsAndGuardConcurrentDrift() throws Exception {
        InMemoryNotesJdbc db = new InMemoryNotesJdbc();
        long durationMs = 1_440_000L;
        db.putVideo("vid-notes", 10L, "系统设计课", "PUBLISHED", 1L, 1L, "c".repeat(64), durationMs);
        // 3 chapters at [0,480s), [480s,960s), [960s,1440s)
        db.addSegment(1L, "vid-notes", 1L, 5_000L, 150_000L, "NARRATION", "ASR", "第一章核心定义");
        db.addSegment(2L, "vid-notes", 1L, 151_000L, 475_000L, "NARRATION", "ASR", "第一章补充说明");
        db.addSegment(3L, "vid-notes", 1L, 485_000L, 650_000L, "NARRATION", "ASR", "第二章原始讲解");
        db.addSegment(4L, "vid-notes", 1L, 651_000L, 955_000L, "NARRATION", "ASR", "第二章注意死锁风险");
        db.addSegment(5L, "vid-notes", 1L, 965_000L, 1_150_000L, "NARRATION", "ASR", "第三章原始总结");
        db.addSegment(6L, "vid-notes", 1L, 1_151_000L, 1_435_000L, "NARRATION", "ASR", "第三章结尾检查");

        TransactionTemplate tx = directTx();
        CourseNotesService notesService = new CourseNotesService(db, tx, MAPPER);
        CourseNotesImpactService impactService = new CourseNotesImpactService(db, tx, MAPPER, notesService);

        // Generate initial note & manually revise chapter 2
        Map<String, Object> created = notesService.generate(10L, "vid-notes", 1L);
        String oldNotesId = String.valueOf(created.get("notes_id"));
        assertEquals(3, created.get("total_chapters"));
        notesService.reviseChapter(10L, oldNotesId, 2, "死锁风险");
        String manualCh2JsonBefore = db.getChapterJson(oldNotesId, 2);

        // Non-owner receives 404 on previewImpact
        ApiError forbidden = assertThrows(ApiError.class, () -> impactService.previewImpact(99L, oldNotesId));
        assertEquals(404, forbidden.getStatusCode().value());

        // Replace segments (new segment IDs + edit ch2 & ch3 text + bump evidence_revision to 2)
        db.clearSegments("vid-notes", 1L);
        db.addSegment(101L, "vid-notes", 1L, 5_000L, 150_000L, "NARRATION", "ASR", "第一章核心定义");
        db.addSegment(102L, "vid-notes", 1L, 151_000L, 475_000L, "NARRATION", "ASR", "第一章补充说明");
        db.addSegment(103L, "vid-notes", 1L, 485_000L, 650_000L, "NARRATION", "ASR", "第二章修订后讲解");
        db.addSegment(104L, "vid-notes", 1L, 651_000L, 955_000L, "NARRATION", "ASR", "第二章注意死锁风险");
        db.addSegment(105L, "vid-notes", 1L, 965_000L, 1_150_000L, "NARRATION", "ASR", "第三章全新重写内容");
        db.addSegment(106L, "vid-notes", 1L, 1_151_000L, 1_435_000L, "NARRATION", "ASR", "第三章结尾检查");
        db.putVideo("vid-notes", 10L, "系统设计课", "PUBLISHED", 1L, 2L, "c".repeat(64), durationMs);

        // Preview impact via controller
        var mvc = MockMvcBuilders.standaloneSetup(new CourseNotesController(notesService, impactService)).build();
        mvc.perform(get("/api/v1/course-notes/" + oldNotesId + "/impact-preview").requestAttr("pf_user_id", 10L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.has_changes").value(true))
                .andExpect(jsonPath("$.summary.total_chapters").value(3))
                .andExpect(jsonPath("$.summary.reusable_chapters").value(1))
                .andExpect(jsonPath("$.summary.recompute_chapters").value(2))
                .andExpect(jsonPath("$.summary.manual_revision_chapters").value(1))
                .andExpect(jsonPath("$.chapters[0].impact_status").value("REUSABLE_REBIND"))
                .andExpect(jsonPath("$.chapters[1].impact_status").value("TEXT_CHANGED"))
                .andExpect(jsonPath("$.chapters[1].default_action").value("PRESERVE_MANUAL"))
                .andExpect(jsonPath("$.chapters[2].impact_status").value("TEXT_CHANGED"))
                .andExpect(jsonPath("$.chapters[2].default_action").value("RECOMPUTE"));

        // Recompute with preserve_manual_revisions=true (default)
        byte[] responseBytes = mvc.perform(post("/api/v1/course-notes/" + oldNotesId + "/recompute-affected")
                        .requestAttr("pf_user_id", 10L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"preserve_manual_revisions\":true,\"overwrite_chapter_nos\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.evidence_revision").value(2))
                .andExpect(jsonPath("$.recompute_summary.reused_chapters").value(1))
                .andExpect(jsonPath("$.recompute_summary.recomputed_chapters").value(1))
                .andExpect(jsonPath("$.recompute_summary.preserved_manual_chapters").value(1))
                .andExpect(jsonPath("$.recompute_summary.overwritten_manual_chapters").value(0))
                .andReturn().getResponse().getContentAsByteArray();

        JsonNode recomputed = MAPPER.readTree(responseBytes);
        String newNotesId = recomputed.path("notes_id").asText();
        assertNotEquals(oldNotesId, newNotesId);
        // Chapter 1 rebound to segment 101
        assertEquals(101L, recomputed.at("/chapters/0/key_points/0/citations/0/segment_id").asLong());
        // Chapter 2 manual revision preserved 100% with metadata flag
        assertEquals(1, recomputed.at("/chapters/1/revision_count").asInt());
        assertEquals(2, recomputed.at("/chapters/1/rev").asInt());
        assertEquals("死锁风险", recomputed.at("/chapters/1/instruction").asText());
        assertTrue(recomputed.at("/chapters/1/manual_revision_preserved").asBoolean());
        JsonNode ch2Before = MAPPER.readTree(manualCh2JsonBefore);
        assertEquals(ch2Before.path("key_points"), recomputed.at("/chapters/1/key_points"));
        // Chapter 3 recomputed with new text
        assertTrue(recomputed.at("/chapters/2/key_points/0/text").asText().contains("第三章全新重写内容"));

        // Explicit overwrite of chapter 2
        Map<String, Object> overwritten = impactService.recomputeAffected(
                10L, oldNotesId, true, List.of(2), CourseNotesService.MODE_EXTRACTIVE_LOCAL);
        Map<String, Object> owSummary = (Map<String, Object>) overwritten.get("recompute_summary");
        assertEquals(0, owSummary.get("preserved_manual_chapters"));
        assertEquals(1, owSummary.get("overwritten_manual_chapters"));
        assertEquals(2, owSummary.get("recomputed_chapters"));

        // Concurrent evidence_revision drift right before commit -> 409 CONFLICT
        impactService.setBeforeCommitHook(() -> db.putVideo(
                "vid-notes", 10L, "系统设计课", "PUBLISHED", 1L, 3L, "c".repeat(64), durationMs));
        ApiError driftErr = assertThrows(ApiError.class,
                () -> impactService.recomputeAffected(10L, oldNotesId, true, List.of(), null));
        assertEquals(409, driftErr.getStatusCode().value());
    }

    private static Path resolveDatasetPath() {
        for (Path candidate : List.of(
                Path.of("../../evals/notes/chapter-impact-10.json"),
                Path.of("evals/notes/chapter-impact-10.json"))) {
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("evals/notes/chapter-impact-10.json not found");
    }

    private static List<ChapterPlanner.NarrationUnit> parseUnits(JsonNode arr) {
        List<ChapterPlanner.NarrationUnit> list = new ArrayList<>(arr.size());
        for (JsonNode item : arr) {
            String text = item.path("text").asText();
            list.add(new ChapterPlanner.NarrationUnit(
                    item.path("segment_id").asLong(),
                    item.path("start_ms").asLong(),
                    item.path("end_ms").asLong(),
                    item.path("origin").asText("ASR"),
                    text,
                    ChapterPlanner.sha256(text)));
        }
        return list;
    }

    private static ChapterPlanner.NarrationUnit unit(long id, long startMs, long endMs, String origin, String text) {
        return new ChapterPlanner.NarrationUnit(id, startMs, endMs, origin, text, ChapterPlanner.sha256(text));
    }

    private static TransactionTemplate directTx() {
        return new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                return action.doInTransaction(null);
            }
        };
    }

    /** In-memory JdbcTemplate covering pf_public_video, pf_video_segment, pf_course_note, and pf_course_note_chapter. */
    private static final class InMemoryNotesJdbc extends JdbcTemplate {
        private final Map<String, Map<String, Object>> videos = new LinkedHashMap<>();
        private final List<Map<String, Object>> segments = new ArrayList<>();
        private final Map<String, Map<String, Object>> notes = new LinkedHashMap<>();
        private final Map<String, List<Map<String, Object>>> chaptersByNote = new LinkedHashMap<>();

        void putVideo(String id, long ownerId, String title, String status, long sourceVersion,
                long evidenceRevision, String contentSha, long durationMs) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", id);
            row.put("owner_id", ownerId);
            row.put("title", title);
            row.put("status", status);
            row.put("source_version", sourceVersion);
            row.put("evidence_revision", evidenceRevision);
            row.put("content_sha256", contentSha);
            row.put("duration_ms", durationMs);
            videos.put(id, row);
        }

        void addSegment(long id, String videoId, long sourceVersion, long startMs, long endMs,
                String sourceType, String origin, String text) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", id);
            row.put("video_id", videoId);
            row.put("source_version", sourceVersion);
            row.put("start_ms", startMs);
            row.put("end_ms", endMs);
            row.put("source_type", sourceType);
            row.put("origin", origin);
            row.put("time_precision", "UTTERANCE");
            row.put("text_content", text);
            row.put("text_sha256", ChapterPlanner.sha256(text));
            segments.add(row);
        }

        void clearSegments(String videoId, long sourceVersion) {
            segments.removeIf(s -> videoId.equals(s.get("video_id"))
                    && ((Number) s.get("source_version")).longValue() == sourceVersion);
        }

        String getChapterJson(String notesId, int chapterNo) {
            return chaptersByNote.getOrDefault(notesId, List.of()).stream()
                    .filter(c -> ((Number) c.get("chapter_no")).intValue() == chapterNo)
                    .map(c -> String.valueOf(c.get("result_json")))
                    .findFirst().orElse("{}");
        }

        @Override
        public List<Map<String, Object>> queryForList(String sql, @Nullable Object... args) {
            if (sql.contains("FROM pf_public_video WHERE id=?")) {
                Map<String, Object> v = videos.get(String.valueOf(args[0]));
                if (v == null) {
                    return List.of();
                }
                Map<String, Object> copy = new LinkedHashMap<>(v);
                copy.put("video_status", v.get("status"));
                copy.put("current_video_version", v.get("source_version"));
                return List.of(copy);
            }
            if (sql.contains("FROM pf_course_note n JOIN pf_public_video v")) {
                String nid = String.valueOf(args[0]);
                long oid = ((Number) args[1]).longValue();
                Map<String, Object> n = notes.get(nid);
                if (n == null || ((Number) n.get("owner_id")).longValue() != oid) {
                    return List.of();
                }
                Map<String, Object> v = videos.get(String.valueOf(n.get("video_id")));
                if (v == null) {
                    return List.of();
                }
                Map<String, Object> merged = new LinkedHashMap<>(n);
                merged.put("video_title", v.get("title"));
                merged.put("video_status", v.get("status"));
                merged.put("current_video_version", v.get("source_version"));
                merged.put("current_evidence_revision", v.get("evidence_revision"));
                merged.put("duration_ms", v.get("duration_ms"));
                return List.of(merged);
            }
            if (sql.contains("FROM pf_course_note WHERE id=? AND owner_id=?")) {
                String nid = String.valueOf(args[0]);
                long oid = ((Number) args[1]).longValue();
                Map<String, Object> n = notes.get(nid);
                if (n == null || ((Number) n.get("owner_id")).longValue() != oid) {
                    return List.of();
                }
                return List.of(new LinkedHashMap<>(n));
            }
            if (sql.contains("FROM pf_course_note_chapter WHERE notes_id=? AND chapter_no=?")) {
                String nid = String.valueOf(args[0]);
                int chNo = ((Number) args[1]).intValue();
                return chaptersByNote.getOrDefault(nid, List.of()).stream()
                        .filter(c -> ((Number) c.get("chapter_no")).intValue() == chNo)
                        .map(LinkedHashMap::new)
                        .map(m -> (Map<String, Object>) m)
                        .toList();
            }
            if (sql.contains("FROM pf_course_note_chapter WHERE notes_id=?")) {
                String nid = String.valueOf(args[0]);
                return chaptersByNote.getOrDefault(nid, List.of()).stream()
                        .map(LinkedHashMap::new)
                        .map(m -> (Map<String, Object>) m)
                        .toList();
            }
            return List.of();
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> List<T> queryForList(String sql, Class<T> elementType, @Nullable Object... args) {
            if (sql.contains("SELECT id FROM pf_course_note WHERE owner_id=? AND video_id=? AND source_version=? AND plan_digest=?")) {
                long oid = ((Number) args[0]).longValue();
                String vid = String.valueOf(args[1]);
                long ver = ((Number) args[2]).longValue();
                String digest = String.valueOf(args[3]);
                List<String> ids = notes.values().stream()
                        .filter(n -> ((Number) n.get("owner_id")).longValue() == oid
                                && vid.equals(n.get("video_id"))
                                && ((Number) n.get("source_version")).longValue() == ver
                                && digest.equals(n.get("plan_digest")))
                        .map(n -> String.valueOf(n.get("id")))
                        .toList();
                return (List<T>) ids;
            }
            return List.of();
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T queryForObject(String sql, Class<T> requiredType, @Nullable Object... args) {
            if (requiredType == Boolean.class) {
                return (T) Boolean.FALSE;
            }
            if (sql.contains("SELECT COUNT(*) FROM pf_course_note_chapter WHERE notes_id=?")) {
                String nid = String.valueOf(args[0]);
                return (T) Integer.valueOf(chaptersByNote.getOrDefault(nid, List.of()).size());
            }
            return (T) Integer.valueOf(0);
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> rowMapper, @Nullable Object... args) {
            if (sql.contains("FROM pf_video_segment WHERE video_id=? AND source_version=?")) {
                String vid = String.valueOf(args[0]);
                long ver = ((Number) args[1]).longValue();
                List<T> out = new ArrayList<>();
                int idx = 0;
                for (Map<String, Object> seg : segments) {
                    if (!vid.equals(seg.get("video_id")) || ((Number) seg.get("source_version")).longValue() != ver) {
                        continue;
                    }
                    try {
                        ResultSet rs = mock(ResultSet.class);
                        when(rs.getLong("id")).thenReturn(((Number) seg.get("id")).longValue());
                        when(rs.getLong("start_ms")).thenReturn(((Number) seg.get("start_ms")).longValue());
                        when(rs.getLong("end_ms")).thenReturn(((Number) seg.get("end_ms")).longValue());
                        when(rs.getString("source_type")).thenReturn(String.valueOf(seg.get("source_type")));
                        when(rs.getString("origin")).thenReturn(String.valueOf(seg.get("origin")));
                        when(rs.getString("time_precision")).thenReturn(String.valueOf(seg.get("time_precision")));
                        when(rs.getString("text_content")).thenReturn(String.valueOf(seg.get("text_content")));
                        when(rs.getString("text_sha256")).thenReturn(String.valueOf(seg.get("text_sha256")));
                        out.add(rowMapper.mapRow(rs, idx++));
                    } catch (SQLException ex) {
                        throw new IllegalStateException(ex);
                    }
                }
                return out;
            }
            return List.of();
        }

        @Override
        public int update(String sql, @Nullable Object... args) {
            Timestamp now = Timestamp.from(Instant.now());
            if (sql.startsWith("INSERT INTO pf_course_note(")) {
                Map<String, Object> n = new LinkedHashMap<>();
                boolean hasFallback = sql.contains("fallback_reason");
                n.put("id", String.valueOf(args[0]));
                n.put("owner_id", ((Number) args[1]).longValue());
                n.put("video_id", String.valueOf(args[2]));
                n.put("source_version", ((Number) args[3]).longValue());
                n.put("content_sha256", String.valueOf(args[4]));
                n.put("plan_rule", String.valueOf(args[5]));
                n.put("plan_digest", String.valueOf(args[6]));
                n.put("generation_mode", String.valueOf(args[7]));
                if (hasFallback) {
                    n.put("fallback_reason", args[8]);
                    n.put("status", String.valueOf(args[9]));
                    n.put("evidence_revision", ((Number) args[10]).longValue());
                } else {
                    n.put("fallback_reason", null);
                    n.put("status", String.valueOf(args[8]));
                    n.put("evidence_revision", ((Number) args[9]).longValue());
                }
                n.put("row_version", 1L);
                n.put("created_at", now);
                n.put("updated_at", now);
                notes.put(String.valueOf(args[0]), n);
                chaptersByNote.putIfAbsent(String.valueOf(args[0]), new ArrayList<>());
                return 1;
            }
            if (sql.startsWith("UPDATE pf_course_note SET content_sha256=?")) {
                String nid = String.valueOf(args[6]);
                Map<String, Object> n = notes.get(nid);
                if (n != null) {
                    n.put("content_sha256", String.valueOf(args[0]));
                    n.put("plan_rule", String.valueOf(args[1]));
                    n.put("generation_mode", String.valueOf(args[2]));
                    n.put("fallback_reason", args[3]);
                    n.put("status", String.valueOf(args[4]));
                    n.put("evidence_revision", ((Number) args[5]).longValue());
                    n.put("row_version", ((Number) n.get("row_version")).longValue() + 1L);
                    n.put("updated_at", now);
                    return 1;
                }
                return 0;
            }
            if (sql.startsWith("UPDATE pf_course_note SET row_version=row_version+1")) {
                Map<String, Object> n = notes.get(String.valueOf(args[0]));
                if (n != null) {
                    n.put("row_version", ((Number) n.get("row_version")).longValue() + 1L);
                    n.put("updated_at", now);
                    return 1;
                }
                return 0;
            }
            if (sql.startsWith("DELETE FROM pf_course_note_chapter WHERE notes_id=?")) {
                chaptersByNote.put(String.valueOf(args[0]), new ArrayList<>());
                return 1;
            }
            if (sql.startsWith("INSERT INTO pf_course_note_chapter(")) {
                Map<String, Object> ch = new LinkedHashMap<>();
                String nid = String.valueOf(args[0]);
                ch.put("notes_id", nid);
                ch.put("chapter_no", ((Number) args[1]).intValue());
                ch.put("start_ms", ((Number) args[2]).longValue());
                ch.put("end_ms", ((Number) args[3]).longValue());
                ch.put("unit_count", ((Number) args[4]).intValue());
                ch.put("units_digest", String.valueOf(args[5]));
                if (args.length == 14) {
                    ch.put("current_rev", ((Number) args[6]).intValue());
                    ch.put("revision_count", ((Number) args[7]).intValue());
                    ch.put("status", String.valueOf(args[8]));
                    ch.put("title", String.valueOf(args[9]));
                    ch.put("instruction_text", args[10]);
                    ch.put("result_json", String.valueOf(args[11]));
                    ch.put("generation_mode", String.valueOf(args[12]));
                    ch.put("fallback_reason", args[13]);
                } else if (args.length == 10) {
                    ch.put("current_rev", 1);
                    ch.put("revision_count", 0);
                    ch.put("status", String.valueOf(args[6]));
                    ch.put("title", String.valueOf(args[7]));
                    ch.put("instruction_text", null);
                    ch.put("result_json", String.valueOf(args[8]));
                    ch.put("generation_mode", String.valueOf(args[9]));
                    ch.put("fallback_reason", null);
                } else {
                    ch.put("current_rev", 1);
                    ch.put("revision_count", 0);
                    ch.put("status", String.valueOf(args[6]));
                    ch.put("title", String.valueOf(args[7]));
                    ch.put("instruction_text", null);
                    ch.put("result_json", String.valueOf(args[8]));
                    ch.put("generation_mode", String.valueOf(args[9]));
                    ch.put("fallback_reason", args[10]);
                }
                ch.put("updated_at", now);
                chaptersByNote.computeIfAbsent(nid, ignored -> new ArrayList<>()).add(ch);
                return 1;
            }
            if (sql.startsWith("UPDATE pf_course_note_chapter SET current_rev=current_rev+1")) {
                String nid = String.valueOf(args[5]);
                int chNo = ((Number) args[6]).intValue();
                for (Map<String, Object> ch : chaptersByNote.getOrDefault(nid, List.of())) {
                    if (((Number) ch.get("chapter_no")).intValue() == chNo) {
                        ch.put("current_rev", ((Number) ch.get("current_rev")).intValue() + 1);
                        ch.put("revision_count", ((Number) ch.get("revision_count")).intValue() + 1);
                        ch.put("status", String.valueOf(args[0]));
                        ch.put("title", String.valueOf(args[1]));
                        ch.put("instruction_text", args[2]);
                        ch.put("result_json", String.valueOf(args[3]));
                        ch.put("generation_mode", String.valueOf(args[4]));
                        ch.put("fallback_reason", null);
                        ch.put("updated_at", now);
                        return 1;
                    }
                }
            }
            return 0;
        }
    }
}
