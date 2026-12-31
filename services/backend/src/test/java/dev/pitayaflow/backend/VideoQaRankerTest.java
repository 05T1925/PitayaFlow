package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import dev.pitayaflow.backend.evidence.SentenceClaimAuditService;
import dev.pitayaflow.backend.evidence.SentenceClaimAuditService.CitedSegment;
import dev.pitayaflow.backend.evidence.VideoQaGrounding;
import dev.pitayaflow.backend.evidence.VideoQaVocabulary;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class VideoQaRankerTest {
    private static List<Long> rank(String query, String... corpus) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String text : corpus) rows.add(Map.of("id", "u" + (rows.size() + 1), "text", text));
        return VideoQaRanker.rank(rows, query, 5);
    }

    @Test void exactIdentifierMixedScriptsAndNoArbitraryCharacterMatches() {
        assertEquals(List.of(2L), rank("Ｇｏ", "Google systems", "我用Go并发开发", "Going through"));
        assertEquals(List.of(2L), rank("HTTP", "HTTPS server", "http客户端"));
        assertTrue(rank("Kafka 的存储策略是什么？", "这项存储策略使用 Redis。").isEmpty());
        assertTrue(rank("MySQL 的 RocksDB 引擎如何启用？", "MySQL 的引擎如何选择").isEmpty());
        assertTrue(rank("what is the", "What is the answer").isEmpty());
        assertEquals(List.of(2L), rank("100%", "覆盖率 100", "覆盖率 100%"));
        assertEquals(List.of(2L), rank("txn_id", "txn xid", "txn_id"));
    }

    @Test void rareCueOutranksRepeatedTopicAndContextAddsSupport() {
        String[] rows = {"pipeline", "pipeline", "pipeline", "pipeline", "pipeline",
                "pipeline", "pipeline", "backpressure", "pipeline"};
        assertEquals(8L, rank("pipeline backpressure", rows).getFirst());
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L), rank("pipeline", rows));
        assertTrue(rank("网关的故障转移是怎么实现的？", "网关如何部署", "流量转移").isEmpty());
        assertFalse(rank("网关的故障转移是怎么实现的？", "网关如何部署", "故障转移和容灾").isEmpty());
    }

    @Test void explicitCostAndMinimumCountQuestionsNeedNearbyQuantityEvidence() {
        assertTrue(rank("扩容需要几台机器？", "扩容机器需要几步。").isEmpty());
        assertFalse(rank("扩容需要几台机器？", "扩容机器", "需要三台。").isEmpty());
        assertTrue(rank("课程多少钱？", "课程开课共 10 节。").isEmpty());
        assertFalse(rank("课程多少钱？", "课程定价为 12 元。").isEmpty());
        assertFalse(rank("课程多少钱？", "本课程免费开放。").isEmpty());
        assertTrue(VideoQaRanker.overview("这门课主要讲了什么？"));
        assertFalse(VideoQaRanker.overview("请总结这门课的 Kafka 原理"));
    }

    @Test void fullCourseBudgetsRejectOversizedSnapshotsRatherThanTruncateLateEvidence() {
        VideoQaService.requireCourseBudget(32_768, 4_194_304);
        assertEquals("QA_FOCUS_TOO_DENSE", assertThrows(ApiError.class,
                () -> VideoQaService.requireCourseBudget(32_769, 4_194_304)).getReason());
        assertEquals("QA_FOCUS_TOO_DENSE", assertThrows(ApiError.class,
                () -> VideoQaService.requireCourseBudget(32_768, 4_194_305)).getReason());
        assertEquals("QA_NO_TEXT_EVIDENCE", assertThrows(ApiError.class,
                () -> VideoQaService.requireCourseBudget(0, 0)).getReason());
    }

    @Test void boundedTranslationRequiresACompoundOrIndependentLocalConcepts() {
        String[] chapter = {"The client opens the connection.", "The browser sends requests to the server.",
                "The price of a photograph."};
        assertEquals(List.of(2L), rank("浏览器如何发起请求？", chapter));
        assertTrue(rank("浏览器", chapter).isEmpty(), "one generic term alone is insufficient");
        assertTrue(rank("请求和缓存", "The request", "Another example", "The cache").isEmpty(),
                "do not join concepts across unrelated cues");
        assertEquals(List.of(1L), rank("How does the database use an index?", "数据库为热字段建索引。"));
        assertEquals(List.of(1L), rank("What is a thread pool?", "线程池可以复用工作线程。"));
        assertEquals(List.of(1L), rank("消息队列怎么用？", "Use a message queue for incoming work."));
        assertTrue(rank("How does Kafka cache requests?", "缓存服务端的请求。").isEmpty());
        assertTrue(rank("How does Kafka cache requests?", "Redis can cache requests.").isEmpty());
        assertTrue(rank("Kafka 的消息队列是什么？", "A message queue routes jobs.").isEmpty());
        assertTrue(rank("缓存请求 key_id", "Cache requests using a key.").isEmpty());
    }

    @Test void namesAreOnlyExpandedUsingBoundedAliasesOrExactLetterSpellings() {
        assertEquals(List.of(2L), rank("K8s", "The number 8", "Kubernetes pods"));
        assertEquals(List.of(2L), rank("PostgreSQL", "postgresqlite", "Postgres runs queries."));
        assertEquals(List.of(1L), rank("JVM", "A J V M instance"));
        assertTrue(rank("JVM", "Just view more").isEmpty());
        assertTrue(rank("GC", "Good code").isEmpty());
        assertTrue(rank("Go", "G O alone").isEmpty());
        assertEquals(List.of(1L), rank("GC", "Garbage collection reclaims memory."));
        assertTrue(rank("Redis", "Reddit discussion").isEmpty());
    }

    @Test void translatedTechnicalAssertionsNeedSupportInTheCitedGroup() {
        var audit = new SentenceClaimAuditService(new EvidenceVerificationService());
        var rows = List.of(new CitedSegment("u1", "ASR", "Kubernetes manages a thread pool.", 0, 900));
        assertTrue(VideoQaGrounding.consistent(audit, "K8s 管理线程池。", rows));
        assertFalse(VideoQaGrounding.consistent(audit, "K8s 管理消息队列。", rows));
        var other = List.of(new CitedSegment("u2", "ASR", "Good code is important.", 0, 900));
        assertFalse(VideoQaGrounding.consistent(audit, "这里采用 GC。", other));
        var memory = List.of(new CitedSegment("u4", "ASR", "This example uses memory.", 0, 900));
        assertTrue(VideoQaGrounding.consistent(audit, "这个示例使用内存。", memory));
        assertFalse(VideoQaGrounding.consistent(audit, "讲者提到了数据库。", memory));
        assertFalse(VideoQaGrounding.consistent(audit, "烤面包需要提前预热烤箱。", memory));
        assertFalse(VideoQaGrounding.consistent(audit, "讲者介绍了 Redis。", memory));
        var zh = List.of(new CitedSegment("u3", "ASR", "使用消息队列。", 0, 900));
        assertTrue(VideoQaGrounding.consistent(audit, "Use a message queue.", zh));
        assertFalse(VideoQaGrounding.consistent(audit, "Use a thread pool.", zh));
    }

    @Test void independentTechnicalTermsNeedTheirOwnEvidenceAndPhrasesConsumeTheirComponents() {
        var audit = new SentenceClaimAuditService(new EvidenceVerificationService());
        var memory = new CitedSegment("u1", "ASR", "This example uses memory.", 0, 900);
        var database = new CitedSegment("u2", "ASR", "It also uses a database.", 900, 1700);
        var claim = "这个示例使用内存和数据库。";
        assertFalse(VideoQaGrounding.consistent(audit, claim, List.of(memory)));
        assertFalse(VideoQaGrounding.consistent(audit, claim, List.of(database)));
        assertTrue(VideoQaGrounding.consistent(audit, claim, List.of(memory, database)));
        assertTrue(VideoQaGrounding.consistent(audit, "视频在这里讲到内存。", List.of(memory)));
        assertFalse(VideoQaGrounding.consistent(audit, "这里讲到内存和缓存。", List.of(memory)));
        var store = List.of(new CitedSegment("u3", "ASR", "Use an object store.", 0, 900));
        assertTrue(VideoQaGrounding.consistent(audit, "使用对象存储。", store));
        assertFalse(VideoQaGrounding.consistent(audit, "使用对象存储和内存。", store));
        var zh = List.of(new CitedSegment("u4", "ASR", "这里使用内存。", 0, 900));
        assertTrue(VideoQaGrounding.consistent(audit, "Use memory.", zh));
        assertFalse(VideoQaGrounding.consistent(audit, "Use memory and a database.", zh));
    }

    @Test void questionSubjectsAreCaseInsensitiveButOrdinaryOpenersAndPhrasePartsAreNotNames() {
        for (var question : List.of("Kafka 如何重试？", "kafka 怎么重试？", "ＫＡＦＫＡ 如何重试？",
                "How does Kafka retry?", "How does kafka retry?", "Explain Kafka retries.")) {
            var check = VideoQaVocabulary.subjectRequirement(question);
            assertTrue(check.test("kafka retries."), question);
            assertFalse(check.test("redis retries."), question);
            assertFalse(check.test("kafkastreams retries."), question);
        }
        assertTrue(VideoQaVocabulary.subjectRequirement("How does load balancing work?").test("通过负载均衡实现。"));
        assertTrue(VideoQaVocabulary.subjectRequirement("Use memory.").test("这里用内存。"));
        assertTrue(VideoQaVocabulary.subjectRequirement("Define Object Storage.").test("这里用对象存储。"));
        assertTrue(VideoQaVocabulary.subjectRequirement("K8s 如何部署？").test("kubernetes deployment"));
        assertFalse(VideoQaVocabulary.subjectRequirement("请求超时是多少 ms？").required());
        assertFalse(VideoQaVocabulary.subjectRequirement("API 如何部署？").test("rapid deployment"));
        assertTrue(VideoQaVocabulary.subjectRequirement("GC 如何工作？").test("垃圾回收释放内存。"));
        assertFalse(VideoQaVocabulary.subjectRequirement("GC 如何工作？").test("good code."));
    }

    @Test void pronounsNeverBridgeCompetingNamesOrAnUnrelatedSubject() {
        var subject = VideoQaVocabulary.subjectRequirement("Kafka 的重试策略？");
        assertTrue(subject.continuesSubject("这里介绍 kafka。", "它支持重试。"));
        assertFalse(subject.continuesSubject("这里介绍 redis。", "它支持重试。"));
        assertFalse(subject.continuesSubject("这里介绍 kafka 和 redis。", "它支持重试。"));
        assertFalse(subject.continuesSubject("这里介绍 kafka。", "它和 redis 都支持重试。"));
        assertFalse(subject.continuesSubject("这里介绍 kafka。", "它们都支持重试。"));
        assertFalse(subject.continuesSubject("这里介绍 kafka。", "服务支持重试。"));
    }

    @Test void placementIsConditionalOnAnExplicitMatchingObjectAndActor() {
        var audit = new SentenceClaimAuditService(new EvidenceVerificationService());
        var jobs = List.of(new CitedSegment("u1", "ASR", "Nomad schedules jobs.", 0, 900));
        assertTrue(VideoQaGrounding.consistent(audit, "Nomad 分配作业。", jobs));
        assertFalse(VideoQaGrounding.consistent(audit, "Nomad 删除作业。", jobs));
        assertFalse(VideoQaGrounding.consistent(audit, "Nomad 分配工作负载。", jobs));
        assertFalse(VideoQaGrounding.consistent(audit, "Nomad 分配内存。", jobs));
        assertFalse(VideoQaGrounding.consistent(audit, "Nomad 不分配作业。", jobs));
        var later = List.of(new CitedSegment("u2", "ASR", "Nomad schedules jobs for tomorrow.", 0, 900));
        assertFalse(VideoQaGrounding.consistent(audit, "Nomad 分配作业。", later));
        var clauses = List.of(new CitedSegment("u3", "ASR", "Orion deletes tasks. Atlas assigns tasks.", 0, 900));
        assertFalse(VideoQaGrounding.consistent(audit, "Orion 分配任务。", clauses));
        assertTrue(VideoQaGrounding.consistent(audit, "Atlas 分配任务。", clauses));
        var reverse = List.of(new CitedSegment("u4", "ASR", "Atlas 调度工作负载。", 0, 900));
        assertTrue(VideoQaGrounding.consistent(audit, "Atlas assigns workloads.", reverse));
        assertFalse(VideoQaGrounding.consistent(audit, "Orion assigns workloads.", reverse));
    }

    @Test void unrelatedActionsAndQuantitiesCannotBeBorrowedAcrossCues() {
        var audit = new SentenceClaimAuditService(new EvidenceVerificationService());
        var sources = List.of(new CitedSegment("u1", "ASR", "The server allocates 16 MB of memory.", 0, 900),
                new CitedSegment("u2", "ASR", "The server releases 64 MB of memory.", 900, 1800));
        assertTrue(VideoQaGrounding.consistent(audit, "服务器分配 16 MB 内存。", sources));
        assertFalse(VideoQaGrounding.consistent(audit, "服务器分配 64 MB 内存。", sources));
        assertFalse(VideoQaGrounding.consistent(audit, "服务器释放 16 MB 内存。", sources));
        assertFalse(VideoQaGrounding.consistent(audit, "服务器分配 16 MB 虚拟内存。", sources));
        var daily = List.of(new CitedSegment("u3", "ASR", "We scheduled a meeting.", 0, 900));
        assertTrue(VideoQaGrounding.consistent(audit, "我们安排了会议。", daily));
        assertFalse(VideoQaGrounding.consistent(audit, "我们取消了会议。", daily));
        assertFalse(VideoQaGrounding.consistent(audit, "我们分配了会议。", daily));
    }

    @Test void participleModifiersAreNotIndependentActionsAndAnOverflowNeverGrantsSupport() {
        var audit = new SentenceClaimAuditService(new EvidenceVerificationService());
        var data = List.of(new CitedSegment("u1", "ASR", "浏览器使用下载的文件。", 0, 900));
        assertTrue(VideoQaGrounding.consistent(audit, "The browser uses downloaded files.", data));
        var overflow = List.of(new CitedSegment("u2", "ASR", "Assign tasks. ".repeat(33), 0, 900));
        assertFalse(VideoQaGrounding.consistent(audit, "分配任务。", overflow));
    }

    @Test void negationAndUntranslatedFragmentsCannotBeBorrowedAcrossClauses() {
        var audit = new SentenceClaimAuditService(new EvidenceVerificationService());
        var source = new CitedSegment("u1", "ASR", "Atlas assigns jobs. Orion does not delete tasks.", 0, 900);
        var rows = List.of(source);
        assertFalse(VideoQaGrounding.consistent(audit, "Atlas 不分配作业。", rows));
        assertTrue(VideoQaGrounding.consistent(audit, "Atlas 分配作业。", rows));
        assertFalse(VideoQaGrounding.consistent(audit, "Orion 删除任务。", rows));
        assertTrue(VideoQaGrounding.consistent(audit, "Orion 不删除任务。", rows));
        var conflict = List.of(new CitedSegment("u5", "ASR", "Atlas assigns jobs. Atlas does not assign jobs.", 0, 900));
        assertFalse(VideoQaGrounding.consistent(audit, "Atlas 分配作业。", conflict));
        var mixed = List.of(source, new CitedSegment("u2", "ASR", "这里是简介。", 900, 1800));
        assertFalse(VideoQaGrounding.consistent(audit, "Atlas 删除作业。", mixed));
        var single = List.of(new CitedSegment("u3", "ASR", "Atlas assigns jobs.", 0, 900));
        assertFalse(VideoQaGrounding.consistent(audit, "Atlas 分配作业，还会窃取隐私。", single));
        var intro = new CitedSegment("u4", "ASR", "这里是介绍。", 900, 1800);
        assertFalse(VideoQaGrounding.consistent(audit, "Atlas 删除作业。", List.of(single.getFirst(), intro)));
    }

    @Test void ambiguousFormsDoNotCreateActionsFromAdjectivesOrUnrelatedObjects() {
        var audit = new SentenceClaimAuditService(new EvidenceVerificationService());
        var memory = List.of(new CitedSegment("u1", "ASR", "The server has free memory.", 0, 900));
        assertFalse(VideoQaGrounding.consistent(audit, "服务器释放内存。", memory));
        var books = List.of(new CitedSegment("u2", "ASR", "I take books.", 0, 900));
        assertFalse(VideoQaGrounding.consistent(audit, "我记录书籍。", books));
    }

    @Test void sameActionByDifferentActorsIsCheckedAgainstTheMatchingRoleOnly() {
        var audit = new SentenceClaimAuditService(new EvidenceVerificationService());
        var rows = List.of(new CitedSegment("u1", "ASR", "The server allocates 16 MB of memory. "
                + "The client allocates 64 MB of memory.", 0, 900));
        assertTrue(VideoQaGrounding.consistent(audit, "服务器分配 16 MB 内存。", rows));
        assertTrue(VideoQaGrounding.consistent(audit, "客户端分配 64 MB 内存。", rows));
        assertFalse(VideoQaGrounding.consistent(audit, "服务器分配 64 MB 内存。", rows));
        assertFalse(VideoQaGrounding.consistent(audit, "客户端分配 16 MB 内存。", rows));
        assertTrue(VideoQaGrounding.consistent(audit, "The server allocates 16 MB of memory.", rows));
        var role = List.of(new CitedSegment("u2", "ASR", "本地服务器分配 16 MB 内存。另一个客户端分配 64 MB 内存。", 0, 900));
        assertTrue(VideoQaGrounding.consistent(audit, "服务器分配了 16 MB 内存。", role));
        assertFalse(VideoQaGrounding.consistent(audit, "服务器分配了 64 MB 内存。", role));
        assertTrue(VideoQaGrounding.consistent(audit, "The server allocates 16 MB of memory.", role));
        assertFalse(VideoQaGrounding.consistent(audit, "The client allocates 16 MB of memory.", role));
        var names = List.of(new CitedSegment("u3", "ASR", "atlas deletes jobs. orion assigns jobs.", 0, 900));
        assertFalse(VideoQaGrounding.consistent(audit, "atlas 分配作业。", names));
        assertTrue(VideoQaGrounding.consistent(audit, "orion 分配作业。", names));
        var negative = List.of(new CitedSegment("u4", "ASR", "The server sends requests. "
                + "The client does not send requests.", 0, 900));
        assertTrue(VideoQaGrounding.consistent(audit, "服务器发送请求。", negative));
        assertFalse(VideoQaGrounding.consistent(audit, "客户端发送请求。", negative));
        assertTrue(VideoQaGrounding.consistent(audit, "客户端不发送请求。", negative));
    }

    @Test void termMaskIncludesTheSignBitAndCannotWrapAtSixtyFiveTerms() {
        var query = new StringBuilder();
        for (int i = 0; i < 65; i++) query.append(" q").append(i);
        assertEquals(List.of(1L), rank(query.toString(), "q63", "q64"));
    }

    @Test void oneCitationGroupPerClaimWithCanonicalUnitsAndAbbreviations() {
        var audit = new SentenceClaimAuditService(new EvidenceVerificationService());
        var sources = List.of(new CitedSegment("u1", "PUBLISHER_ASR", "请求超时为 250 毫秒。", 1000, 1800));
        assertTrue(VideoQaGrounding.consistent(audit, "请求超时为 0.25 秒。", sources));
        assertFalse(VideoQaGrounding.consistent(audit, "请求超时为 25 毫秒。", sources));
        assertFalse(VideoQaGrounding.consistent(audit, "请求超时由 PostgreSQL 决定。", sources));
        assertFalse(VideoQaGrounding.consistent(audit, "请求超时由缓存决定。机器编号是 9876。", sources));
        assertFalse(VideoQaGrounding.consistent(audit, "夏天在海边可以看到海浪和沙滩上的海鸟飞翔。", sources));
        var english = List.of(new CitedSegment("u2", "OCR", "Garbage collection and Java", 2200, 2300));
        assertTrue(VideoQaGrounding.consistent(audit, "Java 中的 GC。", english));
        assertTrue(VideoQaGrounding.consistent(audit, "这里讨论的是垃圾回收的基本原理。", english));
        assertFalse(VideoQaGrounding.consistent(audit, "Java 中的 SSE。", english));
        var kafka = List.of(new CitedSegment("u3", "PUBLISHER_ASR", "Kafka supports retries.", 3000, 4000));
        assertFalse(VideoQaGrounding.consistent(audit, "Redis supports retries.", kafka));
        assertTrue(VideoQaGrounding.consistent(audit, "It supports retries.", kafka));
        assertTrue(VideoQaGrounding.consistent(audit, "Kafka supports retries.", kafka));
    }
}
