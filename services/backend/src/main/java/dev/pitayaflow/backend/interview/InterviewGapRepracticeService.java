package dev.pitayaflow.backend.interview;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.UtcTimestamps;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Deterministic, zero-scoring service powering the interview-gap study-and-repractice loop:
 * <ul>
 *   <li>{@code GET /api/v1/media/{mediaId}/review/questions/{questionId}/repractice-context}:
 *       aggregates the original spoken answer facts (strictly {@code answer_refs} only),
 *       version-verified bound public-course learning cards, and private practice revisions.</li>
 *   <li>{@code POST /api/v1/media/{mediaId}/review/questions/{questionId}/repractice-check}:
 *       verifies every newly added or revised sentence against available public-course quotes and
 *       question gaps, catching keyword stacking that omits preconditions, thresholds, boundaries,
 *       or causal mechanisms ({@code KEYWORD_ONLY_UNSUPPORTED} vs {@code CONDITION_GROUNDED}).</li>
 * </ul>
 *
 * <p>Strictly read-only: never writes private interview text, practice drafts, or learning cards
 * into public, community, or trace tables, and strictly enforces {@code scoring_enabled = false}.
 */
@Service
public final class InterviewGapRepracticeService {
    public static final String MODE_DETERMINISTIC_REPRACTICE_CHECK = "DETERMINISTIC_REPRACTICE_CHECK";
    public static final String VERDICT_CONDITION_GROUNDED = "CONDITION_GROUNDED";
    public static final String VERDICT_KEYWORD_ONLY_UNSUPPORTED = "KEYWORD_ONLY_UNSUPPORTED";
    public static final String VERDICT_UNGROUNDED_NEW_CLAIM = "UNGROUNDED_NEW_CLAIM";

    public static final String AVAILABILITY_AVAILABLE = "AVAILABLE";
    public static final String AVAILABILITY_SOURCE_STALE = "SOURCE_STALE";

    private static final int MAX_REVISED_CHARS = 10_000;
    private static final int MAX_REVISIONS = 10;
    private static final int MAX_CARD_IDS = 20;
    private static final Set<String> CITABLE_SOURCE_TYPES = Set.of("NARRATION", "VISUAL");
    private static final Set<String> FORBIDDEN_ORIGINS = Set.of("KEYFRAME", "OCR_EMPTY", "OCR_FAILED");

    private static final Pattern QUESTION_ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern SENTENCE_SPLIT = Pattern.compile("[。！？!?；;\\r\\n]+");
    private static final Pattern CLAUSE_SPLIT = Pattern.compile("[，,；;。！？!?：:\\r\\n]+");
    private static final Pattern ASCII_TERM = Pattern.compile("[a-z0-9][a-z0-9_+#./-]{1,35}");
    private static final Pattern CJK_RUN = Pattern.compile("[\\u4E00-\\u9FFF]+");

    private static final Pattern IGNORANCE_DISCLAIMER = Pattern.compile(
            "没用过|没有用过|没接触过|没有接触过|不太清楚|不清楚|不了解|不太了解|不知道|忘记了|记不清|没了解过");

    private static final Set<String> STOP_ASCII = Set.of(
            "the", "and", "for", "with", "from", "this", "that", "what", "how", "why",
            "are", "was", "were", "has", "have", "had", "not", "but", "can", "will",
            "into", "over", "under", "when", "then", "also", "only", "each", "every",
            "http", "sql", "api", "url", "id");

    private static final Set<String> STOP_CJK = Set.of(
            "什么", "怎么", "如何", "为什", "机制", "原理", "问题", "细节", "情况", "说明",
            "补充", "过程", "方式", "场景", "相关", "具体", "以及", "或者", "没有", "是否",
            "进行", "我们", "项目", "系统", "可以", "能够", "已经", "同时", "并且", "而且",
            "主要", "负责", "完成", "支持", "实现", "处理", "提升", "降低", "需要", "如果",
            "因为", "所以", "但是", "不是", "不会", "不能", "使用", "采用", "通过", "引入",
            "开启", "加上", "用来", "线上", "后来", "比如", "就是", "这个", "那个",
            "时候", "一定", "总是", "直接", "默认", "参数", "功能", "方案", "策略", "技术",
            "优化", "性能", "解决", "保护", "保障", "稳定", "服务", "业务", "数据",
            "查询", "操作", "请求", "连接", "内存", "线程", "网络", "集群", "节点", "缓存",
            "队列", "消息", "事务", "索引", "未说", "未提", "缺少", "缺失");

    private static final List<String> GAP_FILLER_PHRASES = List.of(
            "未说明", "没有说明", "缺少", "缺失", "未提及", "没有提及", "未提到", "没有提到",
            "未展开", "没有展开", "建议补充", "需要补充", "可以补充", "请补充", "未解释",
            "没有解释", "未量化", "未给出", "没有给出", "未涵盖", "不够具体", "待补充",
            "未区分", "没有区分");

    private static final List<Pattern> UNCONDITIONAL_PATTERNS = List.of(
            Pattern.compile("(?:一定|必然|永远|绝对)(?:能|会|不会|不|保证|防止|解决)"),
            Pattern.compile("(?:总是|总会)(?:能|会|不会|不|保证|零|既)"),
            Pattern.compile("无条件"),
            Pattern.compile("(?:默认|直接)(?:就行|就能|就保证|就实现|就解决|彻底|不会|不加|支持跨分片|刷新本地)"),
            Pattern.compile("直接开启"),
            Pattern.compile("彻底解决(?:所有|全部)?"),
            Pattern.compile("零成本"),
            Pattern.compile("只要[^，,。；;]{0,18}(?:有一次|走了|选好)[^，,。；;]{0,18}(?:就会|就默认|就能)"));

    private static final Pattern LEADING_NEGATION_GUARD = Pattern.compile(
            "(?:不能|无法|不会|并非|不是|而非|并不是|不保证|并不能|仍不能)[^，,。；;]{0,4}$");

    private static final Pattern FORBIDDEN_CLAUSE_PATTERN = Pattern.compile(
            "(严禁|绝不能|禁止|不刷新|不能在[^，,。；;]{0,10}直接做|严禁在[^，,。；;]{0,10}直接做|避免在[^，,。；;]{0,10}直接做)"
                    + "([^，,。；;！？!?\\r\\n]{2,34})");

    private static final Pattern CLAUSE_NEGATION_OR_AVOID = Pattern.compile(
            "严禁|禁止|绝不能|不可|不能|不要|不刷新|不会|不|避免|切忌|防止|拒绝|未|非|无|并非|而非");

    private static final Pattern EVENTUAL_ONLY_CUE = Pattern.compile(
            "最终一致|不能保证(?:绝对)?零丢失|非强一致|而非强一致|只能将丢失窗口限制");

    private static final Pattern STRONG_OR_ZERO_LOSS_CLAIM = Pattern.compile("(?:强一致|零丢失|绝对不丢)");

    private static final Pattern HYPOTHETICAL_PREFIX = Pattern.compile("(?:若|如果|当)[^，,。；;]{0,12}(?:要求|需要)$");

    private static final Pattern QUANTITY_UNIT_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9./])(\\d+(?:\\.\\d+)?)\\s*(ms|毫秒|s|秒|min|分钟|%|msl)(?![A-Za-z])",
            Pattern.CASE_INSENSITIVE);

    private static final List<Pattern> CONDITION_STRUCTURE_PATTERNS = List.of(
            Pattern.compile("(?:仅在|只在|只有在|只有当|仅当|前提是?|条件是?|除非)"),
            Pattern.compile("(?:当|如果|若|一旦)[^。；;！？!?]{2,48}(?:时|后|则|就|会|需|用|改|仍|才会|无法|只能|不能|优先|可以)"),
            Pattern.compile("(?:否则|未显式|不显式|不传|未命中|失联超过|超过[^，,。；;]{1,14}时|达到[^，,。；;]{1,20}且)"));

    private static final List<Pattern> MECHANISM_STRUCTURE_PATTERNS = List.of(
            Pattern.compile("先[^。；;！？!?]{2,48}(?:再|后再)"),
            Pattern.compile("(?:同一(?:个)?本地|同一库内)[^，,。；;！？!?]{1,24}事务"),
            Pattern.compile("原子(?:执行|扣减|计算|校验|完成)"),
            Pattern.compile("(?:待|确认)[^，,。；;！？!?]{2,24}(?:后再|才)"),
            Pattern.compile("配合[^，,。；;！？!?]{2,24}(?:避免|防止|限制|阻断|校验|只放行|放行|兜底)"),
            Pattern.compile("(?:是为了|是因为|目的是)[^。；;！？!?]{4,48}"),
            Pattern.compile("(?:通过|借助)[^，,。；;！？!?]{3,32}(?:消除|避免|防止|限制|确保|允许|控制|拦截|阻断|压缩|隔离)"),
            Pattern.compile("(?:退化为|一致性哈希|double-check|单飞|异步重试|探活|阻塞该连接)"));

    private static final List<Pattern> BOUNDARY_STRUCTURE_PATTERNS = List.of(
            Pattern.compile("(?:从而|以防止|以避免|以缩小|换取|代价是)"),
            Pattern.compile("(?:但|而)(?:因为|由于|前提|仍|一旦|多个|容易|如果|若|需要[^，,。；;]{2,24}才|强制|只能|不能|无法)"),
            Pattern.compile("虽(?:然)?[^。；;！？!?]{2,28}但"),
            Pattern.compile("(?:而非|而不是|只能[^，,。；;！？!?]{2,24}(?:不能|而非)|严禁|禁止)"));

    private record ClueRule(String kind, Pattern pattern) {}

    private static final List<ClueRule> CLUE_RULES = List.of(
            new ClueRule("PREMISE", Pattern.compile("(?:仅在|只在|只有在|只有当|仅当|当|如果|若|一旦)([^，,。；;！？!?\\r\\n]{3,46}?)(?:时|下|后|才|就会|会|就)")),
            new ClueRule("PREMISE", Pattern.compile("(?:前提是?|条件是?)([^，,。；;！？!?\\r\\n]{3,46})")),
            new ClueRule("PREMISE", Pattern.compile("(?:否则|不然)([^，,。；;！？!?\\r\\n]{3,42})")),
            new ClueRule("MECHANISM", Pattern.compile("(先[^。；;！？!?\\r\\n]{2,48}(?:再|后再)[^，,。；;！？!?\\r\\n]{2,28})")),
            new ClueRule("MECHANISM", Pattern.compile("(?:必须|需要|需|配合|依赖|借助)([^，,。；;！？!?\\r\\n]{4,44})")),
            new ClueRule("MECHANISM", Pattern.compile("((?:允许|约束|限制|确保|消除|回表扫描)[^，,。；;！？!?\\r\\n]{4,40})")),
            new ClueRule("BOUNDARY", Pattern.compile("((?:严禁|绝不能|禁止|不刷新|不能保证|无法再|只能|而非|退化为|仅放行)[^，,。；;！？!?\\r\\n]{2,34})")),
            new ClueRule("BOUNDARY", Pattern.compile("((?:但|而)(?:会|容易|仍|强制|仅|无法|不能)[^，,。；;！？!?\\r\\n]{3,38})")),
            new ClueRule("BOUNDARY", Pattern.compile("(?:而)([^，,。；;！？!?\\r\\n]{1,12}(?:强制|仅在|虽然|必须|需要|只能)[^，,。；;！？!?\\r\\n]{2,28})")));

    /** Course card evidence record used by the pure deterministic evaluator and unit tests. */
    public record CourseCardEvidence(
            String cardId,
            String quote,
            String note,
            String availability,
            String videoTitle,
            String origin) {}

    private record ConditionClue(
            String kind,
            String label,
            String rawClause,
            Set<String> constraintTokens,
            @Nullable String sourceCardId) {}

    private record Quantity(String dimension, double value, String raw) {}

    private record LatestQuestionSnapshot(
            String taskId,
            String reportSourceId,
            long reportSourceRevision,
            long reportOutlineRevision,
            long selectionRevision,
            String materialsJson,
            Map<String, Object> original) {}

    @Nullable
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final PracticeDiffService diffService;

    @Autowired
    public InterviewGapRepracticeService(
            @Nullable JdbcTemplate db,
            ObjectMapper mapper,
            PracticeDiffService diffService) {
        this.db = db;
        this.mapper = mapper == null ? new ObjectMapper() : mapper;
        this.diffService = diffService == null ? new PracticeDiffService() : diffService;
    }

    /** Standalone constructor without JDBC for controller compatibility and pure unit tests. */
    public InterviewGapRepracticeService(PracticeDiffService diffService) {
        this(null, new ObjectMapper(), diffService);
    }

    public InterviewGapRepracticeService() {
        this(null, new ObjectMapper(), new PracticeDiffService());
    }

    /**
     * Route 1: {@code GET /api/v1/media/{mediaId}/review/questions/{questionId}/repractice-context}.
     */
    public Map<String, Object> contextForOwnedMedia(long ownerId, String mediaId, String questionId) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        String cleanMediaId = requireValidMediaId(mediaId);
        String cleanQuestionId = requireValidQuestionId(questionId);
        if (db == null) {
            throw ApiError.serviceUnavailable("SERVICE_UNAVAILABLE");
        }

        List<Map<String, Object>> mediaRows = db.queryForList(
                "SELECT m.id, s.id AS source_id, s.current_revision AS current_source_revision, "
                        + "COALESCE(o.current_revision, 0) AS current_outline_revision "
                        + "FROM pf_media m "
                        + "LEFT JOIN pf_transcript_source s ON s.media_id = m.id AND s.media_version = m.content_version "
                        + "LEFT JOIN pf_review_outline o ON o.source_id = s.id "
                        + "WHERE m.id = ? AND m.owner_id = ? AND m.status = 'ACTIVE'",
                cleanMediaId, ownerId);
        if (mediaRows.size() != 1) {
            throw ApiError.missing();
        }
        Map<String, Object> mediaRow = mediaRows.getFirst();
        String currentSourceId = mediaRow.get("source_id") == null ? null : String.valueOf(mediaRow.get("source_id"));
        long currentSourceRev = asLong(mediaRow.get("current_source_revision"), -1L);
        long currentOutlineRev = asLong(mediaRow.get("current_outline_revision"), 0L);

        LatestQuestionSnapshot snapshot = loadLatestQuestionSnapshot(ownerId, cleanMediaId, cleanQuestionId);
        if (snapshot == null) {
            throw ApiError.missing();
        }

        boolean materialsMatch = checkMaterialsMatch(
                ownerId, cleanMediaId, snapshot.selectionRevision(), snapshot.materialsJson());
        boolean sourceStale = computeSourceStale(
                currentSourceId,
                currentSourceRev,
                currentOutlineRev,
                snapshot.reportSourceId(),
                snapshot.reportSourceRevision(),
                snapshot.reportOutlineRevision(),
                materialsMatch);

        List<Map<String, Object>> courseCards = loadBoundCourseCards(ownerId, cleanMediaId, cleanQuestionId);
        List<Map<String, Object>> revisions = loadPracticeRevisions(ownerId, cleanMediaId, cleanQuestionId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("media_id", cleanMediaId);
        out.put("question_id", cleanQuestionId);
        out.put("task_id", snapshot.taskId());
        out.put("source_revision", snapshot.reportSourceRevision());
        out.put("outline_revision", snapshot.reportOutlineRevision());
        out.put("source_stale", sourceStale);
        out.put("practice_editable", !sourceStale);
        out.put("original", snapshot.original());
        out.put("course_cards", courseCards);
        out.put("practice_revisions", revisions);
        return out;
    }

    /**
     * Route 2: {@code POST /api/v1/media/{mediaId}/review/questions/{questionId}/repractice-check}.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> checkForOwnedMedia(
            long ownerId,
            String mediaId,
            String questionId,
            @Nullable String revisedAnswer,
            @Nullable String originalAnswer,
            @Nullable List<String> gaps,
            @Nullable List<String> cardIds) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        String cleanMediaId = requireValidMediaId(mediaId);
        String cleanQuestionId = requireValidQuestionId(questionId);
        if (revisedAnswer == null || revisedAnswer.isBlank() || revisedAnswer.length() > MAX_REVISED_CHARS) {
            throw ApiError.bad("PRACTICE_INPUT_INVALID");
        }

        if (db != null) {
            Integer owned = db.queryForObject(
                    "SELECT COUNT(*) FROM pf_media WHERE id = ? AND owner_id = ? AND status = 'ACTIVE'",
                    Integer.class, cleanMediaId, ownerId);
            if (owned == null || owned != 1) {
                throw ApiError.missing();
            }
        }

        String resolvedOriginal = originalAnswer;
        List<String> resolvedGaps = gaps;
        if ((resolvedOriginal == null || resolvedGaps == null) && db != null) {
            LatestQuestionSnapshot snapshot = loadLatestQuestionSnapshot(ownerId, cleanMediaId, cleanQuestionId);
            if (snapshot != null) {
                if (resolvedOriginal == null) {
                    resolvedOriginal = String.valueOf(snapshot.original().getOrDefault("answer_text", ""));
                }
                if (resolvedGaps == null && snapshot.original().get("gaps") instanceof List<?> rawGaps) {
                    resolvedGaps = (List<String>) rawGaps;
                }
            }
        }
        if (resolvedOriginal == null) {
            resolvedOriginal = "";
        }
        if (resolvedGaps == null) {
            resolvedGaps = List.of();
        }

        List<CourseCardEvidence> cards = List.of();
        if (db != null) {
            cards = loadAvailableEvidenceCards(ownerId, cleanMediaId, cleanQuestionId, cardIds);
        }

        Map<String, Object> evaluated = evaluateRepractice(
                resolvedOriginal, revisedAnswer.strip(), resolvedGaps, cards);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("media_id", cleanMediaId);
        response.put("question_id", cleanQuestionId);
        response.put("scoring_enabled", false);
        response.put("mode", MODE_DETERMINISTIC_REPRACTICE_CHECK);
        response.put("diff", evaluated.get("diff"));
        response.put("sentence_checks", evaluated.get("sentence_checks"));
        response.put("summary", evaluated.get("summary"));
        return response;
    }

    /**
     * Pure deterministic evaluator seam shared with offline 20-question benchmark tests.
     * Strictly zero LLM, zero DB writes, and {@code scoring_enabled = false}.
     */
    public Map<String, Object> evaluateRepractice(
            @Nullable String originalAnswer,
            @Nullable String revisedAnswer,
            @Nullable List<String> gaps,
            @Nullable List<CourseCardEvidence> courseCards) {
        List<CourseCardEvidence> availableCards = new ArrayList<>();
        if (courseCards != null) {
            for (CourseCardEvidence card : courseCards) {
                if (card == null || !AVAILABILITY_AVAILABLE.equals(card.availability())) {
                    continue;
                }
                String q = card.quote() == null ? "" : card.quote().strip();
                String n = card.note() == null ? "" : card.note().strip();
                if (!q.isEmpty() || !n.isEmpty()) {
                    availableCards.add(card);
                }
            }
        }

        List<String> cleanGaps = new ArrayList<>();
        if (gaps != null) {
            for (String g : gaps) {
                if (g != null && !g.isBlank()) {
                    cleanGaps.add(g.strip());
                }
            }
        }

        PracticeDiffService.PracticeDiffResult diffResult = diffService.compare(originalAnswer, revisedAnswer, cleanGaps);
        List<String> addedSentences = new ArrayList<>();
        for (PracticeDiffService.SentenceDiffItem item : diffResult.sentenceDiffs()) {
            if (PracticeDiffService.CHANGE_ADDED.equals(item.changeType())) {
                addedSentences.add(item.text());
            }
        }

        Map<String, String> cardTexts = new LinkedHashMap<>();
        Map<String, Set<String>> cardTerms = new LinkedHashMap<>();
        Set<String> titleTerms = new LinkedHashSet<>();
        for (CourseCardEvidence card : availableCards) {
            String q = card.quote() == null ? "" : card.quote().strip();
            String n = card.note() == null ? "" : card.note().strip();
            String combined = (q + " " + n).strip();
            cardTexts.put(card.cardId(), combined);
            cardTerms.put(card.cardId(), new LinkedHashSet<>(extractTerms(combined)));
            if (card.videoTitle() != null && !card.videoTitle().isBlank()) {
                titleTerms.addAll(extractTerms(card.videoTitle()));
            }
        }

        Set<String> allGapTerms = new LinkedHashSet<>();
        for (String g : cleanGaps) {
            allGapTerms.addAll(extractTerms(g));
        }

        Map<String, List<ConditionClue>> cardClues = new LinkedHashMap<>();
        List<ConditionClue> allClues = new ArrayList<>();
        for (CourseCardEvidence card : availableCards) {
            List<ConditionClue> clues = extractConditionClues(cardTexts.get(card.cardId()), card.cardId(), titleTerms);
            cardClues.put(card.cardId(), clues);
            allClues.addAll(clues);
        }
        List<ConditionClue> gapClues = new ArrayList<>();
        for (String g : cleanGaps) {
            gapClues.addAll(extractConditionClues(g, null, titleTerms));
        }
        if (allClues.isEmpty()) {
            allClues.addAll(gapClues);
        }

        List<Map<String, Object>> sentenceChecks = new ArrayList<>(addedSentences.size());
        int groundedCount = 0;
        int keywordOnlyCount = 0;
        int ungroundedCount = 0;
        Set<String> coveredClueLabels = new LinkedHashSet<>();

        for (String sentence : addedSentences) {
            List<String> sentTermsList = extractTerms(sentence);
            Set<String> sentTerms = new LinkedHashSet<>(sentTermsList);

            List<String> matchedCardIds = new ArrayList<>();
            LinkedHashSet<String> matchedTermsOrdered = new LinkedHashSet<>();

            for (CourseCardEvidence card : availableCards) {
                Set<String> cTerms = cardTerms.get(card.cardId());
                List<String> overlap = new ArrayList<>();
                boolean hasStrongAscii = false;
                for (String t : sentTermsList) {
                    if (cTerms.contains(t)) {
                        overlap.add(t);
                        if (isAscii(t) && t.length() >= 2) {
                            hasStrongAscii = true;
                        }
                    }
                }
                if (overlap.size() >= 2 || (hasStrongAscii && !overlap.isEmpty())) {
                    matchedCardIds.add(card.cardId());
                    matchedTermsOrdered.addAll(overlap);
                }
            }

            List<String> gapOverlap = new ArrayList<>();
            boolean hasStrongGapAscii = false;
            for (String t : sentTermsList) {
                if (allGapTerms.contains(t)) {
                    gapOverlap.add(t);
                    if (isAscii(t) && t.length() >= 3) {
                        hasStrongGapAscii = true;
                    }
                }
            }
            boolean hasGapHit = gapOverlap.size() >= 2 || hasStrongGapAscii;
            matchedTermsOrdered.addAll(gapOverlap);

            if (matchedCardIds.isEmpty() && !hasGapHit) {
                ungroundedCount++;
                Map<String, Object> check = new LinkedHashMap<>();
                check.put("sentence", sentence);
                check.put("verdict", VERDICT_UNGROUNDED_NEW_CLAIM);
                check.put("supported_by_card_ids", List.of());
                check.put("matched_terms", List.of());
                check.put("missing_conditions", List.of());
                check.put("note", "新增表述未关联到本题可用公开课引文或原题缺口，请核对依据或删去无关扩写。");
                sentenceChecks.add(check);
                continue;
            }

            List<String> refTexts = new ArrayList<>();
            for (String cid : matchedCardIds) {
                refTexts.add(cardTexts.get(cid));
            }
            refTexts.addAll(cleanGaps);

            List<ConditionClue> relevantClues = new ArrayList<>();
            for (String cid : matchedCardIds) {
                relevantClues.addAll(cardClues.getOrDefault(cid, List.of()));
            }
            if (relevantClues.isEmpty()) {
                relevantClues.addAll(gapClues);
            }

            LinkedHashSet<String> missingConditions = new LinkedHashSet<>();
            if (IGNORANCE_DISCLAIMER.matcher(sentence).find()) {
                missingConditions.add("仅表达不熟悉/未接触，未补充具体前提条件与机制");
            }
            if (hasUnconditionalOverclaim(sentence)) {
                missingConditions.add("包含绝对化/无条件表述，忽略了课程引文中的前提限制或边界条件");
            }
            missingConditions.addAll(findBoundaryContradictions(sentence, refTexts));

            boolean hasStructure = hasSubstantiveStructure(sentence);
            List<ConditionClue> coveredNow = new ArrayList<>();
            List<ConditionClue> uncoveredNow = new ArrayList<>();
            for (ConditionClue clue : relevantClues) {
                if (clueCoveredBySentence(clue, sentence, sentTerms)) {
                    coveredNow.add(clue);
                } else {
                    uncoveredNow.add(clue);
                }
            }

            if (!hasStructure) {
                missingConditions.add("仅提及概念关键词，缺少明确的触发前提、执行顺序或边界条件说明");
            }
            if (!relevantClues.isEmpty() && coveredNow.isEmpty()) {
                for (int i = 0; i < Math.min(3, uncoveredNow.size()); i++) {
                    missingConditions.add(uncoveredNow.get(i).label());
                }
            }

            List<String> cappedTerms = matchedTermsOrdered.stream().limit(16).toList();
            if (!missingConditions.isEmpty()) {
                keywordOnlyCount++;
                boolean hasClueLabel = uncoveredNow.stream().anyMatch(c -> missingConditions.contains(c.label()));
                if (!hasClueLabel) {
                    for (int i = 0; i < Math.min(2, uncoveredNow.size()); i++) {
                        missingConditions.add(uncoveredNow.get(i).label());
                    }
                }
                Map<String, Object> check = new LinkedHashMap<>();
                check.put("sentence", sentence);
                check.put("verdict", VERDICT_KEYWORD_ONLY_UNSUPPORTED);
                check.put("supported_by_card_ids", List.copyOf(matchedCardIds));
                check.put("matched_terms", cappedTerms);
                check.put("missing_conditions", missingConditions.stream().limit(5).toList());
                check.put("note", "命中课程概念词，但缺少关键前提条件、边界或存在无条件夸大/冲突，请按缺失条件补齐。");
                sentenceChecks.add(check);
            } else {
                groundedCount++;
                for (ConditionClue clue : coveredNow) {
                    coveredClueLabels.add(clue.label());
                }
                Map<String, Object> check = new LinkedHashMap<>();
                check.put("sentence", sentence);
                check.put("verdict", VERDICT_CONDITION_GROUNDED);
                check.put("supported_by_card_ids", List.copyOf(matchedCardIds));
                check.put("matched_terms", cappedTerms);
                check.put("missing_conditions", List.of());
                check.put("note", "已结合课程引文与缺口补齐关键前提条件与机制边界。");
                sentenceChecks.add(check);
            }
        }

        List<String> remainingConditions = new ArrayList<>();
        for (ConditionClue clue : allClues) {
            if (!coveredClueLabels.contains(clue.label()) && !remainingConditions.contains(clue.label())) {
                remainingConditions.add(clue.label());
                if (remainingConditions.size() >= 8) {
                    break;
                }
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total_added_sentences", addedSentences.size());
        summary.put("condition_grounded_count", groundedCount);
        summary.put("keyword_only_count", keywordOnlyCount);
        summary.put("ungrounded_count", ungroundedCount);
        summary.put("remaining_conditions", List.copyOf(remainingConditions));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scoring_enabled", false);
        out.put("mode", MODE_DETERMINISTIC_REPRACTICE_CHECK);
        out.put("diff", formatDiffResult(diffResult));
        out.put("sentence_checks", List.copyOf(sentenceChecks));
        out.put("summary", summary);
        return out;
    }

    /**
     * Extracts the spoken original question facts strictly from {@code answer_refs} for answers.
     * Never substitutes {@code question_refs}, {@code advice}, or {@code revised_answer} as the
     * candidate's original spoken answer: when {@code answer_refs} is absent or empty,
     * {@code answer_text} is strictly {@code ""}.
     */
    public static Map<String, Object> extractOriginalQuestion(JsonNode questionNode) {
        StringBuilder qText = new StringBuilder();
        JsonNode qRefs = questionNode.path("question_refs");
        if (qRefs.isArray()) {
            for (JsonNode ref : qRefs) {
                String t = ref.path("text").asText("").strip();
                if (!t.isEmpty()) {
                    if (!qText.isEmpty()) {
                        qText.append(' ');
                    }
                    qText.append(t);
                }
            }
        }

        StringBuilder aText = new StringBuilder();
        List<Map<String, Object>> answerRefs = new ArrayList<>();
        JsonNode aRefs = questionNode.path("answer_refs");
        if (aRefs.isArray()) {
            for (JsonNode ref : aRefs) {
                String t = ref.path("text").asText("").strip();
                Map<String, Object> refItem = new LinkedHashMap<>();
                refItem.put("segment_id", ref.path("segment_id").asText(""));
                refItem.put("start_ms", ref.path("start_ms").asLong(0L));
                refItem.put("end_ms", ref.path("end_ms").asLong(0L));
                refItem.put("text", t);
                refItem.put("role", ref.path("role").asText(""));
                answerRefs.add(refItem);
                if (!t.isEmpty()) {
                    if (!aText.isEmpty()) {
                        aText.append(' ');
                    }
                    aText.append(t);
                }
            }
        }

        List<String> gaps = new ArrayList<>();
        JsonNode gapNodes = questionNode.path("gaps");
        if (gapNodes.isArray()) {
            for (JsonNode g : gapNodes) {
                String text = g.asText("").strip();
                if (!text.isEmpty()) {
                    gaps.add(text);
                }
            }
        }

        Map<String, Object> original = new LinkedHashMap<>();
        original.put("question_text", qText.toString());
        original.put("status", questionNode.path("status").asText("uncertain"));
        original.put("answer_text", aText.toString());
        original.put("answer_refs", List.copyOf(answerRefs));
        original.put("gaps", List.copyOf(gaps));
        return original;
    }

    /**
     * Computes {@code source_stale} purely from transcript/speaker/outline/material state.
     * Saving a private practice draft never marks {@code source_stale = true}.
     */
    public static boolean computeSourceStale(
            @Nullable String currentSourceId,
            long currentSourceRevision,
            long currentOutlineRevision,
            @Nullable String reportSourceId,
            long reportSourceRevision,
            long reportOutlineRevision,
            boolean materialsMatch) {
        if (currentSourceId == null || reportSourceId == null || !currentSourceId.equals(reportSourceId)) {
            return true;
        }
        return reportSourceRevision != currentSourceRevision
                || reportOutlineRevision != currentOutlineRevision
                || !materialsMatch;
    }

    @Nullable
    private LatestQuestionSnapshot loadLatestQuestionSnapshot(long ownerId, String mediaId, String questionId) {
        if (db == null) {
            return null;
        }
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT j.id AS task_id, rr.report_json, j.result_json, rr.source_id, rr.source_revision, "
                        + "rr.outline_revision, COALESCE(i.selection_revision, 0) AS selection_revision, "
                        + "COALESCE(i.materials_json, '[]') AS materials_json "
                        + "FROM pf_review_result rr "
                        + "JOIN pf_job j ON j.id = rr.job_id "
                        + "LEFT JOIN pf_review_input i ON i.job_id = j.id "
                        + "WHERE j.media_id = ? AND j.owner_id = ? AND j.operation = 'REVIEW' AND j.status = 'SUCCEEDED' "
                        + "ORDER BY rr.created_at DESC, j.created_at DESC LIMIT 1",
                mediaId, ownerId);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> row = rows.getFirst();
        String rawJson = row.get("report_json") instanceof String s && !s.isBlank()
                ? s
                : row.get("result_json") instanceof String s2 ? s2 : null;
        if (rawJson == null || rawJson.isBlank()) {
            return null;
        }
        try {
            JsonNode root = mapper.readTree(rawJson);
            JsonNode questions = root.path("questions");
            if (!questions.isArray()) {
                return null;
            }
            for (JsonNode q : questions) {
                if (questionId.equals(q.path("id").asText(""))) {
                    return new LatestQuestionSnapshot(
                            String.valueOf(row.get("task_id")),
                            row.get("source_id") == null ? null : String.valueOf(row.get("source_id")),
                            asLong(row.get("source_revision"), 0L),
                            asLong(row.get("outline_revision"), 0L),
                            asLong(row.get("selection_revision"), 0L),
                            String.valueOf(row.get("materials_json")),
                            extractOriginalQuestion(q));
                }
            }
        } catch (Exception ex) {
            throw new IllegalStateException("stored review report unreadable", ex);
        }
        return null;
    }

    private boolean checkMaterialsMatch(
            long ownerId, String mediaId, long snapshotSelectionRev, String snapshotMaterialsJson) {
        if (db == null) {
            return true;
        }
        List<Map<String, Object>> selRows = db.queryForList(
                "SELECT revision, materials_json FROM pf_review_selection WHERE media_id = ? AND owner_id = ?",
                mediaId, ownerId);
        long currentRev = selRows.isEmpty() ? 0L : asLong(selRows.getFirst().get("revision"), 0L);
        String currentJson = selRows.isEmpty() ? "[]" : String.valueOf(selRows.getFirst().get("materials_json"));
        if (currentRev != snapshotSelectionRev) {
            return false;
        }
        try {
            List<Map<String, Object>> snapItems = parseMaterialSelection(snapshotMaterialsJson);
            List<Map<String, Object>> curItems = parseMaterialSelection(currentJson);
            if (!snapItems.equals(curItems)) {
                return false;
            }
            for (Map<String, Object> item : snapItems) {
                List<Map<String, Object>> matRows = db.queryForList(
                        "SELECT r.extracted_sha256 FROM pf_material m "
                                + "JOIN pf_material_revision r ON r.material_id = m.id AND r.revision = m.current_revision "
                                + "WHERE m.id = ? AND m.owner_id = ? AND m.status = 'ACTIVE' AND m.current_revision = ?",
                        item.get("material_id"), ownerId, item.get("revision"));
                if (matRows.size() != 1 || !item.get("sha256").equals(matRows.getFirst().get("extracted_sha256"))) {
                    return false;
                }
            }
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    private List<Map<String, Object>> parseMaterialSelection(String rawJson) throws Exception {
        if (rawJson == null || rawJson.isBlank()) {
            return List.of();
        }
        JsonNode array = mapper.readTree(rawJson);
        if (!array.isArray()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode item : array) {
            out.add(Map.of(
                    "material_id", item.path("material_id").asText(""),
                    "revision", item.path("revision").asLong(0L),
                    "sha256", item.path("sha256").asText("")));
        }
        return out;
    }

    private List<Map<String, Object>> loadBoundCourseCards(long ownerId, String mediaId, String questionId) {
        if (db == null) {
            return List.of();
        }
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT c.id, c.video_id, c.source_version, c.segment_id, c.start_ms, c.end_ms, "
                        + "c.question, c.note, c.source_kind, c.interview_gap_text, "
                        + "v.title AS video_title, v.status AS video_status, v.source_version AS current_video_version, "
                        + "s.id AS live_segment_id, s.text_content AS segment_text, s.source_type AS segment_source_type, "
                        + "s.origin AS segment_origin, s.start_ms AS seg_start_ms, s.end_ms AS seg_end_ms "
                        + "FROM pf_learning_card c "
                        + "LEFT JOIN pf_public_video v ON v.id = c.video_id "
                        + "LEFT JOIN pf_video_segment s ON s.id = c.segment_id AND s.video_id = c.video_id "
                        + "AND s.source_version = c.source_version "
                        + "WHERE c.owner_id = ? AND c.interview_media_id = ? AND c.interview_question_id = ? "
                        + "ORDER BY c.updated_at DESC, c.id DESC LIMIT 50",
                ownerId, mediaId, questionId);
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            out.add(toCourseCardView(row));
        }
        return out;
    }

    private List<CourseCardEvidence> loadAvailableEvidenceCards(
            long ownerId, String mediaId, String questionId, @Nullable List<String> cardIds) {
        if (db == null) {
            return List.of();
        }
        List<Map<String, Object>> rows;
        if (cardIds != null && !cardIds.isEmpty()) {
            List<String> cleanIds = new ArrayList<>();
            for (String rawId : cardIds) {
                if (rawId == null || rawId.isBlank()) {
                    continue;
                }
                String trimmed = rawId.trim();
                if (trimmed.length() > 64) {
                    throw ApiError.bad("PRACTICE_INPUT_INVALID");
                }
                if (!cleanIds.contains(trimmed)) {
                    cleanIds.add(trimmed);
                }
                if (cleanIds.size() >= MAX_CARD_IDS) {
                    break;
                }
            }
            if (cleanIds.isEmpty()) {
                return List.of();
            }
            String inPlaceholders = String.join(",", Collections.nCopies(cleanIds.size(), "?"));
            Object[] params = new Object[cleanIds.size() + 1];
            params[0] = ownerId;
            for (int i = 0; i < cleanIds.size(); i++) {
                params[i + 1] = cleanIds.get(i);
            }
            rows = db.queryForList(
                    "SELECT c.id, c.video_id, c.source_version, c.segment_id, c.start_ms, c.end_ms, "
                            + "c.question, c.note, c.source_kind, c.interview_gap_text, "
                            + "v.title AS video_title, v.status AS video_status, v.source_version AS current_video_version, "
                            + "s.id AS live_segment_id, s.text_content AS segment_text, s.source_type AS segment_source_type, "
                            + "s.origin AS segment_origin, s.start_ms AS seg_start_ms, s.end_ms AS seg_end_ms "
                            + "FROM pf_learning_card c "
                            + "LEFT JOIN pf_public_video v ON v.id = c.video_id "
                            + "LEFT JOIN pf_video_segment s ON s.id = c.segment_id AND s.video_id = c.video_id "
                            + "AND s.source_version = c.source_version "
                            + "WHERE c.owner_id = ? AND c.id IN (" + inPlaceholders + ") "
                            + "ORDER BY c.updated_at DESC, c.id DESC",
                    params);
        } else {
            rows = db.queryForList(
                    "SELECT c.id, c.video_id, c.source_version, c.segment_id, c.start_ms, c.end_ms, "
                            + "c.question, c.note, c.source_kind, c.interview_gap_text, "
                            + "v.title AS video_title, v.status AS video_status, v.source_version AS current_video_version, "
                            + "s.id AS live_segment_id, s.text_content AS segment_text, s.source_type AS segment_source_type, "
                            + "s.origin AS segment_origin, s.start_ms AS seg_start_ms, s.end_ms AS seg_end_ms "
                            + "FROM pf_learning_card c "
                            + "LEFT JOIN pf_public_video v ON v.id = c.video_id "
                            + "LEFT JOIN pf_video_segment s ON s.id = c.segment_id AND s.video_id = c.video_id "
                            + "AND s.source_version = c.source_version "
                            + "WHERE c.owner_id = ? AND c.interview_media_id = ? AND c.interview_question_id = ? "
                            + "ORDER BY c.updated_at DESC, c.id DESC LIMIT 50",
                    ownerId, mediaId, questionId);
        }

        List<CourseCardEvidence> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (!isCardSourceAvailable(row)) {
                continue;
            }
            out.add(new CourseCardEvidence(
                    String.valueOf(row.get("id")),
                    row.get("segment_text") == null ? "" : String.valueOf(row.get("segment_text")),
                    row.get("note") == null ? "" : String.valueOf(row.get("note")),
                    AVAILABILITY_AVAILABLE,
                    row.get("video_title") == null ? "" : String.valueOf(row.get("video_title")),
                    row.get("segment_origin") == null ? "" : String.valueOf(row.get("segment_origin"))));
        }
        return out;
    }

    private static Map<String, Object> toCourseCardView(Map<String, Object> row) {
        boolean available = isCardSourceAvailable(row);
        String videoId = String.valueOf(row.get("video_id"));
        long sourceVersion = asLong(row.get("source_version"), 0L);

        Map<String, Object> view = new LinkedHashMap<>();
        view.put("card_id", row.get("id"));
        view.put("video_id", videoId);
        view.put("source_version", sourceVersion);
        view.put("segment_id", asLong(row.get("segment_id"), 0L));
        view.put("start_ms", asLong(row.get("start_ms"), 0L));
        view.put("end_ms", asLong(row.get("end_ms"), 0L));
        view.put("question", row.get("question"));
        view.put("note", row.get("note"));
        view.put("source_kind", row.get("source_kind"));
        view.put("interview_gap_text", row.get("interview_gap_text"));
        view.put("availability", available ? AVAILABILITY_AVAILABLE : AVAILABILITY_SOURCE_STALE);
        if (available) {
            view.put("video_title", row.get("video_title"));
            view.put("quote", row.get("segment_text"));
            view.put("origin", row.get("segment_origin"));
            view.put("source_type", row.get("segment_source_type"));
            view.put("play_url", "/api/v1/videos/" + videoId + "/play?sourceVersion=" + sourceVersion);
        }
        return view;
    }

    private static boolean isCardSourceAvailable(Map<String, Object> row) {
        if (!"PUBLISHED".equals(row.get("video_status"))) {
            return false;
        }
        long cardVer = asLong(row.get("source_version"), -1L);
        long liveVer = asLong(row.get("current_video_version"), -2L);
        if (cardVer <= 0 || cardVer != liveVer) {
            return false;
        }
        if (row.get("live_segment_id") == null) {
            return false;
        }
        String sourceType = row.get("segment_source_type") == null
                ? ""
                : String.valueOf(row.get("segment_source_type")).toUpperCase(Locale.ROOT);
        if (!CITABLE_SOURCE_TYPES.contains(sourceType)) {
            return false;
        }
        String origin = row.get("segment_origin") == null
                ? ""
                : String.valueOf(row.get("segment_origin")).toUpperCase(Locale.ROOT);
        if (FORBIDDEN_ORIGINS.contains(origin)) {
            return false;
        }
        long cardStart = asLong(row.get("start_ms"), -1L);
        long cardEnd = asLong(row.get("end_ms"), -1L);
        long segStart = asLong(row.get("seg_start_ms"), -2L);
        long segEnd = asLong(row.get("seg_end_ms"), -2L);
        return cardStart == segStart && cardEnd == segEnd;
    }

    private List<Map<String, Object>> loadPracticeRevisions(long ownerId, String mediaId, String questionId) {
        if (db == null) {
            return List.of();
        }
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT r.revision, r.text_content, r.created_at "
                        + "FROM pf_practice_answer_revision r "
                        + "JOIN pf_practice_answer p ON p.media_id = r.media_id AND p.question_id = r.question_id "
                        + "WHERE r.media_id = ? AND r.question_id = ? AND p.owner_id = ? "
                        + "ORDER BY r.revision DESC LIMIT ?",
                mediaId, questionId, ownerId, MAX_REVISIONS);
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("revision", asLong(row.get("revision"), 0L));
            item.put("text", row.get("text_content") == null ? "" : String.valueOf(row.get("text_content")));
            item.put("created_at", UtcTimestamps.format(row.get("created_at")));
            out.add(item);
        }
        return out;
    }

    private static Map<String, Object> formatDiffResult(PracticeDiffService.PracticeDiffResult result) {
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("mode", result.mode());
        diff.put("scoring_enabled", false);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("added_sentence_count", result.addedSentenceCount());
        summary.put("removed_sentence_count", result.removedSentenceCount());
        summary.put("unchanged_sentence_count", result.unchangedSentenceCount());
        summary.put("addressed_gap_count", result.addressedGapCount());
        summary.put("remaining_gap_count", result.remainingGapCount());
        diff.put("summary", summary);

        List<Map<String, Object>> sentenceDiffs = new ArrayList<>(result.sentenceDiffs().size());
        for (PracticeDiffService.SentenceDiffItem d : result.sentenceDiffs()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("change_type", d.changeType());
            item.put("text", d.text());
            item.put("original_index", d.originalIndex());
            item.put("revised_index", d.revisedIndex());
            sentenceDiffs.add(item);
        }
        diff.put("sentence_diffs", sentenceDiffs);

        List<Map<String, Object>> gapCoverage = new ArrayList<>(result.gapCoverage().size());
        for (PracticeDiffService.GapCoverageItem g : result.gapCoverage()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("gap", g.gap());
            item.put("status", g.status());
            item.put("addressed_in_original", g.addressedInOriginal());
            item.put("addressed_in_revised", g.addressedInRevised());
            item.put("matched_keywords", g.matchedKeywords());
            item.put("missing_keywords", g.missingKeywords());
            gapCoverage.add(item);
        }
        diff.put("gap_coverage", gapCoverage);

        PracticeDiffService.LengthComparison lc = result.lengthComparison();
        Map<String, Object> lengthView = new LinkedHashMap<>();
        lengthView.put("original_char_count", lc.originalCharCount());
        lengthView.put("revised_char_count", lc.revisedCharCount());
        lengthView.put("char_delta", lc.charDelta());
        lengthView.put("original_estimated_speak_seconds", lc.originalEstimatedSpeakSeconds());
        lengthView.put("revised_estimated_speak_seconds", lc.revisedEstimatedSpeakSeconds());
        lengthView.put("speak_seconds_delta", lc.speakSecondsDelta());
        lengthView.put("chars_per_minute_basis", lc.charsPerMinuteBasis());
        diff.put("length_comparison", lengthView);
        return diff;
    }

    private static List<String> splitSentences(@Nullable String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String[] parts = SENTENCE_SPLIT.split(text.strip());
        List<String> out = new ArrayList<>(parts.length);
        for (String part : parts) {
            String trimmed = part.strip();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static String normalizeText(@Nullable String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).strip();
    }

    private static List<String> extractTerms(@Nullable String text) {
        String norm = normalizeText(text);
        if (norm.isEmpty()) {
            return List.of();
        }
        for (String filler : GAP_FILLER_PHRASES) {
            norm = norm.replace(filler, " ");
        }
        LinkedHashSet<String> terms = new LinkedHashSet<>();

        Matcher ascii = ASCII_TERM.matcher(norm);
        while (ascii.find()) {
            String tok = trimEdgePunct(ascii.group());
            if (tok.length() < 2 || STOP_ASCII.contains(tok) || isAllDigits(tok)) {
                continue;
            }
            terms.add(tok);
        }

        Matcher cjk = CJK_RUN.matcher(norm);
        while (cjk.find()) {
            String run = cjk.group();
            if (run.length() == 2) {
                if (!STOP_CJK.contains(run)) {
                    terms.add(run);
                }
            } else if (run.length() >= 3) {
                for (int i = 0; i + 1 < run.length(); i++) {
                    String bg = run.substring(i, i + 2);
                    if (!STOP_CJK.contains(bg)) {
                        terms.add(bg);
                    }
                }
            }
        }
        return List.copyOf(terms);
    }

    private static Set<String> extractAsciiTokens(@Nullable String text) {
        Set<String> out = new LinkedHashSet<>();
        for (String tok : extractTerms(text)) {
            if (isAscii(tok) && tok.length() >= 2) {
                out.add(tok);
            }
        }
        return out;
    }

    private static List<Quantity> extractQuantities(@Nullable String text) {
        String norm = normalizeText(text);
        if (norm.isEmpty()) {
            return List.of();
        }
        List<Quantity> out = new ArrayList<>();
        Matcher m = QUANTITY_UNIT_PATTERN.matcher(norm);
        while (m.find()) {
            double val = Double.parseDouble(m.group(1));
            String unit = m.group(2).toLowerCase(Locale.ROOT);
            switch (unit) {
                case "ms", "毫秒" -> out.add(new Quantity("TIME_MS", val, m.group(0)));
                case "s", "秒" -> out.add(new Quantity("TIME_MS", val * 1000.0, m.group(0)));
                case "min", "分钟" -> out.add(new Quantity("TIME_MS", val * 60_000.0, m.group(0)));
                case "%" -> out.add(new Quantity("PERCENT", val, m.group(0)));
                case "msl" -> out.add(new Quantity("MSL", val, m.group(0)));
                default -> {
                    // No additional unit conversions required.
                }
            }
        }
        return out;
    }

    private static List<ConditionClue> extractConditionClues(
            String text, @Nullable String sourceCardId, Set<String> topicTerms) {
        List<ConditionClue> clues = new ArrayList<>();
        Set<String> seenLabels = new LinkedHashSet<>();
        for (String sentence : splitSentences(text)) {
            for (ClueRule rule : CLUE_RULES) {
                Matcher match = rule.pattern().matcher(sentence);
                while (match.find()) {
                    String clause = stripClauseEdges(match.group(1));
                    if (clause.length() < 3) {
                        continue;
                    }
                    List<String> rawTokens = extractTerms(clause);
                    Set<String> constraintTokens = new LinkedHashSet<>();
                    for (String tok : rawTokens) {
                        if (!topicTerms.contains(tok)) {
                            constraintTokens.add(tok);
                        }
                    }
                    if (constraintTokens.isEmpty()) {
                        constraintTokens.addAll(rawTokens);
                    }
                    if (constraintTokens.isEmpty()) {
                        continue;
                    }
                    String prefix = switch (rule.kind()) {
                        case "PREMISE" -> "前提：";
                        case "MECHANISM" -> "机制：";
                        default -> "边界：";
                    };
                    String label = prefix + clause;
                    if (seenLabels.add(label)) {
                        clues.add(new ConditionClue(
                                rule.kind(), label, clause, Set.copyOf(constraintTokens), sourceCardId));
                    }
                }
            }
        }
        return clues;
    }

    private static boolean hasUnconditionalOverclaim(String sentence) {
        for (Pattern pattern : UNCONDITIONAL_PATTERNS) {
            Matcher m = pattern.matcher(sentence);
            while (m.find()) {
                int prefixStart = Math.max(0, m.start() - 10);
                String prefix = sentence.substring(prefixStart, m.start());
                if (LEADING_NEGATION_GUARD.matcher(prefix).find()) {
                    continue;
                }
                return true;
            }
        }
        return false;
    }

    private static List<String> findBoundaryContradictions(String sentence, List<String> referenceTexts) {
        List<String> contradictions = new ArrayList<>();
        String combinedRef = String.join("\n", referenceTexts);

        if (EVENTUAL_ONLY_CUE.matcher(combinedRef).find()) {
            for (String rawClause : CLAUSE_SPLIT.split(sentence)) {
                String clause = rawClause.strip();
                if (clause.isEmpty()) {
                    continue;
                }
                Matcher claim = STRONG_OR_ZERO_LOSS_CLAIM.matcher(clause);
                if (!claim.find()) {
                    continue;
                }
                String before = clause.substring(0, claim.start());
                if (CLAUSE_NEGATION_OR_AVOID.matcher(clause).find() || HYPOTHETICAL_PREFIX.matcher(before).find()) {
                    continue;
                }
                contradictions.add("与课程引文的最终一致/非绝对零丢失边界冲突，不可声称无条件强一致或零丢失");
                break;
            }
        }

        Set<String> seenForbidden = new LinkedHashSet<>();
        Set<String> sentAscii = extractAsciiTokens(sentence);
        List<String> allRefSentences = new ArrayList<>();
        Set<String> allRefAscii = new LinkedHashSet<>();
        for (String ref : referenceTexts) {
            for (String s : splitSentences(ref)) {
                allRefSentences.add(s);
                allRefAscii.addAll(extractAsciiTokens(s));
            }
        }

        for (String refSent : allRefSentences) {
            Set<String> refAscii = extractAsciiTokens(refSent);
            Set<String> contrastAscii = new LinkedHashSet<>(allRefAscii);
            contrastAscii.removeAll(refAscii);

            Matcher m = FORBIDDEN_CLAUSE_PATTERN.matcher(refSent);
            while (m.find()) {
                String actionVerb = m.group(1).strip();
                String target = stripClauseEdges(m.group(2));
                List<String> targetTokens = new ArrayList<>();
                List<String> asciiTargets = new ArrayList<>();
                for (String tok : extractTerms(target)) {
                    if (tok.length() >= 2) {
                        targetTokens.add(tok);
                        if (isAscii(tok) && tok.length() >= 3) {
                            asciiTargets.add(tok);
                        }
                    }
                }
                if (targetTokens.isEmpty()) {
                    continue;
                }

                if (asciiTargets.isEmpty()
                        && !refAscii.isEmpty()
                        && !contrastAscii.isEmpty()
                        && Collections.disjoint(sentAscii, refAscii)
                        && !Collections.disjoint(sentAscii, contrastAscii)) {
                    continue;
                }

                boolean hasPositiveHit = false;
                boolean hasExplicitProhibition = false;
                for (String rawClause : CLAUSE_SPLIT.split(sentence)) {
                    String clause = rawClause.strip();
                    if (clause.isEmpty()) {
                        continue;
                    }
                    Set<String> clauseTerms = new LinkedHashSet<>(extractTerms(clause));
                    boolean hit = false;
                    if (!asciiTargets.isEmpty()) {
                        for (String at : asciiTargets) {
                            if (clauseTerms.contains(at)) {
                                hit = true;
                                break;
                            }
                        }
                    } else if (targetTokens.size() >= 2) {
                        int overlap = 0;
                        for (String tt : targetTokens) {
                            if (clauseTerms.contains(tt)) {
                                overlap++;
                            }
                        }
                        if (overlap >= 2) {
                            hit = true;
                        }
                    }
                    if (!hit) {
                        continue;
                    }
                    if (CLAUSE_NEGATION_OR_AVOID.matcher(clause).find()) {
                        hasExplicitProhibition = true;
                    } else {
                        hasPositiveHit = true;
                    }
                }
                if (hasPositiveHit && !hasExplicitProhibition) {
                    String msg = "违反课程引文边界限制（" + actionVerb + target + "）";
                    if (seenForbidden.add(msg)) {
                        contradictions.add(msg);
                    }
                }
            }
        }

        List<Quantity> refQuants = extractQuantities(combinedRef);
        List<Quantity> sentQuants = extractQuantities(sentence);
        if (!refQuants.isEmpty() && !sentQuants.isEmpty()) {
            for (Quantity sq : sentQuants) {
                List<Double> sameDim = new ArrayList<>();
                for (Quantity rq : refQuants) {
                    if (rq.dimension().equals(sq.dimension())) {
                        sameDim.add(rq.value());
                    }
                }
                if (!sameDim.isEmpty()) {
                    boolean matched = false;
                    for (double rv : sameDim) {
                        if (approxEqual(rv, sq.value())) {
                            matched = true;
                            break;
                        }
                    }
                    if (!matched) {
                        contradictions.add("关键数值阈值（" + sq.raw() + "）与课程引文不一致");
                        break;
                    }
                }
            }
        }
        return contradictions;
    }

    private static boolean hasSubstantiveStructure(String sentence) {
        for (Pattern p : CONDITION_STRUCTURE_PATTERNS) {
            if (p.matcher(sentence).find()) {
                return true;
            }
        }
        for (Pattern p : MECHANISM_STRUCTURE_PATTERNS) {
            if (p.matcher(sentence).find()) {
                return true;
            }
        }
        for (Pattern p : BOUNDARY_STRUCTURE_PATTERNS) {
            if (p.matcher(sentence).find()) {
                return true;
            }
        }
        return false;
    }

    private static boolean clueCoveredBySentence(ConditionClue clue, String sentence, Set<String> sentenceTerms) {
        if (clue.constraintTokens().isEmpty()) {
            return false;
        }
        List<String> hits = new ArrayList<>();
        for (String tok : clue.constraintTokens()) {
            if (sentenceTerms.contains(tok)) {
                hits.add(tok);
            }
        }
        if (hits.isEmpty()) {
            return false;
        }
        if (hits.size() >= 2) {
            return true;
        }
        if (clue.constraintTokens().size() <= 2) {
            return true;
        }
        for (String tok : hits) {
            if (isAscii(tok) && tok.length() >= 5) {
                return true;
            }
        }
        List<Quantity> clueQuants = extractQuantities(clue.rawClause());
        List<Quantity> sentQuants = extractQuantities(sentence);
        for (Quantity cq : clueQuants) {
            for (Quantity sq : sentQuants) {
                if (sq.dimension().equals(cq.dimension()) && approxEqual(cq.value(), sq.value())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String requireValidMediaId(@Nullable String mediaId) {
        if (mediaId == null || mediaId.isBlank() || mediaId.trim().length() > 64) {
            throw ApiError.missing();
        }
        return mediaId.trim();
    }

    private static String requireValidQuestionId(@Nullable String questionId) {
        if (questionId == null || !QUESTION_ID_PATTERN.matcher(questionId.trim()).matches()) {
            throw ApiError.bad("PRACTICE_INPUT_INVALID");
        }
        return questionId.trim();
    }

    private static long asLong(@Nullable Object value, long fallback) {
        return value instanceof Number num ? num.longValue() : fallback;
    }

    private static boolean approxEqual(double expected, double actual) {
        return Math.abs(expected - actual) <= Math.max(0.01, Math.abs(expected) * 0.05);
    }

    private static boolean isAscii(String token) {
        for (int i = 0; i < token.length(); i++) {
            if (token.charAt(i) >= 128) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAllDigits(String token) {
        if (token.isEmpty()) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            char ch = token.charAt(i);
            if (!Character.isDigit(ch) && ch != '.') {
                return false;
            }
        }
        return true;
    }

    private static String trimEdgePunct(String token) {
        int start = 0;
        int end = token.length();
        while (start < end && isEdgePunct(token.charAt(start))) {
            start++;
        }
        while (end > start && isEdgePunct(token.charAt(end - 1))) {
            end--;
        }
        return token.substring(start, end);
    }

    private static boolean isEdgePunct(char ch) {
        return ch == '.' || ch == '-' || ch == '/';
    }

    private static String stripClauseEdges(String raw) {
        String s = raw.strip();
        int start = 0;
        int end = s.length();
        while (start < end && isClauseEdge(s.charAt(start))) {
            start++;
        }
        while (end > start && isClauseEdge(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(start, end).strip();
    }

    private static boolean isClauseEdge(char ch) {
        return ch == ' ' || ch == '，' || ch == ',' || ch == '；' || ch == ';'
                || ch == '：' || ch == ':' || ch == '(' || ch == ')' || ch == '（' || ch == '）';
    }
}
