package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Local evaluation fixture only: no HTTP, object storage, queue, DSH loop, or UI. */
@EnabledIfEnvironmentVariable(named = "PF_CHAIN_LIVE", matches = "1")
class Chain01FixtureTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path LOCAL = Path.of("../../.local/chain-01");
    private static final Path RAW = Path.of("../../.local/asr-raw/full.json");
    private static final long MEDIA_DURATION_MS = 2_070_699;

    @Test
    void importRealParsedSegmentsTwiceIdentically() throws Exception {
        String raw = Files.readString(RAW);
        var asr = new DeepgramAsr(MAPPER, "https://api.deepgram.com/v1/listen", "fixture-only", "nova-3", false);
        List<DeepgramAsr.Segment> parsed = asr.parse(raw, MEDIA_DURATION_MS).segments();
        assertFalse(parsed.isEmpty());
        String rawHash = TranscriptService.hash(raw);
        String source = UUID.nameUUIDFromBytes(("pf-chain-01-source:" + rawHash).getBytes(StandardCharsets.UTF_8)).toString();
        String media = UUID.nameUUIDFromBytes(("pf-chain-01-media:" + rawHash).getBytes(StandardCharsets.UTF_8)).toString();
        String username = "chain01_" + rawHash.substring(0, 12);
        long speaker0 = parsed.stream().filter(s -> "speaker-0".equals(s.speakerId())).count();
        long speaker1 = parsed.stream().filter(s -> "speaker-1".equals(s.speakerId())).count();
        long duration0 = parsed.stream().filter(s -> "speaker-0".equals(s.speakerId())).mapToLong(s -> s.endMs() - s.startMs()).sum();
        long duration1 = parsed.stream().filter(s -> "speaker-1".equals(s.speakerId())).mapToLong(s -> s.endMs() - s.startMs()).sum();
        assertTrue(speaker1 < speaker0 && duration1 < duration0, "interviewer rule is ambiguous");
        String interviewer = "speaker-1";

        ArrayNode groups = MAPPER.createArrayNode();
        ArrayNode unassigned = MAPPER.createArrayNode();
        ObjectNode active = null;
        boolean hasAnswer = false;
        for (DeepgramAsr.Segment segment : parsed) {
            if (interviewer.equals(segment.speakerId())) {
                if (active == null || hasAnswer) {
                    active = MAPPER.createObjectNode();
                    active.put("id", "q-" + (groups.size() + 1));
                    active.set("question_ids", MAPPER.createArrayNode());
                    active.set("answer_ids", MAPPER.createArrayNode());
                    groups.add(active);
                    hasAnswer = false;
                }
                ((ArrayNode) active.get("question_ids")).add(segment.id());
            } else if (active == null) {
                unassigned.add(segment.id());
            } else {
                ((ArrayNode) active.get("answer_ids")).add(segment.id());
                hasAnswer = true;
            }
        }
        assertTrue(groups.size() > 0 && groups.size() <= 40, "deterministic outline exceeds evaluation limit");
        ObjectNode outline = MAPPER.createObjectNode();
        outline.set("groups", groups);
        String outlineJson = MAPPER.writeValueAsString(outline);
        String outlineHash = TranscriptService.hash(outlineJson);

        List<TranscriptService.Segment> records = parsed.stream().map(s -> new TranscriptService.Segment(
                s.id(), s.startMs(), s.endMs(), s.text(), s.speakerId(),
                interviewer.equals(s.speakerId()) ? "INTERVIEWER" : "ME", s.track(), s.confidence())).toList();
        String sourceHash = TranscriptService.hash(MAPPER.writeValueAsString(records));
        JdbcTemplate db = database();
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pf_transcript_source WHERE id=?", Integer.class, source));
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')", username, "local-evaluation-only");
        long owner = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, username);
        db.update("INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,kind,status,duration_ms) VALUES(?,?,?,?,?,1,'AUDIO','ACTIVE',?)",
                media, owner, "chain01/" + media, "local-evaluation.wav", rawHash, MEDIA_DURATION_MS);
        db.update("INSERT INTO pf_transcript_source(id,owner_id,media_id,media_version,current_revision) VALUES(?,?,?,?,1)", source, owner, media, 1);
        db.update("INSERT INTO pf_transcript_revision(source_id,revision,origin,content_sha256,speaker_revision,provider,model,parameters_json) VALUES(?,1,'MACHINE',?,1,'deepgram','nova-3','{}')",
                source, sourceHash);
        byte[] first = importAndRead(db, source, records);
        db.update("DELETE FROM pf_transcript_segment WHERE source_id=? AND revision=1", source);
        byte[] second = importAndRead(db, source, records);
        assertArrayEquals(first, second, "two imports must match byte for byte");
        db.update("INSERT INTO pf_review_outline(source_id,current_revision) VALUES(?,1)", source);
        db.update("INSERT INTO pf_review_outline_revision(source_id,revision,transcript_revision,content_sha256,content_json) VALUES(?,1,1,?,?)",
                source, outlineHash, outlineJson);

        ObjectNode context = MAPPER.createObjectNode();
        context.put("source_id", source);
        context.put("media_id", media);
        context.put("owner_id", owner);
        context.put("source_revision", 1);
        context.put("outline_revision", 1);
        context.put("source_sha256", sourceHash);
        context.put("outline_sha256", outlineHash);
        context.set("outline", outline);
        context.set("unassigned_refs", unassigned);
        context.set("segments", MAPPER.valueToTree(records));
        Files.createDirectories(LOCAL);
        Files.writeString(LOCAL.resolve("context.json"), MAPPER.writeValueAsString(context));
        System.out.printf("PF_CHAIN_IMPORT segments=%d speaker_0=%d speaker_1=%d groups=%d unassigned=%d first_ms=%d last_ms=%d rows=%d row_sha256=%s source=%s%n",
                parsed.size(), speaker0, speaker1, groups.size(), unassigned.size(), parsed.getFirst().startMs(),
                parsed.getLast().endMs(), db.queryForObject("SELECT COUNT(*) FROM pf_transcript_segment WHERE source_id=?", Integer.class, source),
                TranscriptService.hash(new String(first, StandardCharsets.UTF_8)), source);
    }

    private static byte[] importAndRead(JdbcTemplate db, String source, List<TranscriptService.Segment> records) throws Exception {
        for (TranscriptService.Segment s : records) {
            db.update("INSERT INTO pf_transcript_segment(source_id,revision,segment_id,start_ms,end_ms,text_content,speaker_id,role_name,track_index,confidence) VALUES(?,1,?,?,?,?,?,?,?,?)",
                    source, s.id(), s.startMs(), s.endMs(), s.text(), s.speakerId(), s.role(), s.track(), s.confidence());
        }
        List<Map<String, Object>> rows = db.queryForList("SELECT segment_id,start_ms,end_ms,text_content,speaker_id,role_name,track_index,confidence FROM pf_transcript_segment WHERE source_id=? AND revision=1 ORDER BY segment_id", source);
        assertEquals(records.size(), rows.size());
        return MAPPER.writeValueAsBytes(rows);
    }

    private static JdbcTemplate database() {
        var ds = new DriverManagerDataSource(System.getenv("PF_DB_URL"), "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(ds).load().migrate();
        return new JdbcTemplate(ds);
    }
}
