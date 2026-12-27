package dev.pitayaflow.backend.interview;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public final class ReviewIncrementalReuseService {
    public interface Planner {
        Map<String,Object> incrementalPlan(long ownerId, String mediaId);
    }

    public record Practice(long revision, String sha256) {}
    public record Snapshot(long ownerId, String mediaId, String sourceId, long sourceRevision, long speakerRevision,
                           long outlineRevision, long selectionRevision, List<Map<String,Object>> materials,
                           Map<String,Practice> practice, String ruleVersion, String modelVersion, String toolVersion,
                           String modelRoute, Map<String,String> segmentsByQuestion) {
        Practice answer(String id) { return practice.getOrDefault(id, new Practice(0, "")); }
        String digest(String id, String materialsSha) {
            return computeDependencySha256(ownerId, mediaId, sourceId, sourceRevision, speakerRevision, outlineRevision,
                    id, segmentsByQuestion.get(id), materialsSha, answer(id).revision(), answer(id).sha256(),
                    ruleVersion, modelVersion, toolVersion, selectionRevision, modelRoute);
        }
    }
    public record CachedQuestion(String sourceJobId, JsonNode question, JsonNode degradation) {}
    public record ReusePlan(Map<String,CachedQuestion> reusableQuestions, List<String> recomputeQuestionIds,
                            Map<String,String> invalidationReasons) {
        public Map<String,Object> view() {
            int total = reusableQuestions.size() + recomputeQuestionIds.size();
            return Map.of("reusable_question_ids", List.copyOf(reusableQuestions.keySet()),
                    "recompute_question_ids", recomputeQuestionIds, "invalidation_reasons", invalidationReasons,
                    "reuse_ratio", total == 0 ? 0.0 : (double) reusableQuestions.size() / total);
        }
    }
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;

    public ReviewIncrementalReuseService(JdbcTemplate db, TransactionTemplate tx, ObjectMapper mapper) {
        this.db = db;
        this.tx = tx;
        this.mapper = mapper;
    }

    public static String computeDependencySha256(long ownerId, String mediaId, String sourceId, long sourceRevision,
            long speakerRevision, long outlineRevision, String questionId, String segmentsSha, String materialsSha,
            long practiceRevision, String practiceSha, String ruleVersion, String modelVersion, String toolVersion) {
        return digest(ownerId, mediaId, sourceId, sourceRevision, speakerRevision, outlineRevision, questionId,
                segmentsSha, materialsSha, practiceRevision, practiceSha, ruleVersion, modelVersion, toolVersion);
    }

    public static String computeDependencySha256(long ownerId, String mediaId, String sourceId, long sourceRevision,
            long speakerRevision, long outlineRevision, String questionId, String segmentsSha, String materialsSha,
            long practiceRevision, String practiceSha, String ruleVersion, String modelVersion, String toolVersion,
            long selectionRevision, String modelRoute) {
        return digest(ownerId, mediaId, sourceId, sourceRevision, speakerRevision, outlineRevision, questionId,
                segmentsSha, materialsSha, practiceRevision, practiceSha, ruleVersion, modelVersion, toolVersion,
                selectionRevision, modelRoute);
    }

    private static String digest(Object... fields) {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            for (Object field : fields) {
                byte[] bytes = field.toString().getBytes(StandardCharsets.UTF_8);
                hash.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                hash.update(bytes);
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private String json(Object value) {
        try {
            return mapper.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("review dependency serialization failed", error);
        }
    }

    private JsonNode parse(String value) {
        if (value == null || value.isBlank()) return mapper.nullNode();
        try {
            return mapper.readTree(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("invalid cached review", error);
        }
    }

    /** Include every assigned segment, even if the model omitted its citation. Preserve outline order. */
    public Map<String,String> segmentDigests(JsonNode groups, List<Map<String,Object>> segments) {
        var byId = new HashMap<String,Map<String,Object>>();
        for (var segment : segments) byId.put((String) segment.get("id"), segment);
        var result = new LinkedHashMap<String,String>();
        for (var group : groups) {
            var assigned = new ArrayList<Map<String,Object>>();
            for (String key : List.of("question_ids", "answer_ids")) {
                for (var ref : group.path(key)) {
                    var segment = byId.get(ref.asText());
                    if (segment == null) throw new IllegalStateException("missing outline segment");
                    assigned.add(segment);
                }
            }
            result.put(group.path("id").asText(), digest(json(group), json(assigned)));
        }
        return result;
    }

    private String materialRefs(Snapshot input) {
        return json(input.materials().stream().map(item -> Map.of("material_id", item.get("material_id"),
                "revision", item.get("revision"))).toList());
    }

    private String invalidSource(Snapshot input, boolean lock) {
        String lockClause = lock ? " FOR UPDATE" : "";
        var sources = db.queryForList("""
                SELECT s.id FROM pf_media m JOIN pf_transcript_source s ON s.media_id=m.id AND s.owner_id=m.owner_id
                    AND s.media_version=m.content_version
                JOIN pf_transcript_revision r ON r.source_id=s.id AND r.revision=s.current_revision
                JOIN pf_review_outline o ON o.source_id=s.id
                JOIN pf_review_outline_revision v ON v.source_id=s.id AND v.revision=o.current_revision
                WHERE m.owner_id=? AND m.id=? AND m.status='ACTIVE' AND s.id=? AND s.current_revision=?
                    AND r.speaker_revision=? AND o.current_revision=? AND v.transcript_revision=s.current_revision""" + lockClause,
                input.ownerId(), input.mediaId(), input.sourceId(), input.sourceRevision(), input.speakerRevision(),
                input.outlineRevision());
        if (sources.size() != 1) return "SOURCE_CHANGED";
        var selection = db.queryForList(
                "SELECT revision,materials_json FROM pf_review_selection WHERE media_id=? AND owner_id=?" + lockClause,
                input.mediaId(), input.ownerId());
        long revision = selection.isEmpty() ? 0 : ((Number) selection.getFirst().get("revision")).longValue();
        String selected = selection.isEmpty() ? "[]" : (String) selection.getFirst().get("materials_json");
        if (revision != input.selectionRevision() || !parse(selected).equals(parse(json(input.materials())))) {
            return "MATERIAL_CHANGED";
        }
        for (var item : input.materials()) {
            if (db.queryForList("""
                    SELECT m.id FROM pf_material m JOIN pf_material_revision r ON r.material_id=m.id AND r.revision=m.current_revision
                    WHERE m.owner_id=? AND m.id=? AND m.status='ACTIVE' AND m.current_revision=? AND r.extracted_sha256=?""" + lockClause,
                    input.ownerId(), item.get("material_id"), item.get("revision"), item.get("sha256")).isEmpty()) {
                return "MATERIAL_CHANGED";
            }
        }
        return "";
    }

    public ReusePlan planIncrementalReuse(Snapshot input) {
        return planIncrementalReuse(input, true);
    }

    public ReusePlan planIncrementalReuse(Snapshot input, boolean lock) {
        return tx.execute(status -> {
            var hits = new LinkedHashMap<String,CachedQuestion>();
            var reasons = new LinkedHashMap<String,String>();
            String invalid = invalidSource(input, lock);
            if (!invalid.isEmpty()) {
                input.segmentsByQuestion().keySet().forEach(id -> reasons.put(id, invalid));
                return new ReusePlan(hits, List.copyOf(reasons.keySet()), reasons);
            }
            var current = new HashMap<String,Practice>();
            String lockClause = lock ? " FOR UPDATE" : "";
            String cacheLockClause = lock ? " FOR SHARE" : "";
            db.query("""
                    SELECT p.question_id,p.current_revision,r.text_sha256 FROM pf_practice_answer p
                    JOIN pf_practice_answer_revision r ON r.media_id=p.media_id AND r.question_id=p.question_id
                        AND r.revision=p.current_revision
                    WHERE p.owner_id=? AND p.media_id=? AND p.source_revision=? AND p.outline_revision=?""" + lockClause,
                    rs -> { current.put(rs.getString(1), new Practice(rs.getLong(2), rs.getString(3))); },
                    input.ownerId(), input.mediaId(), input.sourceRevision(), input.outlineRevision());
            String materialsSha = digest(json(input.materials()));
            String refs = materialRefs(input);
            for (String id : input.segmentsByQuestion().keySet()) {
                if (!java.util.Objects.equals(input.practice().get(id), current.get(id))) {
                    reasons.put(id, "PRACTICE_CHANGED");
                    continue;
                }
                String key = input.digest(id, materialsSha);
                var rows = db.queryForList("""
                        SELECT c.* FROM pf_review_question_cache c JOIN pf_job j ON j.id=c.source_job_id
                            AND j.media_id=c.media_id AND j.owner_id=c.owner_id AND j.status='SUCCEEDED'
                        WHERE c.owner_id=? AND c.media_id=? AND c.question_id=? AND c.dependency_sha256=?""" + cacheLockClause,
                        input.ownerId(), input.mediaId(), id, key);
                if (rows.isEmpty()) {
                    var previous = db.queryForList("""
                            SELECT source_id,source_revision,speaker_revision,outline_revision,selection_revision,
                                material_refs_json,practice_revision,rule_version,tool_version,model_version,model_route
                            FROM pf_review_question_cache WHERE owner_id=? AND media_id=? AND question_id=?
                            ORDER BY created_at DESC LIMIT 1
                            """, input.ownerId(), input.mediaId(), id);
                    String reason = previous.isEmpty() ? "CACHE_MISS" : mismatch(input, id, refs, previous.getFirst());
                    reasons.put(id, reason.isEmpty() ? "DEPENDENCY_CHANGED" : reason);
                    continue;
                }
                var row = rows.getFirst();
                String reason = mismatch(input, id, refs, row);
                if (!reason.isEmpty()) {
                    reasons.put(id, reason);
                    continue;
                }
                JsonNode question = parse((String) row.get("question_json"));
                if (!id.equals(question.path("id").asText())) {
                    reasons.put(id, "CACHE_MISS");
                    continue;
                }
                hits.put(id, new CachedQuestion((String) row.get("source_job_id"), question,
                        parse((String) row.get("degradation_json"))));
            }
            return new ReusePlan(hits, List.copyOf(reasons.keySet()), reasons);
        });
    }

    private String mismatch(Snapshot input, String id, String refs, Map<String,Object> row) {
        if (!input.sourceId().equals(row.get("source_id")) || input.sourceRevision() != ((Number) row.get("source_revision")).longValue()
                || input.speakerRevision() != ((Number) row.get("speaker_revision")).longValue()
                || input.outlineRevision() != ((Number) row.get("outline_revision")).longValue()) return "SOURCE_CHANGED";
        if (!input.ruleVersion().equals(row.get("rule_version")) || !input.toolVersion().equals(row.get("tool_version"))
                || !input.modelVersion().equals(row.get("model_version"))
                || !input.modelRoute().equals(row.get("model_route"))) return "PROTOCOL_CHANGED";
        if (input.selectionRevision() != ((Number) row.get("selection_revision")).longValue()
                || !refs.equals(row.get("material_refs_json"))) return "MATERIAL_CHANGED";
        if (input.answer(id).revision() != ((Number) row.get("practice_revision")).longValue()) return "PRACTICE_CHANGED";
        return "";
    }

    /** Called in the publication transaction after inserting the immutable result. Keep the original job for hits. */
    public void indexPublishedReport(Snapshot input, String jobId, JsonNode report) {
        tx.executeWithoutResult(status -> {
            String refs = materialRefs(input);
            String materialsSha = digest(json(input.materials()));
            var notes = new HashMap<String,JsonNode>();
            for (var note : report.path("degradations")) notes.put(note.path("question_id").asText(), note);
            for (var question : report.path("questions")) {
                String id = question.path("id").asText();
                if (report.path("incremental_reuse").path("source_job_ids").has(id)) continue;
                db.update("""
                        INSERT INTO pf_review_question_cache(id,owner_id,media_id,source_id,question_id,dependency_sha256,
                            source_revision,speaker_revision,outline_revision,selection_revision,practice_revision,
                            rule_version,model_version,tool_version,model_route,material_refs_json,source_job_id,question_json,degradation_json)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) AS incoming
                        ON DUPLICATE KEY UPDATE selection_revision=incoming.selection_revision,model_route=incoming.model_route,
                            source_job_id=incoming.source_job_id,question_json=incoming.question_json,
                            degradation_json=incoming.degradation_json,material_refs_json=incoming.material_refs_json
                        """, UUID.randomUUID().toString(), input.ownerId(), input.mediaId(), input.sourceId(), id,
                        input.digest(id, materialsSha), input.sourceRevision(), input.speakerRevision(), input.outlineRevision(),
                        input.selectionRevision(), input.answer(id).revision(), input.ruleVersion(), input.modelVersion(),
                        input.toolVersion(), input.modelRoute(), refs, jobId, json(question), json(notes.get(id)));
            }
        });
    }

    public ObjectNode assembleAtomicReport(ObjectNode base, Map<String,CachedQuestion> reusedQuestions,
                                            JsonNode recomputedQuestions, List<String> orderedQuestionIds) {
        ObjectNode report = base.deepCopy();
        var questions = report.putArray("questions");
        var pending = new HashMap<String,JsonNode>();
        for (var question : recomputedQuestions) {
            String id = question.path("id").asText();
            if (pending.put(id, question) != null || reusedQuestions.containsKey(id)) {
                throw new IllegalStateException("duplicate review question");
            }
        }
        if (new HashSet<>(orderedQuestionIds).size() != orderedQuestionIds.size()
                || pending.size() + reusedQuestions.size() != orderedQuestionIds.size()) {
            throw new IllegalStateException("invalid review coverage");
        }
        for (String id : orderedQuestionIds) {
            var hit = reusedQuestions.get(id);
            JsonNode question = hit == null ? pending.get(id) : hit.question();
            if (question == null || !id.equals(question.path("id").asText())) {
                throw new IllegalStateException("missing review question");
            }
            questions.add(question.deepCopy());
            if (hit == null || hit.degradation().isNull()) continue;
            JsonNode note = hit.degradation();
            boolean alreadyPresent = false;
            for (JsonNode existing : report.path("degradations")) {
                if (existing.path("question_id").asText().equals(note.path("question_id").asText())) {
                    alreadyPresent = true;
                    break;
                }
            }
            if (alreadyPresent) continue;
            report.withArray("degradations").add(note.deepCopy());
            report.put("refs_dropped", report.path("refs_dropped").asInt() + note.path("dropped_question_refs").asInt()
                    + note.path("dropped_answer_refs").asInt());
            report.put("points_dropped", report.path("points_dropped").asInt() + note.path("dropped_points").asInt());
        }
        return report;
    }
}
