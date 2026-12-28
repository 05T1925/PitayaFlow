package dev.pitayaflow.backend.watch;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.LogRedactor;
import dev.pitayaflow.backend.UtcTimestamps;
import dev.pitayaflow.backend.community.CommentWatchIntake;
import dev.pitayaflow.backend.credentials.UserCredentialService;
import dev.pitayaflow.backend.watch.CommentWatchDraftGateway.DraftResult;
import dev.pitayaflow.backend.watch.CommentWatchFastPath.RouteDecision;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Creator-only comment watch inbox, batch approval/ignore with 10-second cross-refresh undo,
 * and audience feedback report generator.
 *
 * <p>Authorization &amp; isolation invariants:
 * <ul>
 *   <li>Every endpoint verifies {@code pf_public_video.owner_id == creatorUserId}; non-owners and
 *       missing videos receive the exact same HTTP 404 to prevent existence oracles.</li>
 *   <li>Audience danmu and comments are strictly treated as viewer opinions—feedback reports carry
 *       an explicit disclaimer and never modify factual video segments or interview records.</li>
 * </ul>
 */
@Service
public final class CommentWatchService implements CommentWatchIntake {
    public static final int UNDO_WINDOW_SECONDS = 10;
    public static final int MAX_INTAKE_RETRY_ATTEMPTS = 5;
    private static final int RETRY_BATCH_LIMIT = 20;
    private static final int RETRY_BASE_BACKOFF_SECONDS = 15;
    private static final int RETRY_MAX_BACKOFF_SECONDS = 1800;
    public static final String AUDIENCE_OPINION_DISCLAIMER =
            "以下内容汇总自观众弹幕与评论，仅代表观众观点与疑问，不代表原片事实，不污染视频事实库或个人面试数据。";

    private static final Logger log = LoggerFactory.getLogger(CommentWatchService.class);
    private static final int MAX_ID_LENGTH = 36;
    private static final int MAX_BATCH_KEY_LENGTH = 64;
    private static final int MAX_BATCH_ITEMS = 100;
    private static final int MAX_PRAISE_POOL_SIZE = 20;
    private static final int MAX_TEMPLATE_LENGTH = 200;
    private static final int MAX_REPLY_LENGTH = 1000;
    private static final long DANMU_BUCKET_MS = 10_000L;
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]");
    private static final Pattern QUESTION_TEXT = Pattern.compile(
            "[?？]|请问|请教|什么|为什么|为何|怎么|如何|怎样|能否|是否|哪里|哪个|吗|呢|不懂|没看懂|没听懂|报错|有误|错了");

    private static final Set<String> VALID_LANES = Set.of(
            CommentWatchFastPath.LANE_NEEDS_REPLY,
            CommentWatchFastPath.LANE_PRAISE_FAST,
            CommentWatchFastPath.LANE_CHATTER,
            CommentWatchFastPath.LANE_GUARD_BLOCKED,
            CommentWatchFastPath.LANE_AUTO_IGNORED);
    private static final Set<String> VALID_STATUSES = Set.of(
            "PENDING", "APPROVED", "IGNORED", "BLOCKED", "UNDONE");
    private static final Set<String> VALID_BATCH_ACTIONS = Set.of("APPROVE", "IGNORE");

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final ObjectMapper mapper;
    private final CommentWatchFastPath fastPath;
    private final FeedbackBudgetSelector feedbackBudgetSelector;
    private final Clock clock;
    @Nullable
    private final CommentWatchDraftGateway draftGateway;
    @Nullable
    private final UserCredentialService credentials;
    @Nullable
    private org.springframework.context.ApplicationEventPublisher eventPublisher;

    @Autowired(required = false)
    void setEventPublisher(org.springframework.context.ApplicationEventPublisher eventPublisher) {
        this.eventPublisher = eventPublisher;
    }

    @Autowired
    public CommentWatchService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            CommentWatchFastPath fastPath,
            @Nullable CommentWatchDraftGateway draftGateway,
            @Nullable UserCredentialService credentials,
            @org.springframework.beans.factory.annotation.Value("${pf.creator.feedback.direct-read-budget-chars:24000}")
            int directReadBudgetChars) {
        this(db, transaction, mapper, fastPath, Clock.systemUTC(), draftGateway, credentials, directReadBudgetChars);
    }

    public CommentWatchService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            CommentWatchFastPath fastPath,
            @Nullable CommentWatchDraftGateway draftGateway) {
        this(db, transaction, mapper, fastPath, Clock.systemUTC(), draftGateway, null);
    }

    public CommentWatchService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            CommentWatchFastPath fastPath,
            @Nullable CommentWatchDraftGateway draftGateway,
            @Nullable UserCredentialService credentials) {
        this(db, transaction, mapper, fastPath, Clock.systemUTC(), draftGateway, credentials);
    }

    /** Convenience test constructor without remote draft gateway. */
    public CommentWatchService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            CommentWatchFastPath fastPath) {
        this(db, transaction, mapper, fastPath, Clock.systemUTC(), null, null);
    }

    /** Test constructor allowing a deterministic clock for 10-second undo window tests. */
    public CommentWatchService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            CommentWatchFastPath fastPath,
            Clock clock) {
        this(db, transaction, mapper, fastPath, clock, null, null);
    }

    /** Full test constructor with deterministic clock and explicit draft gateway. */
    public CommentWatchService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            CommentWatchFastPath fastPath,
            Clock clock,
            @Nullable CommentWatchDraftGateway draftGateway) {
        this(db, transaction, mapper, fastPath, clock, draftGateway, null);
    }

    public CommentWatchService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            CommentWatchFastPath fastPath,
            Clock clock,
            @Nullable CommentWatchDraftGateway draftGateway,
            @Nullable UserCredentialService credentials) {
        this(db, transaction, mapper, fastPath, clock, draftGateway, credentials,
                FeedbackBudgetSelector.DEFAULT_DIRECT_READ_BUDGET_CHARS);
    }

    public CommentWatchService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            CommentWatchFastPath fastPath,
            Clock clock,
            @Nullable CommentWatchDraftGateway draftGateway,
            @Nullable UserCredentialService credentials,
            int directReadBudgetChars) {
        this.db = db;
        this.transaction = transaction;
        this.mapper = mapper;
        this.fastPath = fastPath;
        this.feedbackBudgetSelector = new FeedbackBudgetSelector(directReadBudgetChars);
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.draftGateway = draftGateway;
        this.credentials = credentials;
    }

    /**
     * Classify a newly published viewer comment via pure local fast-path rules and persist it into
     * the creator's watch inbox without blocking the caller's HTTP thread on external LLM calls.
     * When {@code NEEDS_REPLY} matches and a remote draft model is configured, stores an immediate
     * {@code TEMPLATE_FALLBACK} draft and enqueues asynchronous drafting into
     * {@code pf_comment_watch_retry} for {@link CommentWatchRetryWorker}.
     */
    @Override
    public void onCommentPublished(
            String videoId,
            long videoOwnerId,
            String commentId,
            long commentAuthorId,
            String body) {
        IntakeOutcome outcome = persistWatchItem(videoId, videoOwnerId, commentId, commentAuthorId, body);
        if (outcome.needsAsyncDraft()) {
            db.update(
                    "INSERT INTO pf_comment_watch_retry("
                            + "comment_id, video_id, attempts, next_retry_at, last_error, resolved_at, claim_token, claim_until) "
                            + "VALUES(?, ?, 0, NOW(3), NULL, NULL, NULL, NULL) "
                            + "ON DUPLICATE KEY UPDATE "
                            + "next_retry_at = NOW(3), resolved_at = NULL, claim_token = NULL, claim_until = NULL, "
                            + "updated_at = NOW(3)",
                    commentId, videoId);
        }
    }

    private record IntakeOutcome(boolean enabled, @Nullable RouteDecision decision, boolean needsAsyncDraft) {}

    private IntakeOutcome persistWatchItem(
            String videoId,
            long videoOwnerId,
            String commentId,
            long commentAuthorId,
            String body) {
        if (commentAuthorId == videoOwnerId) {
            return new IntakeOutcome(false, null, false);
        }
        WatchConfig config = loadConfig(videoOwnerId, videoId);
        if (!config.enabled()) {
            return new IntakeOutcome(false, null, false);
        }
        RouteDecision decision = fastPath.classify(body, config.praiseReplyPool(), config.autoClearChatter());
        String initialStatus = switch (decision.lane()) {
            case CommentWatchFastPath.LANE_GUARD_BLOCKED -> "BLOCKED";
            case CommentWatchFastPath.LANE_AUTO_IGNORED -> "IGNORED";
            default -> "PENDING";
        };
        String draftReply = decision.draftReply();
        String draftSource;
        String modelSlot = null;
        boolean needsAsyncDraft = false;
        if (CommentWatchFastPath.LANE_NEEDS_REPLY.equals(decision.lane())) {
            if (draftGateway != null && (draftGateway.isModelConfigured() || hasCreatorByokModel(videoOwnerId))) {
                DraftResult initial = CommentWatchDraftGateway.templateFallback(
                        decision.primaryReason(), "ASYNC_DRAFT_PENDING");
                draftReply = initial.draftReply().isBlank() ? null : initial.draftReply();
                draftSource = CommentWatchDraftGateway.SOURCE_TEMPLATE_FALLBACK;
                needsAsyncDraft = true;
            } else if (draftGateway != null) {
                DraftResult fallback = CommentWatchDraftGateway.templateFallback(
                        decision.primaryReason(), "MODEL_UNCONFIGURED");
                draftReply = fallback.draftReply().isBlank() ? null : fallback.draftReply();
                draftSource = fallback.draftSource();
            } else {
                draftSource = CommentWatchDraftGateway.SOURCE_NONE;
            }
        } else if (CommentWatchFastPath.LANE_PRAISE_FAST.equals(decision.lane())) {
            draftSource = CommentWatchDraftGateway.SOURCE_TEMPLATE_FALLBACK;
        } else {
            draftSource = CommentWatchDraftGateway.SOURCE_NONE;
        }

        String itemId = UUID.randomUUID().toString();
        String flagsJson = writeJsonList(decision.guardFlags());
        db.update(
                "INSERT INTO pf_comment_watch_item("
                        + "id, video_id, author_id, comment_id, lane, primary_reason, secondary_reason, "
                        + "priority_score, risk_reason, "
                        + "guard_flags_json, draft_reply, draft_source, model_slot, status) "
                        + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE updated_at = updated_at",
                itemId,
                videoId,
                videoOwnerId,
                commentId,
                decision.lane(),
                decision.primaryReason(),
                decision.secondaryReason(),
                decision.priorityScore(),
                decision.riskReason(),
                flagsJson,
                draftReply,
                draftSource,
                modelSlot,
                initialStatus);
        return new IntakeOutcome(true, decision, needsAsyncDraft);
    }

    /**
     * Worker compensation and async-drafting processor for {@code pf_comment_watch_retry}.
     * Atomically claims each due row via {@code claim_token}/{@code claim_until} lease, backfills
     * missing watch items, asynchronously calls {@link CommentWatchDraftGateway} only while the item
     * remains {@code PENDING} and not {@code MANUAL_EDITED}, and backs off on failure up to
     * {@value #MAX_INTAKE_RETRY_ATTEMPTS} attempts.
     */
    public int processRetryQueue() {
        List<Map<String, Object>> due = db.queryForList(
                "SELECT r.comment_id, r.video_id, r.attempts, "
                        + "c.author_id AS comment_author_id, c.body AS comment_body, c.status AS comment_status, "
                        + "v.owner_id AS video_owner_id, v.status AS video_status "
                        + "FROM pf_comment_watch_retry r "
                        + "LEFT JOIN pf_video_comment c ON c.id = r.comment_id AND c.video_id = r.video_id "
                        + "LEFT JOIN pf_public_video v ON v.id = r.video_id "
                        + "WHERE r.resolved_at IS NULL AND r.attempts < ? "
                        + "AND r.next_retry_at <= NOW(3) "
                        + "AND (r.claim_until IS NULL OR r.claim_until < NOW(3)) "
                        + "ORDER BY r.next_retry_at ASC, r.comment_id ASC LIMIT ?",
                MAX_INTAKE_RETRY_ATTEMPTS, RETRY_BATCH_LIMIT);
        int resolved = 0;
        for (Map<String, Object> row : due) {
            String commentId = String.valueOf(row.get("comment_id"));
            String videoId = String.valueOf(row.get("video_id"));
            int attempts = intOrZero(row.get("attempts"));
            String claimToken = UUID.randomUUID().toString();
            int claimed = db.update(
                    "UPDATE pf_comment_watch_retry "
                            + "SET claim_token = ?, claim_until = DATE_ADD(NOW(3), INTERVAL 60 SECOND), updated_at = NOW(3) "
                            + "WHERE comment_id = ? AND resolved_at IS NULL "
                            + "AND next_retry_at <= NOW(3) "
                            + "AND (claim_until IS NULL OR claim_until < NOW(3))",
                    claimToken, commentId);
            if (claimed != 1) {
                continue;
            }
            String commentStatus = row.get("comment_status") == null ? "" : String.valueOf(row.get("comment_status"));
            String videoStatus = row.get("video_status") == null ? "" : String.valueOf(row.get("video_status"));
            long commentAuthorId = longOrZero(row.get("comment_author_id"));
            long videoOwnerId = longOrZero(row.get("video_owner_id"));
            String body = row.get("comment_body") == null ? "" : String.valueOf(row.get("comment_body"));

            if (!"ACTIVE".equals(commentStatus) || !"PUBLISHED".equals(videoStatus)
                    || commentAuthorId <= 0 || videoOwnerId <= 0 || commentAuthorId == videoOwnerId) {
                db.update(
                        "UPDATE pf_comment_watch_retry "
                                + "SET resolved_at = NOW(3), claim_token = NULL, claim_until = NULL, "
                                + "last_error = NULL, updated_at = NOW(3) "
                                + "WHERE comment_id = ? AND claim_token = ? AND resolved_at IS NULL",
                        commentId, claimToken);
                resolved++;
                continue;
            }
            try {
                IntakeOutcome outcome = persistWatchItem(videoId, videoOwnerId, commentId, commentAuthorId, body);
                if (outcome.needsAsyncDraft() && outcome.decision() != null && draftGateway != null
                        && isDraftEligible(commentId, videoId)) {
                    CommentWatchDraftGateway.EndpointOverride override = resolveCreatorByokOverride(videoOwnerId);
                    DraftResult drafted = draftGateway.draftForNeedsReply(
                            videoOwnerId, loadVideoTitleOrNull(videoId),
                            body,
                            outcome.decision().primaryReason(),
                            outcome.decision().secondaryReason(),
                            override);
                    String nextDraft = drafted.draftReply().isBlank() ? null : drafted.draftReply();
                    db.update(
                            "UPDATE pf_comment_watch_item "
                                    + "SET draft_reply = ?, draft_source = ?, model_slot = ?, updated_at = NOW(3) "
                                    + "WHERE comment_id = ? AND video_id = ? "
                                    + "AND status = 'PENDING' AND draft_source <> 'MANUAL_EDITED'",
                            nextDraft, drafted.draftSource(), drafted.modelSlot(), commentId, videoId);
                    int nextAttempts = attempts + 1;
                    if (drafted.isTransientFallback()) {
                        if (nextAttempts < MAX_INTAKE_RETRY_ATTEMPTS) {
                            int retryBackoff = Math.min(RETRY_MAX_BACKOFF_SECONDS,
                                    RETRY_BASE_BACKOFF_SECONDS << Math.min(nextAttempts - 1, 6));
                            db.update("UPDATE pf_comment_watch_retry SET attempts=?, next_retry_at=DATE_ADD(NOW(3), INTERVAL ? SECOND), "
                                            + "claim_token=NULL, claim_until=NULL, last_error=?, updated_at=NOW(3) "
                                            + "WHERE comment_id=? AND claim_token=? AND resolved_at IS NULL",
                                    nextAttempts, retryBackoff, drafted.fallbackReason(), commentId, claimToken);
                            continue;
                        }
                        String exhaustedErr = LogRedactor.redact("RETRY_EXHAUSTED:" + drafted.fallbackReason(), 200);
                        db.update(
                                "UPDATE pf_comment_watch_retry "
                                        + "SET attempts = ?, resolved_at = NOW(3), claim_token = NULL, claim_until = NULL, "
                                        + "last_error = ?, updated_at = NOW(3) "
                                        + "WHERE comment_id = ? AND claim_token = ? AND resolved_at IS NULL",
                                nextAttempts, exhaustedErr, commentId, claimToken);
                        log.warn("comment_watch_retry_exhausted comment_id={} attempts={} reason={}",
                                commentId, nextAttempts, drafted.fallbackReason());
                        continue;
                    }
                }
                db.update(
                        "UPDATE pf_comment_watch_retry "
                                + "SET resolved_at = NOW(3), claim_token = NULL, claim_until = NULL, "
                                + "last_error = NULL, updated_at = NOW(3) "
                                + "WHERE comment_id = ? AND claim_token = ? AND resolved_at IS NULL",
                        commentId, claimToken);
                resolved++;
            } catch (RuntimeException ex) {
                int nextAttempts = attempts + 1;
                int backoffSeconds = Math.min(
                        RETRY_MAX_BACKOFF_SECONDS,
                        RETRY_BASE_BACKOFF_SECONDS << Math.min(nextAttempts - 1, 6));
                String rawMsg = ex.getMessage();
                String summary = (rawMsg == null || rawMsg.isBlank())
                        ? ex.getClass().getSimpleName()
                        : ex.getClass().getSimpleName() + ": " + rawMsg;
                String safeErr = LogRedactor.redact(summary, 200);
                db.update(
                        "UPDATE pf_comment_watch_retry "
                                + "SET attempts = ?, "
                                + "next_retry_at = DATE_ADD(NOW(3), INTERVAL ? SECOND), "
                                + "claim_token = NULL, claim_until = NULL, "
                                + "last_error = ?, updated_at = NOW(3) "
                                + "WHERE comment_id = ? AND claim_token = ? AND resolved_at IS NULL",
                        nextAttempts, backoffSeconds, safeErr, commentId, claimToken);
                log.warn("comment_watch_retry_deferred comment_id={} attempts={} max_attempts={}",
                        commentId, nextAttempts, MAX_INTAKE_RETRY_ATTEMPTS);
            }
        }
        return resolved;
    }

    private boolean hasCreatorByokModel(long creatorId) {
        if (credentials == null || creatorId <= 0) {
            return false;
        }
        return credentials.hasActive(creatorId, UserCredentialService.SCOPE_LLM_AUXILIARY)
                || credentials.hasActive(creatorId, UserCredentialService.SCOPE_LLM_PRIMARY);
    }

    @Nullable
    private CommentWatchDraftGateway.EndpointOverride resolveCreatorByokOverride(long creatorId) {
        if (credentials == null || creatorId <= 0) {
            return null;
        }
        var cred = credentials.resolveActive(creatorId, UserCredentialService.SCOPE_LLM_AUXILIARY)
                .or(() -> credentials.resolveActive(creatorId, UserCredentialService.SCOPE_LLM_PRIMARY));
        if (cred.isEmpty()) {
            return null;
        }
        UserCredentialService.ResolvedCredential resolved = cred.get();
        String endpoint = resolved.baseUrl();
        if (endpoint == null && "deepseek-official".equals(resolved.providerId())) {
            endpoint = UserCredentialService.DEEPSEEK_URL;
        }
        return new CommentWatchDraftGateway.EndpointOverride(
                endpoint,
                resolved.apiKey(),
                resolved.modelName());
    }

    private boolean isDraftEligible(String commentId, String videoId) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT status, draft_source FROM pf_comment_watch_item WHERE comment_id = ? AND video_id = ?",
                commentId, videoId);
        if (rows.isEmpty()) {
            return true;
        }
        Map<String, Object> item = rows.getFirst();
        String status = item.get("status") == null ? "" : String.valueOf(item.get("status"));
        String draftSource = item.get("draft_source") == null ? "" : String.valueOf(item.get("draft_source"));
        return "PENDING".equals(status) && !CommentWatchDraftGateway.SOURCE_MANUAL_EDITED.equals(draftSource);
    }

    /** Regenerate a single pending watch item's reply draft on demand for the owning creator. */
    public Map<String, Object> regenerateDraft(long creatorId, String videoId, String itemId) {
        String cleanVideoId = requireId(videoId);
        String cleanItemId = requireId(itemId);
        Map<String, Object> video = requireOwnedVideo(creatorId, cleanVideoId);
        long sourceVersion = longOrZero(video.get("source_version"));
        String videoTitle = video.get("title") == null ? null : String.valueOf(video.get("title"));

        List<Map<String, Object>> rows = db.queryForList(
                "SELECT i.id, i.comment_id, i.lane, i.primary_reason, i.secondary_reason, i.status, "
                        + "c.body AS comment_body "
                        + "FROM pf_comment_watch_item i "
                        + "JOIN pf_video_comment c ON c.id = i.comment_id AND c.video_id = i.video_id "
                        + "AND c.source_version = ? AND c.status = 'ACTIVE' "
                        + "WHERE i.id = ? AND i.video_id = ? AND i.author_id = ?",
                sourceVersion, cleanItemId, cleanVideoId, creatorId);
        if (rows.size() != 1) {
            throw ApiError.missing();
        }
        Map<String, Object> row = rows.getFirst();
        String lane = String.valueOf(row.get("lane"));
        String status = String.valueOf(row.get("status"));
        if (CommentWatchFastPath.LANE_GUARD_BLOCKED.equals(lane) || "BLOCKED".equals(status)) {
            throw ApiError.conflict("guard-blocked comments cannot generate drafts");
        }
        if (!"PENDING".equals(status)) {
            throw ApiError.conflict("only pending watch items can regenerate draft");
        }

        String primaryReason = row.get("primary_reason") == null ? null : String.valueOf(row.get("primary_reason"));
        String secondaryReason = row.get("secondary_reason") == null ? null : String.valueOf(row.get("secondary_reason"));
        String commentBody = row.get("comment_body") == null ? "" : String.valueOf(row.get("comment_body"));

        DraftResult drafted = draftGateway != null
                ? draftGateway.draftForNeedsReply(creatorId, videoTitle, commentBody, primaryReason, secondaryReason,
                        resolveCreatorByokOverride(creatorId))
                : CommentWatchDraftGateway.templateFallback(primaryReason, "GATEWAY_UNCONFIGURED");
        String nextDraft = drafted.draftReply().isBlank() ? null : drafted.draftReply();

        int updated = db.update(
                "UPDATE pf_comment_watch_item "
                        + "SET draft_reply = ?, draft_source = ?, model_slot = ?, updated_at = CURRENT_TIMESTAMP(3) "
                        + "WHERE id = ? AND video_id = ? AND author_id = ? AND status = 'PENDING'",
                nextDraft, drafted.draftSource(), drafted.modelSlot(), cleanItemId, cleanVideoId, creatorId);
        if (updated != 1) {
            throw ApiError.conflict("watch item state changed concurrently");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("item_id", cleanItemId);
        out.put("video_id", cleanVideoId);
        out.put("comment_id", row.get("comment_id"));
        out.put("lane", lane);
        out.put("draft_reply", nextDraft);
        out.put("draft_source", drafted.draftSource());
        out.put("model_slot", drafted.modelSlot());
        out.put("fallback_reason", drafted.fallbackReason());
        return out;
    }

    @Nullable
    private String loadVideoTitleOrNull(String videoId) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT title FROM pf_public_video WHERE id = ?", videoId);
        if (rows.isEmpty() || rows.getFirst().get("title") == null) {
            return null;
        }
        return String.valueOf(rows.getFirst().get("title"));
    }

    /** Multi-video creator comment-watch portal overview. */
    public Map<String, Object> portal(long creatorId) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT v.id AS video_id, v.title, v.status, v.source_version, "
                        + "COALESCE(cfg.enabled, TRUE) AS enabled, "
                        + "COALESCE(cfg.auto_clear_chatter, FALSE) AS auto_clear_chatter, "
                        + "SUM(CASE WHEN i.status = 'PENDING' THEN 1 ELSE 0 END) AS pending_count, "
                        + "SUM(CASE WHEN i.status = 'PENDING' AND i.lane = 'NEEDS_REPLY' THEN 1 ELSE 0 END) AS needs_reply_count, "
                        + "SUM(CASE WHEN i.status = 'PENDING' AND i.lane = 'PRAISE_FAST' THEN 1 ELSE 0 END) AS praise_fast_count, "
                        + "SUM(CASE WHEN i.status = 'PENDING' AND i.lane = 'CHATTER' THEN 1 ELSE 0 END) AS chatter_count, "
                        + "SUM(CASE WHEN i.lane = 'GUARD_BLOCKED' OR i.status = 'BLOCKED' THEN 1 ELSE 0 END) AS blocked_count, "
                        + "SUM(CASE WHEN i.lane = 'AUTO_IGNORED' THEN 1 ELSE 0 END) AS auto_ignored_count "
                        + "FROM pf_public_video v "
                        + "LEFT JOIN pf_comment_watch_config cfg ON cfg.video_id = v.id AND cfg.author_id = v.owner_id "
                        + "LEFT JOIN pf_video_comment c ON c.video_id = v.id AND c.source_version = v.source_version AND c.status = 'ACTIVE' "
                        + "LEFT JOIN pf_comment_watch_item i ON i.comment_id = c.id AND i.video_id = v.id AND i.author_id = v.owner_id "
                        + "WHERE v.owner_id = ? AND v.status = 'PUBLISHED' "
                        + "GROUP BY v.id, v.title, v.status, v.source_version, cfg.enabled, cfg.auto_clear_chatter, v.created_at "
                        + "ORDER BY v.created_at DESC, v.id DESC LIMIT 100",
                creatorId);

        long totalPending = 0;
        long totalPraiseFast = 0;
        long totalBlocked = 0;
        List<Map<String, Object>> videos = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            long pending = longOrZero(row.get("pending_count"));
            long praiseFast = longOrZero(row.get("praise_fast_count"));
            long blocked = longOrZero(row.get("blocked_count"));
            totalPending += pending;
            totalPraiseFast += praiseFast;
            totalBlocked += blocked;

            Map<String, Object> card = new LinkedHashMap<>();
            card.put("video_id", row.get("video_id"));
            card.put("title", row.get("title"));
            card.put("status", row.get("status"));
            card.put("source_version", longOrZero(row.get("source_version")));
            card.put("enabled", booleanValue(row.get("enabled"), true));
            card.put("auto_clear_chatter", booleanValue(row.get("auto_clear_chatter"), false));
            card.put("pending_count", pending);
            card.put("needs_reply_count", longOrZero(row.get("needs_reply_count")));
            card.put("praise_fast_count", praiseFast);
            card.put("chatter_count", longOrZero(row.get("chatter_count")));
            card.put("blocked_count", blocked);
            card.put("auto_ignored_count", longOrZero(row.get("auto_ignored_count")));
            videos.add(card);
        }

        Map<String, Object> portal = new LinkedHashMap<>();
        portal.put("author_id", creatorId);
        portal.put("total_videos", videos.size());
        portal.put("total_pending", totalPending);
        portal.put("total_praise_fast", totalPraiseFast);
        portal.put("total_blocked", totalBlocked);
        portal.put("videos", videos);
        return portal;
    }

    /** Create or update creator comment-watch settings for one owned video. */
    public Map<String, Object> updateConfig(
            long creatorId,
            String videoId,
            @Nullable Boolean enabled,
            @Nullable Boolean autoClearChatter,
            @Nullable List<String> rawPraiseReplyPool) {
        String cleanVideoId = requireId(videoId);
        requireOwnedVideo(creatorId, cleanVideoId);

        WatchConfig existing = loadConfig(creatorId, cleanVideoId);
        boolean nextEnabled = enabled != null ? enabled : existing.enabled();
        boolean nextAutoClear = autoClearChatter != null ? autoClearChatter : existing.autoClearChatter();
        List<String> nextPool = rawPraiseReplyPool != null
                ? validatePraisePool(rawPraiseReplyPool)
                : existing.praiseReplyPool();
        String poolJson = writeJsonList(nextPool);

        db.update(
                "INSERT INTO pf_comment_watch_config("
                        + "author_id, video_id, enabled, auto_clear_chatter, praise_reply_pool_json, updated_at) "
                        + "VALUES(?, ?, ?, ?, ?, CURRENT_TIMESTAMP(3)) "
                        + "ON DUPLICATE KEY UPDATE enabled=VALUES(enabled), "
                        + "auto_clear_chatter=VALUES(auto_clear_chatter), "
                        + "praise_reply_pool_json=VALUES(praise_reply_pool_json), "
                        + "updated_at=CURRENT_TIMESTAMP(3)",
                creatorId, cleanVideoId, nextEnabled, nextAutoClear, poolJson);

        Map<String, Object> view = new LinkedHashMap<>();
        view.put("video_id", cleanVideoId);
        view.put("author_id", creatorId);
        view.put("enabled", nextEnabled);
        view.put("auto_clear_chatter", nextAutoClear);
        view.put("praise_reply_pool", nextPool);
        return view;
    }

    /** List watch inbox items for an owned video, optionally filtered by lane and status. */
    public Map<String, Object> listItems(
            long creatorId,
            String videoId,
            @Nullable String rawLane,
            @Nullable String rawStatus) {
        String cleanVideoId = requireId(videoId);
        long sourceVersion = longOrZero(requireOwnedVideo(creatorId, cleanVideoId).get("source_version"));

        String lane = normalizeOptionalEnum(rawLane, VALID_LANES, "invalid lane");
        String status = normalizeOptionalEnum(rawStatus, VALID_STATUSES, "invalid status");

        StringBuilder sql = new StringBuilder(
                "SELECT i.id, i.video_id, i.author_id, i.comment_id, i.lane, i.primary_reason, "
                        + "i.secondary_reason, i.priority_score, i.risk_reason, "
                        + "i.guard_flags_json, i.draft_reply, i.draft_source, i.model_slot, "
                        + "i.status, i.batch_key, i.undo_expires_at, i.published_comment_id, i.created_at, i.updated_at, "
                        + "c.body AS comment_body, c.author_id AS comment_author_id, u.username AS comment_author_name "
                        + "FROM pf_comment_watch_item i "
                        + "JOIN pf_video_comment c ON c.id = i.comment_id AND c.video_id = i.video_id AND c.status = 'ACTIVE' "
                        + "LEFT JOIN pf_user u ON u.id = c.author_id "
                        + "WHERE i.author_id = ? AND i.video_id = ? AND c.source_version = ?");
        List<Object> args = new ArrayList<>();
        args.add(creatorId);
        args.add(cleanVideoId);
        args.add(sourceVersion);
        if (lane != null) {
            sql.append(" AND i.lane = ?");
            args.add(lane);
        }
        if (status != null) {
            sql.append(" AND i.status = ?");
            args.add(status);
            sql.append(" ORDER BY i.priority_score DESC, i.created_at DESC, i.id DESC LIMIT 200");
        } else {
            sql.append(" ORDER BY CASE WHEN i.status = 'PENDING' THEN 0 ELSE 1 END ASC, i.priority_score DESC, i.created_at DESC, i.id DESC LIMIT 200");
        }

        List<Map<String, Object>> rows = db.queryForList(sql.toString(), args.toArray());
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("item_id", row.get("id"));
            item.put("video_id", row.get("video_id"));
            item.put("comment_id", row.get("comment_id"));
            item.put("comment_body", row.get("comment_body"));
            item.put("comment_author_id", row.get("comment_author_id") instanceof Number n ? n.longValue() : null);
            item.put("comment_author_name", row.get("comment_author_name"));
            item.put("lane", row.get("lane"));
            item.put("primary_reason", row.get("primary_reason"));
            item.put("secondary_reason", row.get("secondary_reason"));
            item.put("priority_score", row.get("priority_score") instanceof Number n ? n.intValue() : 50);
            item.put("risk_reason", row.get("risk_reason") == null ? "NONE" : row.get("risk_reason"));
            item.put("guard_flags", parseJsonStringList(row.get("guard_flags_json")));
            item.put("draft_reply", row.get("draft_reply"));
            item.put("draft_source", row.get("draft_source") == null
                    ? CommentWatchDraftGateway.SOURCE_NONE
                    : row.get("draft_source"));
            item.put("model_slot", row.get("model_slot"));
            item.put("status", row.get("status"));
            item.put("batch_key", row.get("batch_key"));
            item.put("undo_expires_at", formatTimestamp(row.get("undo_expires_at")));
            item.put("published_comment_id", row.get("published_comment_id"));
            item.put("created_at", formatTimestamp(row.get("created_at")));
            items.add(item);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("video_id", cleanVideoId);
        result.put("source_version", sourceVersion);
        result.put("count", items.size());
        result.put("items", items);
        return result;
    }

    /**
     * Batch approve (publish replies) or batch ignore pending watch items, returning a unique
     * {@code batch_key} with a 10-second cross-refresh undo window.
     */
    public Map<String, Object> executeBatch(
            long creatorId,
            String videoId,
            String rawAction,
            List<String> rawItemIds,
            @Nullable String rawReplyOverride) {
        return executeBatch(creatorId, videoId, rawAction, rawItemIds, rawReplyOverride, null);
    }

    /**
     * Batch approve (with optional per-item {@code reply_overrides} taking precedence over
     * {@code reply_override} and stored {@code draft_reply}) or batch ignore pending watch items.
     */
    public Map<String, Object> executeBatch(
            long creatorId,
            String videoId,
            String rawAction,
            List<String> rawItemIds,
            @Nullable String rawReplyOverride,
            @Nullable Map<String, String> rawReplyOverrides) {
        String cleanVideoId = requireId(videoId);
        String action = normalizeBatchAction(rawAction);
        List<String> itemIds = validateBatchItemIds(rawItemIds);
        String replyOverride = validateOptionalReply(rawReplyOverride);
        Map<String, String> replyOverrides = validateReplyOverrides(rawReplyOverrides);
        Map<String, Object> result = transaction.execute(tx -> {
            long sourceVersion = longOrZero(requireOwnedVideo(creatorId, cleanVideoId).get("source_version"));
            String placeholders = String.join(",", itemIds.stream().map(ignored -> "?").toList());
            List<Object> selectArgs = new ArrayList<>();
            selectArgs.add(creatorId);
            selectArgs.add(cleanVideoId);
            selectArgs.addAll(itemIds);
            selectArgs.add(cleanVideoId);
            selectArgs.add(sourceVersion);

            List<Map<String, Object>> locked = db.queryForList(
                    "SELECT id, comment_id, lane, draft_reply, status "
                            + "FROM pf_comment_watch_item "
                            + "WHERE author_id = ? AND video_id = ? AND id IN (" + placeholders + ") "
                            + "AND comment_id IN (SELECT id FROM pf_video_comment WHERE video_id = ? "
                            + "AND source_version = ? AND status = 'ACTIVE') FOR UPDATE",
                    selectArgs.toArray());

            List<Map<String, Object>> eligible = new ArrayList<>();
            for (Map<String, Object> row : locked) {
                String status = String.valueOf(row.get("status"));
                String lane = String.valueOf(row.get("lane"));
                if ("APPROVE".equals(action) && (CommentWatchFastPath.LANE_GUARD_BLOCKED.equals(lane) || "BLOCKED".equals(status))) {
                    throw ApiError.conflict("guard-blocked comments cannot be batch approved");
                }
                if ("PENDING".equals(status)) {
                    eligible.add(row);
                }
            }
            if (eligible.isEmpty()) {
                throw ApiError.conflict("no pending watch items to process");
            }

            String batchKey = "batch-" + UUID.randomUUID();
            List<String> publishedCommentIds = new ArrayList<>();
            List<Long> notifiedUserIds = new ArrayList<>();

            for (Map<String, Object> item : eligible) {
                String itemId = String.valueOf(item.get("id"));
                if ("APPROVE".equals(action)) {
                    String commentId = String.valueOf(item.get("comment_id"));
                    String existingDraft = item.get("draft_reply") == null ? null : String.valueOf(item.get("draft_reply"));
                    String perItemReply = replyOverrides.get(itemId);
                    String replyText = perItemReply != null
                            ? perItemReply
                            : (replyOverride != null ? replyOverride : existingDraft);
                    if (replyText == null || replyText.isBlank()) {
                        throw ApiError.bad("reply text is required to approve item " + itemId);
                    }
                    List<Map<String, Object>> targetComments = db.queryForList(
                            "SELECT id, author_id, root_id FROM pf_video_comment "
                                    + "WHERE id = ? AND video_id = ? AND status = 'ACTIVE' AND source_version = ? FOR SHARE",
                            commentId, cleanVideoId, sourceVersion);
                    if (targetComments.size() != 1) {
                        throw ApiError.conflict("target comment is no longer active");
                    }
                    Map<String, Object> target = targetComments.getFirst();
                    String rootId = String.valueOf(target.get("root_id"));
                    Long replyToUserId = target.get("author_id") instanceof Number num ? num.longValue() : null;
                    if (replyToUserId != null && replyToUserId != creatorId && !notifiedUserIds.contains(replyToUserId)) {
                        notifiedUserIds.add(replyToUserId);
                    }
                    String publishedCommentId = UUID.randomUUID().toString();
                    db.update(
                            "INSERT INTO pf_video_comment("
                                    + "id, video_id, author_id, parent_id, root_id, reply_to_user_id, body, like_count, status, source_version) "
                                    + "VALUES(?, ?, ?, ?, ?, ?, ?, 0, 'ACTIVE', ?)",
                            publishedCommentId, cleanVideoId, creatorId, commentId, rootId, replyToUserId, replyText, sourceVersion);
                    boolean manuallyEdited = perItemReply != null || replyOverride != null;
                    if (manuallyEdited) {
                        db.update(
                                "UPDATE pf_comment_watch_item "
                                        + "SET status = 'APPROVED', draft_reply = ?, draft_source = ?, model_slot = NULL, "
                                        + "batch_key = ?, undo_expires_at = DATE_ADD(NOW(3), INTERVAL 10 SECOND), "
                                        + "published_comment_id = ?, updated_at = CURRENT_TIMESTAMP(3) "
                                        + "WHERE id = ? AND author_id = ? AND status = 'PENDING'",
                                replyText, CommentWatchDraftGateway.SOURCE_MANUAL_EDITED,
                                batchKey, publishedCommentId, itemId, creatorId);
                    } else {
                        db.update(
                                "UPDATE pf_comment_watch_item "
                                        + "SET status = 'APPROVED', draft_reply = ?, batch_key = ?, "
                                        + "undo_expires_at = DATE_ADD(NOW(3), INTERVAL 10 SECOND), "
                                        + "published_comment_id = ?, updated_at = CURRENT_TIMESTAMP(3) "
                                        + "WHERE id = ? AND author_id = ? AND status = 'PENDING'",
                                replyText, batchKey, publishedCommentId, itemId, creatorId);
                    }
                    publishedCommentIds.add(publishedCommentId);
                } else {
                    db.update(
                            "UPDATE pf_comment_watch_item "
                                    + "SET status = 'IGNORED', batch_key = ?, "
                                    + "undo_expires_at = DATE_ADD(NOW(3), INTERVAL 10 SECOND), "
                                    + "updated_at = CURRENT_TIMESTAMP(3) "
                                    + "WHERE id = ? AND author_id = ? AND status = 'PENDING'",
                            batchKey, itemId, creatorId);
                }
            }

            List<Map<String, Object>> expiryRows = db.queryForList(
                    "SELECT MIN(undo_expires_at) AS undo_expires_at "
                            + "FROM pf_comment_watch_item WHERE batch_key = ? AND author_id = ?",
                    batchKey, creatorId);
            String undoExpiresAtIso = (!expiryRows.isEmpty() && expiryRows.getFirst().get("undo_expires_at") != null)
                    ? UtcTimestamps.format(expiryRows.getFirst().get("undo_expires_at"))
                    : clock.instant().plusSeconds(UNDO_WINDOW_SECONDS).toString();

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("batch_key", batchKey);
            out.put("video_id", cleanVideoId);
            out.put("action", action);
            out.put("affected_count", eligible.size());
            out.put("undo_expires_at", undoExpiresAtIso);
            out.put("undo_window_seconds", UNDO_WINDOW_SECONDS);
            out.put("published_comment_ids", publishedCommentIds);
            out.put("_notified_user_ids", List.copyOf(notifiedUserIds));
            return out;
        });
        Map<String, Object> committed = new LinkedHashMap<>(Objects.requireNonNull(result, "executeBatch transaction returned null"));
        Object rawNotified = committed.remove("_notified_user_ids");
        List<Long> notifiedUsers = rawNotified instanceof List<?> list
                ? list.stream().filter(Number.class::isInstance).map(n -> ((Number) n).longValue()).toList()
                : List.of();
        if ("APPROVE".equals(action)) {
            syncBatchStatsAndNotify(cleanVideoId, creatorId, "APPROVE", notifiedUsers);
        }
        return committed;
    }

    /**
     * Undo a batch approval or ignore within the 10-second cross-refresh window: restores items to
     * {@code PENDING} and logically retracts any replies published in that batch.
     */
    public Map<String, Object> undoBatch(long creatorId, String rawBatchKey) {
        if (rawBatchKey == null || rawBatchKey.isBlank() || rawBatchKey.trim().length() > MAX_BATCH_KEY_LENGTH) {
            throw ApiError.missing();
        }
        String batchKey = rawBatchKey.trim();

        Map<String, Object> result = transaction.execute(tx -> {
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT id, video_id, status, undo_expires_at, published_comment_id, "
                            + "(undo_expires_at IS NOT NULL AND undo_expires_at >= NOW(3)) AS undo_within_window "
                            + "FROM pf_comment_watch_item "
                            + "WHERE batch_key = ? AND author_id = ? FOR UPDATE",
                    batchKey, creatorId);
            if (rows.isEmpty()) {
                throw ApiError.missing();
            }

            List<Map<String, Object>> undoable = new ArrayList<>();
            boolean withinDbWindow = true;
            for (Map<String, Object> row : rows) {
                String status = String.valueOf(row.get("status"));
                if ("APPROVED".equals(status) || "IGNORED".equals(status)) {
                    undoable.add(row);
                    if (!booleanValue(row.get("undo_within_window"), false)) {
                        withinDbWindow = false;
                    }
                }
            }
            if (undoable.isEmpty()) {
                throw ApiError.conflict("batch has already been undone");
            }

            if (!withinDbWindow) {
                throw ApiError.conflict("undo window expired");
            }

            int retractedComments = 0;
            for (Map<String, Object> row : undoable) {
                String itemId = String.valueOf(row.get("id"));
                int restored = db.update(
                        "UPDATE pf_comment_watch_item "
                                + "SET status = 'PENDING', undo_expires_at = NULL, published_comment_id = NULL, "
                                + "updated_at = CURRENT_TIMESTAMP(3) "
                                + "WHERE id = ? AND author_id = ? AND batch_key = ? "
                                + "AND status IN ('APPROVED', 'IGNORED') "
                                + "AND undo_expires_at IS NOT NULL AND undo_expires_at >= NOW(3)",
                        itemId, creatorId, batchKey);
                if (restored != 1) {
                    throw ApiError.conflict("undo window expired");
                }
                Object publishedObj = row.get("published_comment_id");
                if (publishedObj != null && !String.valueOf(publishedObj).isBlank()) {
                    String publishedCommentId = String.valueOf(publishedObj);
                    int updated = db.update(
                            "UPDATE pf_video_comment SET status = 'DELETED', updated_at = CURRENT_TIMESTAMP(3) "
                                    + "WHERE id = ? AND author_id = ? AND status = 'ACTIVE'",
                            publishedCommentId, creatorId);
                    retractedComments += updated;
                }
            }

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("batch_key", batchKey);
            out.put("restored_count", undoable.size());
            out.put("retracted_comment_count", retractedComments);
            out.put("status", "PENDING");
            if (!undoable.isEmpty() && undoable.getFirst().get("video_id") != null) {
                out.put("_video_id", String.valueOf(undoable.getFirst().get("video_id")));
            }
            return out;
        });
        Map<String, Object> undone = Objects.requireNonNull(result, "undoBatch transaction returned null");
        Object vidObj = undone.remove("_video_id");
        if (vidObj != null) {
            syncBatchStatsAndNotify(String.valueOf(vidObj), creatorId, "UNDO", List.of());
        }
        return undone;
    }

    private void syncBatchStatsAndNotify(String videoId, long actorId, String action, List<Long> notifiedUserIds) {
        long currentVersion = 1L;
        try {
            List<Map<String, Object>> vrows = db.queryForList(
                    "SELECT source_version FROM pf_public_video WHERE id=? LIMIT 1", videoId);
            if (!vrows.isEmpty() && vrows.getFirst().get("source_version") instanceof Number n) {
                currentVersion = n.longValue();
            }
            db.update(
                    "UPDATE pf_video_stats SET comment_count = ("
                            + "SELECT COUNT(*) FROM pf_video_comment WHERE video_id=? AND source_version=? AND status='ACTIVE') "
                            + "WHERE video_id=?",
                    videoId, currentVersion, videoId);
        } catch (Exception ignored) {
            // Best-effort projection for partial schema tests.
        }
        if (eventPublisher != null) {
            eventPublisher.publishEvent(new dev.pitayaflow.backend.CommentWatchBatchEvent(
                    videoId, currentVersion, action, actorId, notifiedUserIds));
        }
    }

    /**
     * Aggregate viewer danmu and comments into a timestamped creator feedback report.
     *
     * <p>Strictly reads audience danmu and active comments only; never modifies video facts or
     * personal interview records, and stamps every report with an explicit audience-opinion banner.
     */
    public Map<String, Object> generateFeedbackReport(long creatorId, String videoId) {
        String cleanVideoId = requireId(videoId);
        return Objects.requireNonNull(transaction.execute(tx -> buildFeedbackReport(creatorId, cleanVideoId)));
    }

    private Map<String, Object> buildFeedbackReport(long creatorId, String cleanVideoId) {
        Map<String, Object> video = requireOwnedVideo(creatorId, cleanVideoId);
        String videoTitle = String.valueOf(video.get("title"));
        long sourceVersion = longOrZero(video.get("source_version"));
        long feedbackRevision = longOrZero(video.get("feedback_revision"));
        long durationMs = longOrZero(video.get("duration_ms"));

        List<Map<String, Object>> danmuRows = db.queryForList(
                "SELECT id, playback_ms, sender_id, text_content, created_at "
                        + "FROM pf_video_danmu "
                        + "WHERE video_id = ? AND source_version = ? "
                        + "ORDER BY created_at DESC, id DESC",
                cleanVideoId, sourceVersion);

        // Current read is required even when the caller has already opened an older RR snapshot.
        List<Map<String, Object>> commentRows = db.queryForList(
                "SELECT id, author_id, root_id, like_count, body, status, created_at "
                        + "FROM pf_video_comment "
                        + "WHERE video_id = ? AND source_version = ? "
                        + "ORDER BY created_at DESC, id DESC FOR SHARE",
                cleanVideoId, sourceVersion);
        FeedbackBudgetSelector.Selection selection = feedbackBudgetSelector.select(commentRows, danmuRows, creatorId);
        List<Map<String, Object>> selectedComments = selection.comments().stream()
                .map(LinkedHashMap::new).collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        List<Map<String, Object>> selectedDanmu = selection.danmu().stream()
                .map(LinkedHashMap::new).collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        attachSelectedCommentReplyCounts(cleanVideoId, sourceVersion, selectedComments);

        List<Map<String, Object>> clusters = new ArrayList<>();
        buildDanmuQuestionClusters(selectedDanmu, durationMs, clusters);
        buildCommentQuestionCluster(selectedComments, clusters);

        String summaryMarkdown = renderFeedbackMarkdown(
                videoTitle, sourceVersion, selectedDanmu.size(), selectedComments.size(), clusters);
        String clustersJson = writeJsonObject(clusters);
        String reportId = UUID.randomUUID().toString();
        Instant createdAt = clock.instant();
        String snapshotId = UUID.randomUUID().toString();
        int rawDanmuCount = safeCount("SELECT COUNT(*) FROM pf_video_danmu WHERE video_id=? AND source_version=?",
                cleanVideoId, sourceVersion, danmuRows.size());
        int rawCommentCount = safeCount("SELECT COUNT(*) FROM pf_video_comment WHERE video_id=? AND source_version=?",
                cleanVideoId, sourceVersion, commentRows.size());
        long danmuRevision = 0L;
        try {
            Long revision = db.queryForObject("SELECT danmu_revision FROM pf_video_stats WHERE video_id=?", Long.class, cleanVideoId);
            if (revision != null) danmuRevision = revision;
        } catch (DataAccessException unavailable) {
            log.warn("feedback_snapshot_revision_unavailable video_id={} type={}", cleanVideoId,
                    unavailable.getClass().getSimpleName());
        }
        List<Map<String, Object>> anchors = db.queryForList(
                "SELECT id,start_ms,end_ms,source_type,text_content,origin FROM pf_video_segment "
                        + "WHERE video_id=? AND source_version=? ORDER BY start_ms,id", cleanVideoId, sourceVersion);
        int deduplicatedCount = deduplicatedCount(danmuRows, commentRows);
        String snapshotHash = sha256(clustersJson + "|" + writeJsonObject(anchors) + "|" + feedbackRevision + "|" + danmuRevision);
        persistFeedbackSnapshot(snapshotId, cleanVideoId, sourceVersion, feedbackRevision, danmuRevision,
                snapshotHash, rawDanmuCount, rawCommentCount,
                Math.max(0, rawDanmuCount - selectedDanmu.size()) + Math.max(0, rawCommentCount - selectedComments.size()),
                deduplicatedCount, clustersJson, anchors, selection);

        Map<String, Object> coverage = computeAnchorCoverage(anchors);
        String coverageJson = writeJsonObject(coverage);
        try {
            db.update(
                    "INSERT INTO pf_creator_feedback_report("
                            + "id, video_id, author_id, source_version, total_danmu, total_comments, "
                            + "question_clusters_json, summary_markdown, audience_only, feedback_revision, snapshot_id, selection_mode, coverage_json) "
                            + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, TRUE, ?, ?, ?, ?)",
                    reportId, cleanVideoId, creatorId, sourceVersion, rawDanmuCount, rawCommentCount,
                    clustersJson, summaryMarkdown, feedbackRevision, snapshotId, selection.mode(), coverageJson);
        } catch (DataAccessException legacySchema) {
            db.update(
                    "INSERT INTO pf_creator_feedback_report("
                            + "id, video_id, author_id, source_version, total_danmu, total_comments, "
                            + "question_clusters_json, summary_markdown, audience_only, feedback_revision) "
                            + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, TRUE, ?)",
                    reportId, cleanVideoId, creatorId, sourceVersion, rawDanmuCount, rawCommentCount,
                    clustersJson, summaryMarkdown, feedbackRevision);
        }

        Map<String, Object> reportView = buildReportView(
                reportId,
                cleanVideoId,
                creatorId,
                sourceVersion,
                selectedDanmu.size(),
                selectedComments.size(),
                clusters,
                summaryMarkdown,
                createdAt.toString(),
                feedbackRevision, snapshotId, snapshotHash, deduplicatedCount);
        reportView.put("raw_danmu_count", rawDanmuCount);
        reportView.put("raw_comment_count", rawCommentCount);
        reportView.put("excluded_count", Math.max(0, rawDanmuCount - selectedDanmu.size())
                + Math.max(0, rawCommentCount - selectedComments.size()));
        reportView.put("selection_mode", selection.mode());
        reportView.put("selection_counts", selection.counts());
        reportView.put("excluded_reasons", selection.excludedReasons());
        reportView.put("coverage", coverage);
        reportView.put("video_anchors", anchors);
        return reportView;
    }

    private static Map<String, Object> computeAnchorCoverage(List<Map<String, Object>> anchors) {
        int visualCount = 0;
        int asrCount = 0;
        int manualNarrationCount = 0;
        for (Map<String, Object> row : anchors) {
            String sourceType = String.valueOf(row.getOrDefault("source_type", ""));
            String origin = String.valueOf(row.getOrDefault("origin", ""));
            if ("VISUAL".equalsIgnoreCase(sourceType) || "KEYFRAME".equalsIgnoreCase(origin)
                    || "OCR".equalsIgnoreCase(origin)) {
                visualCount++;
            } else if ("NARRATION".equalsIgnoreCase(sourceType)) {
                if ("ASR".equalsIgnoreCase(origin)) {
                    asrCount++;
                } else {
                    manualNarrationCount++;
                }
            }
        }
        Map<String, Object> coverage = new LinkedHashMap<>();
        coverage.put("visual_sampling", visualCount > 0 ? "SAMPLED" : "UNKNOWN");
        coverage.put("asr_transcript", asrCount > 0 ? "AVAILABLE"
                : (manualNarrationCount > 0 ? "MANUAL_NARRATION_ONLY" : "UNKNOWN"));
        coverage.put("visual_keyframe_count", visualCount);
        coverage.put("asr_segment_count", asrCount);
        coverage.put("manual_narration_count", manualNarrationCount);
        return coverage;
    }

    private void attachSelectedCommentReplyCounts(
            String videoId, long sourceVersion, List<Map<String, Object>> selectedComments) {
        List<String> roots = selectedComments.stream()
                .map(row -> row.get("root_id") == null ? null : String.valueOf(row.get("root_id")))
                .filter(Objects::nonNull)
                .filter(root -> !root.isBlank())
                .distinct()
                .toList();
        if (roots.isEmpty()) return;
        String placeholders = String.join(",", roots.stream().map(root -> "?").toList());
        List<Object> args = new ArrayList<>();
        args.add(videoId);
        args.add(sourceVersion);
        args.addAll(roots);
        List<Map<String, Object>> replies = db.queryForList(
                "SELECT root_id, COUNT(*) AS reply_count FROM pf_video_comment WHERE video_id=? "
                        + "AND source_version=? AND status='ACTIVE' AND root_id IN (" + placeholders + ") "
                        + "GROUP BY root_id", args.toArray());
        Map<String, Object> counts = new LinkedHashMap<>();
        for (Map<String, Object> reply : replies) {
            counts.put(String.valueOf(reply.get("root_id")), reply.get("reply_count"));
        }
        for (Map<String, Object> comment : selectedComments) {
            String root = comment.get("root_id") == null ? "" : String.valueOf(comment.get("root_id"));
            if (!root.isBlank()) comment.put("reply_count", counts.getOrDefault(root, 0));
        }
    }

    /** Retrieve the latest generated audience feedback report for an owned video. */
    public Map<String, Object> latestFeedbackReport(long creatorId, String videoId) {
        String cleanVideoId = requireId(videoId);
        return Objects.requireNonNull(transaction.execute(tx -> readFeedbackReport(creatorId, cleanVideoId)));
    }

    /** Returns a standalone, escaped creator report with a restrictive content-security policy. */
    @SuppressWarnings("unchecked")
    public String feedbackReportHtml(long creatorId, String videoId) {
        Map<String, Object> video = requireOwnedVideo(creatorId, requireId(videoId));
        Map<String, Object> report = latestFeedbackReport(creatorId, videoId);
        StringBuilder html = new StringBuilder("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\">");
        html.append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
                .append("<title>观众反馈报告 · ").append(escapeHtml(String.valueOf(video.get("title"))))
                .append("</title><style>body{font-family:system-ui,sans-serif;max-width:920px;margin:24px auto;padding:0 16px;line-height:1.6}"
                        + ".cluster{border:1px solid #d9dde3;padding:14px;margin:12px 0}"
                        + ".meta{color:#5f6875;font-size:13px}</style></head><body>");
        html.append("<h1>").append(escapeHtml(String.valueOf(video.get("title")))).append(" · 观众反馈报告</h1>")
                .append("<p class=\"meta\">").append(escapeHtml(String.valueOf(report.get("disclaimer")))).append("</p>");
        Object rawClusters = report.get("question_clusters");
        if (rawClusters instanceof List<?> clusters) {
            for (Object rawCluster : clusters) {
                if (!(rawCluster instanceof Map<?, ?> cluster)) continue;
                Object topic = cluster.get("topic");
                Object questionCount = cluster.get("question_count");
                Object participantCount = cluster.get("participant_count");
                html.append("<section class=\"cluster\"><h2>")
                        .append(escapeHtml(String.valueOf(topic == null ? "时间窗口反馈" : topic)))
                        .append("</h2><p class=\"meta\">问题 ")
                        .append(escapeHtml(String.valueOf(questionCount == null ? 0 : questionCount)))
                        .append(" 条，参与者 ").append(escapeHtml(String.valueOf(participantCount == null ? 0 : participantCount)))
                        .append(" 人</p>");
                Object quotes = cluster.get("quotes");
                if (quotes instanceof List<?> quoteList) {
                    for (Object rawQuote : quoteList) {
                        if (rawQuote instanceof Map<?, ?> quote) {
                            html.append("<blockquote>").append(escapeHtml(String.valueOf(quote.get("text"))))
                                    .append("</blockquote>");
                        }
                    }
                }
                html.append("</section>");
            }
        }
        return html.append("</body></html>").toString();
    }

    private Map<String, Object> readFeedbackReport(long creatorId, String cleanVideoId) {
        Map<String, Object> video = requireOwnedVideo(creatorId, cleanVideoId);
        long sourceVersion = longOrZero(video.get("source_version"));
        long feedbackRevision = longOrZero(video.get("feedback_revision"));
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, video_id, author_id, source_version, total_danmu, total_comments, "
                        + "question_clusters_json, summary_markdown, created_at "
                        + "FROM pf_creator_feedback_report "
                        + "WHERE author_id = ? AND video_id = ? AND source_version = ? AND audience_only = TRUE "
                        + "AND feedback_revision = ? ORDER BY created_at DESC, id DESC LIMIT 1 FOR SHARE",
                creatorId, cleanVideoId, sourceVersion, feedbackRevision);
        if (rows.isEmpty()) {
            throw ApiError.missing();
        }
        Map<String, Object> row = rows.getFirst();
        JsonClusterResult parsedClusters = parseJsonClusterList(row.get("question_clusters_json"));
        List<Map<String, Object>> clusters = parsedClusters.items();
        if (parsedClusters.corrupt()) {
            Map<String, Object> corrupt = buildReportView(
                    String.valueOf(row.get("id")),
                    String.valueOf(row.get("video_id")),
                    longOrZero(row.get("author_id")),
                    longOrZero(row.get("source_version")),
                    intOrZero(row.get("total_danmu")),
                    intOrZero(row.get("total_comments")),
                    List.of(),
                    String.valueOf(row.get("summary_markdown")),
                    formatTimestamp(row.get("created_at")),
                    feedbackRevision, null, null, 0);
            corrupt.put("status", "CORRUPT");
            corrupt.put("corruption_reason", "question_clusters_json 解析失败");
            return corrupt;
        }
        Map<String, Object> report = buildReportView(
                String.valueOf(row.get("id")),
                String.valueOf(row.get("video_id")),
                longOrZero(row.get("author_id")),
                longOrZero(row.get("source_version")),
                intOrZero(row.get("total_danmu")),
                intOrZero(row.get("total_comments")),
                clusters,
                String.valueOf(row.get("summary_markdown")),
                formatTimestamp(row.get("created_at")),
                feedbackRevision, null, null, 0);
        attachLatestSnapshot(report, cleanVideoId, sourceVersion, feedbackRevision);
        return report;
    }

    private void attachLatestSnapshot(Map<String, Object> report, String videoId, long sourceVersion, long feedbackRevision) {
        try {
            List<Map<String, Object>> snapshots = db.queryForList(
                    "SELECT snapshot_id,snapshot_hash,raw_danmu_count,raw_comment_count,excluded_count,"
                            + "deduplicated_count,video_anchors_json,status FROM pf_feedback_snapshot "
                            + "WHERE video_id=? AND source_version=? AND feedback_revision=? "
                            + "ORDER BY captured_at DESC LIMIT 1",
                    videoId, sourceVersion, feedbackRevision);
            if (!snapshots.isEmpty()) {
                Map<String, Object> snapshot = snapshots.getFirst();
                report.put("snapshot_id", snapshot.get("snapshot_id"));
                report.put("snapshot_hash", snapshot.get("snapshot_hash"));
                report.put("raw_danmu_count", snapshot.get("raw_danmu_count"));
                report.put("raw_comment_count", snapshot.get("raw_comment_count"));
                report.put("excluded_count", snapshot.get("excluded_count"));
                report.put("deduplicated_count", snapshot.get("deduplicated_count"));
                report.put("video_anchors_json", snapshot.get("video_anchors_json"));
                if ("CORRUPT".equals(snapshot.get("status"))) report.put("status", "CORRUPT");
                try {
                    List<Map<String, Object>> selectionRows = db.queryForList(
                            "SELECT selection_mode,selection_counts_json,coverage_json FROM pf_feedback_snapshot "
                                    + "WHERE snapshot_id=? LIMIT 1", snapshot.get("snapshot_id"));
                    if (!selectionRows.isEmpty()) {
                        Map<String, Object> selection = selectionRows.getFirst();
                        report.put("selection_mode", selection.get("selection_mode"));
                        report.put("selection_counts_json", selection.get("selection_counts_json"));
                        report.put("coverage_json", selection.get("coverage_json"));
                    }
                } catch (DataAccessException legacySchema) {
                    log.debug("feedback_snapshot_selection_columns_unavailable type={}",
                            legacySchema.getClass().getSimpleName());
                }
            }
        } catch (DataAccessException unavailable) {
            log.warn("feedback_snapshot_read_skipped video_id={} type={}", videoId,
                    unavailable.getClass().getSimpleName());
        }
    }

    private record WatchConfig(boolean enabled, boolean autoClearChatter, List<String> praiseReplyPool) {}

    private WatchConfig loadConfig(long creatorId, String videoId) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT enabled, auto_clear_chatter, praise_reply_pool_json "
                        + "FROM pf_comment_watch_config WHERE author_id = ? AND video_id = ?",
                creatorId, videoId);
        if (rows.isEmpty()) {
            return new WatchConfig(true, false, CommentWatchFastPath.DEFAULT_PRAISE_REPLY_POOL);
        }
        Map<String, Object> row = rows.getFirst();
        List<String> pool = parseJsonStringList(row.get("praise_reply_pool_json"));
        if (pool.isEmpty()) {
            pool = CommentWatchFastPath.DEFAULT_PRAISE_REPLY_POOL;
        }
        return new WatchConfig(
                booleanValue(row.get("enabled"), true),
                booleanValue(row.get("auto_clear_chatter"), false),
                pool);
    }

    private Map<String, Object> requireOwnedVideo(long creatorId, String videoId) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, owner_id, title, source_version, feedback_revision, duration_ms, status "
                        + "FROM pf_public_video WHERE id = ? AND owner_id = ? AND status = 'PUBLISHED' FOR SHARE",
                videoId, creatorId);
        if (rows.size() != 1) {
            throw ApiError.missing();
        }
        return rows.getFirst();
    }

    private static void buildDanmuQuestionClusters(
            List<Map<String, Object>> danmuRows,
            long durationMs,
            List<Map<String, Object>> out) {
        Map<Long, DanmuBucket> buckets = new TreeMap<>();
        for (Map<String, Object> row : danmuRows) {
            String text = row.get("text_content") == null ? "" : String.valueOf(row.get("text_content")).strip();
            if (!isQuestionText(text)) {
                continue;
            }
            long playbackMs = Math.max(0L, longOrZero(row.get("playback_ms")));
            long bucketStart = (playbackMs / DANMU_BUCKET_MS) * DANMU_BUCKET_MS;
            DanmuBucket bucket = buckets.computeIfAbsent(bucketStart, DanmuBucket::new);
            bucket.count++;
            bucket.participants.add(longOrZero(row.get("sender_id")));
            bucket.topicCounts.merge(topicOf(text), 1, Integer::sum);
            if (bucket.seenTexts.add(text) && bucket.quotes.size() < 5) {
                Map<String, Object> quote = new LinkedHashMap<>();
                quote.put("playback_ms", playbackMs);
                quote.put("danmu_id", row.get("id"));
                quote.put("timestamp_label", formatClock(playbackMs));
                quote.put("sent_at", formatTimestamp(row.get("created_at")));
                quote.put("text", text);
                bucket.quotes.add(quote);
            }
        }
        for (DanmuBucket bucket : buckets.values()) {
            long endMs = durationMs > 0
                    ? Math.min(bucket.startMs + DANMU_BUCKET_MS, durationMs)
                    : bucket.startMs + DANMU_BUCKET_MS;
            bucket.quotes.sort(Comparator.comparingLong(q -> longOrZero(q.get("playback_ms"))));
            Map<String, Object> cluster = new LinkedHashMap<>();
            cluster.put("source", "DANMU");
            cluster.put("topic", bucket.topicCounts.size() == 1
                    ? bucket.topicCounts.keySet().iterator().next() : "多主题时序反馈");
            cluster.put("topic_counts", bucket.topicCounts);
            cluster.put("start_ms", bucket.startMs);
            cluster.put("end_ms", endMs);
            cluster.put("timestamp_label", formatClock(bucket.startMs) + "-" + formatClock(endMs));
            cluster.put("question_count", bucket.count);
            cluster.put("participant_count", bucket.participants.size());
            cluster.put("quotes", bucket.quotes);
            out.add(cluster);
        }
    }

    private static void buildCommentQuestionCluster(
            List<Map<String, Object>> commentRows,
            List<Map<String, Object>> out) {
        Map<String, CommentTopicBucket> buckets = new LinkedHashMap<>();
        for (Map<String, Object> row : commentRows) {
            String body = row.get("body") == null ? "" : String.valueOf(row.get("body")).strip();
            if (!isQuestionText(body)) {
                continue;
            }
            CommentTopicBucket bucket = buckets.computeIfAbsent(topicOf(body), CommentTopicBucket::new);
            bucket.count++;
            bucket.participants.add(longOrZero(row.get("author_id")));
            if (bucket.seen.add(body) && bucket.quotes.size() < 8) {
                Map<String, Object> quote = new LinkedHashMap<>();
                quote.put("comment_id", row.get("id"));
                quote.put("root_id", row.get("root_id"));
                quote.put("reply_count", row.getOrDefault("reply_count", 0));
                quote.put("like_count", row.get("like_count"));
                quote.put("sent_at", formatTimestamp(row.get("created_at")));
                quote.put("text", body);
                bucket.quotes.add(quote);
            }
        }
        for (CommentTopicBucket bucket : buckets.values()) {
            Map<String, Object> cluster = new LinkedHashMap<>();
            cluster.put("source", "COMMENT");
            cluster.put("topic", bucket.topic);
            cluster.put("question_count", bucket.count);
            cluster.put("participant_count", bucket.participants.size());
            cluster.put("quotes", bucket.quotes);
            out.add(cluster);
        }
    }

    @SuppressWarnings("unchecked")
    private static String renderFeedbackMarkdown(
            String videoTitle,
            long sourceVersion,
            int totalDanmu,
            int totalComments,
            List<Map<String, Object>> clusters) {
        StringBuilder md = new StringBuilder();
        md.append("# 观众反馈报告：").append(videoTitle).append(" (v").append(sourceVersion).append(")\n\n");
        md.append("> **声明**：").append(AUDIENCE_OPINION_DISCLAIMER).append("\n\n");
        md.append("- 当前版本的观众发言，排除作者本人。条目按直读预算或代表性主题聚类选择。弹幕按播放时间分组，评论仅记录发布时间。\n");
        md.append("- 采样范围：弹幕 ").append(totalDanmu).append(" 条，评论 ").append(totalComments).append(" 条\n");
        md.append("- 识别到的观众疑问聚类：").append(clusters.size()).append(" 组\n\n");

        if (clusters.isEmpty()) {
            md.append("当前版本暂未发现明显的弹幕或评论区疑问聚类。\n");
            return md.toString();
        }
        for (Map<String, Object> cluster : clusters) {
            String source = String.valueOf(cluster.get("source"));
            int qCount = intOrZero(cluster.get("question_count"));
            int pCount = intOrZero(cluster.get("participant_count"));
            if ("DANMU".equals(source)) {
                md.append("## [弹幕热点 ").append(cluster.get("timestamp_label")).append("] ");
            } else {
                md.append("## [评论区疑问·").append(cluster.getOrDefault("topic", "主题讨论")).append("] ");
            }
            md.append("共 ").append(qCount).append(" 条疑问（").append(pCount).append(" 位观众）\n");
            Object rawQuotes = cluster.get("quotes");
            if (rawQuotes instanceof List<?> list) {
                for (Object entry : list) {
                    if (entry instanceof Map<?, ?> qMap) {
                        Map<String, Object> q = (Map<String, Object>) qMap;
                        String label = q.get("timestamp_label") != null
                                ? "[" + q.get("timestamp_label") + "] "
                                : "";
                        md.append("- ").append(label).append("「").append(q.get("text")).append("」\n");
                    }
                }
            }
            md.append('\n');
        }
        return md.toString();
    }

    private static Map<String, Object> buildReportView(
            String reportId,
            String videoId,
            long authorId,
            long sourceVersion,
            int totalDanmu,
            int totalComments,
            List<Map<String, Object>> clusters,
            String summaryMarkdown,
            @Nullable String createdAt,
            long feedbackRevision,
            @Nullable String snapshotId,
            @Nullable String snapshotHash,
            int deduplicatedCount) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("report_id", reportId);
        view.put("status", "READY");
        view.put("video_id", videoId);
        view.put("author_id", authorId);
        view.put("source_version", sourceVersion);
        view.put("feedback_revision", feedbackRevision);
        view.put("snapshot_id", snapshotId);
        view.put("snapshot_hash", snapshotHash);
        view.put("deduplicated_count", deduplicatedCount);
        view.put("total_danmu", totalDanmu);
        view.put("total_comments", totalComments);
        view.put("disclaimer", AUDIENCE_OPINION_DISCLAIMER);
        view.put("question_clusters", clusters);
        view.put("summary_markdown", summaryMarkdown);
        view.put("created_at", createdAt);
        return view;
    }

    private static final class DanmuBucket {
        final long startMs;
        int count;
        final Set<Long> participants = new LinkedHashSet<>();
        final Set<String> seenTexts = new LinkedHashSet<>();
        final List<Map<String, Object>> quotes = new ArrayList<>();
        final Map<String, Integer> topicCounts = new LinkedHashMap<>();

        DanmuBucket(long startMs) {
            this.startMs = startMs;
        }
    }

    private static final class CommentTopicBucket {
        final String topic;
        int count;
        final Set<Long> participants = new LinkedHashSet<>();
        final Set<String> seen = new LinkedHashSet<>();
        final List<Map<String, Object>> quotes = new ArrayList<>();

        CommentTopicBucket(String topic) { this.topic = topic; }
    }

    private record JsonClusterResult(List<Map<String, Object>> items, boolean corrupt) {}

    private static boolean isQuestionText(String text) {
        return text != null && !text.isBlank() && QUESTION_TEXT.matcher(text).find();
    }

    private static String formatClock(long ms) {
        long totalSeconds = Math.max(0L, ms / 1000L);
        long minutes = totalSeconds / 60L;
        long seconds = totalSeconds % 60L;
        return String.format(Locale.ROOT, "%02d:%02d", minutes, seconds);
    }

    private static String escapeHtml(String raw) {
        if (raw == null) return "";
        return raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private int deduplicatedCount(List<Map<String, Object>> danmuRows, List<Map<String, Object>> commentRows) {
        Set<String> unique = new LinkedHashSet<>();
        int total = 0;
        for (Map<String, Object> row : danmuRows) {
            total++;
            unique.add("D:" + String.valueOf(row.get("text_content")));
        }
        for (Map<String, Object> row : commentRows) {
            total++;
            unique.add("C:" + String.valueOf(row.get("body")));
        }
        return Math.max(0, total - unique.size());
    }

    private int safeCount(String sql, Object first, Object second, int fallback) {
        try {
            Integer count = db.queryForObject(sql, Integer.class, first, second);
            return count == null ? fallback : Math.max(0, count);
        } catch (DataAccessException unavailable) {
            return fallback;
        }
    }

    private void persistFeedbackSnapshot(
            String snapshotId,
            String videoId,
            long sourceVersion,
            long feedbackRevision,
            long danmuRevision,
            String snapshotHash,
            int rawDanmuCount,
            int rawCommentCount,
            int excludedCount,
            int deduplicatedCount,
            String clustersJson,
            List<Map<String, Object>> anchors,
            FeedbackBudgetSelector.Selection selection) {
        try {
            db.update("INSERT INTO pf_feedback_snapshot(snapshot_id,video_id,source_version,feedback_revision,"
                            + "danmu_revision,snapshot_hash,raw_danmu_count,raw_comment_count,excluded_count,"
                            + "deduplicated_count,clusters_json,video_anchors_json,status,selection_mode,selection_counts_json,coverage_json) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    snapshotId, videoId, sourceVersion, feedbackRevision, danmuRevision, snapshotHash,
                    rawDanmuCount, rawCommentCount, excludedCount, deduplicatedCount, clustersJson,
                    writeJsonObject(anchors), "READY", selection.mode(), writeJsonObject(selection.counts()),
                    writeJsonObject(Map.of("visual_sampling", "UNKNOWN", "asr_transcript", "UNKNOWN")));
        } catch (DataAccessException unavailable) {
            try {
                db.update("INSERT INTO pf_feedback_snapshot(snapshot_id,video_id,source_version,feedback_revision,"
                                + "danmu_revision,snapshot_hash,raw_danmu_count,raw_comment_count,excluded_count,"
                                + "deduplicated_count,clusters_json,video_anchors_json,status) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        snapshotId, videoId, sourceVersion, feedbackRevision, danmuRevision, snapshotHash,
                        rawDanmuCount, rawCommentCount, excludedCount, deduplicatedCount, clustersJson,
                        writeJsonObject(anchors), "READY");
            } catch (DataAccessException legacyUnavailable) {
                log.warn("feedback_snapshot_persist_skipped video_id={} type={}", videoId,
                        legacyUnavailable.getClass().getSimpleName());
            }
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(64);
            for (byte item : digest) out.append(String.format(Locale.ROOT, "%02x", item));
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    private static String topicOf(String body) {
        if (body.contains("报错") || body.contains("错误") || body.contains("异常")) return "错误与排查";
        if (body.contains("怎么") || body.contains("如何") || body.contains("步骤") || body.contains("方法")) return "方法与步骤";
        if (body.contains("为什么") || body.contains("为何") || body.contains("原因")) return "原理与原因";
        if (body.contains("价格") || body.contains("成本") || body.contains("性能") || body.contains("速度")) return "成本与性能";
        if (body.contains("例子") || body.contains("示例") || body.contains("案例")) return "示例与案例";
        return "事实与定义";
    }

    private List<String> validatePraisePool(List<String> rawPool) {
        if (rawPool.size() > MAX_PRAISE_POOL_SIZE) {
            throw ApiError.bad("praise_reply_pool cannot exceed " + MAX_PRAISE_POOL_SIZE + " templates");
        }
        List<String> clean = new ArrayList<>(rawPool.size());
        for (String item : rawPool) {
            if (item == null || item.isBlank()) {
                throw ApiError.bad("praise reply template must be non-blank");
            }
            if (CONTROL_CHARS.matcher(item).find()) {
                throw ApiError.bad("praise reply template contains disallowed control characters");
            }
            String trimmed = item.strip();
            if (trimmed.length() > MAX_TEMPLATE_LENGTH) {
                throw ApiError.bad("praise reply template exceeds " + MAX_TEMPLATE_LENGTH + " characters");
            }
            clean.add(trimmed);
        }
        return clean.isEmpty() ? CommentWatchFastPath.DEFAULT_PRAISE_REPLY_POOL : List.copyOf(clean);
    }

    private static String normalizeBatchAction(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiError.bad("batch action must be APPROVE or IGNORE");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!VALID_BATCH_ACTIONS.contains(normalized)) {
            throw ApiError.bad("batch action must be APPROVE or IGNORE");
        }
        return normalized;
    }

    private static List<String> validateBatchItemIds(@Nullable List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            throw ApiError.bad("item_ids must be non-empty");
        }
        if (raw.size() > MAX_BATCH_ITEMS) {
            throw ApiError.bad("batch size cannot exceed " + MAX_BATCH_ITEMS);
        }
        Set<String> deduped = new LinkedHashSet<>();
        for (String id : raw) {
            if (id == null || id.isBlank() || id.trim().length() > MAX_ID_LENGTH) {
                throw ApiError.bad("invalid watch item id");
            }
            deduped.add(id.trim());
        }
        return List.copyOf(deduped);
    }

    private static Map<String, String> validateReplyOverrides(@Nullable Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, String> cleaned = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : raw.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isBlank() || key.trim().length() > MAX_ID_LENGTH) {
                throw ApiError.bad("invalid watch item id");
            }
            String validated = validateOptionalReply(entry.getValue());
            if (validated != null) {
                cleaned.put(key.trim(), validated);
            }
        }
        return cleaned;
    }

    @Nullable
    private static String validateOptionalReply(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        if (CONTROL_CHARS.matcher(raw).find()) {
            throw ApiError.bad("reply contains disallowed control characters");
        }
        String trimmed = raw.strip();
        if (trimmed.length() > MAX_REPLY_LENGTH) {
            throw ApiError.bad("reply exceeds " + MAX_REPLY_LENGTH + " characters");
        }
        return trimmed;
    }

    @Nullable
    private static String normalizeOptionalEnum(@Nullable String raw, Set<String> allowed, String errorMsg) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!allowed.contains(normalized)) {
            throw ApiError.bad(errorMsg);
        }
        return normalized;
    }

    private static String requireId(@Nullable String raw) {
        if (raw == null || raw.isBlank() || raw.trim().length() > MAX_ID_LENGTH) {
            throw ApiError.missing();
        }
        return raw.trim();
    }

    private String writeJsonList(List<String> values) {
        try {
            return mapper.writeValueAsString(values == null ? List.of() : values);
        } catch (Exception ex) {
            throw new IllegalStateException("failed to serialize json list", ex);
        }
    }

    private String writeJsonObject(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("failed to serialize json payload", ex);
        }
    }

    private List<String> parseJsonStringList(@Nullable Object raw) {
        if (raw == null) return List.of();
        String text = String.valueOf(raw);
        if (text.isBlank()) return List.of();
        try {
            List<String> parsed = mapper.readValue(text, new TypeReference<List<String>>() {});
            return parsed == null ? List.of() : parsed;
        } catch (Exception malformed) {
            log.warn("comment_watch_json_list_malformed type={}", malformed.getClass().getSimpleName());
            return List.of();
        }
    }

    private JsonClusterResult parseJsonClusterList(@Nullable Object raw) {
        if (raw == null) return new JsonClusterResult(List.of(), true);
        String text = String.valueOf(raw);
        if (text.isBlank()) return new JsonClusterResult(List.of(), true);
        try {
            List<Map<String, Object>> parsed = mapper.readValue(
                    text, new TypeReference<List<Map<String, Object>>>() {});
            return new JsonClusterResult(parsed == null ? List.of() : parsed, false);
        } catch (Exception malformed) {
            log.warn("creator_report_clusters_malformed type={}", malformed.getClass().getSimpleName());
            return new JsonClusterResult(List.of(), true);
        }
    }

    @Nullable
    private static Instant parseInstant(@Nullable Object value) {
        if (value == null) return null;
        if (value instanceof Instant instant) return instant;
        if (value instanceof Timestamp ts) return ts.toInstant();
        if (value instanceof LocalDateTime ldt) return ldt.toInstant(ZoneOffset.UTC);
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) return null;
        try {
            return Instant.parse(text);
        } catch (Exception isoFailed) {
            try {
                return LocalDateTime.parse(text.replace(' ', 'T')).toInstant(ZoneOffset.UTC);
            } catch (Exception localFailed) {
                log.warn("watch_timestamp_unparseable type={}", localFailed.getClass().getSimpleName());
                return null;
            }
        }
    }

    @Nullable
    private static String formatTimestamp(@Nullable Object value) {
        Instant parsed = parseInstant(value);
        return parsed != null ? parsed.toString() : (value == null ? null : String.valueOf(value));
    }

    private static int intOrZero(@Nullable Object value) {
        return value instanceof Number num ? num.intValue() : 0;
    }

    private static long longOrZero(@Nullable Object value) {
        return value instanceof Number num ? num.longValue() : 0L;
    }

    private static boolean booleanValue(@Nullable Object value, boolean defaultVal) {
        if (value == null) return defaultVal;
        if (value instanceof Boolean bool) return bool;
        if (value instanceof Number num) return num.intValue() != 0;
        return Boolean.parseBoolean(String.valueOf(value));
    }
}
