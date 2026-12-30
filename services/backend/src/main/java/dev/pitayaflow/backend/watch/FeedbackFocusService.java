package dev.pitayaflow.backend.watch;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.VideoSegmentOrigin;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Creator-only question-focused audience feedback recall service.
 *
 * <p>Reserves an independent 25% sub-budget from the direct-read feedback budget so low-like,
 * high-relevance technical viewer comments and danmu are not crowded out by high-like chatter.
 * Enforces root-thread integrity, zero duplication across output sections, authoritative-only
 * video segment linking ({@link VideoSegmentOrigin#canQuote}), explicit unanchored comment
 * separation, and read-only attachment of comment-watch approval metadata.
 */
@Service
public final class FeedbackFocusService {
    public static final String AUDIENCE_DISCLAIMER = "观众评论与弹幕仅代表观众观点，不构成课程事实证据。";
    public static final int MAX_FOCUS_QUERY_LENGTH = 200;
    public static final int DEFAULT_MAX_ITEMS = 12;
    public static final int MAX_ITEMS_LIMIT = 50;
    public static final int MAX_REPLIES_PER_THREAD = 3;
    public static final int MAX_SEGMENT_LINKS = 3;
    public static final long TIMELINE_WINDOW_MS = 20_000L;
    public static final String MATCH_TIMELINE_ALIGNED = "TIMELINE_ALIGNED";
    public static final String MATCH_KEYWORD_CANDIDATE = "KEYWORD_CANDIDATE_CONFIRM_REQUIRED";
    public static final String ANCHOR_COMMENT_TIMECODE = "COMMENT_TIMECODE";
    public static final String ANCHOR_DANMU_PLAYBACK = "DANMU_PLAYBACK_MS";
    public static final String ANCHOR_NONE = "NONE";

    private static final int MAX_ID_LENGTH = 36;
    private static final Pattern SAFE_ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]{1,36}");
    private static final Pattern TIMECODE_PATTERN = Pattern.compile(
            "(?<![0-9:：.])\\[?(?:(\\d{1,2})[:：](\\d{2})[:：](\\d{2})|(\\d{1,3})[:：](\\d{2}))\\]?(?![0-9:：.])");
    private static final Pattern ASCII_TOKEN_PATTERN = Pattern.compile(
            "[a-z][a-z0-9]*(?:\\+\\+|\\+|#)|[a-z0-9][a-z0-9_./-]{1,31}");
    private static final Pattern ZH_RUN_PATTERN = Pattern.compile("[\\u4e00-\\u9fff]{2,}");
    private static final Pattern ZH_SPLIT_PATTERN = Pattern.compile(
            "为什么|为何|怎么回事|怎么办|怎么|如何|怎样|什么|请问|请教|一下吗|一下吧|一下|关于|有关"
                    + "|哪些|哪个|哪里|以及|或者|还是|但是|不过|因为|所以|如果|可以|能否|是否|有没有|是不是"
                    + "|出现|导致|引起|造成|区别|对比|的是|的后|的中|的上|的下"
                    + "|[的了呢吗啊呀吧在和与把被对从到后前中里上下时会都就也还太很最更这那个种段处]");

    private static final Set<String> EN_STOP_WORDS = Set.of(
            "the", "and", "for", "with", "from", "this", "that", "what", "how", "why",
            "please", "about", "into", "your", "have", "does", "when", "where", "which",
            "are", "was", "were", "can", "could", "should", "would", "will", "not", "but",
            "you", "all", "any", "has", "had", "its", "our", "out", "use", "using");

    private static final Set<String> ZH_STOP_WORDS = Set.of(
            "什么", "怎么", "如何", "为何", "请问", "请教", "一下", "讲讲", "介绍", "具体",
            "没有", "缺少", "补充", "需要", "以及", "或者", "这个", "那个", "告诉", "帮我",
            "能否", "是否", "可以", "老师", "视频", "课程", "同学", "大家", "这里", "那里",
            "觉得", "感觉", "不错", "很好", "非常", "真的", "太好", "支持", "收藏", "三连",
            "感谢", "谢谢", "打卡", "来了", "看看", "学习", "讲解", "干货", "满满", "厉害");

    private static final Set<String> GENERIC_ZH_BIGRAMS = Set.of(
            "问题", "时间", "地方", "时候", "部分", "内容", "方面", "情况", "过程", "方式",
            "方法", "原因", "影响", "解决", "处理", "使用", "设置", "配置", "操作", "步骤",
            "效果", "场景", "分析", "实现", "代码", "方案", "原理", "机制", "策略", "排查");

    private final JdbcTemplate db;
    private final int budgetChars;

    @Autowired
    public FeedbackFocusService(
            JdbcTemplate db,
            @Value("${pf.creator.feedback.direct-read-budget-chars:24000}") int directReadBudgetChars) {
        if (directReadBudgetChars < 1) {
            throw new IllegalArgumentException("budget must be positive");
        }
        this.db = db;
        this.budgetChars = directReadBudgetChars;
    }

    public FeedbackFocusService(JdbcTemplate db) {
        this(db, CommentWatchService.DEFAULT_DIRECT_READ_BUDGET_CHARS);
    }

    /**
     * Focus audience comments and danmu around a creator-specified question within an independent
     * 25% sub-budget, preserving root-thread integrity, authoritative segment boundaries, and
     * comment-watch approval metadata.
     */
    public Map<String, Object> focusFeedback(
            long creatorId,
            String videoId,
            String focusQuery,
            @Nullable String snapshotId,
            @Nullable Integer maxItems) {
        if (creatorId <= 0) {
            throw ApiError.unauthorized();
        }
        String cleanVideoId = requireVideoId(videoId);
        String cleanQuery = validateFocusQuery(focusQuery);
        int limit = validateMaxItems(maxItems);
        String requestedSnapshotId = validateOptionalSnapshotId(snapshotId);

        List<Map<String, Object>> videos = db.queryForList(
                "SELECT id, owner_id, title, source_version, feedback_revision, duration_ms, status "
                        + "FROM pf_public_video "
                        + "WHERE id = ? AND owner_id = ? AND status = 'PUBLISHED'",
                cleanVideoId, creatorId);
        if (videos.size() != 1) {
            throw ApiError.missing();
        }
        Map<String, Object> video = videos.getFirst();
        long sourceVersion = longOrZero(video.get("source_version"));
        long feedbackRevision = longOrZero(video.get("feedback_revision"));
        long durationMs = longOrZero(video.get("duration_ms"));

        String resolvedSnapshotId = resolveSnapshotId(
                cleanVideoId, sourceVersion, feedbackRevision, requestedSnapshotId);

        List<Map<String, Object>> commentRows = db.queryForList(
                "SELECT id, author_id, root_id, parent_id, like_count, body, status, created_at "
                        + "FROM pf_video_comment "
                        + "WHERE video_id = ? AND source_version = ? AND status = 'ACTIVE' "
                        + "ORDER BY created_at DESC, id DESC",
                cleanVideoId, sourceVersion);

        List<Map<String, Object>> danmuRows = db.queryForList(
                "SELECT id, playback_ms, sender_id, text_content, created_at "
                        + "FROM pf_video_danmu "
                        + "WHERE video_id = ? AND source_version = ? "
                        + "ORDER BY created_at DESC, id DESC",
                cleanVideoId, sourceVersion);

        List<Map<String, Object>> segmentRows = db.queryForList(
                "SELECT id, start_ms, end_ms, source_type, origin, time_precision, text_content "
                        + "FROM pf_video_segment "
                        + "WHERE video_id = ? AND source_version = ? AND " + VideoSegmentOrigin.QUOTABLE_SQL
                        + " ORDER BY start_ms ASC, id ASC",
                cleanVideoId, sourceVersion);

        Map<String, Object> initial = selectFocusedFromMaterials(
                cleanVideoId,
                creatorId,
                sourceVersion,
                feedbackRevision,
                resolvedSnapshotId,
                durationMs,
                cleanQuery,
                budgetChars,
                limit,
                commentRows,
                danmuRows,
                segmentRows,
                Map.of());

        Set<String> referencedCommentIds = collectReferencedCommentIds(initial);
        if (referencedCommentIds.isEmpty()) {
            return initial;
        }
        Map<String, Map<String, Object>> watchItems = loadWatchItems(
                cleanVideoId, creatorId, referencedCommentIds);
        if (watchItems.isEmpty()) {
            return initial;
        }
        attachWatchMetadata(initial, watchItems);
        return initial;
    }

    /** Pure in-memory entry point for offline unit tests and deterministic benchmark verification. */
    public static Map<String, Object> selectFocusedFromMaterials(
            String videoId,
            long creatorId,
            long sourceVersion,
            long feedbackRevision,
            @Nullable String snapshotId,
            long durationMs,
            String focusQuery,
            int budgetChars,
            int maxItems,
            List<Map<String, Object>> rawComments,
            List<Map<String, Object>> rawDanmu,
            List<Map<String, Object>> rawSegments) {
        return selectFocusedFromMaterials(
                videoId,
                creatorId,
                sourceVersion,
                feedbackRevision,
                snapshotId,
                durationMs,
                focusQuery,
                budgetChars,
                maxItems,
                rawComments,
                rawDanmu,
                rawSegments,
                Map.of());
    }

    /** Pure in-memory entry point with optional pre-loaded comment-watch metadata by comment_id. */
    public static Map<String, Object> selectFocusedFromMaterials(
            String videoId,
            long creatorId,
            long sourceVersion,
            long feedbackRevision,
            @Nullable String snapshotId,
            long durationMs,
            String focusQuery,
            int budgetChars,
            int maxItems,
            List<Map<String, Object>> rawComments,
            List<Map<String, Object>> rawDanmu,
            List<Map<String, Object>> rawSegments,
            @Nullable Map<String, Map<String, Object>> watchItemsByCommentId) {
        String cleanQuery = validateFocusQuery(focusQuery);
        int limit = validateMaxItems(maxItems);
        if (budgetChars < 1) {
            throw new IllegalArgumentException("budgetChars must be positive");
        }
        int focusBudgetChars = computeFocusBudgetChars(budgetChars);

        List<Map<String, Object>> comments = rawComments == null ? List.of() : rawComments;
        List<Map<String, Object>> danmu = rawDanmu == null ? List.of() : rawDanmu;
        Map<String, Map<String, Object>> watchMap = watchItemsByCommentId == null ? Map.of() : watchItemsByCommentId;

        FeedbackBudgetSelector selector = new FeedbackBudgetSelector(budgetChars);
        FeedbackBudgetSelector.Selection baseSelection = selector.select(comments, danmu, creatorId);

        List<Map<String, Object>> eligibleComments = filterEligible(comments, creatorId, "author_id", "body");
        List<Map<String, Object>> eligibleDanmu = filterEligible(danmu, creatorId, "sender_id", "text_content");
        List<AuthoritativeSegment> authoritativeSegments = filterAuthoritativeSegments(rawSegments, durationMs);

        QueryTerms queryTerms = extractQueryTerms(cleanQuery);

        List<DanmuHit> allDanmuHits = scoreDanmu(eligibleDanmu, queryTerms, durationMs);
        int hitDanmuChars = 0;
        for (DanmuHit hit : allDanmuHits) {
            hitDanmuChars += hit.text().length();
        }
        int reservedDanmuBudget = Math.min(Math.max(1, focusBudgetChars / 4), hitDanmuChars);
        int commentFocusBudget = Math.max(1, focusBudgetChars - reservedDanmuBudget);

        List<ThreadCandidate> candidates = buildThreadCandidates(eligibleComments, queryTerms, durationMs);

        List<Map<String, Object>> focusedThreads = new ArrayList<>();
        List<Map<String, Object>> unanchoredComments = new ArrayList<>();
        Set<String> seenRootIds = new LinkedHashSet<>();
        int usedCommentChars = 0;

        for (ThreadCandidate candidate : candidates) {
            if (focusedThreads.size() + unanchoredComments.size() >= limit) {
                break;
            }
            if (!seenRootIds.add(candidate.rootCommentId())) {
                continue;
            }
            List<ScoredComment> fittedReplies = fitRepliesWithinBudget(
                    candidate, commentFocusBudget - usedCommentChars);
            if (fittedReplies == null) {
                continue;
            }
            int threadChars = candidate.rootBody().length();
            for (ScoredComment reply : fittedReplies) {
                threadChars += reply.body().length();
            }
            usedCommentChars += threadChars;

            AnchorInfo anchor = resolveThreadAnchor(candidate, fittedReplies, durationMs);
            List<Map<String, Object>> segmentLinks = anchor.timeAnchorMs() != null
                    ? linkSegmentsByTimeline(authoritativeSegments, anchor.timeAnchorMs(), durationMs, queryTerms)
                    : linkSegmentsByKeyword(
                            authoritativeSegments,
                            queryTerms,
                            candidate.rootBody(),
                            candidate.matchedComment().body());

            Map<String, Object> threadView = buildThreadView(
                    candidate, fittedReplies, anchor, segmentLinks, watchMap);
            if (anchor.timeAnchorMs() != null) {
                focusedThreads.add(threadView);
            } else {
                threadView.put("match_mode", MATCH_KEYWORD_CANDIDATE);
                unanchoredComments.add(threadView);
            }
        }

        int remainingDanmuBudget = Math.max(0, focusBudgetChars - usedCommentChars);
        List<Map<String, Object>> focusedDanmu = new ArrayList<>();
        Set<String> seenDanmuIds = new LinkedHashSet<>();
        int usedDanmuChars = 0;
        for (DanmuHit hit : allDanmuHits) {
            if (focusedDanmu.size() >= limit) {
                break;
            }
            if (!seenDanmuIds.add(hit.idKey())) {
                continue;
            }
            int textLen = hit.text().length();
            if (usedDanmuChars + textLen > remainingDanmuBudget) {
                continue;
            }
            usedDanmuChars += textLen;
            List<Map<String, Object>> links = linkSegmentsByTimeline(
                    authoritativeSegments, hit.playbackMs(), durationMs, queryTerms);
            Map<String, Object> danmuView = new LinkedHashMap<>();
            danmuView.put("danmu_id", hit.rawId());
            danmuView.put("text_content", hit.text());
            danmuView.put("playback_ms", hit.playbackMs());
            danmuView.put("timestamp_label", formatClock(hit.playbackMs()));
            danmuView.put("matched_terms", hit.matchedTerms());
            danmuView.put("recall_reason", "DANMU_KEYWORD_MATCH");
            danmuView.put("anchor_source", ANCHOR_DANMU_PLAYBACK);
            danmuView.put("segment_links", links);
            focusedDanmu.add(danmuView);
        }

        CountSummary countSummary = computeCountSummary(
                baseSelection, eligibleComments.size(), eligibleDanmu.size(),
                focusedThreads, unanchoredComments, focusedDanmu);

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("raw_comments", countSummary.rawComments());
        counts.put("raw_danmu", countSummary.rawDanmu());
        counts.put("eligible_comments", countSummary.eligibleComments());
        counts.put("eligible_danmu", countSummary.eligibleDanmu());
        counts.put("selected_comments", countSummary.selectedComments());
        counts.put("selected_danmu", countSummary.selectedDanmu());
        counts.put("focused_comments", countSummary.focusedComments());
        counts.put("focused_danmu", countSummary.focusedDanmu());
        counts.put("missing_timestamp_comments", countSummary.missingTimestampComments());
        counts.put("duplicate_ratio", countSummary.duplicateRatio());

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("video_id", videoId);
        response.put("source_version", sourceVersion);
        response.put("feedback_revision", feedbackRevision);
        response.put("snapshot_id", snapshotId);
        response.put("focus_query", cleanQuery);
        response.put("budget_chars", budgetChars);
        response.put("focus_budget_chars", focusBudgetChars);
        response.put("audience_disclaimer", AUDIENCE_DISCLAIMER);
        response.put("counts", counts);
        response.put("focused_threads", focusedThreads);
        response.put("focused_danmu", focusedDanmu);
        response.put("unanchored_comments", unanchoredComments);
        return response;
    }

    /** Parse the first valid timestamp within {@code 0..durationMs} from a comment body. */
    @Nullable
    public static Long parseTimecodeMs(@Nullable String text, long durationMs) {
        if (text == null || text.isBlank() || durationMs <= 0) {
            return null;
        }
        Matcher matcher = TIMECODE_PATTERN.matcher(text);
        while (matcher.find()) {
            long totalSeconds;
            if (matcher.group(1) != null) {
                long hours = Long.parseLong(matcher.group(1));
                long minutes = Long.parseLong(matcher.group(2));
                long seconds = Long.parseLong(matcher.group(3));
                if (minutes > 59 || seconds > 59) {
                    continue;
                }
                totalSeconds = hours * 3600L + minutes * 60L + seconds;
            } else {
                long minutes = Long.parseLong(matcher.group(4));
                long seconds = Long.parseLong(matcher.group(5));
                if (seconds > 59) {
                    continue;
                }
                totalSeconds = minutes * 60L + seconds;
            }
            long ms = totalSeconds * 1000L;
            if (ms >= 0L && ms <= durationMs) {
                return ms;
            }
        }
        return null;
    }

    /** Format milliseconds into {@code mm:ss} or {@code h:mm:ss} for timestamps >= 1 hour. */
    public static String formatClock(long ms) {
        long totalSeconds = Math.max(0L, ms / 1000L);
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        if (hours > 0L) {
            return String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds);
        }
        return String.format(Locale.ROOT, "%02d:%02d", minutes, seconds);
    }

    static int computeFocusBudgetChars(int budgetChars) {
        return Math.max(1, budgetChars / CommentWatchService.DEFAULT_FOCUS_BUDGET_DIVISOR);
    }

    @Nullable
    private String resolveSnapshotId(
            String videoId, long sourceVersion, long feedbackRevision, @Nullable String requestedSnapshotId) {
        if (requestedSnapshotId != null) {
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT snapshot_id, source_version, feedback_revision, status "
                            + "FROM pf_feedback_snapshot "
                            + "WHERE snapshot_id = ? AND video_id = ?",
                    requestedSnapshotId, videoId);
            if (rows.size() != 1) {
                throw ApiError.missing();
            }
            Map<String, Object> snap = rows.getFirst();
            if (!"READY".equals(snap.get("status"))) {
                throw ApiError.conflict("CONFLICT");
            }
            if (snap.get("source_version") != null && longOrZero(snap.get("source_version")) != sourceVersion) {
                throw ApiError.conflict("CONFLICT");
            }
            if (snap.get("feedback_revision") != null
                    && longOrZero(snap.get("feedback_revision")) != feedbackRevision) {
                throw ApiError.conflict("CONFLICT");
            }
            return String.valueOf(snap.get("snapshot_id"));
        }
        List<Map<String, Object>> latest = db.queryForList(
                "SELECT snapshot_id "
                        + "FROM pf_feedback_snapshot "
                        + "WHERE video_id = ? AND source_version = ? AND feedback_revision = ? AND status = 'READY' "
                        + "ORDER BY captured_at DESC, snapshot_id DESC LIMIT 1",
                videoId, sourceVersion, feedbackRevision);
        if (latest.isEmpty() || latest.getFirst().get("snapshot_id") == null) {
            return null;
        }
        return String.valueOf(latest.getFirst().get("snapshot_id"));
    }

    private Map<String, Map<String, Object>> loadWatchItems(
            String videoId, long creatorId, Set<String> commentIds) {
        if (commentIds.isEmpty()) {
            return Map.of();
        }
        StringBuilder placeholders = new StringBuilder();
        List<Object> args = new ArrayList<>(commentIds.size() + 2);
        args.add(videoId);
        args.add(creatorId);
        int idx = 0;
        for (String cid : commentIds) {
            if (idx > 0) {
                placeholders.append(',');
            }
            placeholders.append('?');
            args.add(cid);
            idx++;
        }
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, comment_id, lane, primary_reason, draft_source, status "
                        + "FROM pf_comment_watch_item "
                        + "WHERE video_id = ? AND author_id = ? AND comment_id IN (" + placeholders + ")",
                args.toArray());
        Map<String, Map<String, Object>> byCommentId = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            if (row.get("comment_id") != null) {
                byCommentId.put(String.valueOf(row.get("comment_id")), row);
            }
        }
        return byCommentId;
    }

    @SuppressWarnings("unchecked")
    private static Set<String> collectReferencedCommentIds(Map<String, Object> response) {
        Set<String> ids = new LinkedHashSet<>();
        for (String key : List.of("focused_threads", "unanchored_comments")) {
            Object rawList = response.get(key);
            if (!(rawList instanceof List<?> items)) {
                continue;
            }
            for (Object entry : items) {
                if (!(entry instanceof Map<?, ?> map)) {
                    continue;
                }
                addNonBlank(ids, map.get("root_comment_id"));
                addNonBlank(ids, map.get("matched_comment_id"));
                Object rawReplies = map.get("replies");
                if (rawReplies instanceof List<?> replies) {
                    for (Object replyObj : replies) {
                        if (replyObj instanceof Map<?, ?> replyMap) {
                            addNonBlank(ids, replyMap.get("comment_id"));
                        }
                    }
                }
            }
        }
        return ids;
    }

    @SuppressWarnings("unchecked")
    private static void attachWatchMetadata(
            Map<String, Object> response, Map<String, Map<String, Object>> watchItems) {
        for (String key : List.of("focused_threads", "unanchored_comments")) {
            Object rawList = response.get(key);
            if (!(rawList instanceof List<?> items)) {
                continue;
            }
            for (Object entry : items) {
                if (!(entry instanceof Map<?, ?> rawMap)) {
                    continue;
                }
                Map<String, Object> item = (Map<String, Object>) rawMap;
                String matchedId = stringOrEmpty(item.get("matched_comment_id"));
                String rootId = stringOrEmpty(item.get("root_comment_id"));
                Map<String, Object> watch = watchItems.get(matchedId);
                if (watch == null) {
                    watch = watchItems.get(rootId);
                }
                putWatchFields(item, watch);
                Object rawReplies = item.get("replies");
                if (rawReplies instanceof List<?> replies) {
                    for (Object replyObj : replies) {
                        if (replyObj instanceof Map<?, ?> rawReply) {
                            Map<String, Object> reply = (Map<String, Object>) rawReply;
                            String replyId = stringOrEmpty(reply.get("comment_id"));
                            putWatchFields(reply, watchItems.get(replyId));
                        }
                    }
                }
            }
        }
    }

    private static void putWatchFields(Map<String, Object> target, @Nullable Map<String, Object> watch) {
        target.put("watch_item_id", watch == null ? null : watch.getOrDefault("id", watch.get("watch_item_id")));
        target.put("watch_lane", watch == null ? null : watch.getOrDefault("lane", watch.get("watch_lane")));
        target.put("watch_primary_reason",
                watch == null ? null : watch.getOrDefault("primary_reason", watch.get("watch_primary_reason")));
        target.put("watch_draft_source",
                watch == null ? null : watch.getOrDefault("draft_source", watch.get("watch_draft_source")));
        target.put("watch_status", watch == null ? null : watch.getOrDefault("status", watch.get("watch_status")));
    }

    private static Map<String, Object> buildThreadView(
            ThreadCandidate candidate,
            List<ScoredComment> fittedReplies,
            AnchorInfo anchor,
            List<Map<String, Object>> segmentLinks,
            Map<String, Map<String, Object>> watchMap) {
        Map<String, Object> watch = watchMap.get(candidate.matchedComment().id());
        if (watch == null) {
            watch = watchMap.get(candidate.rootCommentId());
        }

        List<Map<String, Object>> replyViews = new ArrayList<>(fittedReplies.size());
        for (ScoredComment reply : fittedReplies) {
            Map<String, Object> replyView = new LinkedHashMap<>();
            replyView.put("comment_id", reply.id());
            replyView.put("parent_id", reply.parentId());
            replyView.put("root_id", reply.rootId());
            replyView.put("body", reply.body());
            replyView.put("like_count", reply.likeCount());
            replyView.put("matched_terms", reply.matchedTerms());
            replyView.put("time_anchor_ms", reply.timecodeMs());
            replyView.put("timestamp_label", reply.timecodeMs() == null ? null : formatClock(reply.timecodeMs()));
            putWatchFields(replyView, watchMap.get(reply.id()));
            replyViews.add(replyView);
        }

        Map<String, Object> view = new LinkedHashMap<>();
        view.put("root_comment_id", candidate.rootCommentId());
        view.put("matched_comment_id", candidate.matchedComment().id());
        view.put("root_body", candidate.rootBody());
        view.put("like_count", candidate.rootLikeCount());
        view.put("matched_terms", candidate.matchedTerms());
        view.put("recall_reason", candidate.recallReason());
        view.put("time_anchor_ms", anchor.timeAnchorMs());
        view.put("timestamp_label", anchor.timeAnchorMs() == null ? null : formatClock(anchor.timeAnchorMs()));
        view.put("anchor_source", anchor.anchorSource());
        putWatchFields(view, watch);
        view.put("replies", replyViews);
        view.put("segment_links", segmentLinks);
        return view;
    }

    @Nullable
    private static List<ScoredComment> fitRepliesWithinBudget(ThreadCandidate candidate, int remainingBudget) {
        int rootLen = candidate.rootBody().length();
        if (rootLen > remainingBudget) {
            return null;
        }
        boolean matchedIsReply = !candidate.matchedComment().id().equals(candidate.rootCommentId());
        List<ScoredComment> selected = new ArrayList<>();
        int used = rootLen;

        if (matchedIsReply) {
            int matchedLen = candidate.matchedComment().body().length();
            if (used + matchedLen > remainingBudget) {
                return null;
            }
            selected.add(candidate.matchedComment());
            used += matchedLen;
        }

        for (ScoredComment reply : candidate.replies()) {
            if (selected.size() >= MAX_REPLIES_PER_THREAD) {
                break;
            }
            if (matchedIsReply && reply.id().equals(candidate.matchedComment().id())) {
                continue;
            }
            int len = reply.body().length();
            if (used + len <= remainingBudget) {
                selected.add(reply);
                used += len;
            }
        }
        return selected;
    }

    private static AnchorInfo resolveThreadAnchor(
            ThreadCandidate candidate, List<ScoredComment> fittedReplies, long durationMs) {
        if (candidate.matchedComment().timecodeMs() != null) {
            return new AnchorInfo(candidate.matchedComment().timecodeMs(), ANCHOR_COMMENT_TIMECODE);
        }
        Long rootTimecode = parseTimecodeMs(candidate.rootBody(), durationMs);
        if (rootTimecode != null) {
            return new AnchorInfo(rootTimecode, ANCHOR_COMMENT_TIMECODE);
        }
        for (ScoredComment reply : fittedReplies) {
            if (reply.timecodeMs() != null) {
                return new AnchorInfo(reply.timecodeMs(), ANCHOR_COMMENT_TIMECODE);
            }
        }
        return new AnchorInfo(null, ANCHOR_NONE);
    }

    private static List<ThreadCandidate> buildThreadCandidates(
            List<Map<String, Object>> eligibleComments, QueryTerms queryTerms, long durationMs) {
        Map<String, ScoredComment> byId = new LinkedHashMap<>();
        Map<String, List<ScoredComment>> repliesByRoot = new LinkedHashMap<>();
        List<ScoredComment> hits = new ArrayList<>();

        for (Map<String, Object> row : eligibleComments) {
            String id = stringOrEmpty(row.get("id"));
            if (id.isEmpty()) {
                continue;
            }
            String parentId = row.get("parent_id") == null ? null : stringOrEmpty(row.get("parent_id"));
            if (parentId != null && parentId.isEmpty()) {
                parentId = null;
            }
            String rawRoot = row.get("root_id") == null ? null : stringOrEmpty(row.get("root_id"));
            String rootId = (rawRoot == null || rawRoot.isEmpty())
                    ? (parentId != null ? parentId : id)
                    : rawRoot;
            String body = stringOrEmpty(row.get("body")).strip();
            long likeCount = longOrZero(row.get("like_count"));
            String createdAt = stringOrEmpty(row.get("created_at"));
            ScoreResult scoreResult = scoreText(body, queryTerms);
            Long timecodeMs = parseTimecodeMs(body, durationMs);

            ScoredComment scored = new ScoredComment(
                    id, parentId, rootId, body, likeCount, createdAt,
                    scoreResult.score(), scoreResult.matchedTerms(), timecodeMs);
            byId.put(id, scored);
            if (parentId != null && !id.equals(rootId)) {
                repliesByRoot.computeIfAbsent(rootId, ignored -> new ArrayList<>()).add(scored);
            }
            if (scoreResult.score() > 0) {
                hits.add(scored);
            }
        }

        Map<String, List<ScoredComment>> hitsByRoot = new LinkedHashMap<>();
        for (ScoredComment hit : hits) {
            String effectiveRootId = byId.containsKey(hit.rootId()) ? hit.rootId() : hit.id();
            hitsByRoot.computeIfAbsent(effectiveRootId, ignored -> new ArrayList<>()).add(hit);
        }

        List<ThreadCandidate> candidates = new ArrayList<>(hitsByRoot.size());
        for (Map.Entry<String, List<ScoredComment>> entry : hitsByRoot.entrySet()) {
            String rootId = entry.getKey();
            List<ScoredComment> threadHits = entry.getValue();
            ScoredComment root = byId.get(rootId);
            if (root == null) {
                root = threadHits.getFirst();
                rootId = root.id();
            }

            ScoredComment bestHit = selectBestHit(threadHits, rootId);
            boolean rootMatched = root.score() > 0;
            boolean replyMatched = false;
            for (ScoredComment h : threadHits) {
                if (!h.id().equals(rootId)) {
                    replyMatched = true;
                    break;
                }
            }
            String recallReason;
            if (rootMatched && replyMatched) {
                recallReason = "ROOT_AND_REPLY_KEYWORD_MATCH";
            } else if (rootMatched) {
                recallReason = "ROOT_KEYWORD_MATCH";
            } else {
                recallReason = "REPLY_KEYWORD_MATCH_WITH_ROOT_CONTEXT";
            }

            Set<String> unionTerms = new LinkedHashSet<>(bestHit.matchedTerms());
            for (ScoredComment h : threadHits) {
                unionTerms.addAll(h.matchedTerms());
            }

            List<ScoredComment> rawReplies = repliesByRoot.getOrDefault(rootId, List.of());
            List<ScoredComment> sortedReplies = new ArrayList<>();
            Set<String> seenReplyIds = new LinkedHashSet<>();
            seenReplyIds.add(rootId);
            for (ScoredComment reply : rawReplies) {
                if (seenReplyIds.add(reply.id())) {
                    sortedReplies.add(reply);
                }
            }
            sortedReplies.sort(Comparator
                    .comparingInt(ScoredComment::score).reversed()
                    .thenComparing((ScoredComment r) -> r.timecodeMs() != null ? 0 : 1)
                    .thenComparing(Comparator.comparingLong(ScoredComment::likeCount).reversed())
                    .thenComparing(ScoredComment::createdAt)
                    .thenComparing(ScoredComment::id));

            int threadScore = bestHit.score() + Math.max(0, threadHits.size() - 1);
            candidates.add(new ThreadCandidate(
                    rootId,
                    root.body(),
                    root.likeCount(),
                    bestHit,
                    List.copyOf(unionTerms),
                    recallReason,
                    threadScore,
                    List.copyOf(sortedReplies)));
        }

        candidates.sort(Comparator
                .comparingInt(ThreadCandidate::threadScore).reversed()
                .thenComparingInt((ThreadCandidate c) -> c.matchedTerms().size()).reversed()
                .thenComparingLong(ThreadCandidate::rootLikeCount).reversed()
                .thenComparing(ThreadCandidate::rootCommentId));
        return candidates;
    }

    private static ScoredComment selectBestHit(List<ScoredComment> hits, String rootId) {
        List<ScoredComment> sorted = new ArrayList<>(hits);
        sorted.sort(Comparator
                .comparingInt(ScoredComment::score).reversed()
                .thenComparingInt((ScoredComment c) -> c.id().equals(rootId) ? 0 : 1)
                .thenComparing(Comparator.comparingLong(ScoredComment::likeCount).reversed())
                .thenComparing(ScoredComment::createdAt)
                .thenComparing(ScoredComment::id));
        return sorted.getFirst();
    }

    private static List<DanmuHit> scoreDanmu(
            List<Map<String, Object>> eligibleDanmu, QueryTerms queryTerms, long durationMs) {
        List<DanmuHit> hits = new ArrayList<>();
        for (Map<String, Object> row : eligibleDanmu) {
            String text = stringOrEmpty(row.get("text_content")).strip();
            if (text.isEmpty()) {
                continue;
            }
            long playbackMs = longOrZero(row.get("playback_ms"));
            if (playbackMs < 0L || (durationMs > 0L && playbackMs > durationMs)) {
                continue;
            }
            ScoreResult score = scoreText(text, queryTerms);
            if (score.score() <= 0) {
                continue;
            }
            Object rawId = row.get("id");
            String idKey = rawId == null ? (playbackMs + ":" + text) : String.valueOf(rawId);
            hits.add(new DanmuHit(rawId, idKey, text, playbackMs, score.score(), score.matchedTerms()));
        }
        hits.sort(Comparator
                .comparingInt(DanmuHit::score).reversed()
                .thenComparingInt((DanmuHit d) -> d.matchedTerms().size()).reversed()
                .thenComparingLong(DanmuHit::playbackMs)
                .thenComparing(DanmuHit::idKey));
        return hits;
    }

    private static List<Map<String, Object>> filterEligible(
            List<Map<String, Object>> rows, long creatorId, String authorKey, String textKey) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            long author = longOrZero(row.get(authorKey));
            if (creatorId > 0L && author == creatorId) {
                continue;
            }
            String status = String.valueOf(row.getOrDefault("status", "ACTIVE"));
            if (!"ACTIVE".equalsIgnoreCase(status)) {
                continue;
            }
            Object rawText = row.get(textKey);
            if (rawText == null || String.valueOf(rawText).isBlank()) {
                continue;
            }
            result.add(row);
        }
        return result;
    }

    private static List<AuthoritativeSegment> filterAuthoritativeSegments(
            @Nullable List<Map<String, Object>> rawSegments, long durationMs) {
        if (rawSegments == null || rawSegments.isEmpty()) {
            return List.of();
        }
        List<AuthoritativeSegment> result = new ArrayList<>();
        for (Map<String, Object> row : rawSegments) {
            String sourceType = stringOrEmpty(row.get("source_type"));
            String origin = stringOrEmpty(row.get("origin"));
            if (!VideoSegmentOrigin.canQuote(sourceType, origin)) {
                continue;
            }
            String text = stringOrEmpty(row.get("text_content")).strip();
            if (text.isEmpty()) {
                continue;
            }
            long startMs = longOrZero(row.get("start_ms"));
            long endMs = longOrZero(row.get("end_ms"));
            if (startMs < 0L || endMs < startMs) {
                continue;
            }
            if (durationMs > 0L && startMs > durationMs) {
                continue;
            }
            String precision = row.get("time_precision") == null ? null : String.valueOf(row.get("time_precision"));
            result.add(new AuthoritativeSegment(
                    longOrZero(row.get("id")),
                    startMs,
                    endMs,
                    sourceType.trim().toUpperCase(Locale.ROOT),
                    VideoSegmentOrigin.wire(origin),
                    VideoSegmentOrigin.resolveTimePrecision(origin, precision),
                    text));
        }
        return result;
    }

    private static List<Map<String, Object>> linkSegmentsByTimeline(
            List<AuthoritativeSegment> segments, long anchorMs, long durationMs, QueryTerms queryTerms) {
        if (segments.isEmpty()) {
            return List.of();
        }
        long windowStart = Math.max(0L, anchorMs - TIMELINE_WINDOW_MS);
        long windowEnd = durationMs > 0L
                ? Math.min(durationMs, anchorMs + TIMELINE_WINDOW_MS)
                : anchorMs + TIMELINE_WINDOW_MS;

        List<SegmentCandidate> candidates = new ArrayList<>();
        for (AuthoritativeSegment seg : segments) {
            if (seg.startMs() <= windowEnd && seg.endMs() >= windowStart) {
                long distanceMs;
                if (anchorMs >= seg.startMs() && anchorMs <= seg.endMs()) {
                    distanceMs = 0L;
                } else {
                    distanceMs = Math.min(Math.abs(anchorMs - seg.startMs()), Math.abs(anchorMs - seg.endMs()));
                }
                int kwScore = scoreText(seg.text(), queryTerms).score();
                candidates.add(new SegmentCandidate(seg, distanceMs, kwScore));
            }
        }
        candidates.sort(Comparator
                .comparingLong(SegmentCandidate::distanceMs)
                .thenComparing(Comparator.comparingInt(SegmentCandidate::keywordScore).reversed())
                .thenComparingLong((SegmentCandidate c) -> c.segment().startMs())
                .thenComparingLong((SegmentCandidate c) -> c.segment().id()));

        List<Map<String, Object>> links = new ArrayList<>();
        int limit = Math.min(MAX_SEGMENT_LINKS, candidates.size());
        for (int i = 0; i < limit; i++) {
            SegmentCandidate c = candidates.get(i);
            links.add(buildSegmentLink(c.segment(), MATCH_TIMELINE_ALIGNED, c.distanceMs(), false));
        }
        return links;
    }

    private static List<Map<String, Object>> linkSegmentsByKeyword(
            List<AuthoritativeSegment> segments,
            QueryTerms queryTerms,
            String rootBody,
            String matchedBody) {
        if (segments.isEmpty()) {
            return List.of();
        }
        QueryTerms commentTerms = extractQueryTerms(rootBody + " " + matchedBody);
        List<SegmentCandidate> candidates = new ArrayList<>();
        for (AuthoritativeSegment seg : segments) {
            int qScore = scoreText(seg.text(), queryTerms).score();
            int cScore = scoreText(seg.text(), commentTerms).score();
            int combined = qScore * 2 + Math.min(cScore, 6);
            if (qScore > 0 || cScore >= 5) {
                candidates.add(new SegmentCandidate(seg, 0L, combined));
            }
        }
        candidates.sort(Comparator
                .comparingInt(SegmentCandidate::keywordScore).reversed()
                .thenComparingLong((SegmentCandidate c) -> c.segment().startMs())
                .thenComparingLong((SegmentCandidate c) -> c.segment().id()));

        List<Map<String, Object>> links = new ArrayList<>();
        int limit = Math.min(MAX_SEGMENT_LINKS, candidates.size());
        for (int i = 0; i < limit; i++) {
            SegmentCandidate c = candidates.get(i);
            links.add(buildSegmentLink(c.segment(), MATCH_KEYWORD_CANDIDATE, null, true));
        }
        return links;
    }

    private static Map<String, Object> buildSegmentLink(
            AuthoritativeSegment seg, String matchMode, @Nullable Long distanceMs, boolean confirmRequired) {
        Map<String, Object> link = new LinkedHashMap<>();
        link.put("segment_id", seg.id());
        link.put("start_ms", seg.startMs());
        link.put("end_ms", seg.endMs());
        link.put("timestamp_label", formatClock(seg.startMs()));
        link.put("source_type", seg.sourceType());
        link.put("origin", seg.origin());
        link.put("time_precision", seg.timePrecision());
        link.put("quote", seg.text());
        link.put("match_mode", matchMode);
        link.put("distance_ms", distanceMs);
        link.put("confirm_required", confirmRequired);
        return link;
    }

    private static CountSummary computeCountSummary(
            FeedbackBudgetSelector.Selection baseSelection,
            int eligibleComments,
            int eligibleDanmu,
            List<Map<String, Object>> focusedThreads,
            List<Map<String, Object>> unanchoredComments,
            List<Map<String, Object>> focusedDanmu) {
        int totalCommentEntries = 0;
        Set<String> uniqueCommentIds = new LinkedHashSet<>();
        for (Map<String, Object> thread : focusedThreads) {
            totalCommentEntries += recordThreadIds(thread, uniqueCommentIds);
        }
        for (Map<String, Object> unanchored : unanchoredComments) {
            totalCommentEntries += recordThreadIds(unanchored, uniqueCommentIds);
        }

        int totalDanmuEntries = 0;
        Set<String> uniqueDanmuIds = new LinkedHashSet<>();
        for (Map<String, Object> d : focusedDanmu) {
            totalDanmuEntries++;
            uniqueDanmuIds.add(String.valueOf(d.get("danmu_id")));
        }

        int totalEntries = totalCommentEntries + totalDanmuEntries;
        int uniqueEntries = uniqueCommentIds.size() + uniqueDanmuIds.size();
        double duplicateRatio = totalEntries == 0
                ? 0.0
                : (double) (totalEntries - uniqueEntries) / (double) totalEntries;

        Map<String, Integer> baseCounts = baseSelection.counts();
        return new CountSummary(
                baseCounts.getOrDefault("raw_comment_count", 0),
                baseCounts.getOrDefault("raw_danmu_count", 0),
                eligibleComments,
                eligibleDanmu,
                baseCounts.getOrDefault("selected_comment_count", 0),
                baseCounts.getOrDefault("selected_danmu_count", 0),
                uniqueCommentIds.size(),
                uniqueDanmuIds.size(),
                unanchoredComments.size(),
                duplicateRatio);
    }

    private static int recordThreadIds(Map<String, Object> thread, Set<String> uniqueIds) {
        int count = 0;
        String rootId = stringOrEmpty(thread.get("root_comment_id"));
        if (!rootId.isEmpty()) {
            count++;
            uniqueIds.add(rootId);
        }
        Object rawReplies = thread.get("replies");
        if (rawReplies instanceof List<?> replies) {
            for (Object replyObj : replies) {
                if (replyObj instanceof Map<?, ?> replyMap) {
                    String replyId = stringOrEmpty(replyMap.get("comment_id"));
                    if (!replyId.isEmpty()) {
                        count++;
                        uniqueIds.add(replyId);
                    }
                }
            }
        }
        return count;
    }

    static QueryTerms extractQueryTerms(String rawQuery) {
        String normalized = normalize(rawQuery).strip();
        Set<String> asciiTerms = new LinkedHashSet<>();
        Matcher asciiMatcher = ASCII_TOKEN_PATTERN.matcher(normalized);
        while (asciiMatcher.find()) {
            String token = trimEdgePunctuation(asciiMatcher.group());
            if (token.length() >= 2 && !EN_STOP_WORDS.contains(token)) {
                asciiTerms.add(token);
                if (token.contains(".") || token.contains("_") || token.contains("-") || token.contains("/")) {
                    for (String part : token.split("[._/-]+")) {
                        if (part.length() >= 2 && !EN_STOP_WORDS.contains(part)) {
                            asciiTerms.add(part);
                        }
                    }
                }
            }
        }

        Set<String> zhPhrases = new LinkedHashSet<>();
        Matcher zhMatcher = ZH_RUN_PATTERN.matcher(normalized);
        while (zhMatcher.find()) {
            String run = zhMatcher.group();
            for (String segment : ZH_SPLIT_PATTERN.split(run)) {
                if (segment.length() >= 2 && !ZH_STOP_WORDS.contains(segment)) {
                    zhPhrases.add(segment);
                }
            }
        }

        Set<String> zhBigrams = new LinkedHashSet<>();
        for (String phrase : zhPhrases) {
            if (phrase.length() >= 3) {
                for (int i = 0; i <= phrase.length() - 2; i++) {
                    String bg = phrase.substring(i, i + 2);
                    if (!ZH_STOP_WORDS.contains(bg) && !zhPhrases.contains(bg)) {
                        zhBigrams.add(bg);
                    }
                }
            }
        }

        if (asciiTerms.isEmpty() && zhPhrases.isEmpty() && !normalized.isEmpty()) {
            for (String part : normalized.split("\\s+")) {
                if (!part.isBlank()) {
                    if (isAsciiWord(part)) {
                        asciiTerms.add(part);
                    } else {
                        zhPhrases.add(part);
                    }
                }
            }
        }

        List<CompiledTerm> compiledAscii = new ArrayList<>(asciiTerms.size());
        for (String term : asciiTerms) {
            compiledAscii.add(new CompiledTerm(term, buildAsciiPattern(term)));
        }
        return new QueryTerms(
                normalized,
                List.copyOf(compiledAscii),
                List.copyOf(zhPhrases),
                List.copyOf(zhBigrams));
    }

    static ScoreResult scoreText(String text, QueryTerms queryTerms) {
        String norm = normalize(text);
        if (norm.isBlank()) {
            return new ScoreResult(0, List.of());
        }
        Set<String> matched = new LinkedHashSet<>();
        int score = 0;
        int primaryHits = 0;
        int nonGenericBigramHits = 0;
        int genericBigramHits = 0;
        boolean hasLongSpecificPrimary = false;
        boolean hasMediumZhPrimary = false;

        if (queryTerms.normalizedQuery().length() >= 2
                && !queryTerms.normalizedQuery().contains(" ")
                && !isAsciiWord(queryTerms.normalizedQuery())
                && norm.contains(queryTerms.normalizedQuery())) {
            score += 6;
        }

        for (CompiledTerm term : queryTerms.asciiTerms()) {
            if (term.pattern().matcher(norm).find()) {
                matched.add(term.raw());
                score += 5;
                primaryHits++;
                if (term.raw().length() >= 8) {
                    hasLongSpecificPrimary = true;
                }
            }
        }

        for (String phrase : queryTerms.zhPhrases()) {
            if (norm.contains(phrase)) {
                matched.add(phrase);
                score += phrase.length() >= 3 ? 6 : 5;
                primaryHits++;
                if (phrase.length() >= 4) {
                    hasLongSpecificPrimary = true;
                }
                if (phrase.length() >= 3) {
                    hasMediumZhPrimary = true;
                }
            }
        }

        for (String bg : queryTerms.zhBigrams()) {
            if (norm.contains(bg)) {
                matched.add(bg);
                if (GENERIC_ZH_BIGRAMS.contains(bg)) {
                    score += 1;
                    genericBigramHits++;
                } else {
                    score += 3;
                    nonGenericBigramHits++;
                }
            }
        }

        if (primaryHits == 0 && nonGenericBigramHits == 0) {
            if (genericBigramHits < 2) {
                return new ScoreResult(0, List.of());
            }
        }
        if (matched.isEmpty()) {
            return new ScoreResult(0, List.of());
        }
        int totalPrimary = queryTerms.asciiTerms().size() + queryTerms.zhPhrases().size();
        if (totalPrimary >= 3 && matched.size() < 2 && !hasLongSpecificPrimary) {
            boolean shortTextSpecific = norm.length() <= 40 && hasMediumZhPrimary;
            if (!shortTextSpecific) {
                return new ScoreResult(0, List.of());
            }
        }
        if (matched.size() >= 2) {
            score += matched.size() * 2;
        }
        return new ScoreResult(score, List.copyOf(matched));
    }

    private static Pattern buildAsciiPattern(String term) {
        String prefix = isAsciiIdentifierChar(term.charAt(0)) ? "(?<![a-z0-9_])" : "";
        String suffix = isAsciiIdentifierChar(term.charAt(term.length() - 1)) ? "(?![a-z0-9_])" : "";
        return Pattern.compile(prefix + Pattern.quote(term) + suffix);
    }

    private static boolean isAsciiIdentifierChar(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '_';
    }

    private static boolean isAsciiWord(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 127) {
                return false;
            }
        }
        return true;
    }

    private static String trimEdgePunctuation(String token) {
        int start = 0;
        int end = token.length();
        while (start < end && (token.charAt(start) == '.' || token.charAt(start) == '-'
                || token.charAt(start) == '/')) {
            start++;
        }
        while (end > start && (token.charAt(end - 1) == '.' || token.charAt(end - 1) == '-'
                || token.charAt(end - 1) == '/')) {
            end--;
        }
        return token.substring(start, end);
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private static String requireVideoId(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiError.missing();
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_ID_LENGTH || !SAFE_ID_PATTERN.matcher(trimmed).matches()) {
            throw ApiError.missing();
        }
        return trimmed;
    }

    private static String validateFocusQuery(@Nullable String raw) {
        if (raw == null) {
            throw ApiError.bad("WATCH_INPUT_INVALID");
        }
        if (raw.codePoints().anyMatch(Character::isISOControl)) {
            throw ApiError.bad("WATCH_INPUT_INVALID");
        }
        String trimmed = raw.strip();
        if (trimmed.isEmpty() || trimmed.codePointCount(0, trimmed.length()) > MAX_FOCUS_QUERY_LENGTH) {
            throw ApiError.bad("WATCH_INPUT_INVALID");
        }
        return trimmed;
    }

    private static int validateMaxItems(@Nullable Integer raw) {
        int value = raw == null ? DEFAULT_MAX_ITEMS : raw;
        if (value < 1 || value > MAX_ITEMS_LIMIT) {
            throw ApiError.bad("WATCH_INPUT_INVALID");
        }
        return value;
    }

    @Nullable
    private static String validateOptionalSnapshotId(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_ID_LENGTH || !SAFE_ID_PATTERN.matcher(trimmed).matches()) {
            throw ApiError.bad("WATCH_INPUT_INVALID");
        }
        return trimmed;
    }

    private static void addNonBlank(Set<String> target, @Nullable Object value) {
        if (value != null) {
            String str = String.valueOf(value).trim();
            if (!str.isEmpty()) {
                target.add(str);
            }
        }
    }

    private static String stringOrEmpty(@Nullable Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static long longOrZero(@Nullable Object value) {
        if (value instanceof Number num) {
            return num.longValue();
        }
        return 0L;
    }

    private record CompiledTerm(String raw, Pattern pattern) {}

    record QueryTerms(
            String normalizedQuery,
            List<CompiledTerm> asciiTerms,
            List<String> zhPhrases,
            List<String> zhBigrams) {}

    record ScoreResult(int score, List<String> matchedTerms) {}

    private record ScoredComment(
            String id,
            @Nullable String parentId,
            String rootId,
            String body,
            long likeCount,
            String createdAt,
            int score,
            List<String> matchedTerms,
            @Nullable Long timecodeMs) {}

    private record ThreadCandidate(
            String rootCommentId,
            String rootBody,
            long rootLikeCount,
            ScoredComment matchedComment,
            List<String> matchedTerms,
            String recallReason,
            int threadScore,
            List<ScoredComment> replies) {}

    private record DanmuHit(
            @Nullable Object rawId,
            String idKey,
            String text,
            long playbackMs,
            int score,
            List<String> matchedTerms) {}

    private record AnchorInfo(@Nullable Long timeAnchorMs, String anchorSource) {}

    private record AuthoritativeSegment(
            long id,
            long startMs,
            long endMs,
            String sourceType,
            String origin,
            String timePrecision,
            String text) {}

    private record SegmentCandidate(AuthoritativeSegment segment, long distanceMs, int keywordScore) {}

    private record CountSummary(
            int rawComments,
            int rawDanmu,
            int eligibleComments,
            int eligibleDanmu,
            int selectedComments,
            int selectedDanmu,
            int focusedComments,
            int focusedDanmu,
            int missingTimestampComments,
            double duplicateRatio) {}
}
