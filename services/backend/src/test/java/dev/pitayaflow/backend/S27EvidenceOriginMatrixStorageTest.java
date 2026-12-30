package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pitayaflow.backend.assistant.CompanionAssistantService;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import dev.pitayaflow.backend.evidence.SentenceClaimAuditService;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import dev.pitayaflow.backend.multimodal.TemporalVideoContext;
import dev.pitayaflow.backend.multimodal.TemporalVideoContextService;
import dev.pitayaflow.backend.multimodal.VideoAgentLoopService;
import dev.pitayaflow.backend.multimodal.VideoModeReportService;
import dev.pitayaflow.backend.notes.CourseNotesService;
import dev.pitayaflow.backend.retrieval.HybridRetrievalService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;

/** 真库来源矩阵，覆盖 12 类输入与五个事实入口。 */
@EnabledIfEnvironmentVariable(named = "PF_S3_INTEGRATION", matches = "1")
class S27EvidenceOriginMatrixStorageTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long STEP_MS = 600_000L;
    private static final String FOLLOWUP = "复述一下刚才的结论";
    private record Origin(String stored, String type, String precision, String expected, String kind) {}
    private static final List<Origin> ORIGINS = List.of(
            new Origin("PUBLISHER_ASR", "NARRATION", "IMPORTED_CUE", "PUBLISHER_ASR", "PUBLISHER_ASR"),
            new Origin("COMMUNITY_SUB", "NARRATION", "IMPORTED_CUE", "COMMUNITY_SUB", "COMMUNITY_SUB"),
            new Origin("AUTHOR_FILE", "NARRATION", "IMPORTED_CUE", "AUTHOR_FILE", "AUTHOR_FILE"),
            new Origin("LOCAL_ASR", "NARRATION", "IMPORTED_CUE", "LOCAL_ASR", "LOCAL_ASR"),
            new Origin("ASR", "NARRATION", "UTTERANCE", "ASR", "ASR"),
            new Origin("MANUAL", "NARRATION", "AUTHORED", "MANUAL", "MANUAL_NARRATION"),
            new Origin("SYNTHETIC", "NARRATION", "AUTHORED", "SYNTHETIC_SCRIPT", "MANUAL_NARRATION"),
            new Origin("OCR", "VISUAL", "KEYFRAME", "OCR", "OCR"),
            new Origin("KEYFRAME", "VISUAL", "KEYFRAME", null, "VISUAL_KEYFRAME"),
            new Origin("OCR_FAILED", "VISUAL", "KEYFRAME", null, null),
            new Origin("DANMU", "INTERACTION", "UNKNOWN", null, null),
            new Origin("UNKNOWN", "NARRATION", "UNKNOWN", null, null));

    private record StoredOrigin(Origin origin, long id, String token) {
        boolean quotable() { return origin.expected() != null; }
        String unitId() { return "u" + id; }
        void check(JsonNode item, String entry) {
            String context = entry + " " + origin.stored();
            assertEquals(origin.expected(), item.path("origin").asText(), context);
            assertEquals(origin.precision(), item.path("time_precision").asText(), context);
        }
    }

    @Test
    void twelveOriginsRemainDeterministicAcrossFiveEntryContracts() throws Exception {
        String dbUrl = System.getenv("PF_DB_URL");
        assertNotNull(dbUrl);
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                dbUrl, "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(dataSource).load().migrate();
        JdbcTemplate db = new JdbcTemplate(dataSource);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String username = "s27_matrix_" + suffix;
        long createdOwner = 0L;
        String videoId = UUID.randomUUID().toString();

        PublicVideoService videos = null;
        try {
            db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')", username, "s27-test-only");
            long owner = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, username);
            createdOwner = owner;
            db.update("INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,NOW(3))",
                    videoId, owner, "s27-matrix/" + videoId, "来源矩阵合成课程", "a".repeat(64), 1L,
                    ORIGINS.size() * STEP_MS, 1L, "PUBLISHED");
            List<StoredOrigin> rows = insertOrigins(db, videoId);
            assertEquals(12, rows.size());

            videos = new PublicVideoService(db, null, null, null, tx);
            VideoSearchService search = new VideoSearchService(db, videos);
            CourseNotesService notes = new CourseNotesService(db, tx, MAPPER);
            var context = new TemporalVideoContextService(db);
            var assistant = assistant(db, tx);
            try {
                verifySearch(search, videoId, owner, rows);
                verifyCaptions(new VideoLearningService(db, videos, tx), videoId, rows);
                verifyQa(db, videoId, rows);
                verifyTimeline(context.assembleContext(videoId, owner, 1L, 1L), rows);
                verifyCritic(db, tx, context, videoId, owner, rows);
                var note = notes.generate(owner, videoId, 1L);
                verifyNotes(MAPPER.valueToTree(note), rows);
                var sessions = verifyAssistant(assistant, videoId, owner, rows);

                var duringReplacement = new VideoSearchService(db, videos, () ->
                        db.update("UPDATE pf_public_video SET evidence_revision=evidence_revision+1 WHERE id=?", videoId));
                var conflict = assertThrows(ApiError.class, () -> duringReplacement.search(videoId, 1L, rows.getFirst().token(),
                        "KEYWORD", VideoSearchService.Viewer.learner(owner)));
                assertEquals(409, conflict.getStatusCode().value());
                assertThrows(ApiError.class, () -> context.assembleContext(videoId, owner, 1L, 1L));
                assertEquals("STALE", notes.detail(owner, (String) note.get("notes_id")).get("status"));
                rejectReuse(assistant, owner, videoId, 1L, sessions);
                db.update("UPDATE pf_public_video SET source_version=2, evidence_revision=3 WHERE id=?", videoId);
                assertThrows(ApiError.class, () -> search.search(videoId, 1L, "矩阵", "KEYWORD",
                        VideoSearchService.Viewer.learner(owner)));
                var fresh = search.search(videoId, 2L, "矩阵", "KEYWORD", VideoSearchService.Viewer.learner(owner));
                assertEquals(List.of(), fresh.get("items"));
                assertTrue(VideoQaService.textUnits(db, videoId, 2L, null).isEmpty());
                assertTrue(context.assembleContext(videoId, owner, 2L, 3L).units().isEmpty());
                var freshNote = notes.generate(owner, videoId, 2L);
                assertEquals("NO_EVIDENCE", freshNote.get("status"));
                assertEquals(List.of(), freshNote.get("chapters"));
                rejectReuse(assistant, owner, videoId, 2L, sessions);
            } finally {
                assistant.shutdown();
            }
        } finally {
            long owner = createdOwner;
            if (owner > 0) {
                db.update("DELETE FROM pf_companion_message WHERE owner_id=?", owner);
                db.update("DELETE FROM pf_companion_session WHERE owner_id=?", owner);
            }
            db.update("DELETE FROM pf_course_note_chapter WHERE notes_id IN (SELECT id FROM pf_course_note WHERE video_id=?)", videoId);
            db.update("DELETE FROM pf_course_note WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_analysis_run WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_mode_report WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_video_segment WHERE video_id=?", videoId);
            db.update("DELETE FROM pf_public_video WHERE id=?", videoId);
            if (owner > 0) db.update("DELETE FROM pf_user WHERE id=?", owner);
            if (videos != null) videos.stopHeartbeats();
        }
    }

    private static List<StoredOrigin> insertOrigins(JdbcTemplate db, String videoId) {
        List<StoredOrigin> rows = new ArrayList<>();
        for (int index = 0; index < ORIGINS.size(); index++) {
            Origin origin = ORIGINS.get(index);
            String token = "matrixcue" + (100 + index);
            long start = index * STEP_MS + 1_000L;
            long end = start + 2_000L;
            GeneratedKeyHolder key = new GeneratedKeyHolder();
            db.update(connection -> {
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,origin,time_precision,text_content) "
                                + "VALUES(?,1,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS);
                statement.setString(1, videoId);
                statement.setLong(2, start);
                statement.setLong(3, end);
                statement.setString(4, origin.type());
                statement.setString(5, origin.stored());
                statement.setString(6, origin.precision());
                statement.setString(7, "矩阵片段 " + token + " 保留原始出处。");
                return statement;
            }, key);
            rows.add(new StoredOrigin(origin, key.getKey().longValue(), token));
        }
        return List.copyOf(rows);
    }

    private static void verifySearch(VideoSearchService search, String video, long owner, List<StoredOrigin> rows) {
        for (StoredOrigin row : rows) {
            var result = search.search(video, 1L, row.token(), "KEYWORD", VideoSearchService.Viewer.learner(owner));
            JsonNode items = MAPPER.valueToTree(result.get("items"));
            assertEquals(row.quotable() ? 1 : 0, items.size(), "search " + row);
            if (row.quotable()) {
                assertEquals(row.id(), items.get(0).path("segment_id").asLong());
                row.check(items.get(0), "search");
            }
        }
    }

    private static void verifyCaptions(VideoLearningService learning, String video, List<StoredOrigin> rows) {
        var captions = learning.captions(video, null, null, null, 100);
        String exported = learning.captionsVtt(video);
        for (StoredOrigin row : rows) {
            boolean caption = row.quotable() && "NARRATION".equals(row.origin().type());
            var found = captions.stream().filter(item -> ((Number) item.get("segment_id")).longValue() == row.id()).toList();
            assertEquals(caption ? 1 : 0, found.size(), "captions " + row);
            if (caption) row.check(MAPPER.valueToTree(found.getFirst()), "captions");
            assertEquals(caption, exported.contains(row.token()), "export " + row);
        }
    }

    private static void verifyQa(JdbcTemplate db, String video, List<StoredOrigin> rows) {
        var gate = new VideoQaDraft(MAPPER, contractsDirectory());
        var units = VideoQaService.textUnits(db, video, 1L, null);
        for (StoredOrigin row : rows) {
            var found = units.stream().filter(unit -> row.unitId().equals(unit.get("id"))).toList();
            assertEquals(row.quotable() ? 1 : 0, found.size(), "qa " + row);
            ObjectNode draft = MAPPER.createObjectNode().put("status", "ANSWERED");
            draft.putArray("sentences").addObject().put("text", row.token()).putArray("cites").add(row.unitId());
            Set<String> served = Set.of(row.unitId());
            if ("INTERACTION".equals(row.origin().type())) {
                assertThrows(VideoQaDraft.ForeignCitation.class,
                        () -> VideoQaService.gateDraft(db, gate, draft, video, 1L, null, served));
                continue;
            }
            var gated = VideoQaService.gateDraft(db, gate, draft, video, 1L, null, served);
            assertEquals(found.size(), gated.sentences().size(), "gate " + row);
            if (row.quotable()) {
                row.check(MAPPER.valueToTree(found.getFirst()), "qa");
                row.check(gated.sentences().at("/0/citations/0"), "gate");
                assertThrows(VideoQaDraft.ForeignCitation.class,
                        () -> VideoQaService.gateDraft(db, gate, draft, video, 2L, null, served));
            }
        }
    }

    private static void verifyTimeline(TemporalVideoContext context, List<StoredOrigin> rows) {
        for (StoredOrigin row : rows) {
            var found = context.units().stream().filter(unit -> unit.unitId().equals(String.valueOf(row.id()))).toList();
            assertEquals(row.origin().kind() == null ? 0 : 1, found.size(), "timeline " + row);
            if (found.isEmpty()) continue;
            var unit = found.getFirst();
            assertEquals(row.origin().kind(), unit.sourceKind());
            if (row.quotable()) row.check(MAPPER.valueToTree(unit), "timeline");
            else assertTrue(unit.text().isEmpty() && unit.ocrText().isEmpty());
        }
        assertEquals(4, context.coverage().get("imported_caption_count"));
        assertEquals(5, context.coverage().get("narration_count"));
        assertEquals("IMPORTED", context.coverage().get("asr_status"));
    }

    private static void verifyCritic(JdbcTemplate db, TransactionTemplate tx, TemporalVideoContextService context,
            String video, long owner, List<StoredOrigin> rows) {
        var router = new AnalysisModeRouter();
        var verifier = new EvidenceVerificationService();
        var reports = new VideoModeReportService(db, router, context, verifier, MAPPER);
        var loop = new VideoAgentLoopService(db, tx, MAPPER, router, context, reports, verifier,
                new SentenceClaimAuditService(verifier));
        JsonNode run = MAPPER.valueToTree(loop.analyze(video, owner, "矩阵片段", "GENERAL"));
        JsonNode rounds = run.required("rounds");
        JsonNode last = rounds.get(rounds.size() - 1);
        JsonNode bindings = last.required("claim_bindings");
        assertEquals(8, bindings.size());
        for (StoredOrigin row : rows) {
            if (!row.quotable()) continue;
            var binding = bindings.valueStream().filter(b -> b.path("unit_id").asLong() == row.id()).findFirst().orElseThrow();
            row.check(binding, "critic");
            String kind = "SYNTHETIC".equals(row.origin().stored()) ? "SYNTHETIC_SCRIPT" : row.origin().kind();
            assertEquals(kind, binding.required("source_kind").asText());
        }
        JsonNode persisted = MAPPER.valueToTree(loop.listRuns(video, owner));
        JsonNode verdict = persisted.at("/0/rounds/" + (rounds.size() - 1) + "/critic_verdict");
        assertEquals("EXTRACTIVE_QUOTES", verdict.required("verification_scope").asText());
        assertEquals(8, verdict.required("verified_claim_count").asInt());
        assertEquals(4, verdict.required("imported_caption_verified_count").asInt());
        assertEquals(1, verdict.required("manual_narration_verified_count").asInt());
        JsonNode audit = verdict.required("sentence_claim_audit");
        assertEquals("SENTENCE_CLAIM_AUDIT", audit.required("mode").asText());
        assertTrue(audit.required("supported_count").asInt() > 0);
        assertEquals(last.at("/executor_output/sections").size(), audit.required("supported_count").asInt());
        assertEquals(0, audit.required("insufficient_count").asInt());
        assertEquals(0, audit.required("contradicted_count").asInt());
    }

    private static void verifyNotes(JsonNode note, List<StoredOrigin> rows) {
        var citations = note.path("chapters").findValues("citations");
        for (StoredOrigin row : rows) {
            int count = 0;
            for (JsonNode group : citations) {
                for (JsonNode citation : group) {
                    if (citation.path("segment_id").asLong() != row.id()) continue;
                    row.check(citation, "notes");
                    count++;
                }
            }
            assertEquals(row.quotable(), count > 0, "notes " + row);
        }
    }

    private static CompanionAssistantService assistant(JdbcTemplate db, TransactionTemplate tx) {
        var memory = new PersonalMemoryService(db, tx);
        var retrieval = new HybridRetrievalService(db, new AnalysisModeRouter(), memory, null, null);
        return new CompanionAssistantService(MAPPER, db, retrieval, memory, null, null, null, null, null, null,
                null, null, "", "", "matrix", 5_000L, 100);
    }

    private static List<String> verifyAssistant(CompanionAssistantService assistant, String video,
            long owner, List<StoredOrigin> rows) {
        List<String> sessions = new ArrayList<>();
        for (StoredOrigin row : rows) {
            var first = assistant.chat(owner, new CompanionAssistantService.ChatRequest(
                    "请解释 " + row.token(), video, 1L, null, 0L, List.of(), null, true));
            String session = (String) first.get("session_id");
            assertNotNull(session);
            sessions.add(session);
            var reply = followup(assistant, owner, video, 1L, session);
            assertEquals(row.quotable(), reply.get("followup_reused"), "reuse " + row);
            for (var result : List.of(first, reply)) {
                JsonNode refs = MAPPER.valueToTree(result.get("citations"));
                assertEquals(row.quotable() ? 1 : 0, refs.size(), "assistant " + row);
                if (row.quotable()) {
                    assertEquals(row.id(), refs.get(0).path("id").asLong());
                    row.check(refs.get(0), "assistant");
                }
            }
        }
        return sessions;
    }

    private static Map<String, Object> followup(CompanionAssistantService assistant, long owner,
            String video, long version, String session) {
        return assistant.chat(owner, new CompanionAssistantService.ChatRequest(
                FOLLOWUP, video, version, null, 0L, List.of(), session, false));
    }

    private static void rejectReuse(CompanionAssistantService assistant, long owner, String video,
            long version, List<String> sessions) {
        for (String session : sessions) {
            var response = followup(assistant, owner, video, version, session);
            assertFalse(Boolean.TRUE.equals(response.get("followup_reused")));
            assertEquals(List.of(), response.get("citations"));
        }
    }

    private static String contractsDirectory() {
        for (String candidate : List.of("packages/contracts", "../../packages/contracts")) {
            if (Files.isDirectory(Path.of(candidate))) return candidate;
        }
        return "packages/contracts";
    }
}
