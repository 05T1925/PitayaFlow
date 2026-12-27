package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter.AnalysisMode;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter.BranchCoverage;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter.RepairPlan;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter.RouteDecision;
import dev.pitayaflow.backend.evidence.EvidenceController;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService.ClaimAssertion;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService.SourceSegment;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService.VerificationReport;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class EvidenceVerificationTest {
    private final EvidenceVerificationService verifier = new EvidenceVerificationService();
    private final AnalysisModeRouter router = new AnalysisModeRouter();

    @Test
    void verifiesCompleteSentenceClaimsAcrossAllowedSourcesAndRejectsDanmuAndComments() {
        List<SourceSegment> segments = List.of(
                new SourceSegment("seg-asr", "ASR", "我们在生产环境使用 Redis 缓存热点数据。峰值大约 300 QPS，平均响应 2 秒。", 12_000, 18_500),
                new SourceSegment("seg-ocr", "OCR", "Architecture slide: stateless API gateway with 512MB cache.", 20_000, 24_000),
                new SourceSegment("seg-both", "ASR+OCR", "接口采用异步队列解耦。", 30_000, 35_000),
                new SourceSegment("seg-mat", "MATERIAL", "项目文档记录：主库写入走悲观锁控制并发。", 0, 0),
                new SourceSegment("seg-danmu", "DANMU", "我觉得这个项目绝对有 10 万 QPS。", 14_000, 14_500),
                new SourceSegment("seg-comment", "COMMENT", "作者肯定上线了分库分表。", 15_000, 15_500));

        List<ClaimAssertion> claims = List.of(
                new ClaimAssertion("c-asr", "seg-asr", "峰值大约 300 QPS，平均响应 2 秒。", "峰值 300 QPS，响应约 2000ms。", "SUPPORTED"),
                new ClaimAssertion("c-ocr", "seg-ocr", "Architecture slide: stateless API gateway with 512MB cache.",
                        "API gateway is stateless with 512MB cache.", "SUPPORTED"),
                new ClaimAssertion("c-both", "seg-both", "接口采用异步队列解耦。", "系统通过异步队列完成解耦。", null),
                new ClaimAssertion("c-mat", "seg-mat", "项目文档记录：主库写入走悲观锁控制并发。", "主库写路径使用悲观锁。", "SUPPORTED"),
                new ClaimAssertion("c-danmu", "seg-danmu", "我觉得这个项目绝对有 10 万 QPS。", "项目达到 10 万 QPS。", "SUPPORTED"),
                new ClaimAssertion("c-comment", "seg-comment", "作者肯定上线了分库分表。", "作者已经上线分库分表。", "SUPPORTED"));

        VerificationReport report = verifier.verifyClaims(segments, claims);

        assertEquals(4, report.supportedCount());
        assertEquals(2, report.contradictedCount());
        assertEquals(0, report.insufficientCount());
        assertEquals(0.6667, report.citationMatchRate());
        assertEquals(0.6667, report.claimBindingRate());
        assertEquals(0.6667, report.claimEvidenceSupportRate());

        assertEquals("SUPPORTED", report.verdicts().get(0).status());
        assertEquals("COMPLETE_SENTENCE", report.verdicts().get(0).boundary());
        assertEquals(12_000L, report.verdicts().get(0).timestampMs());
        assertEquals("ASR", report.verdicts().get(0).sourceType());

        assertEquals("CONTRADICTED", report.verdicts().get(4).status());
        assertEquals("FORBIDDEN_SOURCE_TYPE", report.verdicts().get(4).reasonCode());
        assertEquals("DANMU", report.verdicts().get(4).sourceType());

        assertEquals("CONTRADICTED", report.verdicts().get(5).status());
        assertEquals("FORBIDDEN_SOURCE_TYPE", report.verdicts().get(5).reasonCode());
        assertEquals("COMMENT", report.verdicts().get(5).sourceType());
    }

    @Test
    void interceptsTruncatedNegationBoundaryEvenWhenModelApproves() {
        List<SourceSegment> segments = List.of(
                new SourceSegment("seg-zh", "ASR", "我从来没有做过分库分表。", 5_000, 8_000),
                new SourceSegment("seg-en", "ASR", "We never deployed Kafka in production.", 9_000, 12_000),
                new SourceSegment("seg-partial", "ASR", "我在核心交易链路里做过缓存预热优化。", 13_000, 17_000));

        List<ClaimAssertion> claims = List.of(
                new ClaimAssertion("c-zh-trunc", "seg-zh", "做过分库分表", "候选人做过分库分表。", "SUPPORTED"),
                new ClaimAssertion("c-en-trunc", "seg-en", "deployed Kafka in production", "The team deployed Kafka in production.", "SUPPORTED"),
                new ClaimAssertion("c-partial", "seg-partial", "做过缓存预热", "候选人做过缓存预热。", "SUPPORTED"));

        VerificationReport report = verifier.verifyClaims(segments, claims);

        assertEquals("CONTRADICTED", report.verdicts().get(0).status());
        assertEquals("NEGATED_BOUNDARY", report.verdicts().get(0).reasonCode());
        assertEquals("NEGATED_TRUNCATION", report.verdicts().get(0).boundary());

        assertEquals("CONTRADICTED", report.verdicts().get(1).status());
        assertEquals("NEGATED_BOUNDARY", report.verdicts().get(1).reasonCode());
        assertEquals("NEGATED_TRUNCATION", report.verdicts().get(1).boundary());

        assertEquals("INSUFFICIENT", report.verdicts().get(2).status());
        assertEquals("PARTIAL_BOUNDARY", report.verdicts().get(2).reasonCode());
        assertEquals("PARTIAL_FRAGMENT", report.verdicts().get(2).boundary());
    }

    @Test
    void detectsPolarityReversalNumericTamperingAndConditionalToFactDrift() {
        List<SourceSegment> segments = List.of(
                new SourceSegment("s-pol-zh", "ASR", "我们并未在支付链路引入分布式事务。", 1_000, 4_000),
                new SourceSegment("s-pol-en", "ASR", "The service does not persist raw audio locally.", 5_000, 8_000),
                new SourceSegment("s-num", "ASR", "系统峰值 300 QPS，平均耗时 2 秒。", 9_000, 12_000),
                new SourceSegment("s-cond", "ASR", "如果以后上 Kafka，可以把日志落盘解耦。", 13_000, 16_000),
                new SourceSegment("s-q", "ASR", "是否需要引入读写分离架构？", 17_000, 19_000),
                new SourceSegment("s-cond-ok", "ASR", "如果以后上 Kafka，可以把日志落盘解耦。", 20_000, 23_000));

        List<ClaimAssertion> claims = List.of(
                new ClaimAssertion("c-pol-zh", "s-pol-zh", "我们并未在支付链路引入分布式事务。", "支付链路引入了分布式事务。", "SUPPORTED"),
                new ClaimAssertion("c-pol-en", "s-pol-en", "The service does not persist raw audio locally.",
                        "The service persists raw audio locally.", "SUPPORTED"),
                new ClaimAssertion("c-qps", "s-num", "系统峰值 300 QPS，平均耗时 2 秒。", "系统峰值 3000 QPS，平均耗时 2 秒。", "SUPPORTED"),
                new ClaimAssertion("c-ms", "s-num", "系统峰值 300 QPS，平均耗时 2 秒。", "系统峰值 300 QPS，平均耗时 200ms。", "SUPPORTED"),
                new ClaimAssertion("c-cond", "s-cond", "如果以后上 Kafka，可以把日志落盘解耦。", "团队已经落地 Kafka 实现日志解耦。", "SUPPORTED"),
                new ClaimAssertion("c-q", "s-q", "是否需要引入读写分离架构？", "项目已经落地读写分离架构。", "SUPPORTED"),
                new ClaimAssertion("c-cond-ok", "s-cond-ok", "如果以后上 Kafka，可以把日志落盘解耦。",
                        "如果未来引入 Kafka，可用于日志落盘解耦。", "SUPPORTED"));

        VerificationReport report = verifier.verifyClaims(segments, claims);

        assertEquals("POLARITY_REVERSAL", report.verdicts().get(0).reasonCode());
        assertEquals("POLARITY_REVERSAL", report.verdicts().get(1).reasonCode());
        assertEquals("NUMERIC_MISMATCH", report.verdicts().get(2).reasonCode());
        assertEquals("NUMERIC_MISMATCH", report.verdicts().get(3).reasonCode());
        assertEquals("CONDITIONAL_TO_FACT", report.verdicts().get(4).reasonCode());
        assertEquals("CONDITIONAL_TO_FACT", report.verdicts().get(5).reasonCode());
        assertEquals("SUPPORTED", report.verdicts().get(6).status());
        assertEquals("VERIFIED", report.verdicts().get(6).reasonCode());
    }

    @Test
    void detectsAllTwelveTechnicalAndFactualAntonymPairs() {
        List<String[]> pairs = List.of(
                new String[]{"接口采用同步调用。", "接口采用异步调用。"},
                new String[]{"任务按串行流程执行。", "任务按并行流程执行。"},
                new String[]{"账务模块要求强一致。", "账务模块要求最终一致。"},
                new String[]{"网关节点是有状态设计。", "网关节点是无状态设计。"},
                new String[]{"缓存部署在本地内存。", "缓存部署在分布式集群。"},
                new String[]{"网络层采用阻塞模式。", "网络层采用非阻塞模式。"},
                new String[]{"该业务属于读多写少场景。", "该业务属于写多读少场景。"},
                new String[]{"上线后错误率明显减少。", "上线后错误率明显增加。"},
                new String[]{"风控审核结果是通过。", "风控审核结果是拒绝。"},
                new String[]{"当前版本支持断点续传。", "当前版本不支持断点续传。"},
                new String[]{"生产环境已启用限流开关。", "生产环境已禁用限流开关。"},
                new String[]{"灰度发布全部成功。", "灰度发布全部失败。"});

        for (int i = 0; i < pairs.size(); i++) {
            String src = pairs.get(i)[0];
            String claim = pairs.get(i)[1];
            VerificationReport report = verifier.verifyClaims(
                    List.of(new SourceSegment("seg-" + i, "ASR", src, i * 1000L, (i + 1) * 1000L)),
                    List.of(new ClaimAssertion("claim-" + i, "seg-" + i, src, claim, "SUPPORTED")));
            assertEquals("CONTRADICTED", report.verdicts().getFirst().status(), "pair #" + i + " must contradict");
            assertEquals("ANTONYM_CONFLICT", report.verdicts().getFirst().reasonCode(), "pair #" + i + " must flag ANTONYM_CONFLICT");
        }
    }

    @Test
    void routesFourAnalysisModesAndBlocksIncompleteContextFromVectorIndexing() {
        RouteDecision audit = router.route("请帮我做事实核查与证据校验，看看有哪些矛盾论断");
        assertEquals(AnalysisMode.AUDIT, audit.mode());
        assertEquals("KEYWORD_INTENT", audit.matchedBy());
        assertFalse(audit.outline().isEmpty());
        assertTrue(audit.advisorySources().isEmpty());

        RouteDecision study = router.route("整理一份复习笔记、核心知识点和面试准备自测题");
        assertEquals(AnalysisMode.STUDY, study.mode());

        RouteDecision creator = router.route("分析这个视频的完播率、节奏钩子和弹幕情绪反馈");
        assertEquals(AnalysisMode.CREATOR, creator.mode());
        assertEquals(List.of("DANMU", "COMMENT"), creator.advisorySources());

        RouteDecision general = router.route("简单介绍一下这个视频的大致内容");
        assertEquals(AnalysisMode.GENERAL, general.mode());
        assertEquals("DEFAULT", general.matchedBy());

        RouteDecision explicit = router.route("随便写点什么", "study");
        assertEquals(AnalysisMode.STUDY, explicit.mode());
        assertEquals("EXPLICIT", explicit.matchedBy());
        assertEquals(1.0, explicit.confidence());

        ApiError invalidMode = assertThrows(ApiError.class, () -> router.route("test", "UNKNOWN_MODE"));
        assertEquals(HttpStatus.BAD_REQUEST, invalidMode.getStatusCode());

        // Missing OCR: reuse ASR, run OCR only, and strictly refuse vector indexing.
        RepairPlan missingOcr = router.computeRepairPlan(new BranchCoverage(true, false, false, 3L));
        assertTrue(missingOcr.repairRequired());
        assertFalse(missingOcr.vectorIndexAllowed());
        assertEquals("INCOMPLETE_EVIDENCE_CONTEXT", missingOcr.blockedReason());
        assertEquals(List.of("ASR"), missingOcr.reusedBranches());
        assertEquals(List.of("OCR"), missingOcr.immediateBranches());
        assertEquals(List.of("VECTOR"), missingOcr.deferredBranches());

        // Missing ASR even if stale vector flag is true: vector is still blocked until ASR finishes.
        RepairPlan missingAsr = router.computeRepairPlan(new BranchCoverage(false, true, true, 4L));
        assertFalse(missingAsr.vectorIndexAllowed());
        assertEquals(List.of("OCR"), missingAsr.reusedBranches());
        assertEquals(List.of("ASR"), missingAsr.immediateBranches());
        assertEquals(List.of("VECTOR"), missingAsr.deferredBranches());

        // Both ASR and OCR complete, only vector missing: reuse ASR+OCR and run VECTOR.
        RepairPlan vectorOnly = router.computeRepairPlan(new BranchCoverage(true, true, false, 5L));
        assertTrue(vectorOnly.repairRequired());
        assertTrue(vectorOnly.vectorIndexAllowed());
        assertNull(vectorOnly.blockedReason());
        assertEquals(List.of("ASR", "OCR"), vectorOnly.reusedBranches());
        assertEquals(List.of("VECTOR"), vectorOnly.immediateBranches());
        assertTrue(vectorOnly.deferredBranches().isEmpty());

        // All complete: no repair needed.
        RepairPlan healthy = router.computeRepairPlan(new BranchCoverage(true, true, true, 5L));
        assertFalse(healthy.repairRequired());
        assertTrue(healthy.vectorIndexAllowed());
        assertEquals(List.of("ASR", "OCR", "VECTOR"), healthy.reusedBranches());
    }

    @Test
    void evidenceControllerExposesVerifyAndRouteEndpoints() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new EvidenceController(verifier, router)).build();

        String verifyBody = """
                {
                  "segments": [
                    {"segment_id": "s1", "source_type": "ASR", "text": "我从来没有做过分库分表。", "start_ms": 1000, "end_ms": 4000}
                  ],
                  "claims": [
                    {"claim_id": "c1", "segment_id": "s1", "quote": "做过分库分表", "assertion": "做过分库分表", "model_verdict": "SUPPORTED"}
                  ]
                }
                """;
        mvc.perform(post("/api/v1/evidence/verify")
                        .requestAttr("pf_user_id", 42L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(verifyBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contradicted_count").value(1))
                .andExpect(jsonPath("$.verdicts[0].reason_code").value("NEGATED_BOUNDARY"));

        String routeBody = """
                {"prompt": "请做证据校验和事实核查"}
                """;
        mvc.perform(post("/api/v1/evidence/route")
                        .requestAttr("pf_user_id", 42L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(routeBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("AUDIT"))
                .andExpect(jsonPath("$.outline[0].id").value("claims"));
    }

    @Test
    void loadsEvidenceRulesFromSharedContractAndSupportsBuiltinFallback() {
        assertTrue(verifier.isLoadedFromContract(), "verifier must load rules from packages/contracts/evidence-rules.json");
        assertEquals("evidence-rules-2", verifier.rulesVersion());

        EvidenceVerificationService fallback = new EvidenceVerificationService(
                new ObjectMapper(), Path.of("/nonexistent/evidence-rules.json"));
        assertFalse(fallback.isLoadedFromContract());
        VerificationReport report = fallback.verifyClaims(
                List.of(new SourceSegment("s1", "ASR", "我从来没有做过分库分表。", 0, 1000)),
                List.of(new ClaimAssertion("c1", "s1", "做过分库分表", "做过分库分表", "SUPPORTED")));
        assertEquals("NEGATED_BOUNDARY", report.verdicts().getFirst().reasonCode());
    }
}
