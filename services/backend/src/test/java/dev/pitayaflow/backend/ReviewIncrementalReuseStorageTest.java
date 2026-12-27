package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.pitayaflow.backend.interview.ReviewIncrementalReuseService;
import dev.pitayaflow.backend.interview.InterviewEnhancementController;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named = "PF_S5_INTEGRATION", matches = "1")
class ReviewIncrementalReuseStorageTest {
    static JdbcTemplate db;
    static TransactionTemplate tx;

    @BeforeAll
    static void setup() {
        var source = new DriverManagerDataSource(System.getenv("PF_DB_URL"), "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    }

    final ObjectMapper mapper = new ObjectMapper();
    final String media = UUID.randomUUID().toString();
    final String source = UUID.randomUUID().toString();
    final MaterialService materials = new MaterialService(db, tx, mapper);
    final PracticeService practice = new PracticeService(db, tx, mapper, materials);
    final ReviewIncrementalReuseService reuse = new ReviewIncrementalReuseService(db, tx, mapper);
    final DurableCallLedgerService ledger = new DurableCallLedgerService(db, tx);
    final AgentService bridge = mock(AgentService.class);
    final QuestionReviewService reviews = new QuestionReviewService(db, tx, mapper, new JobLease(db), bridge,
            materials, practice, "fixture", "success", "review", true, 0, 300,
            new PolicySnapshots(db, mapper, "../../packages/contracts"), new ReviewDraftContract(mapper, "../../packages/contracts"),
            null, null, null, reuse, ledger);
    final List<List<String>> dispatched = new ArrayList<>();
    long owner;

    long account() {
        String name = "e4_" + UUID.randomUUID().toString().substring(0, 16);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,'fixture','USER')", name);
        return db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, name);
    }

    String seed() throws Exception {
        owner = account();
        db.update("""
                INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,kind,status)
                VALUES(?,?,?,'fixture.wav',?,1,'WAV','ACTIVE')
                """, media, owner, media, "a".repeat(64));
        db.update("INSERT INTO pf_transcript_source(id,owner_id,media_id,media_version,current_revision) VALUES(?,?,?,1,1)",
                source, owner, media);
        var segments = new ArrayList<TranscriptService.Segment>();
        var groups = mapper.createArrayNode();
        for (int i = 1; i <= 3; i++) {
            segments.add(new TranscriptService.Segment("p" + i, i * 1000, i * 1000 + 300, "prompt " + i, "A", "INTERVIEWER", 0, null));
            segments.add(new TranscriptService.Segment("a" + i, i * 1000 + 400, i * 1000 + 800, "answer " + i, "B", "ME", 0, null));
            var group = groups.addObject().put("id", "q-" + i);
            if (i == 2) group.put("parent_id", "q-1");
            group.putArray("question_ids").add("p" + i);
            group.putArray("answer_ids").add("a" + i);
        }
        db.update("""
                INSERT INTO pf_transcript_revision(source_id,revision,origin,content_sha256,speaker_revision,provider,model,parameters_json)
                VALUES(?,1,'HUMAN',?,1,'fixture','fixture','{}')
                """, source, TranscriptService.hash(mapper.writeValueAsString(segments)));
        for (var segment : segments) {
            db.update("""
                    INSERT INTO pf_transcript_segment(source_id,revision,segment_id,start_ms,end_ms,text_content,speaker_id,role_name,track_index)
                    VALUES(?,1,?,?,?,?,?,?,0)
                    """, source, segment.id(), segment.startMs(), segment.endMs(), segment.text(), segment.speakerId(), segment.role());
        }
        reviews.reviseOutline(owner, media, mapper.createObjectNode().put("expected_revision", 0)
                .put("transcript_revision", 1).set("groups", groups));
        var item = materials.ingest(owner, "fixture", "TXT", new byte[]{65}, "background.txt");
        String material = (String) item.get("material_id");
        materials.select(owner, media, 0, List.of(material));
        ReflectionTestUtils.setField(reviews, "configuredPort", 18080);
        ReflectionTestUtils.setField(reviews, "localPort", 18080);
        when(bridge.validResult(any())).thenReturn(true);
        when(bridge.invoke(any(), any(), any())).thenAnswer(call -> {
            assertTrue(call.<BooleanSupplier>getArgument(2).getAsBoolean());
            return respond(call.getArgument(0));
        });
        return material;
    }

    JsonNode respond(JsonNode spec) {
        String attempt = spec.path("attempt_id").asText(), token = spec.path("grant_token").asText();
        assertEquals("DISPATCHING", db.queryForObject("SELECT state FROM pf_agent_call_ledger WHERE attempt_id=?", String.class, attempt));
        var page = reviews.authorized(attempt, token, media, Long.toString(owner));
        var frame = mapper.createObjectNode().put("provider", "pf-scripted").put("model", "pf-scripted")
                .put("delivery_usable", true).put("delivery_reason", "accepted");
        for (String key : List.of("task_id", "run_id", "attempt_id", "execution_epoch")) frame.set(key, spec.path(key));
        frame.putObject("cleanup").put("tree_stop_confirmed", true).put("home_removed", true);
        frame.putObject("validation").put("usable", true);
        frame.putObject("execution").put("policy_hash", spec.path("policy_hash").asText()).put("requests_admitted", 1)
                .put("requests_denied", 0).put("tool_calls", 1).put("output_bytes", 100);
        frame.putObject("usage").put("input", 4).put("output", 5).put("total", 9);
        frame.putArray("registered_tools").add("read_review_transcript");
        var draft = frame.putObject("draft").put("source_id", source).put("source_revision", 1).put("outline_revision", 1);
        draft.putArray("unassigned_refs");
        var questions = draft.putArray("questions");
        var ids = new ArrayList<String>();
        for (var group : page.path("outline").path("groups")) {
            String id = group.path("id").asText();
            ids.add(id);
            var question = questions.addObject().put("id", id).put("advice", "fixture " + dispatched.size()).put("reason", "fixture");
            question.putArray("gaps");
            question.putArray("covered_points");
            question.putArray("question_refs").addObject().put("segment_id", group.path("question_ids").get(0).asText());
            question.putArray("answer_refs").addObject().put("segment_id", group.path("answer_ids").get(0).asText());
        }
        if (!dispatched.isEmpty()) {
            assertEquals("q-1", page.path("reused_parent_context").get(0).path("id").asText());
        }
        assertEquals(2 * ids.size(), page.path("segments").size());
        dispatched.add(ids);
        reviews.ready(attempt, token, media, Long.toString(owner));
        return frame;
    }

    String publish() {
        String job = (String) reviews.accept(owner, media, UUID.randomUUID().toString()).get("task_id");
        reviews.run(job);
        assertEquals("SUCCEEDED", db.queryForObject("SELECT status FROM pf_job WHERE id=?", String.class, job));
        return job;
    }

    String stored(String job) {
        return db.queryForObject("SELECT report_json FROM pf_review_result WHERE job_id=?", String.class, job);
    }

    @Test
    void onlyModifiedPracticeIsSentAndPublishedWithOriginalSiblings() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            try {
                verifyRoundTrip();
            } catch (Exception error) {
                throw new AssertionError(error);
            }
        });
    }

    void verifyRoundTrip() throws Exception {
        String material = seed();
        String originalJob = publish();
        String original = stored(originalJob);
        assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM pf_review_question_cache WHERE media_id=?", Integer.class, media));
        practice.save(owner, media, originalJob, "q-2", 0, "revised fixture");
        var plan = reviews.incrementalPlan(owner, media);
        assertEquals(List.of("q-1", "q-3"), plan.get("reusable_question_ids"));
        assertEquals(List.of("q-2"), plan.get("recompute_question_ids"));
        assertEquals(2.0 / 3, plan.get("reuse_ratio"));
        assertEquals(Map.of("q-2", "PRACTICE_CHANGED"), plan.get("invalidation_reasons"));
        var mvc = MockMvcBuilders.standaloneSetup(new InterviewEnhancementController(null, null, null, reviews)).build();
        String url = "/api/v1/media/" + media + "/review/incremental-plan";
        mvc.perform(post(url)).andExpect(status().isUnauthorized());
        mvc.perform(post(url).requestAttr("pf_user_id", owner)).andExpect(status().isOk());
        long other = account();
        mvc.perform(post(url).requestAttr("pf_user_id", other)).andExpect(status().isNotFound());
        var inputs = new java.util.LinkedHashMap<String,String>();
        for (String id : List.of("q-1", "q-2", "q-3")) inputs.put(id, "identical");
        var foreign = new ReviewIncrementalReuseService.Snapshot(other, media, source, 1, 1, 1, 1,
                materials.selection(owner, media, false).materials(), Map.of(), QuestionReviewService.RULE,
                QuestionReviewService.MODEL, QuestionReviewService.TOOL, "review", inputs);
        assertTrue(reuse.planIncrementalReuse(foreign).reusableQuestions().isEmpty());

        var next = mapper.readTree(stored(publish()));
        assertEquals(List.of(List.of("q-1", "q-2", "q-3"), List.of("q-2")), dispatched);
        assertEquals(original, stored(originalJob));
        var oldQuestions = mapper.readTree(original).path("questions");
        var questions = next.path("questions");
        assertEquals(3, questions.size());
        assertEquals(oldQuestions.get(0), questions.get(0));
        assertEquals("q-2", questions.get(1).path("id").asText());
        assertNotEquals(oldQuestions.get(1), questions.get(1));
        assertEquals(oldQuestions.get(2), questions.get(2));
        var audit = next.path("incremental_reuse");
        assertEquals(originalJob, audit.path("source_job_ids").path("q-1").asText());
        assertEquals(originalJob, audit.path("source_job_ids").path("q-3").asText());
        assertEquals(2.0 / 3, audit.path("reuse_ratio").asDouble());
        assertEquals(2, ledger.budgetSnapshot(owner, "INTERVIEW_REVIEW").usedUnits());
        assertEquals(1.0, reviews.incrementalPlan(owner, media).get("reuse_ratio"));
        assertThrows(IllegalStateException.class, () -> reuse.assembleAtomicReport(mapper.createObjectNode(), Map.of(),
                questions, List.of("q-1", "q-1", "q-3")));
        assertThrows(IllegalStateException.class, () -> reuse.assembleAtomicReport(mapper.createObjectNode(), Map.of(),
                questions, List.of("q-1", "q-2", "missing")));
        db.update("UPDATE pf_review_question_cache SET rule_version='old' WHERE media_id=?", media);
        assertEquals(0.0, reviews.incrementalPlan(owner, media).get("reuse_ratio"));
        db.update("UPDATE pf_review_question_cache SET rule_version=? WHERE media_id=?", QuestionReviewService.RULE, media);
        db.update("""
                INSERT INTO pf_transcript_revision(source_id,revision,origin,content_sha256,speaker_revision,provider,model,parameters_json)
                VALUES(?,2,'HUMAN',?,1,'fixture','fixture','{}')
                """, source, "b".repeat(64));
        db.update("""
                INSERT INTO pf_transcript_segment(source_id,revision,segment_id,start_ms,end_ms,text_content,speaker_id,role_name,track_index)
                SELECT source_id,2,segment_id,start_ms,end_ms,CONCAT(text_content,' edited'),speaker_id,role_name,track_index
                FROM pf_transcript_segment WHERE source_id=? AND revision=1
                """, source);
        db.update("UPDATE pf_transcript_source SET current_revision=2 WHERE id=?", source);
        assertEquals(0.0, reviews.incrementalPlan(owner, media).get("reuse_ratio"));
        db.update("UPDATE pf_transcript_source SET current_revision=1 WHERE id=?", source);
        assertEquals(1.0, reviews.incrementalPlan(owner, media).get("reuse_ratio"));
        materials.delete(owner, material);
        var revoked = reviews.incrementalPlan(owner, media);
        assertEquals(0.0, revoked.get("reuse_ratio"));
        assertEquals(Map.of("q-1", "MATERIAL_CHANGED", "q-2", "MATERIAL_CHANGED", "q-3", "MATERIAL_CHANGED"),
                revoked.get("invalidation_reasons"));
    }

    @Test
    void prefixSeparatesAdjacentUtf8Fields() {
        assertNotEquals(digest("ab", "c"), digest("a", "bc"));
    }

    @Test
    void selectionRevisionAndModelRouteInvalidateDependencyHash() {
        String first = ReviewIncrementalReuseService.computeDependencySha256(1, media, source, 1, 1, 1,
                "q-1", "segments", "materials", 0, "", "rule", "model", "tool",
                1, "review:pf-scripted:pf-scripted");
        String changedSelection = ReviewIncrementalReuseService.computeDependencySha256(1, media, source, 1, 1, 1,
                "q-1", "segments", "materials", 0, "", "rule", "model", "tool",
                2, "review:pf-scripted:pf-scripted");
        String changedRoute = ReviewIncrementalReuseService.computeDependencySha256(1, media, source, 1, 1, 1,
                "q-1", "segments", "materials", 0, "", "rule", "model", "tool",
                1, "review-live:deepseek-official:deepseek-v3");
        assertNotEquals(first, changedSelection);
        assertNotEquals(first, changedRoute);
    }

    @Test
    void storedModelRouteChangeInvalidatesReusableCacheRows() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            try {
                seed();
                publish();
                db.update("UPDATE pf_review_question_cache SET model_route=? WHERE media_id=?",
                        "review-live:deepseek-official:deepseek-v3", media);
                var plan = reviews.incrementalPlan(owner, media);
                assertEquals(0.0, plan.get("reuse_ratio"));
                assertEquals("PROTOCOL_CHANGED", ((Map<?, ?>) plan.get("invalidation_reasons")).get("q-1"));
            } catch (Exception error) {
                throw new AssertionError(error);
            }
        });
    }

    @Test
    void partialRecomputeSendsOnlyAssignedSegmentsAndKeepsParentContext() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            try {
                seed();
                String originalJob = publish();
                practice.save(owner, media, originalJob, "q-2", 0, "revised fixture");
                publish();
                assertEquals(List.of(List.of("q-1", "q-2", "q-3"), List.of("q-2")), dispatched);
            } catch (Exception error) {
                throw new AssertionError(error);
            }
        });
    }

    @Test
    void forcedPartialMaterialWindowUsesExcerptForLongMaterial() {
        var adapter = new ReviewMaterialWindowAdapter(mapper,
                new dev.pitayaflow.backend.interview.MaterialExcerptService(db, mapper));
        String text = "# Redis session storage\n" + "session token and cache details ".repeat(300);
        var material = new java.util.LinkedHashMap<String, Object>();
        material.put("material_id", "material-long");
        material.put("revision", 1);
        material.put("sha256", "a".repeat(64));
        material.put("text", text);
        var content = new java.util.LinkedHashMap<String, Object>();
        var segments = List.<Map<String, Object>>of(
                Map.of("id", "p-1", "role", "INTERVIEWER", "text", "How is Redis used?"));
        content.put("segments", segments);
        content.put("materials", List.of(material));
        JsonNode page = adapter.boundEvidencePagePayload(content, List.of(material), segments, segments, null, true);
        assertTrue(page.path("materials").get(0).path("excerpted").asBoolean());
    }

    @Test
    void reusedDegradationIsCountedOnceWhenAssemblingAtomicReport() {
        var base = mapper.createObjectNode().put("refs_dropped", 1).put("points_dropped", 2);
        var degradations = base.putArray("degradations");
        degradations.addObject().put("question_id", "q-1").put("dropped_question_refs", 1)
                .put("dropped_answer_refs", 0).put("dropped_points", 1);
        var question = mapper.createObjectNode().put("id", "q-1");
        var note = mapper.createObjectNode().put("question_id", "q-1").put("dropped_question_refs", 1)
                .put("dropped_answer_refs", 0).put("dropped_points", 1);
        var assembled = reuse.assembleAtomicReport(base, Map.of("q-1",
                new ReviewIncrementalReuseService.CachedQuestion("job", question, note)),
                mapper.createArrayNode(), List.of("q-1"));
        assertEquals(1, assembled.path("degradations").size());
        assertEquals(1, assembled.path("refs_dropped").asInt());
        assertEquals(2, assembled.path("points_dropped").asInt());
    }

    @Test
    void reusableQuestionSurvivesSuccessfulSourceJobRefresh() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            try {
                seed();
                String originalJob = publish();
                practice.save(owner, media, originalJob, "q-2", 0, "revised fixture");
                String replacement = UUID.randomUUID().toString();
                db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,deadline_at)"
                                + " VALUES(?,?,?,1,'REVIEW',?,?, 'SUCCEEDED', DATE_ADD(NOW(3),INTERVAL 300 SECOND))",
                        replacement, owner, media, "refresh_" + UUID.randomUUID(), "0".repeat(64));
                db.update("""
                        INSERT INTO pf_review_result(job_id,attempt_id,run_id,epoch,source_id,source_revision,
                            source_sha256,outline_revision,outline_sha256,report_json)
                        SELECT ?,?,?,epoch,source_id,source_revision,source_sha256,outline_revision,outline_sha256,report_json
                        FROM pf_review_result WHERE job_id=?
                        """, replacement, UUID.randomUUID().toString(), UUID.randomUUID().toString(), originalJob);
                doAnswer(call -> {
                    assertTrue(call.<BooleanSupplier>getArgument(2).getAsBoolean());
                    JsonNode frame = respond(call.getArgument(0));
                    db.update("UPDATE pf_review_question_cache SET source_job_id=? WHERE media_id=? AND question_id IN ('q-1','q-3')",
                            replacement, media);
                    return frame;
                }).when(bridge).invoke(any(), any(), any());
                String published = publish();
                assertNotNull(stored(published));
                var plan = reviews.incrementalPlan(owner, media);
                assertEquals(1.0, plan.get("reuse_ratio"));
            } catch (Exception error) {
                throw new AssertionError(error);
            }
        });
    }

    String digest(String media, String source) {
        return ReviewIncrementalReuseService.computeDependencySha256(1, media, source, 1, 1, 1,
                "q-1", "segments", "materials", 0, "", "rule", "model", "tool");
    }
}
