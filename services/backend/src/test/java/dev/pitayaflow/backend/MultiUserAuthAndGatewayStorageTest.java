package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.community.CommunityService;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.notes.ChapterPlanner;
import dev.pitayaflow.backend.notes.CourseNotesModelGateway;
import dev.pitayaflow.backend.resilience.ArtifactCleanupService;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import dev.pitayaflow.backend.watch.CommentWatchDraftGateway;
import dev.pitayaflow.backend.watch.CommentWatchFastPath;
import dev.pitayaflow.backend.watch.CommentWatchGuard;
import dev.pitayaflow.backend.watch.CommentWatchService;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** S6-02 full storage + Redis 7.4 regression suite for multi-user auth, privacy, ledger reconciliation, and retry backoff. */
class MultiUserAuthAndGatewayStorageTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test void invalidRegistrationModeFailsClosed() {
        assertEquals("ADMIN_ONLY", IdentityService.normalizeMode("unexpected"));
    }

    @Test void supportedRegistrationModesRemainStable() {
        assertEquals("OPEN", IdentityService.normalizeMode("open"));
        assertEquals("INVITE", IdentityService.normalizeMode(" invite "));
        assertEquals("ADMIN_ONLY", IdentityService.normalizeMode("ADMIN_ONLY"));
    }

    @Test void multiUserModesInviteRateLimitRevocationAndPrivateIsolationOnRealMySqlAndRedis() throws Exception {
        String dbUrl = System.getenv("PF_DB_URL");
        String redisHost = System.getenv("PF_REDIS_HOST");
        Assumptions.assumeTrue(dbUrl != null && !dbUrl.isBlank() && redisHost != null && !redisHost.isBlank(),
                "PF_DB_URL and PF_REDIS_HOST are required for the real storage scenario");
        var dataSource = new DriverManagerDataSource(dbUrl, "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(dataSource).load().migrate();
        JdbcTemplate db = new JdbcTemplate(dataSource);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));

        var redisConfig = new RedisStandaloneConfiguration(redisHost,
                Integer.parseInt(System.getenv().getOrDefault("PF_REDIS_PORT", "6379")));
        String redisPassword = System.getenv("PF_REDIS_PASSWORD");
        if (redisPassword != null && !redisPassword.isBlank()) redisConfig.setPassword(RedisPassword.of(redisPassword));
        var factory = new LettuceConnectionFactory(redisConfig);
        var redis = new StringRedisTemplate(factory);
        factory.afterPropertiesSet();
        redis.afterPropertiesSet();

        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String userA = "s6a_" + suffix;
        String userB = "s6b_" + suffix;
        String userInv = "s6i_" + suffix;
        String adminUser = "s6adm_" + suffix;
        String attackerIp = "203.0.113." + (10 + Math.abs(suffix.hashCode() % 200));
        String legitIp = "198.51.100." + (10 + Math.abs(suffix.hashCode() % 200));
        String mediaId = UUID.randomUUID().toString();
        List<String> redisKeys = new ArrayList<>();
        List<String> inviteHashes = new ArrayList<>();
        List<Long> userIds = new ArrayList<>();
        try {
            // 1. ADMIN_ONLY refuses public registration.
            IdentityService adminOnly = new IdentityService(db, redis, "", PasswordCodec::matches, "ADMIN_ONLY");
            ApiError disabled = assertThrows(ApiError.class, () -> adminOnly.register(userA, "strong-pass-123", "A", null));
            assertEquals(HttpStatus.FORBIDDEN, disabled.getStatusCode());
            assertEquals("REGISTRATION_DISABLED", disabled.getReason());

            // 2. OPEN registers regular USER (never ADMIN), supports logout & logoutAll token_epoch revocation.
            IdentityService open = new IdentityService(db, redis, "", PasswordCodec::matches, "OPEN");
            var regA = open.register(userA, "strong-pass-123", "Alice Learner", null);
            long idA = ((Number) regA.get("user_id")).longValue();
            userIds.add(idA);
            assertEquals("USER", regA.get("role"));
            String tokA1 = String.valueOf(regA.get("token"));
            redisKeys.add("pf:session:" + sha256(tokA1));
            redisKeys.add("pf:user-epoch:" + idA);

            var loginA2 = open.login(userA, "strong-pass-123", legitIp);
            String tokA2 = String.valueOf(loginA2.get("token"));
            redisKeys.add("pf:session:" + sha256(tokA2));
            assertEquals(idA, open.resolve("Bearer " + tokA1));
            assertEquals(idA, open.resolve("Bearer " + tokA2));

            // Single logout revokes only tokA1; tokA2 remains valid.
            open.logout(tokA1);
            assertThrows(ApiError.class, () -> open.resolve("Bearer " + tokA1));
            assertEquals(idA, open.resolve("Bearer " + tokA2));

            // logoutAll increments token_epoch and immediately invalidates all sessions of userA.
            var loginA3 = open.login(userA, "strong-pass-123", legitIp);
            String tokA3 = String.valueOf(loginA3.get("token"));
            redisKeys.add("pf:session:" + sha256(tokA3));
            open.logoutAll(idA, tokA2);
            assertThrows(ApiError.class, () -> open.resolve("Bearer " + tokA2));
            assertThrows(ApiError.class, () -> open.resolve("Bearer " + tokA3));

            // 3. IP+username rate limiting stops attacker IP without locking out real user from legit IP.
            redisKeys.add(IdentityService.failureKey(attackerIp, userA));
            redisKeys.add(IdentityService.ipFailureKey(attackerIp));
            redisKeys.add(IdentityService.failureKey(legitIp, userA));
            redisKeys.add(IdentityService.ipFailureKey(legitIp));
            for (int i = 0; i < IdentityService.MAX_FAILURES; i++) {
                assertEquals(HttpStatus.UNAUTHORIZED,
                        assertThrows(ApiError.class, () -> open.login(userA, "wrong-password", attackerIp)).getStatusCode());
            }
            assertEquals(HttpStatus.TOO_MANY_REQUESTS,
                    assertThrows(ApiError.class, () -> open.login(userA, "strong-pass-123", attackerIp)).getStatusCode());
            var legitLogin = open.login(userA, "strong-pass-123", legitIp);
            String legitTok = String.valueOf(legitLogin.get("token"));
            redisKeys.add("pf:session:" + sha256(legitTok));
            assertEquals(idA, open.resolve("Bearer " + legitTok));

            // 4. INVITE mode atomically consumes 1-use invite and rejects reuse.
            Long existingAdmin = db.query("SELECT id FROM pf_user WHERE role='ADMIN' LIMIT 1",
                    rs -> rs.next() ? rs.getLong(1) : null);
            long adminId;
            if (existingAdmin != null) {
                adminId = existingAdmin;
            } else {
                db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'ADMIN')", adminUser, PasswordCodec.hash("admin-pass-1234"));
                adminId = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, adminUser);
                userIds.add(adminId);
            }
            IdentityService inviteOnly = new IdentityService(db, redis, "", PasswordCodec::matches, "INVITE");
            var invite = inviteOnly.createInvite(adminId, 1, Instant.now().plusSeconds(3600));
            String code = String.valueOf(invite.get("invite_code"));
            inviteHashes.add(sha256(code));
            assertEquals("INVALID_INVITE_CODE",
                    assertThrows(ApiError.class, () -> inviteOnly.register(userInv, "strong-pass-123", "Inv", "wrong-code")).getReason());
            var regInv = inviteOnly.register(userInv, "strong-pass-123", "Invited User", code);
            long idInv = ((Number) regInv.get("user_id")).longValue();
            userIds.add(idInv);
            redisKeys.add("pf:session:" + sha256(String.valueOf(regInv.get("token"))));
            redisKeys.add("pf:user-epoch:" + idInv);
            assertEquals("INVALID_INVITE_CODE",
                    assertThrows(ApiError.class, () -> inviteOnly.register(userB, "strong-pass-123", "B", code)).getReason());

            // 5. Strict private isolation: userB cannot access userA's private media, and userA is 404 on public community space.
            var regB = open.register(userB, "strong-pass-123", "Bob", null);
            long idB = ((Number) regB.get("user_id")).longValue();
            userIds.add(idB);
            redisKeys.add("pf:session:" + sha256(String.valueOf(regB.get("token"))));
            redisKeys.add("pf:user-epoch:" + idB);
            db.update("INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,kind,status) VALUES(?,?,?,?,?,16,'WAV','ACTIVE')",
                    mediaId, idA, "media/s6-priv-" + mediaId, "priv.wav", "a".repeat(64));
            Path mediaTmp = Files.createTempDirectory("pf-s602-priv-");
            MediaService mediaService = new MediaService(db, mock(ObjectStore.class), mock(Probe.class), tx,
                    new ProbeTempFiles(mediaTmp.toString()), (ArtifactCleanupService) null);
            try {
                assertNotNull(mediaService.owned(mediaId, idA));
                assertEquals(HttpStatus.NOT_FOUND,
                        assertThrows(ApiError.class, () -> mediaService.owned(mediaId, idB)).getStatusCode());
            } finally {
                mediaService.stopHeartbeats();
                Files.deleteIfExists(mediaTmp);
            }
            CommunityService community = new CommunityService(db, tx);
            assertEquals(HttpStatus.NOT_FOUND,
                    assertThrows(ApiError.class, () -> community.userSpace(idB, idA)).getStatusCode());
            assertFalse(Boolean.TRUE.equals(open.me(idA).get("has_published_videos")));
        } finally {
            db.update("DELETE FROM pf_media WHERE id=?", mediaId);
            for (String h : inviteHashes) db.update("DELETE FROM pf_invite_code WHERE code_sha256=?", h);
            for (Long uid : userIds) db.update("DELETE FROM pf_user WHERE id=?", uid);
            for (String key : redisKeys) redis.delete(key);
            factory.destroy();
        }
    }

    @Test void ledgerReconcilePeriodicResetCourseNotesUnknownAndWatchRetryBackoffOnRealMySql() throws Exception {
        String dbUrl = System.getenv("PF_DB_URL");
        Assumptions.assumeTrue(dbUrl != null && !dbUrl.isBlank(), "PF_DB_URL is required");
        var dataSource = new DriverManagerDataSource(dbUrl, "pf_s1", System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(dataSource).load().migrate();
        JdbcTemplate db = new JdbcTemplate(dataSource);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        DurableCallLedgerService ledger = new DurableCallLedgerService(db, tx);

        long owner = 900_000_000L + Math.abs(UUID.randomUUID().hashCode() % 100_000_000);
        String videoId = UUID.randomUUID().toString();
        String commentId = UUID.randomUUID().toString();
        String username = "s6led_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String viewerName = "s6v_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Long creatorId = null;
        Long viewerId = null;
        try {
            // 1. Stale PREPARED call (>5 min) releases reserved_units; periodic budget resets used_units.
            ledger.ensureBudget(owner, "S6_RECONCILE", 10L);
            String staleCall = ledger.prepareCall(owner, "S6_RECONCILE", null, UUID.randomUUID().toString(), 1L, 4L,
                    "1".repeat(64), "test", "m");
            db.update("UPDATE pf_agent_call_ledger SET created_at = DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 10 MINUTE) WHERE call_id=?", staleCall);
            assertEquals(4L, ledger.budgetSnapshot(owner, "S6_RECONCILE").reservedUnits());
            assertTrue(ledger.reconcileStalePreparedAndExpiredDispatches() >= 1);
            assertEquals(0L, ledger.budgetSnapshot(owner, "S6_RECONCILE").reservedUnits());
            assertEquals("RELEASED", db.queryForObject("SELECT state FROM pf_agent_call_ledger WHERE call_id=?", String.class, staleCall));

            db.update("UPDATE pf_budget_ledger SET used_units=7, unknown_charged_units=2, reset_period_days=1, "
                    + "period_started_at=DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 2 DAY) WHERE owner_id=? AND scope='S6_RECONCILE'", owner);
            assertTrue(ledger.resetExpiredPeriodBudgets() >= 1);
            var afterReset = ledger.budgetSnapshot(owner, "S6_RECONCILE");
            assertEquals(0L, afterReset.usedUnits());
            assertEquals(0L, afterReset.unknownChargedUnits());

            // 2. CourseNotesModelGateway: exhausted budget returns AI_BUDGET_EXHAUSTED; timeout marks UNKNOWN (not COMMITTED).
            ledger.ensureBudget(owner, "COURSE_NOTES", 1L);
            db.update("UPDATE pf_budget_ledger SET used_units=1 WHERE owner_id=? AND scope='COURSE_NOTES'", owner);
            HttpClient timeoutClient = mock(HttpClient.class);
            when(timeoutClient.sendAsync(any(), any())).thenReturn(CompletableFuture.failedFuture(new TimeoutException("synthetic")));
            CourseNotesModelGateway gateway = new CourseNotesModelGateway(MAPPER, null, new OutboundUrlGuard(true), ledger,
                    true, "http://127.0.0.1:18099", "sk-test", "deepseek-flash", 2000L, timeoutClient);
            var chapter = new ChapterPlanner.PlannedChapter(1, 0L, 10_000L,
                    List.of(new ChapterPlanner.NarrationUnit(1L, 0L, 10_000L, "ASR", "讲解内容", "e".repeat(64))), "d".repeat(64));
            var exhausted = gateway.generate(owner, "课程", chapter, null);
            assertFalse(exhausted.generated());
            assertEquals("AI_BUDGET_EXHAUSTED", exhausted.fallbackReason());

            db.update("UPDATE pf_budget_ledger SET budget_units=10, used_units=0 WHERE owner_id=? AND scope='COURSE_NOTES'", owner);
            var timedOut = gateway.generate(owner, "课程", chapter, null);
            assertFalse(timedOut.generated());
            assertEquals("UNKNOWN", db.queryForObject(
                    "SELECT state FROM pf_agent_call_ledger WHERE owner_id=? AND scope='COURSE_NOTES' ORDER BY created_at DESC LIMIT 1",
                    String.class, owner));

            // 3. CommentWatchService transient model failure keeps retry row unresolved with backoff.
            db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')", username, PasswordCodec.hash("creator-pass-123"));
            creatorId = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, username);
            db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')", viewerName, PasswordCodec.hash("viewer-pass-123"));
            viewerId = db.queryForObject("SELECT id FROM pf_user WHERE username=?", Long.class, viewerName);
            db.update("INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at) "
                    + "VALUES(?,?,?,?,?,10,1000,1,'PUBLISHED',NOW(3))",
                    videoId, creatorId, "public-video/s6w-" + videoId, "S6 Watch", "b".repeat(64));
            db.update("INSERT INTO pf_video_comment(id,video_id,source_version,root_id,author_id,body,status) VALUES(?,?,1,?,?,'请问这里怎么实现分片校验？','ACTIVE')",
                    commentId, videoId, commentId, viewerId);
            db.update("INSERT INTO pf_comment_watch_retry(comment_id,video_id,attempts,next_retry_at) VALUES(?,?,0,DATE_SUB(NOW(3),INTERVAL 1 SECOND))",
                    commentId, videoId);

            CommentWatchDraftGateway flakyDraft = mock(CommentWatchDraftGateway.class);
            when(flakyDraft.isModelConfigured()).thenReturn(true);
            when(flakyDraft.draftForNeedsReply(any(Long.class), any(), any(), any(), any(), any()))
                    .thenReturn(new CommentWatchDraftGateway.DraftResult("模板草稿", CommentWatchDraftGateway.SOURCE_TEMPLATE_FALLBACK, null, "MODEL_TIMEOUT"));
            CommentWatchService watch = new CommentWatchService(db, tx, MAPPER, new CommentWatchFastPath(new CommentWatchGuard()), flakyDraft, null);
            assertEquals(0, watch.processRetryQueue());
            var retryRow = db.queryForMap("SELECT attempts, resolved_at, last_error FROM pf_comment_watch_retry WHERE comment_id=?", commentId);
            assertEquals(1, ((Number) retryRow.get("attempts")).intValue());
            assertEquals(null, retryRow.get("resolved_at"));
            assertEquals("MODEL_TIMEOUT", retryRow.get("last_error"));
        } finally {
            db.update("DELETE FROM pf_comment_watch_retry WHERE comment_id=?", commentId);
            db.update("DELETE FROM pf_comment_watch_item WHERE comment_id=?", commentId);
            db.update("DELETE FROM pf_video_comment WHERE id=?", commentId);
            db.update("DELETE FROM pf_public_video WHERE id=?", videoId);
            if (viewerId != null) db.update("DELETE FROM pf_user WHERE id=?", viewerId);
            if (creatorId != null) db.update("DELETE FROM pf_user WHERE id=?", creatorId);
            db.update("DELETE FROM pf_agent_call_ledger WHERE owner_id=?", owner);
            db.update("DELETE FROM pf_budget_ledger WHERE owner_id=?", owner);
        }
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
