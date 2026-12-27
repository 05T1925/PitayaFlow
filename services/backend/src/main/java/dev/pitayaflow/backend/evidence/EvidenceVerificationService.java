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
    public static final Set<String> ALLOWED_SOURCE_TYPES = Set.of("ASR", "OCR", "ASR+OCR", "MATERIAL");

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
            List<AntonymPair> antonymPairs) {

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
                    "不少", "不难", "不乏", "淹没", "吞没", "埋没", "沉没");
            List<String> defaultContrastPivots = List.of(
                    "但是", "不过", "可是", "然而", "而是", "但", "however", "instead", "but", "yet");
            List<String> defaultConditionalEn = List.of(
                    "if", "whether", "suppose", "assuming", "hypothetically", "might", "could",
                    "plan to", "intend to", "in the future");
            List<String> defaultConditionalZh = List.of(
                    "如果", "假如", "假设", "要是", "倘若", "若以后", "若未来", "未来可能",
                    "以后可能", "以后上", "打算以后", "计划以后", "准备以后", "还没来得及",
                    "是否", "能不能", "要不要", "是不是", "吗？", "吗?");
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
                            List.of("无限重试", "无限同步重试", "unbounded retry", "infinite retry")));
            return new RuleSet(
                    "evidence-rules-1-builtin",
                    false,
                    ALLOWED_SOURCE_TYPES,
                    Set.of("DANMU", "COMMENT"),
                    compileWordListPattern(defaultEnNegations),
                    defaultZhNegations,
                    defaultNeutralCompounds,
                    defaultContrastPivots,
                    compileWordListPattern(defaultConditionalEn),
                    defaultConditionalZh,
                    defaultAntonyms);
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

    private record MeasuredQuantity(double canonicalValue, String dimension, String rawText) {}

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
        if (rules.forbiddenSourceTypes().contains(sourceType) || !rules.allowedSourceTypes().contains(sourceType)) {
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
        if (isConditionalOrQuestion(evidenceSentence) && !isConditionalOrQuestion(assertion)) {
            return new Evaluation(
                    new ClaimVerdict(claimId, STATUS_CONTRADICTED, "CONDITIONAL_TO_FACT", boundary,
                            segment.startMs(), sourceType),
                    true, completeBoundary);
        }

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
            String version = root.path("version").asText("evidence-rules-1");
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
                    List.copyOf(antonyms));
        } catch (Exception ex) {
            log.warn("evidence_rules_load_fallback path={} type={}", rulesFile, ex.getClass().getSimpleName());
            return RuleSet.defaults();
        }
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
                if (!matched) return true;
            }
        }
        return false;
    }

    private static boolean hasUngroundedNumeric(String evidence, String assertion) {
        List<MeasuredQuantity> source = extractQuantities(evidence);
        for (MeasuredQuantity claim : extractQuantities(assertion)) {
            if (!"BARE".equals(claim.dimension())
                    && source.stream().noneMatch(item -> item.dimension().equals(claim.dimension()))) {
                return true;
            }
        }
        return false;
    }

    private boolean hasPolarityReversal(String evidence, String assertion) {
        String[] evidenceParts = contrastParts(evidence);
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
        return hasNegation(evidence) != hasNegation(assertion);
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
                case "" -> dimension = "BARE";
                default -> dimension = classifierDimension(normalizedUnit, text, matcher.end());
            }
            result.add(new MeasuredQuantity(canonical, dimension, matcher.group(0)));
        }
        Matcher zhMatcher = CHINESE_QUANTITY_PATTERN.matcher(text);
        while (zhMatcher.find()) {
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
            result.add(new MeasuredQuantity(canonical, dimension, zhMatcher.group(0)));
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
                default -> 0;
            };
            if (unit == 0) return -1;
            if (unit == 10_000) {
                section = (section + current) == 0 ? 1 : (section + current);
                total += section * 10_000L;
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
        for (AntonymPair pair : rules.antonymPairs()) {
            int srcSide = detectSideMask(evidence, pair);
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
