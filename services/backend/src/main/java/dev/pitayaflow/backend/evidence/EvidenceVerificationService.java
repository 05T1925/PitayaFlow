package dev.pitayaflow.backend.evidence;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Full-sentence boundary verification and rule-first, model-second claim audit.
 *
 * <p>Rule tables (allowed/forbidden sources, negation lists, neutral compounds, contrast pivots,
 * conditional markers, and antonym pairs) are loaded from the shared cross-language contract
 * {@code packages/contracts/evidence-rules.json}, with built-in fallback defaults for isolated
 * tests running outside the repository workspace.
 */
@Service
public final class EvidenceVerificationService {
    private static final Logger log = LoggerFactory.getLogger(EvidenceVerificationService.class);
    public static final String RULES_FILENAME = "evidence-rules.json";
    public static final Set<String> ALLOWED_SOURCE_TYPES = Set.of(
            "ASR", "OCR", "ASR+OCR", "MATERIAL", "PUBLISHER_ASR", "COMMUNITY_SUB",
            "AUTHOR_FILE", "LOCAL_ASR", "MANUAL", "SYNTHETIC_SCRIPT");

    public static final String STATUS_SUPPORTED = "SUPPORTED";
    public static final String STATUS_CONTRADICTED = "CONTRADICTED";
    public static final String STATUS_INSUFFICIENT = "INSUFFICIENT";

    public static final String BOUNDARY_COMPLETE = "COMPLETE_SENTENCE";
    public static final String BOUNDARY_PARTIAL = "PARTIAL_FRAGMENT";
    public static final String BOUNDARY_NEGATED = "NEGATED_TRUNCATION";
    public static final String BOUNDARY_UNMATCHED = "UNMATCHED";

    private static final Pattern QUANTITY_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9.])(\\d+(?:\\.\\d+)?)\\s*"
                    + "(?:(百万|[kKwWmM千万])(?![A-Za-z]))?\\s*"
                    + "(?:(ms|seconds?|sec|minutes?|min|hours?|qps|tps|rps|ops|tb|gb|mb|kb|bytes?|b|h|s)(?![A-Za-z])"
                    + "|(毫秒|秒|分钟|小时|百分比|%|次|个|条|台|节点|人|倍|核|天|周|月|年|位))?",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern CHINESE_QUANTITY_PATTERN = Pattern.compile(
            "([零一二两三四五六七八九十百千万]+)\\s*(毫秒|秒|分钟|小时|百分比|%|次|个|条|台|节点|人|倍|核|天|周|月|年|位)");
    private static final Pattern CHINESE_LARGE_PATTERN = Pattern.compile(
            "([零一二两三四五六七八九十百]+[万亿])(?!(?:毫秒|秒|分钟|小时|百分比|%|次|个|条|台|节点|人|倍|核|天|周|月|年|位))");
    private static final Pattern VERSION_PREFIX_PATTERN = Pattern.compile(
            "(?:^|[^A-Za-z0-9])(?:[A-Za-z][A-Za-z0-9_+-]*(?:[\\s/]|v))$", Pattern.CASE_INSENSITIVE);
    private static final Pattern TWO_WING_SPLIT_PATTERN = Pattern.compile(
            "(?:[，,]\\s*而(?!是)|\\b(?:whereas|while)\\b)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TECH_ENTITY_PATTERN = Pattern.compile(
            "(?:[A-Z]{2,}[A-Za-z0-9_+-]*|[A-Z][a-z]+[A-Z][A-Za-z0-9]*|\\b[A-Z][a-z]{2,}\\b)");
    private static final Pattern ASCII_WORD_PATTERN = Pattern.compile("[A-Za-z][A-Za-z0-9_+-]{1,31}");
    private static final Pattern CJK_RUN_PATTERN = Pattern.compile("[\\u4E00-\\u9FFF]+");
    private static final List<String> DEFAULT_PREMISES = List.of(
            "(?:开启|启用)([^，,。；;.!！？?\\r\\n]{1,40}?)后",
            "(?:仅在|只在)([^，,。；;.!！？?\\r\\n]{1,40}?)(?:下|时)",
            "在([^，,。；;.!！？?\\r\\n]{1,40}?)(?:的)?(?:前提|条件)下",
            "当([^，,。；;.!！？?\\r\\n]{1,40}?)(?:开启|启用)时",
            "\\b(?:when|with)\\s+([^,.;!?\\r\\n]{1,60}?)\\s+(?:is\\s+)?enabled\\b",
            "\\bunder\\s+([^,.;!?\\r\\n]{1,60}?)\\s+mode\\b",
            "\\b(?:only\\s+when|after\\s+enabling)\\s+(?:the\\s+)?([\\w+-]+(?:[ \\t]+[\\w+-]+){0,2})");
    private static final List<String> DEFAULT_UNCONDITIONAL_ZH = List.of("默认", "始终", "总是", "直接", "总会");
    private static final List<String> DEFAULT_UNCONDITIONAL_EN = List.of("always", "by default", "directly");
    private static final Set<String> COMMON_UNITS_AND_STARTERS = Set.of(
            "ms", "kb", "mb", "gb", "tb", "qps", "tps", "rps", "ops", "http", "https", "api", "url",
            "cpu", "ram", "sql", "select", "insert", "update", "delete", "io", "id", "ip", "ok", "v1", "v2",
            "the", "this", "that", "these", "those", "when", "after", "before", "during", "while", "since",
            "only", "each", "every", "both", "most", "some", "many", "more", "less", "all", "any", "for",
            "with", "from", "into", "over", "under", "using", "based", "given", "note", "audit", "system",
            "service", "server", "client", "cache", "database", "query", "index", "order", "payment",
            "user", "team", "pipeline", "gateway", "cluster", "candidate", "interview", "course", "leveled",
            "regular", "local", "global", "batch", "async", "sync", "read", "write", "data", "log", "logs",
            "error", "errors", "table", "tables", "node", "nodes", "task", "tasks", "worker", "workers");
    private static final Set<String> STOP_CONTENT_TOKENS = Set.of(
            "the", "and", "for", "with", "from", "this", "that", "into", "over", "when", "then", "also",
            "only", "each", "every", "are", "was", "were", "has", "have", "had", "not", "but", "can", "will",
            "系统", "通过", "使用", "采用", "进行", "可以", "能够", "已经", "同时", "并且", "而且", "以及",
            "或者", "其中", "主要", "负责", "完成", "支持", "实现", "处理", "提升", "降低", "需要", "如果",
            "因为", "所以", "但是", "没有", "不是", "不会", "不能", "我们", "他们", "候选", "选人", "团队");
    private static final Set<String> GENERIC_CLASSIFIERS = Set.of("个", "次", "条", "台", "倍", "位");
    private static final Pattern FOLLOWING_CJK_HEAD = Pattern.compile("^\\s*([\\u4E00-\\u9FFF]{2})");

    private record AntonymPair(String name, List<String> left, List<String> right) {}

    private record RuleSet(
            String version,
            boolean loadedFromContract,
            Set<String> allowedSourceTypes,
            Set<String> forbiddenSourceTypes,
            Pattern enNegationPattern,
            List<String> zhNegations,
            List<String> neutralCompounds,
            List<String> contrastPivots,
            Pattern conditionalEnPattern,
            List<String> conditionalZh,
            List<AntonymPair> antonymPairs,
            List<Pattern> premisePatterns,
            List<String> unconditionalMarkersZh,
            Pattern unconditionalEnPattern) {

        static RuleSet defaults() {
            List<String> defaultEnNegations = List.of(
                    "never", "not", "no", "without", "neither", "nor", "cannot",
                    "can't", "don't", "doesn't", "didn't", "won't", "wouldn't",
                    "haven't", "hasn't", "hadn't", "isn't", "aren't", "wasn't", "weren't");
            List<String> defaultZhNegations = List.of(
                    "从来没有", "从未", "从不", "并没有", "并未", "没有", "未曾", "未能",
                    "并非", "不是", "不会", "不能", "不可", "不敢", "不曾", "无法", "否认",
                    "没", "未", "不", "无");
            List<String> defaultNeutralCompounds = List.of(
                    "未来", "无状态", "非阻塞", "不仅", "不但", "不过", "不断", "不止", "不错",
                    "无论", "无疑", "不同", "不可变", "无穷", "无限", "无锁", "无缝",
                    "不少", "不难", "不乏", "淹没", "吞没", "埋没", "沉没",
                    "未落盘", "未同步", "未送达", "未持久化", "未消费", "未确认", "未命中",
                    "不可用", "不可达", "不可或缺", "不稳定");
            List<String> defaultContrastPivots = List.of(
                    "但是", "不过", "可是", "然而", "而是", "但", "however", "instead", "but", "yet");
            List<String> defaultConditionalEn = List.of(
                    "if", "whether", "suppose", "assuming", "hypothetically", "might", "could",
                    "plan to", "intend to", "in the future");
            List<String> defaultConditionalZh = List.of(
                    "如果", "假如", "假设", "要是", "倘若", "若以后", "若未来", "未来可能",
                    "以后可能", "以后上", "打算以后", "计划以后", "准备以后", "还没来得及",
                    "是否", "能不能", "要不要", "是不是", "吗？", "吗?",
                    "计划把", "计划将", "计划在", "计划从", "计划引入", "计划采用", "计划提升",
                    "计划迁移", "打算把", "打算将", "拟于", "未来将", "当未来");
            List<AntonymPair> defaultAntonyms = List.of(
                    new AntonymPair("sync_async", List.of("同步", "synchronous", "sync"), List.of("异步", "asynchronous", "async")),
                    new AntonymPair("serial_parallel", List.of("串行", "顺序执行", "serial", "sequential"), List.of("并行", "并发执行", "parallel", "concurrent")),
                    new AntonymPair("consistency", List.of("强一致", "强一致性", "strong consistency", "strongly consistent"),
                            List.of("最终一致", "最终一致性", "eventual consistency", "eventually consistent")),
                    new AntonymPair("stateful_stateless", List.of("有状态", "stateful"), List.of("无状态", "stateless")),
                    new AntonymPair("local_distributed", List.of("本地", "单机", "local"), List.of("分布式", "distributed")),
                    new AntonymPair("blocking_nonblocking", List.of("阻塞", "blocking"), List.of("非阻塞", "non-blocking", "nonblocking")),
                    new AntonymPair("read_write_ratio", List.of("读多写少", "read-heavy"), List.of("写多读少", "write-heavy")),
                    new AntonymPair("increase_decrease", List.of("增加", "上升", "提升", "提高", "增长", "延长", "变长", "increase", "increased"),
                            List.of("减少", "下降", "降低", "缩减", "缩短", "变短", "decrease", "decreased", "reduced")),
                    new AntonymPair("approve_reject", List.of("通过", "允许", "放行", "approved", "allowed"),
                            List.of("拒绝", "拦截", "驳回", "rejected", "denied")),
                    new AntonymPair("support_unsupport", List.of("支持", "兼容", "supported", "supports"),
                            List.of("不支持", "不兼容", "unsupported", "not supported")),
                    new AntonymPair("enable_disable", List.of("启用", "开启", "enabled"), List.of("禁用", "关闭", "停用", "disabled")),
                    new AntonymPair("success_failure", List.of("成功", "succeeded", "success", "successful"),
                            List.of("失败", "failed", "failure")),
                    new AntonymPair("public_private", List.of("公开", "公共", "public"), List.of("私有", "私密", "private")),
                    new AntonymPair("optimistic_pessimistic", List.of("乐观锁", "optimistic lock"), List.of("悲观锁", "pessimistic lock")),
                    new AntonymPair("fault_tolerance", List.of("熔断", "降级", "circuit breaker", "fallback", "degrade"),
                            List.of("无限重试", "无限同步重试", "unbounded retry", "infinite retry")),
                    new AntonymPair("ownership_attribution",
                            List.of("另一位同事主导", "其他同事主导", "他人主导", "别人主导", "并非由我主导",
                                    "led by another colleague", "owned by another teammate"),
                            List.of("独自完成", "独立完成", "单独完成", "一人完成", "全部由其主导",
                                    "completed alone", "solely completed")),
                    new AntonymPair("quantifier_frequency",
                            List.of("每次", "每条", "每一次", "every time", "on every"),
                            List.of("仅在首次", "仅在第一次", "仅一次", "只生成一次", "只在首次",
                                    "only once", "only on the first")));
            return new RuleSet(
                    "evidence-rules-3-builtin",
                    false,
                    ALLOWED_SOURCE_TYPES,
                    Set.of("DANMU", "COMMENT", "KEYFRAME", "OCR_FAILED", "OCR_EMPTY", "UNKNOWN"),
                    compileWordListPattern(defaultEnNegations),
                    defaultZhNegations,
                    defaultNeutralCompounds,
                    defaultContrastPivots,
                    compileWordListPattern(defaultConditionalEn),
                    defaultConditionalZh,
                    defaultAntonyms,
                    compilePremises(DEFAULT_PREMISES),
                    DEFAULT_UNCONDITIONAL_ZH,
                    compileWordListPattern(DEFAULT_UNCONDITIONAL_EN));
        }
    }

    private final RuleSet rules;

    @Autowired
    public EvidenceVerificationService(
            ObjectMapper mapper,
            @Value("${pf.agent.contracts-dir:packages/contracts}") String contractsDir) {
        this.rules = loadRuleSet(mapper, resolveContractFile(contractsDir));
    }

    public EvidenceVerificationService(ObjectMapper mapper, @Nullable Path rulesFile) {
        this.rules = loadRuleSet(mapper, rulesFile);
    }

    public EvidenceVerificationService() {
        this(new ObjectMapper(), resolveContractFile("packages/contracts"));
    }

    public boolean isLoadedFromContract() {
        return rules.loadedFromContract();
    }

    public String rulesVersion() {
        return rules.version();
    }

    public record SourceSegment(
            @JsonAlias("segment_id") String segmentId,
            @JsonAlias("source_type") String sourceType,
            String text,
            @JsonAlias("start_ms") long startMs,
            @JsonAlias("end_ms") long endMs) {}

    public record ClaimAssertion(
            @JsonAlias("claim_id") String claimId,
            @JsonAlias("segment_id") String segmentId,
            String quote,
            String assertion,
            @JsonAlias("model_verdict") @Nullable String modelVerdict) {}

    public record ClaimVerdict(
            String claimId,
            String status,
            String reasonCode,
            String boundary,
            long timestampMs,
            String sourceType) {}

    public record VerificationReport(
            double citationMatchRate,
            double claimBindingRate,
            double claimEvidenceSupportRate,
            int supportedCount,
            int contradictedCount,
            int insufficientCount,
            List<ClaimVerdict> verdicts) {}

    private record MeasuredQuantity(double canonicalValue, String dimension, String rawText, int start, int end) {}

    private record SentenceMatch(int quoteStart, int quoteEnd, int sentenceStart, int sentenceEnd) {}

    public VerificationReport verifyClaims(List<SourceSegment> segments, List<ClaimAssertion> claims) {
        Map<String, SourceSegment> byId = new HashMap<>();
        if (segments != null) {
            for (SourceSegment segment : segments) {
                if (segment != null && segment.segmentId() != null && !segment.segmentId().isBlank()) {
                    byId.put(segment.segmentId().trim(), segment);
                }
            }
        }
        if (claims == null || claims.isEmpty()) {
            return new VerificationReport(0.0, 0.0, 0.0, 0, 0, 0, List.of());
        }

        List<ClaimVerdict> verdicts = new ArrayList<>(claims.size());
        int boundCount = 0;
        int citationMatchedCount = 0;

        for (int index = 0; index < claims.size(); index++) {
            ClaimAssertion claim = claims.get(index);
            String claimId = (claim != null && claim.claimId() != null && !claim.claimId().isBlank())
                    ? claim.claimId().trim()
                    : "claim-" + (index + 1);
            Evaluation evaluation = evaluateOne(claimId, claim, byId);
            verdicts.add(evaluation.verdict());
            if (evaluation.bound()) boundCount++;
            if (evaluation.citationMatched()) citationMatchedCount++;
        }
        return summarize(verdicts, round4((double) citationMatchedCount / claims.size()),
                round4((double) boundCount / claims.size()));
    }

    static VerificationReport summarize(List<ClaimVerdict> verdicts, double citationRate, double bindingRate) {
        int supportedCount = 0;
        int contradictedCount = 0;
        int insufficientCount = 0;
        for (ClaimVerdict verdict : verdicts) {
            switch (verdict.status()) {
                case STATUS_SUPPORTED -> supportedCount++;
                case STATUS_CONTRADICTED -> contradictedCount++;
                default -> insufficientCount++;
            }
        }

        return new VerificationReport(
                citationRate,
                bindingRate,
                round4((double) supportedCount / verdicts.size()),
                supportedCount,
                contradictedCount,
                insufficientCount,
                List.copyOf(verdicts));
    }

    private record Evaluation(ClaimVerdict verdict, boolean bound, boolean citationMatched) {}

    private Evaluation evaluateOne(String claimId, @Nullable ClaimAssertion claim, Map<String, SourceSegment> segments) {
        if (claim == null || claim.assertion() == null || claim.assertion().isBlank()) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_INSUFFICIENT, "EMPTY_ASSERTION", BOUNDARY_UNMATCHED, -1L, "UNKNOWN"),
                    false, false);
        }
        String segmentId = claim.segmentId() == null ? "" : claim.segmentId().trim();
        SourceSegment segment = segments.get(segmentId);
        if (segment == null) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_INSUFFICIENT, "SEGMENT_NOT_FOUND", BOUNDARY_UNMATCHED, -1L, "UNKNOWN"),
                    false, false);
        }

        String sourceType = normalizeSourceType(segment.sourceType());
        if (!allowsSourceType(sourceType)) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_CONTRADICTED, "FORBIDDEN_SOURCE_TYPE", BOUNDARY_UNMATCHED,
                            segment.startMs(), sourceType),
                    false, false);
        }

        String rawText = segment.text() == null ? "" : segment.text();
        String quote = claim.quote() == null ? "" : claim.quote().trim();
        if (quote.isEmpty()) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_INSUFFICIENT, "QUOTE_NOT_FOUND", BOUNDARY_UNMATCHED,
                            segment.startMs(), sourceType),
                    true, false);
        }

        SentenceMatch match = locateQuote(rawText, quote);
        if (match == null) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_INSUFFICIENT, "QUOTE_NOT_FOUND", BOUNDARY_UNMATCHED,
                            segment.startMs(), sourceType),
                    true, false);
        }

        String prefixInSentence = rawText.substring(match.sentenceStart(), match.quoteStart());
        if (hasTruncatedNegation(prefixInSentence, quote)) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_CONTRADICTED, "NEGATED_BOUNDARY", BOUNDARY_NEGATED,
                            segment.startMs(), sourceType),
                    true, false);
        }

        boolean completeBoundary = isCompleteSentenceBoundary(rawText, match);
        String boundary = completeBoundary ? BOUNDARY_COMPLETE : BOUNDARY_PARTIAL;
        String evidenceSentence = rawText.substring(match.sentenceStart(), match.sentenceEnd()).trim();
        String assertion = claim.assertion().trim();

        // Deterministic rules run BEFORE consulting any model verdict.
        if (hasNumericMismatch(evidenceSentence, assertion)) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_CONTRADICTED, "NUMERIC_MISMATCH", boundary,
                            segment.startMs(), sourceType),
                    true, completeBoundary);
        }

        if (hasAntonymConflict(evidenceSentence, assertion)) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_CONTRADICTED, "ANTONYM_CONFLICT", boundary,
                            segment.startMs(), sourceType),
                    true, completeBoundary);
        }

        if (completeBoundary && hasUngroundedNumeric(evidenceSentence, assertion)) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_INSUFFICIENT, "UNGROUNDED_NUMERIC", boundary,
                            segment.startMs(), sourceType),
                    true, true);
        }

        if (hasConditionOmitted(evidenceSentence, assertion)) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_CONTRADICTED, "CONDITION_OMITTED", boundary,
                            segment.startMs(), sourceType),
                    true, completeBoundary);
        }

        if (isConditionalOrQuestion(evidenceSentence) && !isConditionalOrQuestion(assertion)) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_CONTRADICTED, "CONDITIONAL_TO_FACT", boundary,
                            segment.startMs(), sourceType),
                    true, completeBoundary);
        }

        if (hasPolarityReversal(evidenceSentence, assertion)) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_CONTRADICTED, "POLARITY_REVERSAL", boundary,
                            segment.startMs(), sourceType),
                    true, completeBoundary);
        }

        if (!completeBoundary) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_INSUFFICIENT, "PARTIAL_BOUNDARY", BOUNDARY_PARTIAL,
                            segment.startMs(), sourceType),
                    true, false);
        }

        if (hasUngroundedTechEntity(evidenceSentence, assertion)) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_INSUFFICIENT, "UNGROUNDED_ENTITY", boundary,
                            segment.startMs(), sourceType),
                    true, true);
        }

        if (hasUngroundedClaim(evidenceSentence, assertion)) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_INSUFFICIENT, "UNGROUNDED_CLAIM", boundary,
                            segment.startMs(), sourceType),
                    true, true);
        }

        String modelVerdict = claim.modelVerdict() == null
                ? ""
                : claim.modelVerdict().trim().toUpperCase(Locale.ROOT);
        if (STATUS_CONTRADICTED.equals(modelVerdict)) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_CONTRADICTED, "MODEL_CONTRADICTED", BOUNDARY_COMPLETE,
                            segment.startMs(), sourceType),
                    true, true);
        }
        if (STATUS_INSUFFICIENT.equals(modelVerdict)) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_INSUFFICIENT, "MODEL_INSUFFICIENT", BOUNDARY_COMPLETE,
                            segment.startMs(), sourceType),
                    true, true);
        }

        return new Evaluation(
                new ClaimVerdict(claimId, STATUS_SUPPORTED, "VERIFIED", BOUNDARY_COMPLETE,
                        segment.startMs(), sourceType),
                true, true);
    }

    @Nullable
    private static Path resolveContractFile(@Nullable String contractsDir) {
        List<Path> candidates = new ArrayList<>();
        if (contractsDir != null && !contractsDir.isBlank()) {
            candidates.add(Path.of(contractsDir.trim()).resolve(RULES_FILENAME));
        }
        candidates.add(Path.of("packages/contracts", RULES_FILENAME));
        candidates.add(Path.of("../../packages/contracts", RULES_FILENAME));
        for (Path candidate : candidates) {
            Path normalized = candidate.toAbsolutePath().normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        return null;
    }

    private static RuleSet loadRuleSet(ObjectMapper mapper, @Nullable Path rulesFile) {
        if (rulesFile == null || !Files.isRegularFile(rulesFile)) {
            return RuleSet.defaults();
        }
        try {
            JsonNode root = mapper.readTree(Files.readString(rulesFile, StandardCharsets.UTF_8));
            String version = root.path("version").asText("evidence-rules-3");
            Set<String> allowed = readUpperSet(root.path("allowed_source_types"));
            Set<String> forbidden = readUpperSet(root.path("forbidden_source_types"));
            List<String> enNegations = readStringList(root.path("en_negations"));
            List<String> zhNegations = readStringList(root.path("zh_negations"));
            List<String> neutralCompounds = readStringList(root.path("neutral_compounds"));
            List<String> contrastPivots = readStringList(root.path("contrast_pivots"));
            List<String> conditionalEn = readStringList(root.path("conditional_en"));
            List<String> conditionalZh = readStringList(root.path("conditional_zh"));
            List<AntonymPair> antonyms = readAntonymPairs(root.path("antonym_pairs"));
            if (allowed.isEmpty() || enNegations.isEmpty() || zhNegations.isEmpty()
                    || conditionalEn.isEmpty() || antonyms.isEmpty()) {
                throw new IllegalStateException("incomplete evidence-rules.json");
            }
            return new RuleSet(
                    version,
                    true,
                    Set.copyOf(allowed),
                    Set.copyOf(forbidden),
                    compileWordListPattern(enNegations),
                    List.copyOf(zhNegations),
                    List.copyOf(neutralCompounds),
                    List.copyOf(contrastPivots),
                    compileWordListPattern(conditionalEn),
                    List.copyOf(conditionalZh),
                    List.copyOf(antonyms),
                    compilePremises(optionalTerms(root, "premise_patterns", DEFAULT_PREMISES)),
                    optionalTerms(root, "unconditional_markers_zh", DEFAULT_UNCONDITIONAL_ZH),
                    compileWordListPattern(optionalTerms(root, "unconditional_markers_en", DEFAULT_UNCONDITIONAL_EN)));
        } catch (Exception ex) {
            log.warn("evidence_rules_load_fallback path={} type={}", rulesFile, ex.getClass().getSimpleName());
            return RuleSet.defaults();
        }
    }

    private static List<String> optionalTerms(JsonNode root, String key, List<String> defaults) {
        List<String> terms = readStringList(root.path(key));
        return terms.isEmpty() ? defaults : List.copyOf(terms);
    }

    private static List<Pattern> compilePremises(List<String> expressions) {
        return expressions.stream().map(pattern -> Pattern.compile(pattern, Pattern.CASE_INSENSITIVE)).toList();
    }

    private static Set<String> readUpperSet(JsonNode node) {
        Set<String> out = new LinkedHashSet<>();
        if (node != null && node.isArray()) {
            for (JsonNode item : node) {
                String text = item.asText("").trim().toUpperCase(Locale.ROOT);
                if (!text.isEmpty()) out.add(text);
            }
        }
        return out;
    }

    private static List<String> readStringList(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node != null && node.isArray()) {
            for (JsonNode item : node) {
                String text = item.asText("");
                if (!text.isEmpty()) out.add(text);
            }
        }
        return out;
    }

    private static List<AntonymPair> readAntonymPairs(JsonNode node) {
        List<AntonymPair> out = new ArrayList<>();
        if (node != null && node.isArray()) {
            for (JsonNode item : node) {
                String name = item.path("name").asText("").trim();
                List<String> left = readStringList(item.path("left"));
                List<String> right = readStringList(item.path("right"));
                if (!name.isEmpty() && !left.isEmpty() && !right.isEmpty()) {
                    out.add(new AntonymPair(name, List.copyOf(left), List.copyOf(right)));
                }
            }
        }
        return out;
    }

    private static Pattern compileWordListPattern(List<String> terms) {
        StringBuilder sb = new StringBuilder("\\b(");
        for (int i = 0; i < terms.size(); i++) {
            if (i > 0) sb.append('|');
            sb.append(Pattern.quote(terms.get(i)));
        }
        sb.append(")\\b");
        return Pattern.compile(sb.toString(), Pattern.CASE_INSENSITIVE);
    }

    boolean allowsSourceType(@Nullable String raw) {
        String type = normalizeSourceType(raw);
        return rules.allowedSourceTypes().contains(type) && !rules.forbiddenSourceTypes().contains(type);
    }

    private static String normalizeSourceType(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return "UNKNOWN";
        return raw.trim().toUpperCase(Locale.ROOT);
    }

    @Nullable
    private static SentenceMatch locateQuote(String rawText, String quote) {
        int start = rawText.indexOf(quote);
        if (start < 0) return null;
        int end = start + quote.length();

        int sentenceStart = start;
        while (sentenceStart > 0 && !isSentenceTerminator(rawText, sentenceStart - 1)) {
            sentenceStart--;
        }
        while (sentenceStart < start && Character.isWhitespace(rawText.charAt(sentenceStart))) {
            sentenceStart++;
        }

        int sentenceEnd = end;
        while (sentenceEnd < rawText.length() && !isSentenceTerminator(rawText, sentenceEnd)) {
            sentenceEnd++;
        }
        if (sentenceEnd < rawText.length() && isSentenceTerminator(rawText, sentenceEnd)) {
            sentenceEnd++;
        }
        return new SentenceMatch(start, end, sentenceStart, sentenceEnd);
    }

    private static boolean isSentenceTerminator(String text, int index) {
        char ch = text.charAt(index);
        if (ch == '.') {
            boolean leftDigit = index > 0 && Character.isDigit(text.charAt(index - 1));
            boolean rightDigit = index + 1 < text.length() && Character.isDigit(text.charAt(index + 1));
            return !(leftDigit && rightDigit);
        }
        return ch == '。' || ch == '！' || ch == '？' || ch == '!' || ch == '?'
                || ch == '；' || ch == ';' || ch == '\n' || ch == '\r' || ch == '：' || ch == ':';
    }

    private static boolean isCompleteSentenceBoundary(String rawText, SentenceMatch match) {
        String leftGap = rawText.substring(match.sentenceStart(), match.quoteStart()).trim();
        boolean leftOk = leftGap.isEmpty() || isOnlyOpeningPunctuation(leftGap);
        String rightGap = rawText.substring(match.quoteEnd(), match.sentenceEnd()).trim();
        boolean rightOk = rightGap.isEmpty() || isOnlyClosingOrTerminalPunctuation(rightGap);
        return leftOk && rightOk;
    }

    private static boolean isOnlyOpeningPunctuation(String text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch != '"' && ch != '\'' && ch != '“' && ch != '‘' && ch != '「' && ch != '『' && ch != '(' && ch != '（') {
                return false;
            }
        }
        return true;
    }

    private static boolean isOnlyClosingOrTerminalPunctuation(String text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            boolean allowed = ch == '。' || ch == '！' || ch == '？' || ch == '.' || ch == '!' || ch == '?'
                    || ch == '；' || ch == ';' || ch == '"' || ch == '\'' || ch == '”' || ch == '’'
                    || ch == '」' || ch == '』' || ch == ')' || ch == '）';
            if (!allowed) return false;
        }
        return true;
    }

    private boolean hasTruncatedNegation(String prefixInSentence, String quote) {
        if (prefixInSentence == null || prefixInSentence.isBlank()) return false;
        String lowerQuote = quote.toLowerCase(Locale.ROOT).trim();
        for (String pivot : rules.contrastPivots()) {
            if (lowerQuote.startsWith(pivot)) return false;
        }
        String relevantPrefix = sliceAfterLastPivot(prefixInSentence);
        return hasNegation(relevantPrefix);
    }

    private String sliceAfterLastPivot(String prefix) {
        String lower = prefix.toLowerCase(Locale.ROOT);
        int cut = 0;
        for (String pivot : rules.contrastPivots()) {
            int pos = lower.lastIndexOf(pivot);
            if (pos >= 0) {
                cut = Math.max(cut, pos + pivot.length());
            }
        }
        return prefix.substring(cut);
    }

    private boolean isConditionalOrQuestion(String text) {
        if (text == null || text.isBlank()) return false;
        if (text.contains("?") || text.contains("？")) return true;
        for (String marker : rules.conditionalZh()) {
            if (text.contains(marker)) return true;
        }
        return rules.conditionalEnPattern().matcher(text).find();
    }

    private boolean hasConditionOmitted(String evidence, String assertion) {
        if (evidence.equals(assertion)) return false;
        for (Pattern pattern : rules.premisePatterns()) {
            Matcher match = pattern.matcher(evidence);
            while (match.find()) {
                if (assertion.contains(match.group())) continue;
                Set<String> core = extractContentTokens(match.group(1));
                if (!core.isEmpty() && !sharesAnyToken(core, extractContentTokens(assertion))) return true;
                boolean unconditional = rules.unconditionalMarkersZh().stream().anyMatch(assertion::contains)
                        || rules.unconditionalEnPattern().matcher(assertion).find();
                if (unconditional && rules.premisePatterns().stream().noneMatch(p -> p.matcher(assertion).find())) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hasNegation(String text) {
        if (text == null || text.isBlank()) return false;
        String cleaned = stripNeutralCompounds(text);
        if (rules.enNegationPattern().matcher(cleaned).find()) return true;
        for (String cue : rules.zhNegations()) {
            if (cleaned.contains(cue)) return true;
        }
        return false;
    }

    private String stripNeutralCompounds(String text) {
        String result = text;
        for (String neutral : rules.neutralCompounds()) {
            result = result.replace(neutral, " ");
        }
        return result;
    }

    static Set<String> extractContentTokens(String text) {
        Set<String> tokens = new LinkedHashSet<>();
        if (text == null || text.isBlank()) return tokens;
        Matcher ascii = ASCII_WORD_PATTERN.matcher(text);
        while (ascii.find()) {
            String w = ascii.group(0).toLowerCase(Locale.ROOT);
            if (!STOP_CONTENT_TOKENS.contains(w) && !isAllDigits(w)) {
                tokens.add(w);
            }
        }
        Matcher cjk = CJK_RUN_PATTERN.matcher(text);
        while (cjk.find()) {
            String run = cjk.group(0);
            if (run.length() == 2) {
                if (!STOP_CONTENT_TOKENS.contains(run)) tokens.add(run);
            } else {
                for (int i = 0; i + 1 < run.length(); i++) {
                    String bg = run.substring(i, i + 2);
                    if (!STOP_CONTENT_TOKENS.contains(bg)) tokens.add(bg);
                }
            }
        }
        return tokens;
    }

    private static boolean isAllDigits(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return false;
        }
        return true;
    }

    private static Set<String> extractAsciiInitialisms(String text) {
        List<String> words = new ArrayList<>();
        if (text != null) {
            Matcher m = ASCII_WORD_PATTERN.matcher(text);
            while (m.find()) words.add(m.group(0));
        }
        Set<String> acronyms = new LinkedHashSet<>();
        for (int i = 0; i < words.size(); i++) {
            StringBuilder acc = new StringBuilder();
            acc.append(Character.toLowerCase(words.get(i).charAt(0)));
            for (int j = i + 1; j < Math.min(words.size(), i + 5); j++) {
                acc.append(Character.toLowerCase(words.get(j).charAt(0)));
                acronyms.add(acc.toString());
            }
        }
        return acronyms;
    }

    private static double sentenceContentOverlap(String evidence, String assertion) {
        Set<String> claimTokens = extractContentTokens(assertion);
        if (claimTokens.isEmpty()) return 1.0;
        Set<String> evTokens = extractContentTokens(evidence);
        Set<String> evAcronyms = extractAsciiInitialisms(evidence);
        Set<String> clAcronyms = extractAsciiInitialisms(assertion);
        int matched = 0;
        for (String tok : claimTokens) {
            if (evTokens.contains(tok) || evAcronyms.contains(tok)
                    || (tok.length() >= 2 && clAcronyms.contains(tok) && evTokens.contains(tok))) {
                matched++;
            } else if (isAsciiToken(tok) && evTokens.stream().anyMatch(
                    ev -> isAsciiToken(ev) && ev.length() >= 3 && (tok.contains(ev) || ev.contains(tok)))) {
                matched++;
            }
        }
        return (double) matched / claimTokens.size();
    }

    private static boolean sharesAnyToken(Set<String> left, Set<String> right) {
        for (String tok : left) {
            if (right.contains(tok)) return true;
        }
        return false;
    }

    private static boolean isQuantityContextAnchored(
            String evidence, MeasuredQuantity sq, String assertion, MeasuredQuantity cq) {
        if ("BARE".equals(cq.dimension()) || extractContentTokens(assertion).size() <= 4) return true;
        String srcWin = evidence.substring(Math.max(0, sq.start() - 14), Math.min(evidence.length(), sq.end() + 14));
        String clWin = assertion.substring(Math.max(0, cq.start() - 14), Math.min(assertion.length(), cq.end() + 14));
        if (sharesAnyToken(extractContentTokens(srcWin), extractContentTokens(clWin))) {
            return true;
        }
        return sentenceContentOverlap(evidence, assertion) >= 0.45;
    }

    private static boolean hasNumericMismatch(String evidence, String assertion) {
        List<MeasuredQuantity> src = extractQuantities(evidence);
        List<MeasuredQuantity> claim = extractQuantities(assertion);
        if (src.isEmpty() || claim.isEmpty()) return false;

        for (MeasuredQuantity cq : claim) {
            List<MeasuredQuantity> sameDim = src.stream()
                    .filter(sq -> sq.dimension().equals(cq.dimension()))
                    .toList();
            if (!sameDim.isEmpty()) {
                boolean matched = sameDim.stream().anyMatch(sq -> approximatelyEqual(sq.canonicalValue(), cq.canonicalValue()));
                if (!matched && sameDim.stream().anyMatch(sq -> isQuantityContextAnchored(evidence, sq, assertion, cq))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasUngroundedNumeric(String evidence, String assertion) {
        List<MeasuredQuantity> source = extractQuantities(evidence);
        for (MeasuredQuantity cq : extractQuantities(assertion)) {
            if ("BARE".equals(cq.dimension())) continue;
            List<MeasuredQuantity> sameDim = source.stream()
                    .filter(sq -> sq.dimension().equals(cq.dimension()))
                    .toList();
            if (sameDim.isEmpty()) {
                return true;
            }
            boolean matched = sameDim.stream().anyMatch(sq -> approximatelyEqual(sq.canonicalValue(), cq.canonicalValue()));
            if (!matched && sameDim.stream().noneMatch(sq -> isQuantityContextAnchored(evidence, sq, assertion, cq))) {
                return true;
            }
        }
        return false;
    }

    private static String routeTwoWingEvidence(String evidence, String assertion) {
        if (TWO_WING_SPLIT_PATTERN.matcher(assertion).find()) return evidence;
        Matcher m = TWO_WING_SPLIT_PATTERN.matcher(evidence);
        if (!m.find()) return evidence;
        String left = evidence.substring(0, m.start()).trim();
        String right = evidence.substring(m.end()).trim();
        if (left.isEmpty() || right.isEmpty()) return evidence;

        String leftHead = left.substring(0, Math.min(28, left.length()));
        String rightHead = right.substring(0, Math.min(28, right.length()));
        Set<String> leftTokens = new LinkedHashSet<>(extractContentTokens(leftHead));
        leftTokens.addAll(extractAsciiInitialisms(leftHead));
        Set<String> rightTokens = new LinkedHashSet<>(extractContentTokens(rightHead));
        rightTokens.addAll(extractAsciiInitialisms(rightHead));

        Set<String> leftOnly = new LinkedHashSet<>(leftTokens);
        leftOnly.removeAll(rightTokens);
        Set<String> rightOnly = new LinkedHashSet<>(rightTokens);
        rightOnly.removeAll(leftTokens);

        Set<String> claimTokens = new LinkedHashSet<>(extractContentTokens(assertion));
        claimTokens.addAll(extractAsciiInitialisms(assertion));

        boolean leftHit = leftOnly.stream().anyMatch(t -> isAsciiToken(t) && t.length() >= 2 && claimTokens.contains(t));
        boolean rightHit = rightOnly.stream().anyMatch(t -> isAsciiToken(t) && t.length() >= 2 && claimTokens.contains(t));
        if (leftHit && !rightHit) return left;
        if (rightHit && !leftHit) return right;
        return evidence;
    }

    private static boolean hasUngroundedTechEntity(String evidence, String assertion) {
        Set<String> claimTokens = extractContentTokens(assertion);
        if (claimTokens.size() < 8) return false;
        if (sentenceContentOverlap(evidence, assertion) >= 0.36) return false;
        String evLower = evidence.toLowerCase(Locale.ROOT);
        Set<String> evAcronyms = extractAsciiInitialisms(evidence);
        Matcher m = TECH_ENTITY_PATTERN.matcher(assertion);
        while (m.find()) {
            String ent = m.group(0);
            String low = ent.toLowerCase(Locale.ROOT);
            if (COMMON_UNITS_AND_STARTERS.contains(low)) continue;
            if (evLower.contains(low) || evAcronyms.contains(low)) continue;
            if (m.start() == 0 && Character.isUpperCase(ent.charAt(0)) && ent.substring(1).equals(low.substring(1))) {
                continue;
            }
            return true;
        }
        return false;
    }

    /**
     * S14 (evidence-rules-3): Language-agnostic lexical grounding check. When a long claim (>=10
     * content tokens) shares almost no content tokens (<15%) with the evidence sentence, the claim
     * is marked INSUFFICIENT (UNGROUNDED_CLAIM) instead of defaulting to SUPPORTED.
     */
    private static boolean hasUngroundedClaim(String evidence, String assertion) {
        Set<String> claimTokens = extractContentTokens(assertion);
        if (claimTokens.size() < 10) return false;
        return sentenceContentOverlap(evidence, assertion) < 0.15;
    }

    private boolean hasPolarityReversal(String evidence, String assertion) {
        String routed = routeTwoWingEvidence(evidence, assertion);
        String[] evidenceParts = contrastParts(routed);
        String[] assertionParts = contrastParts(assertion);
        if (evidenceParts != null && assertionParts != null) {
            boolean beforeConflict = hasNegation(evidenceParts[0]) != hasNegation(assertionParts[0]);
            boolean afterConflict = hasNegation(evidenceParts[1]) != hasNegation(assertionParts[1]);
            return beforeConflict || afterConflict;
        }
        if (evidenceParts != null) {
            String selected = selectRelevantContrastPart(evidenceParts, assertion);
            return hasNegation(selected) != hasNegation(assertion);
        }
        boolean evNeg = hasNegation(routed);
        boolean clNeg = hasNegation(assertion);
        if (evNeg && !clNeg) {
            String[] rawClauses = routed.split("[，,]");
            List<String> posClauses = new ArrayList<>();
            List<String> negClauses = new ArrayList<>();
            for (String raw : rawClauses) {
                String c = raw.trim();
                if (c.isEmpty()) continue;
                if (hasNegation(c)) negClauses.add(c);
                else posClauses.add(c);
            }
            if (!posClauses.isEmpty() && !negClauses.isEmpty()) {
                Set<String> claimToks = extractContentTokens(assertion);
                boolean posOverlap = posClauses.stream().anyMatch(c -> sharesAnyToken(claimToks, extractContentTokens(c)));
                boolean negOverlap = negClauses.stream().anyMatch(c -> sharesAnyToken(claimToks, extractContentTokens(c)));
                if (posOverlap && !negOverlap) {
                    return false;
                }
            }
        }
        return evNeg != clNeg;
    }

    private String[] contrastParts(String text) {
        if (text == null || text.isBlank()) return null;
        String lower = text.toLowerCase(Locale.ROOT);
        int pivotStart = -1;
        int pivotEnd = -1;
        for (String pivot : rules.contrastPivots()) {
            String token = pivot.toLowerCase(Locale.ROOT);
            boolean ascii = isAsciiToken(token);
            int from = 0;
            while (from <= lower.length() - token.length()) {
                int index = lower.indexOf(token, from);
                if (index < 0) break;
                int end = index + token.length();
                if (!ascii || hasAsciiBoundaries(lower, index, end)) {
                    if (pivotStart < 0 || index < pivotStart) {
                        pivotStart = index;
                        pivotEnd = end;
                    }
                    break;
                }
                from = index + 1;
            }
        }
        if (pivotStart < 0) return null;
        return new String[]{text.substring(0, pivotStart), text.substring(pivotEnd)};
    }

    private String selectRelevantContrastPart(String[] parts, String assertion) {
        int before = bigramOverlap(parts[0], assertion);
        int after = bigramOverlap(parts[1], assertion);
        return after > before ? parts[1] : parts[0];
    }

    private static int bigramOverlap(String left, String right) {
        Set<String> leftBigrams = bigrams(left);
        Set<String> rightBigrams = bigrams(right);
        leftBigrams.retainAll(rightBigrams);
        return leftBigrams.size();
    }

    private static Set<String> bigrams(String text) {
        String normalized = text == null ? "" : text.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        Set<String> result = new LinkedHashSet<>();
        for (int i = 0; i + 1 < normalized.length(); i++) result.add(normalized.substring(i, i + 2));
        return result;
    }

    private static List<MeasuredQuantity> extractQuantities(String text) {
        List<MeasuredQuantity> result = new ArrayList<>();
        Matcher matcher = QUANTITY_PATTERN.matcher(text);
        while (matcher.find()) {
            double number = Double.parseDouble(matcher.group(1));
            String mult = matcher.group(2);
            String unit = matcher.group(3) != null ? matcher.group(3) : matcher.group(4);
            if (mult != null) {
                number *= multiplierFactor(mult);
            }
            String normalizedUnit = unit == null ? "" : unit.toLowerCase(Locale.ROOT);
            double canonical = number;
            String dimension;
            switch (normalizedUnit) {
                case "ms", "毫秒" -> dimension = "TIME_MS";
                case "s", "sec", "second", "seconds", "秒" -> {
                    canonical = number * 1000.0;
                    dimension = "TIME_MS";
                }
                case "min", "minute", "minutes", "分钟" -> {
                    canonical = number * 60_000.0;
                    dimension = "TIME_MS";
                }
                case "h", "hour", "hours", "小时" -> {
                    canonical = number * 3_600_000.0;
                    dimension = "TIME_MS";
                }
                case "qps", "tps", "rps", "ops" -> dimension = "THROUGHPUT_" + normalizedUnit.toUpperCase(Locale.ROOT);
                case "b", "byte", "bytes" -> dimension = "BYTES";
                case "kb" -> {
                    canonical = number * 1024.0;
                    dimension = "BYTES";
                }
                case "mb" -> {
                    canonical = number * 1024.0 * 1024.0;
                    dimension = "BYTES";
                }
                case "gb" -> {
                    canonical = number * 1024.0 * 1024.0 * 1024.0;
                    dimension = "BYTES";
                }
                case "tb" -> {
                    canonical = number * 1024.0 * 1024.0 * 1024.0 * 1024.0;
                    dimension = "BYTES";
                }
                case "%", "百分比" -> dimension = "PERCENT";
                case "" -> {
                    String prefix = text.substring(0, matcher.start());
                    if (VERSION_PREFIX_PATTERN.matcher(prefix).find()) {
                        continue;
                    }
                    dimension = "BARE";
                }
                default -> dimension = classifierDimension(normalizedUnit, text, matcher.end());
            }
            result.add(new MeasuredQuantity(canonical, dimension, matcher.group(0), matcher.start(), matcher.end()));
        }
        Matcher zhMatcher = CHINESE_QUANTITY_PATTERN.matcher(text);
        while (zhMatcher.find()) {
            if (zhMatcher.start() > 0 && text.charAt(zhMatcher.start() - 1) == '第') {
                continue;
            }
            double number = parseChineseNumber(zhMatcher.group(1));
            if (number <= 0) continue;
            String normalizedUnit = zhMatcher.group(2).toLowerCase(Locale.ROOT);
            double canonical = number;
            String dimension = switch (normalizedUnit) {
                case "毫秒" -> "TIME_MS";
                case "秒" -> { canonical = number * 1000.0; yield "TIME_MS"; }
                case "分钟" -> { canonical = number * 60_000.0; yield "TIME_MS"; }
                case "小时" -> { canonical = number * 3_600_000.0; yield "TIME_MS"; }
                case "%", "百分比" -> "PERCENT";
                default -> classifierDimension(normalizedUnit, text, zhMatcher.end());
            };
            result.add(new MeasuredQuantity(canonical, dimension, zhMatcher.group(0), zhMatcher.start(), zhMatcher.end()));
        }
        Matcher largeMatcher = CHINESE_LARGE_PATTERN.matcher(text);
        while (largeMatcher.find()) {
            if (largeMatcher.start() > 0 && text.charAt(largeMatcher.start() - 1) == '第') {
                continue;
            }
            double number = parseChineseNumber(largeMatcher.group(1));
            if (number <= 0) continue;
            result.add(new MeasuredQuantity(number, "CHINESE_LARGE", largeMatcher.group(0),
                    largeMatcher.start(), largeMatcher.end()));
        }
        return result;
    }

    private static String classifierDimension(String normalizedUnit, String text, int unitEnd) {
        if (GENERIC_CLASSIFIERS.contains(normalizedUnit) && unitEnd < text.length()) {
            Matcher head = FOLLOWING_CJK_HEAD.matcher(text.substring(unitEnd));
            if (head.find()) {
                return "UNIT_" + normalizedUnit + "_" + head.group(1);
            }
        }
        return "UNIT_" + normalizedUnit;
    }

    private static double parseChineseNumber(String raw) {
        if (raw == null || raw.isEmpty()) return -1;
        long total = 0;
        long section = 0;
        long current = 0;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            int digit = switch (ch) {
                case '零' -> 0;
                case '一' -> 1;
                case '二', '两' -> 2;
                case '三' -> 3;
                case '四' -> 4;
                case '五' -> 5;
                case '六' -> 6;
                case '七' -> 7;
                case '八' -> 8;
                case '九' -> 9;
                default -> -1;
            };
            if (digit >= 0) {
                current = digit;
                continue;
            }
            long unit = switch (ch) {
                case '十' -> 10;
                case '百' -> 100;
                case '千' -> 1_000;
                case '万' -> 10_000;
                case '亿' -> 100_000_000;
                default -> 0;
            };
            if (unit == 0) return -1;
            if (unit == 10_000 || unit == 100_000_000) {
                section = (section + current) == 0 ? 1 : (section + current);
                total += section * unit;
                section = 0;
                current = 0;
            } else {
                long factor = current == 0 && unit == 10 ? 1 : current;
                if (factor == 0) return -1;
                section += factor * unit;
                current = 0;
            }
        }
        return (double) (total + section + current);
    }

    private static double multiplierFactor(String mult) {
        return switch (mult.toLowerCase(Locale.ROOT)) {
            case "k", "千" -> 1_000.0;
            case "w", "万" -> 10_000.0;
            case "m", "百万" -> 1_000_000.0;
            default -> 1.0;
        };
    }

    private static boolean approximatelyEqual(double a, double b) {
        double scale = Math.max(1.0, Math.max(Math.abs(a), Math.abs(b)));
        return Math.abs(a - b) <= scale * 1e-6;
    }

    private boolean hasAntonymConflict(String evidence, String assertion) {
        String routed = routeTwoWingEvidence(evidence, assertion);
        for (AntonymPair pair : rules.antonymPairs()) {
            int srcSide = detectSideMask(routed, pair);
            int claimSide = detectSideMask(assertion, pair);
            // Conflict only when evidence commits to one side and assertion commits to the opposite side.
            if ((srcSide == 1 && claimSide == 2) || (srcSide == 2 && claimSide == 1)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Bitmask: 1 = left side matched, 2 = right side matched, 3 = both, 0 = neither.
     * Matches longer tokens first and masks consumed spans so "非阻塞" never matches "阻塞"
     * and "不支持" never matches "支持".
     */
    private static int detectSideMask(String text, AntonymPair pair) {
        String lower = text.toLowerCase(Locale.ROOT);
        record TaggedToken(String token, int bit) {}
        List<TaggedToken> tokens = new ArrayList<>();
        for (String item : pair.left()) tokens.add(new TaggedToken(item.toLowerCase(Locale.ROOT), 1));
        for (String item : pair.right()) tokens.add(new TaggedToken(item.toLowerCase(Locale.ROOT), 2));
        tokens.sort(Comparator.comparingInt((TaggedToken t) -> t.token().length()).reversed());

        boolean[] consumed = new boolean[lower.length()];
        int mask = 0;
        for (TaggedToken item : tokens) {
            String tok = item.token();
            boolean asciiWord = isAsciiToken(tok);
            int from = 0;
            while (from <= lower.length() - tok.length()) {
                int idx = lower.indexOf(tok, from);
                if (idx < 0) break;
                int end = idx + tok.length();
                if (!anyConsumed(consumed, idx, end) && (!asciiWord || hasAsciiBoundaries(lower, idx, end))) {
                    mask |= item.bit();
                    for (int pos = idx; pos < end; pos++) consumed[pos] = true;
                }
                from = idx + 1;
            }
        }
        return mask;
    }

    private static boolean isAsciiToken(String token) {
        for (int i = 0; i < token.length(); i++) {
            if (token.charAt(i) > 127) return false;
        }
        return true;
    }

    private static boolean anyConsumed(boolean[] consumed, int start, int end) {
        for (int i = start; i < end; i++) {
            if (consumed[i]) return true;
        }
        return false;
    }

    private static boolean hasAsciiBoundaries(String text, int start, int end) {
        boolean leftOk = start == 0 || !isAsciiAlphaNum(text.charAt(start - 1));
        boolean rightOk = end == text.length() || !isAsciiAlphaNum(text.charAt(end));
        return leftOk && rightOk;
    }

    private static boolean isAsciiAlphaNum(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9');
    }

    private static double round4(double value) {
        return Math.round(value * 10_000.0) / 10_000.0;
    }
}
