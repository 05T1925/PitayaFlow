package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import dev.pitayaflow.backend.notes.CourseNotesModelGateway;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;

class S7HardeningTest {

    @Test
    void mediaProcessEnvStripsApplicationSecretsAndKeepsSafeVars() {
        ProcessBuilder pb = new ProcessBuilder("echo", "ok");
        MediaProcessEnv.applyMinimal(pb, Map.of(
                "PATH", "/usr/bin:/bin",
                "TMPDIR", "/tmp",
                "PF_DB_PASSWORD", "super-secret-db",
                "PF_BYOK_MASTER_KEY", "super-secret-byok",
                "PF_MINIO_SECRET_KEY", "super-secret-minio",
                "PF_MODEL_API_KEY", "sk-secret-model",
                "PF_ASR_API_KEY", "dg-secret-asr"
        ));
        Map<String, String> env = pb.environment();
        assertEquals("/usr/bin:/bin", env.get("PATH"));
        assertEquals("/tmp", env.get("TMPDIR"));
        assertFalse(env.containsKey("PF_DB_PASSWORD"));
        assertFalse(env.containsKey("PF_BYOK_MASTER_KEY"));
        assertFalse(env.containsKey("PF_MINIO_SECRET_KEY"));
        assertFalse(env.containsKey("PF_MODEL_API_KEY"));
        assertFalse(env.containsKey("PF_ASR_API_KEY"));
    }

    @Test
    void streamingSha256MatchesExactDigest(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("sample.bin");
        byte[] bytes = "pitayaflow-streaming-sha256-check-".repeat(1024).getBytes(StandardCharsets.UTF_8);
        Files.write(file, bytes);
        String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        assertEquals(expected, MediaService.sha256File(file));
    }

    @Test
    void malformedInviteExpiryReturns400InsteadOf500() {
        IdentityService identity = mock(IdentityService.class);
        IdentityController controller = new IdentityController(identity, false);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("pf_user_id", 1L);
        ApiError error = assertThrows(ApiError.class, () ->
                controller.invite(new IdentityController.Invite(5, "not-an-iso-instant"), request));
        assertEquals(400, error.getStatusCode().value());
        assertEquals("INVALID_EXPIRES_AT", error.getReason());
    }

    @Test
    void followUpRejectsOversizedHistoryEntry() throws Exception {
        QuestionReviewService service = mock(QuestionReviewService.class);
        PracticeService practice = mock(PracticeService.class);
        QuestionReviewController controller = new QuestionReviewController(service, practice);
        ObjectMapper mapper = new ObjectMapper();
        String huge = "x".repeat(2500);
        var body = mapper.readTree("{\"answer_text\":\"简短回答\",\"history\":[{\"answer\":\"" + huge + "\"}]}");
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("pf_user_id", 1L);
        org.mockito.Mockito.when(service.report(1L, "m1", "t1")).thenReturn(Map.of(
                "report", mapper.readTree("{\"questions\":[{\"id\":\"q1\"}]}")
        ));
        ApiError error = assertThrows(ApiError.class, () ->
                controller.followUp("m1", "t1", "q1", body, request));
        assertEquals(400, error.getStatusCode().value());
        assertEquals("FOLLOW_UP_INPUT_INVALID", error.getReason());
    }

    @Test
    void courseNotesGatewayStripsMarkdownJsonFence() {
        assertEquals("{\"title\":\"第1章\"}",
                CourseNotesModelGateway.stripJsonFence("```json\n{\"title\":\"第1章\"}\n```"));
        assertEquals("{\"title\":\"第1章\"}",
                CourseNotesModelGateway.stripJsonFence("{\"title\":\"第1章\"}"));
    }

    @Test
    void l1EvidenceCatchesChineseNumeralsAntonymShorterAndCjkAsciiBoundaries() {
        EvidenceVerificationService verifier = new EvidenceVerificationService();
        // Chinese numeral ungrounded extrapolation (S27 / S57 pattern)
        var r1 = verifier.verifyClaims(
                List.of(new EvidenceVerificationService.SourceSegment("s1", "ASR", "我们把热点商品放在 Redis 集群里。", 0, 4000)),
                List.of(new EvidenceVerificationService.ClaimAssertion("c1", "s1", "我们把热点商品放在 Redis 集群里。", "系统吞吐提升三倍。", null)));
        assertEquals("INSUFFICIENT", r1.verdicts().getFirst().status());
        assertEquals("UNGROUNDED_NUMERIC", r1.verdicts().getFirst().reasonCode());

        // Antonym "缩短" vs "增加" (S11 pattern)
        var r2 = verifier.verifyClaims(
                List.of(new EvidenceVerificationService.SourceSegment("s2", "ASR", "改造后查询耗时缩短了一半。", 0, 4000)),
                List.of(new EvidenceVerificationService.ClaimAssertion("c2", "s2", "改造后查询耗时缩短了一半。", "改造后查询耗时显著增加。", null)));
        assertEquals("CONTRADICTED", r2.verdicts().getFirst().status());
        assertEquals("ANTONYM_CONFLICT", r2.verdicts().getFirst().reasonCode());

        // CJK + ASCII mixed token boundary ("采用async模式" vs "采用sync模式")
        var r3 = verifier.verifyClaims(
                List.of(new EvidenceVerificationService.SourceSegment("s3", "ASR", "写路径采用async模式投递任务。", 0, 4000)),
                List.of(new EvidenceVerificationService.ClaimAssertion("c3", "s3", "写路径采用async模式投递任务。", "写路径采用sync模式执行任务。", null)));
        assertEquals("CONTRADICTED", r3.verdicts().getFirst().status());
        assertEquals("ANTONYM_CONFLICT", r3.verdicts().getFirst().reasonCode());
    }
}
