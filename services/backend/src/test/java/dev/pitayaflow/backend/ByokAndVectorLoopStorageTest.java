package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.credentials.ByokCipher;
import dev.pitayaflow.backend.credentials.UserCredentialService;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import dev.pitayaflow.backend.retrieval.HybridRetrievalService;
import dev.pitayaflow.backend.retrieval.LocalHybridVectorRetriever;
import dev.pitayaflow.backend.retrieval.RetrievalPort;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Real MySQL 8.4 storage integration tests for V33 BYOK vault and S2 narration auto-vector indexing.
 */
@EnabledIfEnvironmentVariable(named = "PF_S3_INTEGRATION", matches = "1")
class ByokAndVectorLoopStorageTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static JdbcTemplate db;
    private static TransactionTemplate tx;
    private static long ownerA;
    private static long ownerB;
    private static final String PREFIX = "byok_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final List<String> VIDEO_IDS = new ArrayList<>();

    @BeforeAll
    static void setup() {
        var ds = new DriverManagerDataSource(System.getenv("PF_DB_URL"), "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(ds).load().migrate();
        db = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        for (String name : List.of(PREFIX + "_a", PREFIX + "_b")) {
            db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')", name, "synthetic-test-only");
        }
        ownerA = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, PREFIX + "_a");
        ownerB = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, PREFIX + "_b");
    }

    @AfterAll
    static void cleanup() {
        if (db == null) {
            return;
        }
        for (String vid : VIDEO_IDS) {
            db.update("DELETE FROM pf_video_embedding WHERE video_id=?", vid);
            db.update("DELETE FROM pf_video_segment WHERE video_id=?", vid);
            db.update("DELETE FROM pf_video_stats WHERE video_id=?", vid);
            db.update("DELETE FROM pf_public_video WHERE id=?", vid);
        }
        db.update("DELETE FROM pf_user_provider_key WHERE owner_id IN (?,?)", ownerA, ownerB);
        db.update("DELETE FROM pf_user WHERE id IN (?,?)", ownerA, ownerB);
    }

    @Test
    void v33ByokVaultPersistsCiphertextRotatesIsolatesCrossAccountAndWipesOnRevoke() {
        UserCredentialService creds = new UserCredentialService(
                db, tx, new ByokCipher("pf-real-mysql-byok-master-key-32-bytes"), false);

        Map<String, Object> v1 = creds.upsert(
                ownerA, "LLM_PRIMARY", "deepseek-official", "https://api.deepseek.com", "deepseek-flash",
                "sk-ownerA-first-secret-1111");
        assertEquals("sk-••••1111", v1.get("key_fingerprint"));
        assertEquals(1, v1.get("key_version"));
        assertFalse(v1.toString().contains("sk-ownerA-first-secret-1111"));

        // Raw database row must hold encrypted ciphertext, never plaintext.
        Map<String, Object> rawRow = db.queryForMap(
                "SELECT ciphertext_b64, iv_b64, status FROM pf_user_provider_key WHERE owner_id=? AND slot_scope='LLM_PRIMARY'",
                ownerA);
        String storedCipher = String.valueOf(rawRow.get("ciphertext_b64"));
        assertFalse(storedCipher.isBlank());
        assertNotEquals("sk-ownerA-first-secret-1111", storedCipher);
        assertFalse(storedCipher.contains("ownerA"));

        // Owner A resolves decrypted secret; Owner B sees nothing and gets 404 on revoke.
        var resolvedA = creds.resolveActive(ownerA, "LLM_PRIMARY");
        assertTrue(resolvedA.isPresent());
        assertEquals("sk-ownerA-first-secret-1111", resolvedA.get().apiKey());
        assertTrue(creds.resolveActive(ownerB, "LLM_PRIMARY").isEmpty());
        assertThrows(ApiError.class, () -> creds.revoke(ownerB, "LLM_PRIMARY"));

        // Rotate secret -> key_version increments to 2.
        Map<String, Object> v2 = creds.upsert(
                ownerA, "LLM_PRIMARY", "deepseek-official", "https://api.deepseek.com", "deepseek-flash",
                "sk-ownerA-rotated-secret-2222");
        assertEquals(2, v2.get("key_version"));
        assertEquals("sk-••••2222", v2.get("key_fingerprint"));
        assertEquals("sk-ownerA-rotated-secret-2222", creds.resolveActive(ownerA, "LLM_PRIMARY").orElseThrow().apiKey());

        // Revoke wipes ciphertext + IV immediately.
        Map<String, Object> revoked = creds.revoke(ownerA, "LLM_PRIMARY");
        assertEquals("REVOKED", revoked.get("status"));
        assertTrue(creds.resolveActive(ownerA, "LLM_PRIMARY").isEmpty());
        Map<String, Object> wipedRow = db.queryForMap(
                "SELECT ciphertext_b64, iv_b64, status, revoked_at, base_url, model_name FROM pf_user_provider_key WHERE owner_id=? AND slot_scope='LLM_PRIMARY'",
                ownerA);
        assertEquals("", wipedRow.get("ciphertext_b64"));
        assertEquals("", wipedRow.get("iv_b64"));
        assertNull(wipedRow.get("base_url"));
        assertNull(wipedRow.get("model_name"));
        assertEquals("REVOKED", wipedRow.get("status"));
        assertTrue(wipedRow.get("revoked_at") != null);
    }

    @Test
    void legacyCredentialsRequireReentryAndRemainRevocable() {
        var creds = new UserCredentialService(db, tx, new ByokCipher("synthetic-master-key"), false);
        db.update("INSERT INTO pf_user_provider_key(id, owner_id, slot_scope, provider_id, ciphertext_b64, iv_b64, key_fingerprint) "
                + "VALUES(UUID(),?,'LLM_PRIMARY','deepseek-official','legacy','legacy','masked')", ownerB);
        var primary = MAPPER.valueToTree(creds.listMasked(ownerB)).at("/items/0");
        assertFalse(primary.get("configured").asBoolean());
        assertEquals("ROTATION_REQUIRED", primary.get("status").asText());
        assertFalse(creds.hasActive(ownerB, "LLM_PRIMARY"));
        assertTrue(creds.resolveActive(ownerB, "LLM_PRIMARY").isEmpty());
        creds.revoke(ownerB, "LLM_PRIMARY");
        creds.upsert(ownerB, "LLM_PRIMARY", "deepseek-official", null, null, "synthetic-new-key");
        assertEquals("synthetic-new-key", creds.resolveActive(ownerB, "LLM_PRIMARY").orElseThrow().apiKey());
        creds.revoke(ownerB, "LLM_PRIMARY");
    }

    @ParameterizedTest
    @ValueSource(strings = {"base_url='https://8.8.4.4'", "model_name='other-model'", "key_version=key_version+1"})
    void refusesCredentialWithModifiedRoutingOrVersion(String change) {
        var creds = new UserCredentialService(db, tx, new ByokCipher("synthetic-master-key"), false);
        creds.upsert(ownerB, "LLM_AUXILIARY", "openai-compatible", "https://8.8.8.8/v1", "model-a", "synthetic-key");
        assertTrue(creds.resolveActive(ownerB, "LLM_AUXILIARY").isPresent());
        db.update("UPDATE pf_user_provider_key SET " + change + " WHERE owner_id=? AND slot_scope='LLM_AUXILIARY'", ownerB);
        assertTrue(creds.resolveActive(ownerB, "LLM_AUXILIARY").isEmpty());
    }

    @Test
    void s2AutoIndexingWritesPfVideoEmbeddingAndFeedsHybridRecallOnRealMysql() throws Exception {
        String vid = UUID.randomUUID().toString();
        VIDEO_IDS.add(vid);
        db.update(
                "INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,NOW(3))",
                vid, ownerA, "byok-s2/" + vid, "分布式事务讲解", "b".repeat(64), 1024L, 120_000L, 1L, "PUBLISHED");
        db.update("INSERT INTO pf_video_stats(video_id) VALUES(?)", vid);
        db.update(
                "INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content,origin,time_precision) "
                        + "VALUES(?,1,1000,5000,'NARRATION','两阶段提交协议在协调者宕机时可能出现阻塞','ASR','UTTERANCE'),"
                        + "(?,1,6000,11000,'NARRATION','本地消息表通过数据库事务与定时轮询实现最终一致性','ASR','UTTERANCE')",
                vid, vid);

        LocalHybridVectorRetriever retriever = new LocalHybridVectorRetriever(db, MAPPER, new AnalysisModeRouter(), null);
        var store = new ObjectStore(
                System.getenv("PF_MINIO_ENDPOINT"), System.getenv("PF_MINIO_ACCESS_KEY"),
                System.getenv("PF_MINIO_SECRET_KEY"), System.getenv("PF_MINIO_BUCKET"));
        var temps = new ProbeTempFiles(Files.createTempDirectory("pf-byok-s2-probe-").toString());
        PublicVideoNarration narration = new PublicVideoNarration(
                db, tx, store, new Probe(MAPPER, "ffprobe", 12), temps,
                new JobLease(db, new PolicySnapshots(db, MAPPER, "../../packages/contracts"), () -> {}),
                new DeepgramAsr(MAPPER, "", "", "nova-3", false), MAPPER,
                new PolicySnapshots(db, MAPPER, "../../packages/contracts"), "ffmpeg",
                () -> {}, null, null, retriever);

        narration.autoIndexNarrationUnits(vid, 1L);

        Integer embCount = db.queryForObject(
                "SELECT COUNT(*) FROM pf_video_embedding WHERE video_id=? AND source_version=1", Integer.class, vid);
        assertEquals(2, embCount);

        HybridRetrievalService hybrid = new HybridRetrievalService(
                db, new AnalysisModeRouter(), new PersonalMemoryService(db, tx), null, retriever);
        RetrievalPort.HybridSearchResult result = hybrid.searchHybrid(new RetrievalPort.HybridSearchRequest(
                ownerB, vid, 1L, "本地消息表 最终一致性", 5, false, List.of(), 0, null));
        assertFalse(result.videoHits().isEmpty());
        assertTrue(result.videoHits().getFirst().text().contains("本地消息表"));
    }
}
