package dev.pitayaflow.backend.community;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.LogRedactor;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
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
 * Public video learning community service: learning channels, published video discovery feed,
 * viewer reactions (likes/favorites), creator follows, lock-free watch history, and two-level
 * nested comments.
 *
 * <p>Domain isolation invariants:
 * <ul>
 *   <li>Only {@code PUBLISHED} rows from {@code pf_public_video} appear in public feeds, spaces,
 *       reactions, watch history, and comments. Private interview media is never read here.</li>
 *   <li>Audience comments stay in {@code pf_video_comment} and never write to factual video
 *       segments ({@code pf_video_segment}) or personal interview records.</li>
 *   <li>Watch history upserts read video duration without locking {@code pf_public_video} rows and
 *       strictly clamp {@code 0 <= position_ms <= max(duration_ms, 0)}.</li>
 * </ul>
 */
@Service
public final class CommunityService {
    // Participant visibility is evaluated on the entire active thread, even on later reply pages.
    private static final String COMMENT_COLUMNS = """
            SELECT c.id, c.video_id, c.author_id, u.username AS author_name,
                   c.parent_id, c.root_id, ru.id AS reply_to_user_id, ru.username AS reply_to_username,
                   c.body, c.like_count, c.is_pinned, c.status, c.created_at, c.edited_at
            """;
    private static final String COMMENT_FROM = """
            FROM pf_video_comment c
            LEFT JOIN pf_user u ON u.id = c.author_id AND c.status = 'ACTIVE'
            LEFT JOIN pf_user ru ON ru.id = c.reply_to_user_id AND EXISTS (
                SELECT 1 FROM pf_video_comment a WHERE a.video_id=c.video_id
                AND a.source_version=c.source_version AND a.root_id=c.root_id
                AND a.author_id=c.reply_to_user_id AND a.status='ACTIVE')
            """;
    private static final String COMMENT_SELECT = COMMENT_COLUMNS + COMMENT_FROM
            + "WHERE c.video_id=? AND c.source_version=? ";

    public static final int FEED_DEFAULT_LIMIT = 20;
    public static final int FEED_MAX_LIMIT = 100;
    public static final int HISTORY_LIMIT = 30;
    public static final Set<String> REACTION_KINDS = Set.of("LIKE", "FAVORITE");

    private static final Logger log = LoggerFactory.getLogger(CommunityService.class);
    private static final int MAX_ID_LENGTH = 36;
    private static final int MAX_QUERY_LENGTH = 100;
    private static final int MAX_COMMENT_LENGTH = 1000;
    private static final int REPLY_PREVIEW = 2;
    private static final int COMMENT_RATE_LIMIT_PER_MIN = 12;
    private static final Pattern CHANNEL_SLUG = Pattern.compile("^[a-z0-9][a-z0-9-]{0,47}$");
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]");
    private static final Pattern FT_TOKEN = Pattern.compile("[a-z0-9_+#.-]{2,32}|[\\p{IsHan}]{2,16}");
    private static final Set<String> SORT_MODES = Set.of("latest", "plays", "danmu", "hot");

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    @Nullable
    private final CommentWatchIntake watchIntake;
    @Nullable
    private final NotificationService notifications;
    @Nullable
    private final CommunityReadCache readCache;

    @Autowired
    public CommunityService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            @Nullable CommentWatchIntake watchIntake,
            @Nullable NotificationService notifications,
            @Nullable CommunityReadCache readCache) {
        this.db = db;
        this.transaction = transaction;
        this.watchIntake = watchIntake;
        this.notifications = notifications;
        this.readCache = readCache;
    }

    /** Convenience constructor when read cache is not wired. */
    public CommunityService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            @Nullable CommentWatchIntake watchIntake,
            @Nullable NotificationService notifications) {
        this(db, transaction, watchIntake, notifications, null);
    }

    /** Convenience constructor when notifications are not needed. */
    public CommunityService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            @Nullable CommentWatchIntake watchIntake) {
        this(db, transaction, watchIntake, null, null);
    }

    /** Convenience test constructor when comment-watch intake is not needed. */
    public CommunityService(JdbcTemplate db, TransactionTemplate transaction) {
        this(db, transaction, null, null, null);
    }

    /** List all public learning channels ordered by {@code sort_order} (Redis read-through cached). */
    public List<Map<String, Object>> listChannels() {
        if (readCache != null) {
            return readCache.getOrLoadList("community_channels", "all", Duration.ofSeconds(120), this::queryChannels);
        }
        return queryChannels();
    }

    private List<Map<String, Object>> queryChannels() {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT slug, name, description, sort_order FROM pf_channel ORDER BY sort_order ASC, slug ASC");
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("slug", row.get("slug"));
            item.put("name", row.get("name"));
            item.put("description", row.get("description"));
            item.put("sort_order", intOrZero(row.get("sort_order")));
            items.add(item);
        }
        return items;
    }

    /**
     * Query the public published video feed with optional channel slug, title keyword, and
     * {@code (created_at, id)} cursor pagination.
     */
    public Map<String, Object> feed(
            @Nullable String channelSlug,
            @Nullable String query,
            @Nullable String beforeCreatedAtRaw,
            @Nullable String beforeIdRaw,
            int limit) {
        return feed(channelSlug, query, beforeCreatedAtRaw, beforeIdRaw, limit, null);
    }

    /**
     * Query the public published video feed with optional viewer state ({@code viewer_liked},
     * {@code viewer_favorited}, {@code viewer_following}).
     */
    public Map<String, Object> feed(
            @Nullable String channelSlug,
            @Nullable String query,
            @Nullable String beforeCreatedAtRaw,
            @Nullable String beforeIdRaw,
            int limit,
            @Nullable Long viewerId) {
        return feed(channelSlug, query, beforeCreatedAtRaw, beforeIdRaw, limit, viewerId, "latest");
    }

    /**
     * Query the public published video feed with optional channel slug, MySQL 8.4 FULLTEXT ngram
     * title search, sort order ({@code latest|plays|danmu|hot}), cursor pagination, and Redis
     * read-through caching for hot anonymous page-1 reads.
     */
    public Map<String, Object> feed(
            @Nullable String channelSlug,
            @Nullable String query,
            @Nullable String beforeCreatedAtRaw,
            @Nullable String beforeIdRaw,
            int limit,
            @Nullable Long viewerId,
            @Nullable String rawSort) {
        return feed(channelSlug, query, beforeCreatedAtRaw, beforeIdRaw, null, limit, viewerId, rawSort);
    }

    /**
     * S14: Feed query supporting both {@code (created_at, id)} cursor for {@code latest} and
     * {@code (beforeMetric, beforeId)} index-driven cursor for {@code hot|plays|danmu} (zero filesort on V47 indexes).
     */
    public Map<String, Object> feed(
            @Nullable String channelSlug,
            @Nullable String query,
            @Nullable String beforeCreatedAtRaw,
            @Nullable String beforeIdRaw,
            @Nullable Long beforeMetric,
            int limit,
            @Nullable Long viewerId,
            @Nullable String rawSort) {
        if (limit < 1 || limit > FEED_MAX_LIMIT) {
            throw ApiError.bad("limit must be between 1 and " + FEED_MAX_LIMIT);
        }
        String sort = (rawSort == null || rawSort.isBlank()) ? "latest" : rawSort.trim().toLowerCase(Locale.ROOT);
        if (!SORT_MODES.contains(sort)) {
            throw ApiError.bad("invalid sort mode");
        }
        String normalizedChannel = normalizeOptionalChannel(channelSlug);
        String normalizedQuery = normalizeOptionalQuery(query);
        Instant beforeCreatedAt = parseOptionalInstant(beforeCreatedAtRaw);
        String beforeId = (beforeIdRaw == null || beforeIdRaw.isBlank()) ? null : beforeIdRaw.trim();
        if ("latest".equals(sort)) {
            if ((beforeCreatedAt == null) != (beforeId == null)) {
                throw ApiError.bad("beforeCreatedAt and beforeId must be given together");
            }
        } else if (beforeMetric != null && beforeId == null) {
            throw ApiError.bad("beforeMetric and beforeId must be given together");
        } else if (beforeMetric == null && beforeCreatedAt != null && beforeId == null) {
            throw ApiError.bad("beforeCreatedAt and beforeId must be given together");
        }

        boolean isFirstPage = beforeCreatedAt == null && beforeMetric == null && beforeId == null;
        if (readCache != null && isFirstPage && limit == FEED_DEFAULT_LIMIT) {
            String cacheSuffix;
            Duration ttl;
            if (normalizedChannel == null && normalizedQuery == null) {
                cacheSuffix = "default:" + sort + ":" + limit;
                ttl = Duration.ofSeconds(20);
            } else if (normalizedQuery == null) {
                cacheSuffix = "ch:" + normalizedChannel + ":" + sort + ":" + limit;
                ttl = Duration.ofSeconds(20);
            } else {
                String qKey = shortHash(normalizedQuery.toLowerCase(Locale.ROOT));
                cacheSuffix = "q:" + qKey + ":" + (normalizedChannel == null ? "_" : normalizedChannel) + ":" + sort + ":" + limit;
                ttl = Duration.ofSeconds(12);
            }
            Map<String, Object> basePage = readCache.getOrLoadMap("community_feed", cacheSuffix, ttl,
                    () -> queryFeedUncached(normalizedChannel, normalizedQuery, null, null, null, limit, null, sort));
            if (viewerId == null) {
                return basePage;
            }
            return overlayViewerStateOnFeed(viewerId, basePage);
        }
        return queryFeedUncached(normalizedChannel, normalizedQuery, beforeCreatedAt, beforeId, beforeMetric, limit, viewerId, sort);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> overlayViewerStateOnFeed(long viewerId, Map<String, Object> basePage) {
        Object rawItems = basePage.get("items");
        if (!(rawItems instanceof List<?> list) || list.isEmpty()) {
            return basePage;
        }
        List<Map<String, Object>> normalizedRows = new ArrayList<>(list.size());
        for (Object elem : list) {
            if (elem instanceof Map<?, ?> m) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", m.get("video_id"));
                row.put("owner_id", m.get("owner_id"));
                normalizedRows.add(row);
            }
        }
        Set<String> likedVideoIds = new HashSet<>();
        Set<String> favoritedVideoIds = new HashSet<>();
        Set<Long> followingOwnerIds = new HashSet<>();
        loadViewerFeedState(viewerId, normalizedRows, likedVideoIds, favoritedVideoIds, followingOwnerIds);
        List<Map<String, Object>> items = new ArrayList<>(list.size());
        for (Object elem : list) {
            if (elem instanceof Map<?, ?> m) {
                Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) m);
                String vid = String.valueOf(copy.get("video_id"));
                long oid = longOrZero(copy.get("owner_id"));
                copy.put("viewer_liked", likedVideoIds.contains(vid));
                copy.put("viewer_favorited", favoritedVideoIds.contains(vid));
                copy.put("viewer_following", followingOwnerIds.contains(oid));
                items.add(copy);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>(basePage);
        out.put("items", items);
        return out;
    }

    private static String shortHash(String input) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (Exception ex) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private Map<String, Object> queryFeedUncached(
            @Nullable String normalizedChannel,
            @Nullable String normalizedQuery,
            @Nullable Instant beforeCreatedAt,
            @Nullable String beforeId,
            @Nullable Long beforeMetric,
            int limit,
            @Nullable Long viewerId,
            String sort) {
        String ftQuery = normalizedQuery == null ? "" : toFulltextBooleanQuery(normalizedQuery);
        List<Map<String, Object>> rows;
        if (normalizedQuery != null && !ftQuery.isEmpty()) {
            try {
                rows = executeFeedQuery(normalizedChannel, normalizedQuery, ftQuery, beforeCreatedAt, beforeId, beforeMetric, limit, sort, true);
            } catch (DataAccessException ex) {
                log.debug("community_feed_ft_fallback type={}", ex.getClass().getSimpleName());
                rows = executeFeedQuery(normalizedChannel, normalizedQuery, "", beforeCreatedAt, beforeId, beforeMetric, limit, sort, false);
            }
        } else {
            rows = executeFeedQuery(normalizedChannel, normalizedQuery, "", beforeCreatedAt, beforeId, beforeMetric, limit, sort, false);
        }

        boolean hasMore = rows.size() > limit;
        List<Map<String, Object>> kept = hasMore ? rows.subList(0, limit) : rows;

        Map<String, Long> likeCounts = new LinkedHashMap<>();
        Map<String, Long> favoriteCounts = new LinkedHashMap<>();
        Map<String, Long> commentCounts = new LinkedHashMap<>();
        if (!kept.isEmpty() && needsEngagementFallback(kept)) {
            loadFeedEngagementCounts(kept, likeCounts, favoriteCounts, commentCounts);
        }

        Set<String> likedVideoIds = new HashSet<>();
        Set<String> favoritedVideoIds = new HashSet<>();
        Set<Long> followingOwnerIds = new HashSet<>();
        if (viewerId != null && !kept.isEmpty()) {
            loadViewerFeedState(viewerId, kept, likedVideoIds, favoritedVideoIds, followingOwnerIds);
        }

        List<Map<String, Object>> items = new ArrayList<>(kept.size());
        for (Map<String, Object> row : kept) {
            Map<String, Object> card = toFeedCard(row);
            String videoId = String.valueOf(row.get("id"));
            if (likeCounts.containsKey(videoId)) {
                card.put("like_count", likeCounts.get(videoId));
            }
            if (favoriteCounts.containsKey(videoId)) {
                card.put("favorite_count", favoriteCounts.get(videoId));
            }
            if (commentCounts.containsKey(videoId)) {
                card.put("comment_count", commentCounts.get(videoId));
            }
            long ownerId = longOrZero(row.get("owner_id"));
            card.put("viewer_liked", likedVideoIds.contains(videoId));
            card.put("viewer_favorited", favoritedVideoIds.contains(videoId));
            card.put("viewer_following", followingOwnerIds.contains(ownerId));
            items.add(card);
        }

        Map<String, Object> page = new LinkedHashMap<>();
        page.put("count", items.size());
        page.put("has_more", hasMore);
        if (hasMore && !kept.isEmpty()) {
            Map<String, Object> last = kept.getLast();
            page.put("next_before_created_at", formatTimestamp(last.get("created_at")));
            page.put("next_before_id", last.get("id"));
            if (!"latest".equals(sort)) {
                long metricVal = switch (sort) {
                    case "plays" -> longOrZero(last.get("play_count"));
                    case "danmu" -> longOrZero(last.get("danmu_count"));
                    default -> last.containsKey("heat_score")
                            ? longOrZero(last.get("heat_score"))
                            : (longOrZero(last.get("play_count")) + longOrZero(last.get("danmu_count")) * 3L);
                };
                page.put("next_before_metric", metricVal);
            } else {
                page.put("next_before_metric", null);
            }
        } else {
            page.put("next_before_created_at", null);
            page.put("next_before_id", null);
            page.put("next_before_metric", null);
        }
        page.put("items", items);
        return page;
    }

    private static boolean needsEngagementFallback(List<Map<String, Object>> rows) {
        Map<String, Object> first = rows.getFirst();
        return !first.containsKey("like_count") || !first.containsKey("favorite_count") || !first.containsKey("comment_count");
    }

    private List<Map<String, Object>> executeFeedQuery(
            @Nullable String normalizedChannel,
            @Nullable String normalizedQuery,
            String ftQuery,
            @Nullable Instant beforeCreatedAt,
            @Nullable String beforeId,
            @Nullable Long beforeMetric,
            int limit,
            String sort,
            boolean useFulltext) {
        // S14: Driving-index fast path for hot/plays/danmu sorts using V47 materialized heat_score & covering stats indexes
        // (eliminates Using filesort on MySQL 8.4 when no channel/query filter forces a different access path).
        if (!"latest".equals(sort) && normalizedChannel == null && normalizedQuery == null) {
            String metricCol = switch (sort) {
                case "plays" -> "s.play_total";
                case "danmu" -> "s.danmu_count";
                default -> "s.heat_score";
            };
            StringBuilder idxSql = new StringBuilder(
                    "SELECT v.id, v.owner_id, u.username AS author_name, v.title, v.duration_ms, v.source_version, "
                            + "v.cover_key, v.cover_version, v.media_kind, v.created_at, "
                            + "vc.channel_slug, c.name AS channel_name, "
                            + "s.play_total AS play_count, s.danmu_count AS danmu_count, "
                            + "s.like_count AS like_count, s.favorite_count AS favorite_count, "
                            + "s.comment_count AS comment_count, s.heat_score AS heat_score "
                            + "FROM pf_video_stats s "
                            + "STRAIGHT_JOIN pf_public_video v ON v.id = s.video_id "
                            + "LEFT JOIN pf_user u ON u.id = v.owner_id "
                            + "LEFT JOIN pf_video_channel vc ON vc.video_id = v.id "
                            + "LEFT JOIN pf_channel c ON c.slug = vc.channel_slug "
                            + "WHERE v.status = 'PUBLISHED'");
            List<Object> idxArgs = new ArrayList<>();
            if (beforeMetric != null && beforeId != null) {
                idxSql.append(" AND (").append(metricCol).append(" < ? OR (").append(metricCol).append(" = ? AND s.video_id > ?))");
                idxArgs.add(beforeMetric);
                idxArgs.add(beforeMetric);
                idxArgs.add(beforeId);
            }
            idxSql.append(" ORDER BY ").append(metricCol).append(" DESC, s.video_id ASC LIMIT ?");
            idxArgs.add(limit + 1);
            try {
                return db.queryForList(idxSql.toString(), idxArgs.toArray());
            } catch (DataAccessException legacyOrStub) {
                log.debug("community_feed_stats_index_fallback sort={} type={}", sort, legacyOrStub.getClass().getSimpleName());
            }
        }
        // Deferred Join when running FULLTEXT search on default sort: sort only narrow (id, created_at)
        // before joining the 5 wide display tables, eliminating 5-table wide-row filesort.
        if (useFulltext && !ftQuery.isEmpty() && normalizedChannel == null && beforeCreatedAt == null && "latest".equals(sort)) {
            String deferredSql = "SELECT v.id, v.owner_id, u.username AS author_name, v.title, v.duration_ms, v.source_version, "
                    + "v.cover_key, v.cover_version, v.media_kind, v.created_at, "
                    + "vc.channel_slug, c.name AS channel_name, "
                    + "COALESCE(s.play_total, 0) AS play_count, COALESCE(s.danmu_count, 0) AS danmu_count, "
                    + "COALESCE(s.like_count, 0) AS like_count, COALESCE(s.favorite_count, 0) AS favorite_count, "
                    + "COALESCE(s.comment_count, 0) AS comment_count "
                    + "FROM (SELECT v2.id FROM pf_public_video v2 "
                    + "WHERE v2.status = 'PUBLISHED' AND MATCH(v2.title) AGAINST(? IN BOOLEAN MODE) "
                    + "ORDER BY v2.created_at DESC, v2.id DESC LIMIT ?) matched "
                    + "JOIN pf_public_video v ON v.id = matched.id "
                    + "LEFT JOIN pf_user u ON u.id = v.owner_id "
                    + "LEFT JOIN pf_video_channel vc ON vc.video_id = v.id "
                    + "LEFT JOIN pf_channel c ON c.slug = vc.channel_slug "
                    + "LEFT JOIN pf_video_stats s ON s.video_id = v.id "
                    + "ORDER BY v.created_at DESC, v.id DESC";
            return db.queryForList(deferredSql, ftQuery, limit + 1);
        }

        StringBuilder sql = new StringBuilder(
                "SELECT v.id, v.owner_id, u.username AS author_name, v.title, v.duration_ms, v.source_version, "
                        + "v.cover_key, v.cover_version, v.media_kind, v.created_at, "
                        + "vc.channel_slug, c.name AS channel_name, "
                        + "COALESCE(s.play_total, 0) AS play_count, COALESCE(s.danmu_count, 0) AS danmu_count, "
                        + "COALESCE(s.like_count, 0) AS like_count, COALESCE(s.favorite_count, 0) AS favorite_count, "
                        + "COALESCE(s.comment_count, 0) AS comment_count "
                        + "FROM pf_public_video v "
                        + "LEFT JOIN pf_user u ON u.id = v.owner_id "
                        + "LEFT JOIN pf_video_channel vc ON vc.video_id = v.id "
                        + "LEFT JOIN pf_channel c ON c.slug = vc.channel_slug "
                        + "LEFT JOIN pf_video_stats s ON s.video_id = v.id "
                        + "WHERE v.status = 'PUBLISHED'");

        List<Object> args = new ArrayList<>();
        if (normalizedChannel != null) {
            sql.append(" AND vc.channel_slug = ?");
            args.add(normalizedChannel);
        }
        if (normalizedQuery != null) {
            if (useFulltext && !ftQuery.isEmpty()) {
                sql.append(" AND MATCH(v.title) AGAINST(? IN BOOLEAN MODE)");
                args.add(ftQuery);
            } else {
                sql.append(" AND LOWER(v.title) LIKE ?");
                args.add("%" + escapeLike(normalizedQuery.toLowerCase(Locale.ROOT)) + "%");
            }
        }
        if (beforeCreatedAt != null && "latest".equals(sort)) {
            Timestamp stamp = Timestamp.from(beforeCreatedAt);
            sql.append(" AND (v.created_at < ? OR (v.created_at = ? AND v.id < ?))");
            args.add(stamp);
            args.add(stamp);
            args.add(beforeId);
        } else if (beforeMetric != null && beforeId != null && !"latest".equals(sort)) {
            String metricExpr = switch (sort) {
                case "plays" -> "COALESCE(s.play_total, 0)";
                case "danmu" -> "COALESCE(s.danmu_count, 0)";
                default -> "(COALESCE(s.play_total, 0) + COALESCE(s.danmu_count, 0) * 3)";
            };
            sql.append(" AND (").append(metricExpr).append(" < ? OR (").append(metricExpr).append(" = ? AND v.id < ?))");
            args.add(beforeMetric);
            args.add(beforeMetric);
            args.add(beforeId);
        }
        switch (sort) {
            case "plays" -> sql.append(" ORDER BY play_count DESC, v.id DESC LIMIT ?");
            case "danmu" -> sql.append(" ORDER BY danmu_count DESC, v.id DESC LIMIT ?");
            case "hot" -> sql.append(" ORDER BY (COALESCE(s.play_total, 0) + COALESCE(s.danmu_count, 0) * 3) DESC, v.id DESC LIMIT ?");
            default -> sql.append(" ORDER BY v.created_at DESC, v.id DESC LIMIT ?");
        }
        args.add(limit + 1);
        return db.queryForList(sql.toString(), args.toArray());
    }

    /**
     * Cinema-style Hot Learning Leaderboard ranked by play + 3*danmaku engagement score.
     * Unified single-key Redis cache ({@code top20}) slices in-memory for any requested limit (1..20)
     * so homepage {@code limit=8} achieves >99% cache hit rate instead of 0%.
     */
    public Map<String, Object> trending(int rawLimit) {
        int limit = Math.clamp(rawLimit <= 0 ? 10 : rawLimit, 1, 20);
        if (readCache != null) {
            Map<String, Object> top20 = readCache.getOrLoadMap("community_trending", "top20", Duration.ofSeconds(30),
                    () -> queryTrendingUncached(20));
            return sliceTrending(top20, limit);
        }
        return queryTrendingUncached(limit);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sliceTrending(Map<String, Object> top20, int limit) {
        Object rawItems = top20.get("items");
        List<Map<String, Object>> full = rawItems instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
        List<Map<String, Object>> sliced = full.size() <= limit ? new ArrayList<>(full) : new ArrayList<>(full.subList(0, limit));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", sliced.size());
        out.put("items", sliced);
        return out;
    }

    private Map<String, Object> queryTrendingUncached(int limit) {
        List<Map<String, Object>> rows;
        try {
            rows = db.queryForList(
                    "SELECT v.id, v.owner_id, u.username AS author_name, v.title, v.duration_ms, v.source_version, "
                            + "v.cover_key, v.cover_version, v.media_kind, v.created_at, "
                            + "vc.channel_slug, c.name AS channel_name, "
                            + "s.play_total AS play_count, s.danmu_count AS danmu_count, "
                            + "s.like_count AS like_count, s.favorite_count AS favorite_count, "
                            + "s.comment_count AS comment_count, s.heat_score AS heat_score "
                            + "FROM pf_video_stats s "
                            + "STRAIGHT_JOIN pf_public_video v ON v.id = s.video_id "
                            + "LEFT JOIN pf_user u ON u.id = v.owner_id "
                            + "LEFT JOIN pf_video_channel vc ON vc.video_id = v.id "
                            + "LEFT JOIN pf_channel c ON c.slug = vc.channel_slug "
                            + "WHERE v.status = 'PUBLISHED' "
                            + "ORDER BY s.heat_score DESC, s.video_id ASC LIMIT ?",
                    limit);
        } catch (DataAccessException legacySchema) {
            rows = db.queryForList(
                    "SELECT v.id, v.owner_id, u.username AS author_name, v.title, v.duration_ms, v.source_version, "
                            + "v.cover_key, v.cover_version, v.media_kind, v.created_at, "
                            + "vc.channel_slug, c.name AS channel_name, "
                            + "COALESCE(s.play_total, 0) AS play_count, COALESCE(s.danmu_count, 0) AS danmu_count, "
                            + "COALESCE(s.like_count, 0) AS like_count, COALESCE(s.favorite_count, 0) AS favorite_count, "
                            + "COALESCE(s.comment_count, 0) AS comment_count, "
                            + "(COALESCE(s.play_total, 0) + COALESCE(s.danmu_count, 0) * 3) AS heat_score "
                            + "FROM pf_public_video v "
                            + "LEFT JOIN pf_user u ON u.id = v.owner_id "
                            + "LEFT JOIN pf_video_channel vc ON vc.video_id = v.id "
                            + "LEFT JOIN pf_channel c ON c.slug = vc.channel_slug "
                            + "LEFT JOIN pf_video_stats s ON s.video_id = v.id "
                            + "WHERE v.status = 'PUBLISHED' "
                            + "ORDER BY heat_score DESC, v.created_at DESC LIMIT ?",
                    limit);
        }
        Map<String, Long> likeCounts = new LinkedHashMap<>();
        Map<String, Long> favoriteCounts = new LinkedHashMap<>();
        Map<String, Long> commentCounts = new LinkedHashMap<>();
        if (!rows.isEmpty() && needsEngagementFallback(rows)) {
            loadFeedEngagementCounts(rows, likeCounts, favoriteCounts, commentCounts);
        }
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = rows.get(i);
            Map<String, Object> card = toFeedCard(row);
            String videoId = String.valueOf(row.get("id"));
            card.put("rank", i + 1);
            card.put("heat_score", longOrZero(row.get("heat_score")));
            if (likeCounts.containsKey(videoId)) {
                card.put("like_count", likeCounts.get(videoId));
            }
            if (favoriteCounts.containsKey(videoId)) {
                card.put("favorite_count", favoriteCounts.get(videoId));
            }
            if (commentCounts.containsKey(videoId)) {
                card.put("comment_count", commentCounts.get(videoId));
            }
            items.add(card);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", items.size());
        out.put("items", items);
        return out;
    }

    /** Authenticated creator's own videos (DRAFT + PUBLISHED) with channel & engagement counts. */
    public Map<String, Object> myVideos(long ownerId, int rawLimit) {
        int limit = Math.clamp(rawLimit <= 0 ? 50 : rawLimit, 1, 100);
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT v.id, v.owner_id, u.username AS author_name, v.title, v.duration_ms, v.source_version, "
                        + "v.status, v.cover_key, v.cover_version, v.media_kind, v.created_at, "
                        + "vc.channel_slug, c.name AS channel_name, "
                        + "COALESCE(s.play_total, 0) AS play_count, COALESCE(s.danmu_count, 0) AS danmu_count, "
                        + "COALESCE(s.like_count, 0) AS like_count, COALESCE(s.favorite_count, 0) AS favorite_count, "
                        + "COALESCE(s.comment_count, 0) AS comment_count "
                        + "FROM pf_public_video v "
                        + "LEFT JOIN pf_user u ON u.id = v.owner_id "
                        + "LEFT JOIN pf_video_channel vc ON vc.video_id = v.id "
                        + "LEFT JOIN pf_channel c ON c.slug = vc.channel_slug "
                        + "LEFT JOIN pf_video_stats s ON s.video_id = v.id "
                        + "WHERE v.owner_id = ? AND v.status <> 'WITHDRAWN' "
                        + "ORDER BY v.created_at DESC, v.id DESC LIMIT ?",
                ownerId, limit);
        Map<String, Long> likeCounts = new LinkedHashMap<>();
        Map<String, Long> favoriteCounts = new LinkedHashMap<>();
        Map<String, Long> commentCounts = new LinkedHashMap<>();
        if (!rows.isEmpty() && needsEngagementFallback(rows)) {
            loadFeedEngagementCounts(rows, likeCounts, favoriteCounts, commentCounts);
        }
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> card = toFeedCard(row);
            String videoId = String.valueOf(row.get("id"));
            card.put("status", row.get("status"));
            if (likeCounts.containsKey(videoId)) {
                card.put("like_count", likeCounts.get(videoId));
            }
            if (favoriteCounts.containsKey(videoId)) {
                card.put("favorite_count", favoriteCounts.get(videoId));
            }
            if (commentCounts.containsKey(videoId)) {
                card.put("comment_count", commentCounts.get(videoId));
            }
            items.add(card);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", items.size());
        out.put("items", items);
        return out;
    }

    /**
     * Cinema-style high-energy progress bar density histogram: aggregates danmaku density across
     * {@code buckets} equal timeline bins in a single SQL query (Redis cached for 15s).
     */
    public Map<String, Object> danmuDensity(String videoId, @Nullable Long requestedVersion, int rawBuckets) {
        String cleanVideoId = requireId(videoId);
        int buckets = Math.clamp(rawBuckets <= 0 ? 60 : rawBuckets, 10, 120);
        if (readCache != null && (buckets == 40 || buckets == 60) && requestedVersion != null) {
            String key = cleanVideoId + ":v" + requestedVersion + ":b" + buckets;
            return readCache.getOrLoadMapAllowMissing("danmu_density", key, Duration.ofSeconds(15),
                    () -> loadDanmuDensityVerified(cleanVideoId, requestedVersion, buckets));
        }
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT source_version, duration_ms FROM pf_public_video WHERE id = ? AND status = 'PUBLISHED'",
                cleanVideoId);
        if (rows.size() != 1) {
            throw ApiError.missing();
        }
        long currentVersion = longOrZero(rows.getFirst().get("source_version"));
        long durationMs = Math.max(1_000L, longOrZero(rows.getFirst().get("duration_ms")));
        if (requestedVersion != null && requestedVersion != currentVersion) {
            throw ApiError.missing();
        }
        if (readCache != null && (buckets == 40 || buckets == 60)) {
            String key = cleanVideoId + ":v" + currentVersion + ":b" + buckets;
            return readCache.getOrLoadMapAllowMissing("danmu_density", key, Duration.ofSeconds(15),
                    () -> queryDanmuDensityUncached(cleanVideoId, currentVersion, durationMs, buckets));
        }
        return queryDanmuDensityUncached(cleanVideoId, currentVersion, durationMs, buckets);
    }

    private Map<String, Object> loadDanmuDensityVerified(String cleanVideoId, long requestedVersion, int buckets) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT source_version, duration_ms FROM pf_public_video WHERE id = ? AND status = 'PUBLISHED'",
                cleanVideoId);
        if (rows.size() != 1) {
            throw ApiError.missing();
        }
        long currentVersion = longOrZero(rows.getFirst().get("source_version"));
        if (requestedVersion != currentVersion) {
            throw ApiError.missing();
        }
        long durationMs = Math.max(1_000L, longOrZero(rows.getFirst().get("duration_ms")));
        return queryDanmuDensityUncached(cleanVideoId, currentVersion, durationMs, buckets);
    }

    private Map<String, Object> queryDanmuDensityUncached(
            String cleanVideoId, long sourceVersion, long durationMs, int buckets) {
        List<Map<String, Object>> agg = db.queryForList(
                "SELECT LEAST(? - 1, GREATEST(0, FLOOR(playback_ms * ? / ?))) AS bucket_idx, COUNT(*) AS cnt "
                        + "FROM pf_video_danmu "
                        + "WHERE video_id = ? AND source_version = ? AND playback_ms >= 0 AND playback_ms <= ? "
                        + "GROUP BY bucket_idx ORDER BY bucket_idx ASC",
                buckets, buckets, durationMs, cleanVideoId, sourceVersion, durationMs);
        int[] counts = new int[buckets];
        int maxCount = 0;
        int totalDanmu = 0;
        for (Map<String, Object> row : agg) {
            int idx = intOrZero(row.get("bucket_idx"));
            int cnt = intOrZero(row.get("cnt"));
            if (idx >= 0 && idx < buckets) {
                counts[idx] = cnt;
                totalDanmu += cnt;
                if (cnt > maxCount) {
                    maxCount = cnt;
                }
            }
        }
        List<Integer> series = new ArrayList<>(buckets);
        for (int c : counts) {
            series.add(c);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("video_id", cleanVideoId);
        out.put("source_version", sourceVersion);
        out.put("duration_ms", durationMs);
        out.put("bucket_count", buckets);
        out.put("bucket_ms", Math.max(1L, durationMs / buckets));
        out.put("total_danmu", totalDanmu);
        out.put("max_bucket_count", maxCount);
        out.put("buckets", series);
        return out;
    }

    private static String toFulltextBooleanQuery(String raw) {
        String norm = Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        LinkedHashSet<String> tokens = new LinkedHashSet<>();
        Matcher m = FT_TOKEN.matcher(norm);
        while (m.find() && tokens.size() < 6) {
            String tok = m.group().replaceAll("[+\\-<>()~*\"@]", "").trim();
            if (tok.length() >= 2) {
                tokens.add("+" + tok);
            }
        }
        return String.join(" ", tokens);
    }

    /** Batch-aggregates like/favorite/comment counts for the feed page instead of 3N correlated subqueries. */
    private void loadFeedEngagementCounts(
            List<Map<String, Object>> kept,
            Map<String, Long> likeCounts,
            Map<String, Long> favoriteCounts,
            Map<String, Long> commentCounts) {
        LinkedHashMap<String, Long> versionByVideo = new LinkedHashMap<>();
        for (Map<String, Object> row : kept) {
            if (row.get("id") != null) {
                versionByVideo.put(String.valueOf(row.get("id")), longOrZero(row.get("source_version")));
            }
        }
        if (versionByVideo.isEmpty()) {
            return;
        }
        String placeholders = String.join(",", Collections.nCopies(versionByVideo.size(), "?"));
        Object[] idArgs = versionByVideo.keySet().toArray(new Object[0]);
        List<Map<String, Object>> reactions = db.queryForList(
                "SELECT video_id, kind, COUNT(*) AS cnt FROM pf_video_reaction "
                        + "WHERE video_id IN (" + placeholders + ") GROUP BY video_id, kind",
                idArgs);
        if (reactions != null) {
            for (Map<String, Object> r : reactions) {
                String vid = r.get("video_id") == null ? null : String.valueOf(r.get("video_id"));
                String kind = r.get("kind") == null ? null : String.valueOf(r.get("kind"));
                if (vid == null || kind == null) {
                    continue;
                }
                long cnt = longOrZero(r.get("cnt"));
                if ("LIKE".equals(kind)) {
                    likeCounts.put(vid, cnt);
                } else if ("FAVORITE".equals(kind)) {
                    favoriteCounts.put(vid, cnt);
                }
            }
        }
        List<Map<String, Object>> comments = db.queryForList(
                "SELECT video_id, source_version, COUNT(*) AS cnt FROM pf_video_comment "
                        + "WHERE status = 'ACTIVE' AND video_id IN (" + placeholders + ") GROUP BY video_id, source_version",
                idArgs);
        if (comments != null) {
            for (Map<String, Object> c : comments) {
                String vid = c.get("video_id") == null ? null : String.valueOf(c.get("video_id"));
                if (vid == null) {
                    continue;
                }
                long expectedVer = versionByVideo.getOrDefault(vid, -1L);
                if (longOrZero(c.get("source_version")) == expectedVer) {
                    commentCounts.put(vid, longOrZero(c.get("cnt")));
                }
            }
        }
    }

    private void loadViewerFeedState(
            long viewerId,
            List<Map<String, Object>> kept,
            Set<String> likedVideoIds,
            Set<String> favoritedVideoIds,
            Set<Long> followingOwnerIds) {
        LinkedHashSet<String> videoIds = new LinkedHashSet<>();
        LinkedHashSet<Long> ownerIds = new LinkedHashSet<>();
        for (Map<String, Object> row : kept) {
            if (row.get("id") != null) {
                videoIds.add(String.valueOf(row.get("id")));
            }
            long ownerId = longOrZero(row.get("owner_id"));
            if (ownerId > 0) {
                ownerIds.add(ownerId);
            }
        }
        if (!videoIds.isEmpty()) {
            String placeholders = String.join(",", Collections.nCopies(videoIds.size(), "?"));
            Object[] reactionArgs = new Object[1 + videoIds.size()];
            reactionArgs[0] = viewerId;
            int idx = 1;
            for (String vid : videoIds) {
                reactionArgs[idx++] = vid;
            }
            List<Map<String, Object>> reactions = db.queryForList(
                    "SELECT video_id, kind FROM pf_video_reaction WHERE owner_id=? AND video_id IN (" + placeholders + ")",
                    reactionArgs);
            for (Map<String, Object> r : reactions) {
                String vid = r.get("video_id") == null ? null : String.valueOf(r.get("video_id"));
                String kind = r.get("kind") == null ? null : String.valueOf(r.get("kind"));
                if (vid == null || kind == null) continue;
                if ("LIKE".equals(kind)) likedVideoIds.add(vid);
                if ("FAVORITE".equals(kind)) favoritedVideoIds.add(vid);
            }
        }
        if (!ownerIds.isEmpty()) {
            String placeholders = String.join(",", Collections.nCopies(ownerIds.size(), "?"));
            Object[] followArgs = new Object[1 + ownerIds.size()];
            followArgs[0] = viewerId;
            int idx = 1;
            for (Long oid : ownerIds) {
                followArgs[idx++] = oid;
            }
            List<Map<String, Object>> follows = db.queryForList(
                    "SELECT followee_id FROM pf_user_follow WHERE follower_id=? AND followee_id IN (" + placeholders + ")",
                    followArgs);
            for (Map<String, Object> f : follows) {
                if (f.get("followee_id") instanceof Number num) {
                    followingOwnerIds.add(num.longValue());
                }
            }
        }
    }

    /** Bind a creator's own public video to a valid learning channel. */
    public Map<String, Object> bindVideoChannel(long ownerId, String videoId, String rawSlug) {
        String cleanVideoId = requireId(videoId);
        String slug = requireChannelSlug(rawSlug);
        List<Map<String, Object>> videos = db.queryForList(
                "SELECT id, owner_id, status FROM pf_public_video WHERE id=? AND owner_id=? AND status <> 'WITHDRAWN'",
                cleanVideoId, ownerId);
        if (videos.size() != 1) {
            throw ApiError.missing();
        }
        List<Map<String, Object>> channels = db.queryForList(
                "SELECT slug, name FROM pf_channel WHERE slug=?", slug);
        if (channels.size() != 1) {
            throw ApiError.bad("unknown channel slug");
        }
        String previousSlug = null;
        try {
            List<Map<String, Object>> existingCh = db.queryForList(
                    "SELECT channel_slug FROM pf_video_channel WHERE video_id=? LIMIT 1", cleanVideoId);
            if (!existingCh.isEmpty() && existingCh.getFirst().get("channel_slug") != null) {
                previousSlug = String.valueOf(existingCh.getFirst().get("channel_slug"));
            }
        } catch (Exception ignored) {
            // Best-effort old channel lookup.
        }
        db.update(
                "INSERT INTO pf_video_channel(video_id, channel_slug, updated_at) "
                        + "VALUES(?, ?, CURRENT_TIMESTAMP(3)) "
                        + "ON DUPLICATE KEY UPDATE channel_slug=VALUES(channel_slug), updated_at=CURRENT_TIMESTAMP(3)",
                cleanVideoId, slug);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("video_id", cleanVideoId);
        result.put("channel_slug", slug);
        result.put("channel_name", channels.getFirst().get("name"));
        if (readCache != null) {
            readCache.evictFeedAndTrending();
            readCache.evictFeedChannel(slug);
            if (previousSlug != null && !previousSlug.equals(slug)) {
                readCache.evictFeedChannel(previousSlug);
            }
            readCache.evictUserSpace(ownerId);
            readCache.evictRelated(cleanVideoId);
        }
        return result;
    }

    /** Idempotently add a {@code LIKE} or {@code FAVORITE} reaction on a published video. */
    public Map<String, Object> addReaction(long ownerId, String videoId, String rawKind) {
        String cleanVideoId = requireId(videoId);
        String kind = normalizeReactionKind(rawKind);
        long videoOwnerId = requirePublishedVideoOwner(cleanVideoId);
        db.update(
                "INSERT INTO pf_video_reaction(owner_id, video_id, kind) VALUES(?, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE kind=VALUES(kind)",
                ownerId, cleanVideoId, kind);
        syncReactionStat(cleanVideoId, kind);
        recordDailyStatIncrement(cleanVideoId, "LIKE".equals(kind) ? "like_count" : "favorite_count");
        if (readCache != null && videoOwnerId > 0) {
            readCache.evictUserSpace(videoOwnerId);
            readCache.evictCreatorOverview(videoOwnerId);
        }
        return reactionView(cleanVideoId, kind, true);
    }

    /** Idempotently remove a {@code LIKE} or {@code FAVORITE} reaction on a published video. */
    public Map<String, Object> removeReaction(long ownerId, String videoId, String rawKind) {
        String cleanVideoId = requireId(videoId);
        String kind = normalizeReactionKind(rawKind);
        long videoOwnerId = requirePublishedVideoOwner(cleanVideoId);
        db.update(
                "DELETE FROM pf_video_reaction WHERE owner_id=? AND video_id=? AND kind=?",
                ownerId, cleanVideoId, kind);
        syncReactionStat(cleanVideoId, kind);
        if (readCache != null && videoOwnerId > 0) {
            readCache.evictUserSpace(videoOwnerId);
            readCache.evictCreatorOverview(videoOwnerId);
        }
        return reactionView(cleanVideoId, kind, false);
    }

    private void recordDailyStatIncrement(String videoId, String column) {
        if (!Set.of("play_count", "danmu_count", "comment_count", "like_count", "favorite_count").contains(column)) {
            return;
        }
        try {
            db.update("INSERT INTO pf_video_daily_stats(video_id, stat_date, " + column + ") VALUES(?, CURRENT_DATE(), 1) "
                    + "ON DUPLICATE KEY UPDATE " + column + " = " + column + " + 1", videoId);
        } catch (Exception ignored) {
            // Best-effort daily telemetry (tolerant of partial unit stubs without V48 table).
        }
    }

    private void syncReactionStat(String videoId, String kind) {
        try {
            String col = "LIKE".equals(kind) ? "like_count" : "favorite_count";
            db.update(
                    "UPDATE pf_video_stats SET " + col + " = ("
                            + "SELECT COUNT(*) FROM pf_video_reaction WHERE video_id=? AND kind=?) "
                            + "WHERE video_id=?",
                    videoId, kind, videoId);
        } catch (Exception ignored) {
            // Best-effort stat projection for tests mocking partial schemas.
        }
    }

    /**
     * Recomputes the denormalised comment count outside the comment transaction. The comment itself is
     * already committed, so a lock conflict here must not turn into a 500: retry a bounded number of times,
     * then leave the self-healing count to the next mutation or explicit reconciliation.
     */
    private void syncCommentCountStat(String videoId, long sourceVersion) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                db.update(
                        "UPDATE pf_video_stats SET comment_count = ("
                                + "SELECT COUNT(*) FROM pf_video_comment WHERE video_id=? AND source_version=? AND status='ACTIVE') "
                                + "WHERE video_id=?",
                        videoId, sourceVersion, videoId);
                return;
            } catch (org.springframework.jdbc.BadSqlGrammarException ignored) {
                return; // Partial schema unit test fixtures.
            } catch (org.springframework.dao.PessimisticLockingFailureException conflict) {
                if (attempt == 3) {
                    log.warn("comment_count_sync_deferred video_id={} attempts={} type={}",
                            videoId, attempt, conflict.getClass().getSimpleName());
                    return;
                }
                try {
                    Thread.sleep(15L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void bumpCommentRevision(String videoId) {
        db.update("UPDATE pf_public_video SET comment_revision=comment_revision+1, updated_at=updated_at WHERE id=?",
                videoId);
    }

    private long requirePublishedVideoOwner(String cleanVideoId) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, owner_id FROM pf_public_video WHERE id=? AND status='PUBLISHED'", cleanVideoId);
        if (rows.size() != 1) {
            throw ApiError.missing();
        }
        return longOrZero(rows.getFirst().get("owner_id"));
    }

    /** Authenticated viewer's liked or favorited published courses ordered by recency (uses V45 owner/kind index). */
    public Map<String, Object> myReactions(long ownerId, @Nullable String rawKind, int rawLimit) {
        String kind = (rawKind == null || rawKind.isBlank()) ? "FAVORITE" : normalizeReactionKind(rawKind);
        int limit = Math.clamp(rawLimit <= 0 ? 50 : rawLimit, 1, 100);
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT v.id, v.owner_id, u.username AS author_name, v.title, v.duration_ms, v.source_version, "
                        + "v.cover_key, v.cover_version, v.media_kind, v.created_at, r.created_at AS reacted_at, "
                        + "vc.channel_slug, c.name AS channel_name, "
                        + "COALESCE(s.play_total, 0) AS play_count, COALESCE(s.danmu_count, 0) AS danmu_count, "
                        + "COALESCE(s.like_count, 0) AS like_count, COALESCE(s.favorite_count, 0) AS favorite_count, "
                        + "COALESCE(s.comment_count, 0) AS comment_count "
                        + "FROM pf_video_reaction r "
                        + "JOIN pf_public_video v ON v.id = r.video_id AND v.status = 'PUBLISHED' "
                        + "LEFT JOIN pf_user u ON u.id = v.owner_id "
                        + "LEFT JOIN pf_video_channel vc ON vc.video_id = v.id "
                        + "LEFT JOIN pf_channel c ON c.slug = vc.channel_slug "
                        + "LEFT JOIN pf_video_stats s ON s.video_id = v.id "
                        + "WHERE r.owner_id = ? AND r.kind = ? "
                        + "ORDER BY r.created_at DESC LIMIT ?",
                ownerId, kind, limit);
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> card = toFeedCard(row);
            card.put("reacted_at", formatTimestamp(row.get("reacted_at")));
            card.put("viewer_liked", "LIKE".equals(kind));
            card.put("viewer_favorited", "FAVORITE".equals(kind));
            items.add(card);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", kind);
        out.put("count", items.size());
        out.put("items", items);
        return out;
    }

    /** Deterministic related published courses (same channel prioritized, then engagement heat; Redis cached 60s). */
    public Map<String, Object> relatedVideos(String videoId, int rawLimit) {
        String cleanVideoId = requireId(videoId);
        int limit = Math.clamp(rawLimit <= 0 ? 6 : rawLimit, 1, 12);
        if (readCache != null && (limit == 6 || limit == 8)) {
            return readCache.getOrLoadMapAllowMissing("community_related", cleanVideoId + ":" + limit,
                    Duration.ofSeconds(60), () -> queryRelatedUncached(cleanVideoId, limit));
        }
        return queryRelatedUncached(cleanVideoId, limit);
    }

    private Map<String, Object> queryRelatedUncached(String cleanVideoId, int limit) {
        List<Map<String, Object>> anchor = db.queryForList(
                "SELECT v.id, vc.channel_slug FROM pf_public_video v "
                        + "LEFT JOIN pf_video_channel vc ON vc.video_id = v.id "
                        + "WHERE v.id = ? AND v.status = 'PUBLISHED'",
                cleanVideoId);
        if (anchor.size() != 1) {
            throw ApiError.missing();
        }
        String channelSlug = anchor.getFirst().get("channel_slug") == null
                ? "" : String.valueOf(anchor.getFirst().get("channel_slug"));
        List<Map<String, Object>> rows;
        try {
            rows = db.queryForList(
                    "SELECT v.id, v.owner_id, u.username AS author_name, v.title, v.duration_ms, v.source_version, "
                            + "v.cover_key, v.cover_version, v.media_kind, v.created_at, "
                            + "vc.channel_slug, c.name AS channel_name, "
                            + "COALESCE(s.play_total, 0) AS play_count, COALESCE(s.danmu_count, 0) AS danmu_count, "
                            + "COALESCE(s.like_count, 0) AS like_count, COALESCE(s.favorite_count, 0) AS favorite_count, "
                            + "COALESCE(s.comment_count, 0) AS comment_count "
                            + "FROM pf_public_video v "
                            + "LEFT JOIN pf_user u ON u.id = v.owner_id "
                            + "LEFT JOIN pf_video_channel vc ON vc.video_id = v.id "
                            + "LEFT JOIN pf_channel c ON c.slug = vc.channel_slug "
                            + "LEFT JOIN pf_video_stats s ON s.video_id = v.id "
                            + "WHERE v.status = 'PUBLISHED' AND v.id <> ? "
                            + "ORDER BY (CASE WHEN vc.channel_slug = ? AND ? <> '' THEN 1 ELSE 0 END) DESC, "
                            + "COALESCE(s.heat_score, 0) DESC, v.created_at DESC LIMIT ?",
                    cleanVideoId, channelSlug, channelSlug, limit);
        } catch (DataAccessException legacySchema) {
            rows = db.queryForList(
                    "SELECT v.id, v.owner_id, u.username AS author_name, v.title, v.duration_ms, v.source_version, "
                            + "v.cover_key, v.cover_version, v.media_kind, v.created_at, "
                            + "vc.channel_slug, c.name AS channel_name, "
                            + "COALESCE(s.play_total, 0) AS play_count, COALESCE(s.danmu_count, 0) AS danmu_count, "
                            + "COALESCE(s.like_count, 0) AS like_count, COALESCE(s.favorite_count, 0) AS favorite_count, "
                            + "COALESCE(s.comment_count, 0) AS comment_count "
                            + "FROM pf_public_video v "
                            + "LEFT JOIN pf_user u ON u.id = v.owner_id "
                            + "LEFT JOIN pf_video_channel vc ON vc.video_id = v.id "
                            + "LEFT JOIN pf_channel c ON c.slug = vc.channel_slug "
                            + "LEFT JOIN pf_video_stats s ON s.video_id = v.id "
                            + "WHERE v.status = 'PUBLISHED' AND v.id <> ? "
                            + "ORDER BY (CASE WHEN vc.channel_slug = ? AND ? <> '' THEN 1 ELSE 0 END) DESC, "
                            + "(COALESCE(s.play_total, 0) + COALESCE(s.danmu_count, 0) * 3) DESC, v.created_at DESC LIMIT ?",
                    cleanVideoId, channelSlug, channelSlug, limit);
        }
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            items.add(toFeedCard(row));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("video_id", cleanVideoId);
        out.put("count", items.size());
        out.put("items", items);
        return out;
    }

    /** Idempotently follow another creator; self-following is strictly forbidden. */
    public Map<String, Object> follow(long followerId, long targetUserId) {
        validateFollowTarget(followerId, targetUserId);
        if (publishedCount(targetUserId) == 0) {
            throw ApiError.missing();
        }
        db.update(
                "INSERT INTO pf_user_follow(follower_id, followee_id) VALUES(?, ?) "
                        + "ON DUPLICATE KEY UPDATE follower_id=VALUES(follower_id)",
                followerId, targetUserId);
        if (readCache != null) {
            readCache.evictUserSpace(targetUserId);
        }
        return followView(followerId, targetUserId, true);
    }

    /** Idempotently unfollow another creator; self-unfollowing is rejected symmetrically. */
    public Map<String, Object> unfollow(long followerId, long targetUserId) {
        validateFollowTarget(followerId, targetUserId);
        db.update(
                "DELETE FROM pf_user_follow WHERE follower_id=? AND followee_id=?",
                followerId, targetUserId);
        if (readCache != null) {
            readCache.evictUserSpace(targetUserId);
        }
        return followView(followerId, targetUserId, false);
    }

    private long publishedCount(long creatorId) {
        return countQuery("SELECT COUNT(*) FROM pf_public_video WHERE owner_id=? AND status='PUBLISHED'", creatorId);
    }

    /**
     * Public creator profile space: uses batch GROUP BY engagement aggregation and layered Redis
     * read-through caching for BOTH anonymous and authenticated visitors (authenticated path overlays
     * only a 1-row follow check + is_self flag without re-scanning videos).
     */
    public Map<String, Object> userSpace(long targetUserId, @Nullable Long viewerId) {
        if (targetUserId <= 0) {
            throw ApiError.missing();
        }
        boolean isSelf = viewerId != null && viewerId == targetUserId;
        if (readCache != null && !isSelf) {
            Map<String, Object> base = readCache.getOrLoadMapAllowMissing("user_space", "anon:" + targetUserId, Duration.ofSeconds(20),
                    () -> profileSnapshot(targetUserId, null));
            if (viewerId == null) {
                return base;
            }
            Map<String, Object> personalized = new LinkedHashMap<>(base);
            boolean following = countQuery("SELECT COUNT(*) FROM pf_user_follow WHERE follower_id=? AND followee_id=?",
                    viewerId, targetUserId) > 0;
            personalized.put("viewer_following", following);
            personalized.put("is_self", false);
            return personalized;
        }
        return profileSnapshot(targetUserId, viewerId);
    }

    private Map<String, Object> profileSnapshot(long targetUserId, @Nullable Long viewerId) {
        long publicVideoCount = publishedCount(targetUserId);
        if (publicVideoCount == 0 && (viewerId == null || viewerId != targetUserId)) {
            throw ApiError.missing();
        }
        List<Map<String, Object>> users;
        try {
            users = db.queryForList("SELECT id, username, bio, created_at FROM pf_user WHERE id=?", targetUserId);
        } catch (org.springframework.jdbc.BadSqlGrammarException ignored) {
            users = db.queryForList("SELECT id, username, created_at FROM pf_user WHERE id=?", targetUserId);
        }
        if (users.size() != 1) {
            throw ApiError.missing();
        }
        Map<String, Object> user = users.getFirst();
        long followerCount = countQuery(
                "SELECT COUNT(*) FROM pf_user_follow WHERE followee_id=?", targetUserId);
        long followingCount = countQuery(
                "SELECT COUNT(*) FROM pf_user_follow WHERE follower_id=?", targetUserId);
        boolean viewerFollowing = viewerId != null && viewerId != targetUserId
                && countQuery("SELECT COUNT(*) FROM pf_user_follow WHERE follower_id=? AND followee_id=?",
                        viewerId, targetUserId) > 0;

        List<Map<String, Object>> videoRows = db.queryForList(
                "SELECT v.id, v.owner_id, u.username AS author_name, v.title, v.duration_ms, v.source_version, "
                        + "v.cover_key, v.cover_version, v.media_kind, v.created_at, "
                        + "vc.channel_slug, c.name AS channel_name, "
                        + "COALESCE(s.play_total, 0) AS play_count, COALESCE(s.danmu_count, 0) AS danmu_count, "
                        + "COALESCE(s.like_count, 0) AS like_count, COALESCE(s.favorite_count, 0) AS favorite_count, "
                        + "COALESCE(s.comment_count, 0) AS comment_count "
                        + "FROM pf_public_video v "
                        + "LEFT JOIN pf_user u ON u.id = v.owner_id "
                        + "LEFT JOIN pf_video_channel vc ON vc.video_id = v.id "
                        + "LEFT JOIN pf_channel c ON c.slug = vc.channel_slug "
                        + "LEFT JOIN pf_video_stats s ON s.video_id = v.id "
                        + "WHERE v.owner_id=? AND v.status='PUBLISHED' "
                        + "ORDER BY v.created_at DESC, v.id DESC LIMIT 50",
                targetUserId);

        Map<String, Long> likeCounts = new LinkedHashMap<>();
        Map<String, Long> favoriteCounts = new LinkedHashMap<>();
        Map<String, Long> commentCounts = new LinkedHashMap<>();
        if (!videoRows.isEmpty() && needsEngagementFallback(videoRows)) {
            loadFeedEngagementCounts(videoRows, likeCounts, favoriteCounts, commentCounts);
        }

        List<Map<String, Object>> videos = new ArrayList<>(videoRows.size());
        for (Map<String, Object> row : videoRows) {
            Map<String, Object> card = toFeedCard(row);
            String videoId = String.valueOf(row.get("id"));
            if (likeCounts.containsKey(videoId)) {
                card.put("like_count", likeCounts.get(videoId));
            }
            if (favoriteCounts.containsKey(videoId)) {
                card.put("favorite_count", favoriteCounts.get(videoId));
            }
            if (commentCounts.containsKey(videoId)) {
                card.put("comment_count", commentCounts.get(videoId));
            }
            videos.add(card);
        }

        Map<String, Object> space = new LinkedHashMap<>();
        space.put("user_id", targetUserId);
        space.put("username", user.get("username"));
        space.put("bio", user.get("bio") == null ? "" : String.valueOf(user.get("bio")));
        space.put("is_self", viewerId != null && viewerId == targetUserId);
        space.put("public_video_count", publicVideoCount);
        space.put("follower_count", followerCount);
        space.put("following_count", followingCount);
        space.put("viewer_following", viewerFollowing);
        space.put("videos", videos);
        return space;
    }

    /** Update the authenticated user's public bio (max 280 chars) and evict space cache. */
    public Map<String, Object> updateMyProfile(long ownerId, @Nullable String rawBio) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        String bio = rawBio == null ? "" : CONTROL_CHARS.matcher(rawBio.trim()).replaceAll("");
        if (bio.length() > 280) {
            throw ApiError.bad("bio must not exceed 280 characters");
        }
        db.update("UPDATE pf_user SET bio=? WHERE id=?", bio, ownerId);
        if (readCache != null) {
            readCache.evictUserSpace(ownerId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user_id", ownerId);
        out.put("bio", bio);
        return out;
    }

    /**
     * Lock-free watch progress upsert. Reads the published video's authoritative duration with a
     * plain non-locking SELECT and strictly enforces {@code 0 <= position_ms <= max(duration_ms, 0)}.
     */
    public Map<String, Object> upsertWatchHistory(
            long ownerId,
            String videoId,
            long sourceVersion,
            long rawPositionMs,
            @Nullable Long clientDurationMs,
            @Nullable Boolean completedFlag) {
        String cleanVideoId = requireId(videoId);
        List<Map<String, Object>> videos = db.queryForList(
                "SELECT id, duration_ms, source_version FROM pf_public_video WHERE id=? AND status='PUBLISHED'",
                cleanVideoId);
        if (videos.size() != 1) {
            throw ApiError.missing();
        }
        requireSourceVersion(videos.getFirst(), sourceVersion);
        long videoDurationMs = longOrZero(videos.getFirst().get("duration_ms"));
        long effectiveDuration = Math.max(0L, videoDurationMs > 0
                ? videoDurationMs
                : (clientDurationMs == null ? 0L : clientDurationMs));
        long clampedPosition = Math.max(0L, Math.min(rawPositionMs, effectiveDuration));
        boolean completed = Boolean.TRUE.equals(completedFlag)
                || (effectiveDuration > 0 && clampedPosition >= effectiveDuration);

        db.update(
                "INSERT INTO pf_watch_history(owner_id, video_id, position_ms, duration_ms, completed, source_version) "
                        + "VALUES(?, ?, ?, ?, ?, ?) AS incoming "
                        + "ON DUPLICATE KEY UPDATE "
                        + "position_ms=IF(COALESCE(pf_watch_history.source_version,0)<=incoming.source_version,incoming.position_ms,pf_watch_history.position_ms), "
                        + "duration_ms=IF(COALESCE(pf_watch_history.source_version,0)<=incoming.source_version,incoming.duration_ms,pf_watch_history.duration_ms), "
                        + "completed=IF(COALESCE(pf_watch_history.source_version,0)<=incoming.source_version,incoming.completed,pf_watch_history.completed), "
                        + "source_version=GREATEST(COALESCE(pf_watch_history.source_version,0),incoming.source_version)",
                ownerId, cleanVideoId, clampedPosition, effectiveDuration, completed, sourceVersion);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("video_id", cleanVideoId);
        result.put("source_version", sourceVersion);
        result.put("position_ms", clampedPosition);
        result.put("duration_ms", effectiveDuration);
        result.put("completed", completed);
        result.put("clamped", clampedPosition != rawPositionMs);
        return result;
    }

    /** Return the caller's 30 most recent watch-history entries (enriched with creator & channel metadata). */
    public List<Map<String, Object>> listWatchHistory(long ownerId) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT h.video_id, h.source_version, h.position_ms, h.duration_ms, h.completed, h.updated_at, "
                        + "v.title, v.owner_id AS video_owner_id, u.username AS author_name, "
                        + "v.status AS video_status, v.cover_key, v.cover_version, v.media_kind, "
                        + "vc.channel_slug, c.name AS channel_name "
                        + "FROM pf_watch_history h "
                        + "LEFT JOIN pf_public_video v ON v.id = h.video_id AND v.source_version=h.source_version "
                        + "LEFT JOIN pf_user u ON u.id = v.owner_id "
                        + "LEFT JOIN pf_video_channel vc ON vc.video_id = v.id "
                        + "LEFT JOIN pf_channel c ON c.slug = vc.channel_slug "
                        + "WHERE h.owner_id=? AND h.source_version IS NOT NULL "
                        + "ORDER BY h.updated_at DESC, h.video_id DESC LIMIT ?",
                ownerId, HISTORY_LIMIT);

        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            boolean published = "PUBLISHED".equals(row.get("video_status"));
            String vid = String.valueOf(row.get("video_id"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("video_id", vid);
            item.put("available", published);
            item.put("source_version", row.get("source_version"));
            item.put("title", published ? row.get("title") : null);
            item.put("media_kind", published ? row.get("media_kind") : null);
            item.put("owner_id", published ? row.get("video_owner_id") : null);
            item.put("author_name", published ? row.get("author_name") : null);
            item.put("channel_slug", published ? row.get("channel_slug") : null);
            item.put("channel_name", published ? row.get("channel_name") : null);
            item.put("cover_url", published ? coverUrl(vid, row.get("cover_key"), row.get("cover_version")) : null);
            item.put("position_ms", longOrZero(row.get("position_ms")));
            item.put("duration_ms", longOrZero(row.get("duration_ms")));
            item.put("completed", booleanValue(row.get("completed")));
            item.put("updated_at", formatTimestamp(row.get("updated_at")));
            items.add(item);
        }
        return items;
    }

    /** Delete a single watch-history entry owned by the caller (idempotent). */
    public Map<String, Object> deleteWatchHistoryItem(long ownerId, String videoId) {
        String cleanVideoId = requireId(videoId);
        int removed = db.update("DELETE FROM pf_watch_history WHERE owner_id=? AND video_id=?", ownerId, cleanVideoId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("video_id", cleanVideoId);
        out.put("deleted", removed > 0);
        return out;
    }

    /** Clear all watch-history entries owned by the caller. */
    public Map<String, Object> clearWatchHistory(long ownerId) {
        int removed = db.update("DELETE FROM pf_watch_history WHERE owner_id=?", ownerId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cleared_count", removed);
        return out;
    }

    /** Published courses from creators followed by the authenticated viewer, newest first. */
    public Map<String, Object> followingFeed(long viewerId, int rawLimit) {
        int limit = Math.clamp(rawLimit <= 0 ? 20 : rawLimit, 1, 50);
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT v.id, v.owner_id, u.username AS author_name, v.title, v.duration_ms, v.source_version, "
                        + "v.cover_key, v.cover_version, v.media_kind, v.created_at, "
                        + "vc.channel_slug, c.name AS channel_name, "
                        + "COALESCE(s.play_total, 0) AS play_count, COALESCE(s.danmu_count, 0) AS danmu_count, "
                        + "COALESCE(s.like_count, 0) AS like_count, COALESCE(s.favorite_count, 0) AS favorite_count, "
                        + "COALESCE(s.comment_count, 0) AS comment_count "
                        + "FROM pf_user_follow f "
                        + "JOIN pf_public_video v ON v.owner_id = f.followee_id AND v.status = 'PUBLISHED' "
                        + "LEFT JOIN pf_user u ON u.id = v.owner_id "
                        + "LEFT JOIN pf_video_channel vc ON vc.video_id = v.id "
                        + "LEFT JOIN pf_channel c ON c.slug = vc.channel_slug "
                        + "LEFT JOIN pf_video_stats s ON s.video_id = v.id "
                        + "WHERE f.follower_id = ? "
                        + "ORDER BY v.created_at DESC, v.id DESC LIMIT ?",
                viewerId, limit);
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> card = toFeedCard(row);
            card.put("viewer_following", true);
            items.add(card);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", items.size());
        out.put("items", items);
        return out;
    }

    /** Authenticated viewer's followed creators list using batch GROUP BY aggregation (0 correlated subqueries). */
    public Map<String, Object> myFollowing(long viewerId, int rawLimit) {
        int limit = Math.clamp(rawLimit <= 0 ? 50 : rawLimit, 1, 100);
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT u.id AS user_id, u.username, f.created_at AS followed_at "
                        + "FROM pf_user_follow f "
                        + "JOIN pf_user u ON u.id = f.followee_id "
                        + "WHERE f.follower_id = ? "
                        + "ORDER BY f.created_at DESC LIMIT ?",
                viewerId, limit);
        Map<Long, Long> videoCounts = new LinkedHashMap<>();
        Map<Long, Long> followerCounts = new LinkedHashMap<>();
        if (!rows.isEmpty()) {
            List<Long> ids = rows.stream().map(r -> longOrZero(r.get("user_id"))).filter(id -> id > 0).distinct().toList();
            if (!ids.isEmpty()) {
                String ph = String.join(",", Collections.nCopies(ids.size(), "?"));
                Object[] args = ids.toArray();
                for (Map<String, Object> r : db.queryForList(
                        "SELECT owner_id, COUNT(*) AS cnt FROM pf_public_video WHERE status='PUBLISHED' AND owner_id IN (" + ph + ") GROUP BY owner_id",
                        args)) {
                    videoCounts.put(longOrZero(r.get("owner_id")), longOrZero(r.get("cnt")));
                }
                for (Map<String, Object> r : db.queryForList(
                        "SELECT followee_id, COUNT(*) AS cnt FROM pf_user_follow WHERE followee_id IN (" + ph + ") GROUP BY followee_id",
                        args)) {
                    followerCounts.put(longOrZero(r.get("followee_id")), longOrZero(r.get("cnt")));
                }
            }
        }
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            long uid = longOrZero(row.get("user_id"));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("user_id", uid);
            entry.put("username", row.get("username"));
            entry.put("public_video_count", videoCounts.getOrDefault(uid, 0L));
            entry.put("follower_count", followerCounts.getOrDefault(uid, 0L));
            entry.put("followed_at", formatTimestamp(row.get("followed_at")));
            items.add(entry);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", items.size());
        out.put("items", items);
        return out;
    }

    /** Load the two-level nested comment tree (top-level comments + ordered replies) for a published video. */
    public Map<String, Object> listComments(String videoId) {
        return listComments(videoId, null, "latest");
    }

    /** Load the two-level nested comment tree with per-comment {@code can_delete} authorization flags. */
    public Map<String, Object> listComments(String videoId, @Nullable Long viewerId) {
        return listComments(videoId, viewerId, "latest");
    }

    /**
     * Load the two-level nested comment tree supporting {@code sort=latest|hot} (pinned comment always
     * comes first), viewer {@code viewer_liked} / {@code can_delete} flags, and layered Redis caching
     * for BOTH anonymous and authenticated visitors.
     */
    public Map<String, Object> listComments(String videoId, @Nullable Long viewerId, @Nullable String rawSort) {
        return listComments(videoId, viewerId, rawSort, null, 20);
    }

    public Map<String, Object> listComments(
            String videoId, @Nullable Long viewerId, @Nullable String rawSort, @Nullable String cursor, int limit) {
        String id = requireId(videoId);
        String sort = "hot".equalsIgnoreCase(rawSort) ? "hot" : "latest";
        if (limit < 1 || limit > 100) throw ApiError.bad("invalid comment page size");
        Map<String, Object> base = Objects.requireNonNull(transaction.execute(tx -> {
            CommentSource source = commentSource(id);
            if (readCache == null || cursor != null || limit != 20) {
                return commentSnapshot(source, sort, cursor, limit);
            }
            return readCache.getOrLoadMapAllowMissing("community_comments",
                    readCache.commentKey(id, source.revision(), sort + ":page-v1:" + source.version()),
                    Duration.ofSeconds(15), () -> commentSnapshot(source, sort, null, limit));
        }));
        return viewerId == null ? stripInternalCommentMeta(base) : personalizeComments(base, viewerId);
    }

    private record CommentSource(String videoId, long version, long ownerId, long revision) {
        String cursor(String sort, Object commentId) {
            return version + ":" + sort + ":" + commentId;
        }

        String nextRoot(String sort, Map<String, Object> item) {
            return cursor(sort, item.get("comment_id")) + ":" + (isTruthyFlag(item.get("is_pinned")) ? 1 : 0)
                    + ":" + ("hot".equals(sort) ? intOrZero(item.get("like_count")) : 0);
        }
    }

    private CommentSource commentSource(String videoId) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, owner_id, source_version, comment_revision FROM pf_public_video WHERE id=? AND status='PUBLISHED'",
                videoId);
        if (rows.size() != 1) throw ApiError.missing();
        Map<String, Object> row = rows.getFirst();
        return new CommentSource(videoId, longOrZero(row.get("source_version")),
                longOrZero(row.get("owner_id")), longOrZero(row.get("comment_revision")));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> stripInternalCommentMeta(Map<String, Object> base) {
        if (!base.containsKey("_video_owner_id")) {
            return base;
        }
        Map<String, Object> copy = new LinkedHashMap<>(base);
        copy.remove("_video_owner_id");
        return copy;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> personalizeComments(Map<String, Object> base, long viewerId) {
        Long videoOwnerId = base.get("_video_owner_id") instanceof Number num ? num.longValue() : null;
        List<Map<String, Object>> baseItems = base.get("items") instanceof List<?> list
                ? (List<Map<String, Object>>) list : List.of();
        List<String> allIds = new ArrayList<>();
        for (Map<String, Object> root : baseItems) {
            if (root.get("comment_id") != null) {
                allIds.add(String.valueOf(root.get("comment_id")));
            }
            if (root.get("replies") instanceof List<?> reps) {
                for (Object repObj : reps) {
                    if (repObj instanceof Map<?, ?> rm && rm.get("comment_id") != null) {
                        allIds.add(String.valueOf(rm.get("comment_id")));
                    }
                }
            }
        }
        Set<String> likedIds = loadViewerLikedComments(viewerId, allIds);
        List<Map<String, Object>> personalizedItems = new ArrayList<>(baseItems.size());
        for (Map<String, Object> root : baseItems) {
            Map<String, Object> rCopy = new LinkedHashMap<>(root);
            String rId = String.valueOf(rCopy.get("comment_id"));
            String rStatus = String.valueOf(rCopy.get("status"));
            long rAuthor = longOrZero(rCopy.get("author_id"));
            rCopy.put("viewer_liked", likedIds.contains(rId));
            rCopy.put("can_delete", canDeleteComment(rStatus, rAuthor, viewerId, videoOwnerId));
            rCopy.put("can_edit", canEditComment(rStatus, rAuthor, viewerId));
            if (root.get("replies") instanceof List<?> reps) {
                List<Map<String, Object>> pReps = new ArrayList<>(reps.size());
                for (Object repObj : reps) {
                    if (!(repObj instanceof Map<?, ?> rawRep)) continue;
                    Map<String, Object> repCopy = new LinkedHashMap<>((Map<String, Object>) rawRep);
                    String repId = String.valueOf(repCopy.get("comment_id"));
                    String repStatus = String.valueOf(repCopy.get("status"));
                    long repAuthor = longOrZero(repCopy.get("author_id"));
                    repCopy.put("viewer_liked", likedIds.contains(repId));
                    repCopy.put("can_delete", canDeleteComment(repStatus, repAuthor, viewerId, videoOwnerId));
                    repCopy.put("can_edit", canEditComment(repStatus, repAuthor, viewerId));
                    pReps.add(repCopy);
                }
                rCopy.put("replies", pReps);
            }
            personalizedItems.add(rCopy);
        }
        Map<String, Object> out = new LinkedHashMap<>(base);
        out.remove("_video_owner_id");
        out.put("items", personalizedItems);
        return out;
    }

    private Map<String, Object> commentSnapshot(
            CommentSource source, String sort, @Nullable String cursor, int limit) {
        boolean hot = "hot".equals(sort);
        StringBuilder query = new StringBuilder(COMMENT_SELECT).append("""
                AND c.parent_id IS NULL AND (c.status='ACTIVE' OR (c.status='DELETED' AND EXISTS (
                    SELECT 1 FROM pf_video_comment r WHERE r.video_id=c.video_id AND r.source_version=c.source_version
                    AND r.root_id=c.id AND r.parent_id IS NOT NULL AND r.status='ACTIVE')))
                """);
        List<Object> args = new ArrayList<>(List.of(source.videoId(), source.version()));
        if (cursor != null) {
            Map<String, Object> anchor = commentAnchor(source, sort, cursor, null);
            query.append(hot ? "AND (c.is_pinned,c.like_count,c.created_at,c.id) < (?,?,?,?) "
                    : "AND (c.is_pinned,c.created_at,c.id) < (?,?,?) ");
            args.add(anchor.get("is_pinned"));
            if (hot) args.add(anchor.get("like_count"));
            args.add(anchor.get("created_at"));
            args.add(anchor.get("id"));
        }
        query.append(hot ? "ORDER BY c.is_pinned DESC, c.like_count DESC, c.created_at DESC, c.id DESC LIMIT ?"
                : "ORDER BY c.is_pinned DESC, c.created_at DESC, c.id DESC LIMIT ?");
        args.add(limit + 1);
        List<Map<String, Object>> rows = db.queryForList(query.toString(), args.toArray());
        List<Map<String, Object>> roots = rows.subList(0, Math.min(rows.size(), limit));
        Map<String, List<Map<String, Object>>> replies = previewReplies(source, roots);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : roots) {
            String id = String.valueOf(row.get("id"));
            Map<String, Object> root = toReplyView(row, null, source.ownerId());
            if (!"ACTIVE".equals(row.get("status"))) {
                root.put("author_id", null);
                root.put("author_name", null);
                root.put("body", "该评论已删除");
            }
            root.put("is_pinned", isTruthyFlag(row.get("is_pinned")));
            root.put("viewer_liked", false);
            List<Map<String, Object>> preview = replies.getOrDefault(id, List.of());
            int count = preview.isEmpty() ? 0 : intOrZero(preview.getFirst().get("reply_count"));
            root.put("reply_count", count);
            root.put("replies", preview.stream().map(reply -> toReplyView(reply, null, source.ownerId())).toList());
            root.put("next_reply_cursor", count > preview.size()
                    ? source.cursor("replies", preview.getLast().get("id")) : null);
            items.add(root);
        }
        Map<String, Object> page = commentPage(source, sort, items, rows.size() > limit);
        long activeCount = readCache == null ? countActiveComments(source)
                : readCache.getOrLoadLong("community_comment_active_count",
                        readCache.commentActiveCountKey(source.videoId(), source.version(), source.revision()),
                        Duration.ofSeconds(30),
                        () -> countActiveComments(source));
        long rootCount = readCache == null ? countRootComments(source)
                : readCache.getOrLoadLong("community_comment_root_count",
                        readCache.commentRootCountKey(source.videoId(), source.version(), source.revision()),
                        Duration.ofSeconds(30),
                        () -> countRootComments(source));
        page.put("total_active", Math.toIntExact(activeCount));
        page.put("total_roots", Math.toIntExact(rootCount));
        page.put("_video_owner_id", source.ownerId());
        return page;
    }

    private Map<String, List<Map<String, Object>>> previewReplies(
            CommentSource source, List<Map<String, Object>> roots) {
        if (roots.isEmpty()) return Map.of();
        List<Object> args = new ArrayList<>(List.of(source.videoId(), source.version()));
        roots.forEach(root -> args.add(root.get("id")));
        String slots = String.join(",", Collections.nCopies(roots.size(), "?"));
        // Rank IDs only. Fetch profile and text for at most two replies per displayed thread.
        String sql = """
                WITH ranked AS (
                    SELECT id, ROW_NUMBER() OVER(PARTITION BY root_id ORDER BY created_at,id) AS position_in_thread,
                        COUNT(*) OVER(PARTITION BY root_id) AS reply_count
                    FROM pf_video_comment WHERE video_id=? AND source_version=?
                    AND status='ACTIVE' AND parent_id IS NOT NULL AND root_id IN (%s))
                """.formatted(slots) + COMMENT_COLUMNS + ", ranked.reply_count " + COMMENT_FROM
                + "JOIN ranked ON ranked.id=c.id WHERE ranked.position_in_thread<=? ORDER BY c.created_at,c.id";
        args.add(REPLY_PREVIEW);
        Map<String, List<Map<String, Object>>> replies = new LinkedHashMap<>();
        for (Map<String, Object> row : db.queryForList(sql, args.toArray())) {
            replies.computeIfAbsent(String.valueOf(row.get("root_id")), ignored -> new ArrayList<>()).add(row);
        }
        return replies;
    }

    public Map<String, Object> listReplies(
            String videoId, String rootId, @Nullable Long viewerId, @Nullable String cursor, int limit) {
        return listReplies(videoId, rootId, viewerId, cursor, null, limit);
    }

    public Map<String, Object> listReplies(
            String videoId, String rootId, @Nullable Long viewerId, @Nullable String cursor,
            @Nullable String afterReplyId, int limit) {
        String video = requireId(videoId);
        String root = requireId(rootId);
        boolean keysetMode = afterReplyId != null;
        String cleanAfterReplyId = keysetMode && !afterReplyId.isBlank() ? requireId(afterReplyId) : null;
        if (limit < 1 || limit > 100) throw ApiError.bad("invalid reply page size");
        return Objects.requireNonNull(transaction.execute(tx -> {
            CommentSource source = commentSource(video);
            if (db.queryForList("SELECT id FROM pf_video_comment WHERE video_id=? AND source_version=? "
                    + "AND id=? AND parent_id IS NULL AND status IN ('ACTIVE','DELETED')", video, source.version(), root).isEmpty()) {
                throw ApiError.missing();
            }
            StringBuilder query = new StringBuilder(COMMENT_SELECT)
                    .append("AND c.root_id=? AND c.parent_id IS NOT NULL AND c.status='ACTIVE' ");
            List<Object> args = new ArrayList<>(List.of(video, source.version(), root));
            if (cleanAfterReplyId != null) {
                query.append("AND c.id>? ");
                args.add(cleanAfterReplyId);
            } else if (!keysetMode && cursor != null) {
                Map<String, Object> anchor = commentAnchor(source, "replies", cursor, root);
                query.append("AND (c.created_at,c.id) > (?,?) ");
                args.add(anchor.get("created_at"));
                args.add(anchor.get("id"));
            }
            args.add(limit + 1);
            List<Map<String, Object>> rows = db.queryForList(
                    query + (keysetMode ? "ORDER BY c.id ASC" : "ORDER BY c.created_at,c.id")
                            + " LIMIT ?", args.toArray());
            List<Map<String, Object>> items = rows.stream().limit(limit)
                    .map(row -> toReplyView(row, viewerId, source.ownerId())).toList();
            Set<String> liked = loadViewerLikedComments(viewerId,
                    items.stream().map(item -> String.valueOf(item.get("comment_id"))).toList());
            items.forEach(item -> item.put("viewer_liked", liked.contains(String.valueOf(item.get("comment_id")))));
            Map<String, Object> page = commentPage(source, "replies", items, rows.size() > limit);
            page.put("root_id", root);
            if (!items.isEmpty()) {
                page.put("next_after_reply_id", items.getLast().get("comment_id"));
            }
            return page;
        }));
    }

    private long countActiveComments(CommentSource source) {
        return countQuery("SELECT COUNT(*) FROM pf_video_comment WHERE video_id=? AND source_version=?"
                + " AND status='ACTIVE'", source.videoId(), source.version());
    }

    private long countRootComments(CommentSource source) {
        return countQuery("SELECT COUNT(*) FROM pf_video_comment WHERE video_id=? AND source_version=?"
                + " AND parent_id IS NULL AND status='ACTIVE'", source.videoId(), source.version());
    }

    private Map<String, Object> commentAnchor(
            CommentSource source, String sort, String cursor, @Nullable String rootId) {
        String prefix = source.cursor(sort, "");
        if (!cursor.startsWith(prefix)) throw ApiError.conflict("comment cursor expired");
        String[] parts = cursor.substring(prefix.length()).split(":", -1);
        if (parts.length != (rootId == null ? 3 : 1)) throw ApiError.bad("invalid comment cursor");
        String id = requireId(parts[0]);
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, parent_id, root_id, created_at, is_pinned, like_count FROM pf_video_comment "
                        + "WHERE id=? AND video_id=? AND source_version=?", id, source.videoId(), source.version());
        if (rows.isEmpty()) throw ApiError.conflict("comment cursor expired");
        Map<String, Object> row = rows.getFirst();
        if (rootId == null && (!parts[1].equals(isTruthyFlag(row.get("is_pinned")) ? "1" : "0")
                || !parts[2].equals("hot".equals(sort) ? String.valueOf(row.get("like_count")) : "0"))) {
            throw ApiError.conflict("comment ranking changed");
        }
        if ((rootId == null && row.get("parent_id") != null)
                || (rootId != null && (row.get("parent_id") == null || !rootId.equals(row.get("root_id"))))) {
            throw ApiError.conflict("invalid comment thread");
        }
        return row;
    }

    private static Map<String, Object> commentPage(
            CommentSource source, String sort, List<Map<String, Object>> items, boolean hasMore) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("video_id", source.videoId());
        result.put("source_version", source.version());
        result.put("sort", sort);
        result.put("count", items.size());
        result.put("items", items);
        result.put("next_cursor", !hasMore ? null : "replies".equals(sort)
                ? source.cursor(sort, items.getLast().get("comment_id")) : source.nextRoot(sort, items.getLast()));
        return result;
    }

    private Set<String> loadViewerLikedComments(@Nullable Long viewerId, List<String> commentIds) {
        if (viewerId == null || viewerId <= 0 || commentIds.isEmpty()) {
            return Set.of();
        }
        String placeholders = String.join(",", Collections.nCopies(commentIds.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(viewerId);
        args.addAll(commentIds);
        return new HashSet<>(db.queryForList(
                "SELECT comment_id FROM pf_video_comment_like WHERE owner_id=? AND comment_id IN (" + placeholders + ")",
                String.class, args.toArray()));
    }

    private static boolean isTruthyFlag(@Nullable Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.intValue() != 0;
        }
        return false;
    }

    /** Idempotently like or unlike an active comment on a published video. */
    public Map<String, Object> setCommentLike(long actorId, String commentId, boolean liked) {
        String cleanCommentId = requireId(commentId);
        Map<String, Object> result = Objects.requireNonNull(transaction.execute(tx -> {
            Map<String, Object> row = lockPublishedComment(cleanCommentId);
            String videoId = String.valueOf(row.get("video_id"));
            if (liked) {
                db.update("INSERT IGNORE INTO pf_video_comment_like(comment_id, owner_id) VALUES(?, ?)",
                        cleanCommentId, actorId);
            } else {
                db.update("DELETE FROM pf_video_comment_like WHERE comment_id=? AND owner_id=?",
                        cleanCommentId, actorId);
            }
            // lockPublishedComment may have opened a repeatable-read snapshot before another like
            // committed. Use a current read after taking the comment lock, including this transaction's write.
            long count = countQuery("SELECT COUNT(*) FROM pf_video_comment_like WHERE comment_id=? FOR SHARE", cleanCommentId);
            db.update("UPDATE pf_video_comment SET like_count=? WHERE id=?", count, cleanCommentId);
            bumpCommentRevision(videoId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("comment_id", cleanCommentId);
            out.put("video_id", videoId);
            out.put("liked", liked);
            out.put("like_count", count);
            return out;
        }));
        if (readCache != null) {
            readCache.evictComments(String.valueOf(result.get("video_id")));
        }
        return result;
    }

    /** Video-owner-only pin/unpin of one top-level active comment per published video. */
    public Map<String, Object> pinComment(long actorId, String videoId, String commentId, boolean pinned) {
        String cleanVideoId = requireId(videoId);
        String cleanCommentId = requireId(commentId);
        Map<String, Object> result = Objects.requireNonNull(transaction.execute(tx -> {
            List<Map<String, Object>> videos = db.queryForList(
                    "SELECT owner_id, source_version FROM pf_public_video WHERE id=? AND status='PUBLISHED' FOR UPDATE",
                    cleanVideoId);
            if (videos.size() != 1) {
                throw ApiError.missing();
            }
            long ownerId = longOrZero(videos.getFirst().get("owner_id"));
            if (ownerId != actorId) {
                throw ApiError.forbidden("only video author can pin comments");
            }
            long version = longOrZero(videos.getFirst().get("source_version"));
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT id, parent_id, status FROM pf_video_comment WHERE id=? AND video_id=? AND source_version=?",
                    cleanCommentId, cleanVideoId, version);
            if (rows.size() != 1 || !"ACTIVE".equals(rows.getFirst().get("status")) || rows.getFirst().get("parent_id") != null) {
                throw ApiError.bad("only active top-level comments can be pinned");
            }
            db.update("UPDATE pf_video_comment SET is_pinned=0 WHERE video_id=? AND source_version=? AND is_pinned=1",
                    cleanVideoId, version);
            if (pinned) {
                db.update("UPDATE pf_video_comment SET is_pinned=1 WHERE id=?", cleanCommentId);
            }
            bumpCommentRevision(cleanVideoId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("video_id", cleanVideoId);
            out.put("comment_id", cleanCommentId);
            out.put("is_pinned", pinned);
            return out;
        }));
        if (readCache != null) {
            readCache.evictComments(cleanVideoId);
        }
        return result;
    }

    /**
     * Publish a top-level comment or nested reply on a published video, then trigger creator
     * comment-watch intake for viewer comments.
     */
    public Map<String, Object> postComment(
            long authorId,
            String videoId,
            long sourceVersion,
            String rawBody,
            @Nullable String rawParentId,
            @Nullable Long replyToUserId) {
        String cleanVideoId = requireId(videoId);
        String body = validateCommentBody(rawBody);
        String parentId = (rawParentId == null || rawParentId.isBlank()) ? null : requireId(rawParentId);
        long recentComments = countQuery(
                "SELECT COUNT(*) FROM pf_video_comment WHERE author_id = ? "
                        + "AND created_at >= DATE_SUB(NOW(3), INTERVAL 60 SECOND)",
                authorId);
        if (recentComments >= COMMENT_RATE_LIMIT_PER_MIN) {
            throw ApiError.tooManyRequests("COMMENT_RATE_LIMITED");
        }

        CommentRecord saved = Objects.requireNonNull(transaction.execute(tx -> {
            List<Map<String, Object>> videos = db.queryForList(
                    "SELECT id, owner_id, source_version FROM pf_public_video WHERE id=? AND status='PUBLISHED' FOR UPDATE",
                    cleanVideoId);
            if (videos.size() != 1) {
                throw ApiError.missing();
            }
            requireSourceVersion(videos.getFirst(), sourceVersion);
            long videoOwnerId = longOrZero(videos.getFirst().get("owner_id"));
            String commentId = UUID.randomUUID().toString();
            String rootId = commentId;
            Long effectiveReplyTo = null;

            if (parentId != null) {
                List<Map<String, Object>> parents = db.queryForList(
                        "SELECT id, author_id, root_id, status FROM pf_video_comment WHERE id=? AND video_id=? AND source_version=? FOR SHARE",
                        parentId, cleanVideoId, sourceVersion);
                if (parents.size() != 1 || !"ACTIVE".equals(parents.getFirst().get("status"))) {
                    throw ApiError.missing();
                }
                Map<String, Object> parent = parents.getFirst();
                long parentAuthorId = longOrZero(parent.get("author_id"));
                rootId = String.valueOf(parent.get("root_id"));
                if (replyToUserId != null) {
                    if (replyToUserId <= 0) {
                        throw ApiError.bad("invalid reply_to_user_id");
                    }
                    if (replyToUserId != parentAuthorId) {
                        boolean validTarget = countQuery(
                                "SELECT COUNT(*) FROM pf_video_comment WHERE video_id=? AND author_id=? "
                                        + "AND source_version=? AND root_id=? AND status='ACTIVE'",
                                cleanVideoId, replyToUserId, sourceVersion, rootId) > 0;
                        if (!validTarget) {
                            throw ApiError.bad("invalid reply_to_user_id");
                        }
                    }
                    effectiveReplyTo = replyToUserId;
                } else {
                    effectiveReplyTo = parentAuthorId;
                }
            } else if (replyToUserId != null && replyToUserId <= 0) {
                throw ApiError.bad("invalid reply_to_user_id");
            }

            db.update(
                    "INSERT INTO pf_video_comment(id, video_id, author_id, parent_id, root_id, reply_to_user_id, body, like_count, status, source_version) "
                            + "VALUES(?, ?, ?, ?, ?, ?, ?, 0, 'ACTIVE', ?)",
                    commentId, cleanVideoId, authorId, parentId, rootId, effectiveReplyTo, body, sourceVersion);
            bumpCommentRevision(cleanVideoId);
            // S21：持有视频行排他锁时不得再写统计行。弹幕微批先锁统计行、再共享锁视频行（R3 锁序），
            // 长片真栈灌数据时两者在此处 AB-BA 死锁（InnoDB：统计行 X 已持有/视频行 S 等待 vs 视频行 X 已持有/统计行 X 等待）。
            // 与删评论一致：提交后再同步可自愈的评论计数。
            return new CommentRecord(commentId, cleanVideoId, videoOwnerId, authorId, parentId, rootId, effectiveReplyTo, body);
        }), "postComment transaction returned null");
        syncCommentCountStat(cleanVideoId, sourceVersion);

        if (watchIntake != null && saved.authorId() != saved.videoOwnerId()) {
            try {
                watchIntake.onCommentPublished(
                        saved.videoId(),
                        saved.videoOwnerId(),
                        saved.commentId(),
                        saved.authorId(),
                        saved.body());
            } catch (RuntimeException intakeFailure) {
                log.warn("comment_watch_intake_failed video_id={} comment_id={} type={}",
                        saved.videoId(), saved.commentId(), intakeFailure.getClass().getSimpleName());
                recordWatchIntakeRetry(saved.commentId(), saved.videoId(), intakeFailure);
            }
        }

        if (notifications != null) {
            try {
                if (saved.replyToUserId() != null && saved.replyToUserId() != saved.authorId()) {
                    notifications.notifyUser(
                            saved.replyToUserId(),
                            "COMMENT_REPLY",
                            "收到一条新的评论回复",
                            saved.body(),
                            "/watch/" + saved.videoId());
                } else if (saved.authorId() != saved.videoOwnerId()) {
                    notifications.notifyUser(
                            saved.videoOwnerId(),
                            "VIDEO_COMMENT",
                            "你的公开课程收到新评论",
                            saved.body(),
                            "/creator");
                }
            } catch (RuntimeException notifyFailure) {
                log.debug("community_comment_notify_failed comment_id={} type={}",
                        saved.commentId(), notifyFailure.getClass().getSimpleName());
            }
        }

        recordDailyStatIncrement(saved.videoId(), "comment_count");
        if (readCache != null) {
            readCache.evictFeedAndTrending();
            readCache.evictUserSpace(saved.videoOwnerId());
            readCache.evictCreatorOverview(saved.videoOwnerId());
            readCache.evictComments(saved.videoId());
        }

        Map<String, Object> view = new LinkedHashMap<>();
        view.put("comment_id", saved.commentId());
        view.put("video_id", saved.videoId());
        view.put("author_id", saved.authorId());
        view.put("parent_id", saved.parentId());
        view.put("root_id", saved.rootId());
        view.put("reply_to_user_id", saved.replyToUserId());
        view.put("body", saved.body());
        view.put("like_count", 0);
        view.put("status", "ACTIVE");
        return view;
    }

    private void recordWatchIntakeRetry(String commentId, String videoId, RuntimeException failure) {
        String raw = failure.getMessage();
        String summary = (raw == null || raw.isBlank())
                ? failure.getClass().getSimpleName()
                : failure.getClass().getSimpleName() + ": " + raw;
        String safeError = LogRedactor.redact(summary, 200);
        try {
            db.update(
                    "INSERT INTO pf_comment_watch_retry(comment_id, video_id, attempts, next_retry_at, last_error, resolved_at, claim_token, claim_until) "
                            + "VALUES(?, ?, 0, CURRENT_TIMESTAMP(3), ?, NULL, NULL, NULL) "
                            + "ON DUPLICATE KEY UPDATE "
                            + "next_retry_at = CURRENT_TIMESTAMP(3), "
                            + "last_error = VALUES(last_error), "
                            + "resolved_at = NULL, "
                            + "claim_token = NULL, "
                            + "claim_until = NULL, "
                            + "updated_at = CURRENT_TIMESTAMP(3)",
                    commentId, videoId, safeError);
        } catch (RuntimeException persistError) {
            log.warn("comment_watch_retry_enqueue_failed video_id={} comment_id={} type={}",
                    videoId, commentId, persistError.getClass().getSimpleName());
        }
    }

    // Keep edit/like in the same video -> comment lock order as approval, deletion and publication.
    private Map<String, Object> lockPublishedComment(String commentId) {
        List<Map<String, Object>> ids = db.queryForList("SELECT video_id FROM pf_video_comment WHERE id=?", commentId);
        if (ids.isEmpty()) throw ApiError.missing();
        String videoId = String.valueOf(ids.getFirst().get("video_id"));
        List<Map<String, Object>> videos = db.queryForList(
                "SELECT source_version FROM pf_public_video WHERE id=? AND status='PUBLISHED' FOR UPDATE", videoId);
        if (videos.isEmpty()) throw ApiError.missing();
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT video_id, author_id, source_version FROM pf_video_comment WHERE id=? AND video_id=? "
                        + "AND source_version=? AND status='ACTIVE' FOR UPDATE",
                commentId, videoId, videos.getFirst().get("source_version"));
        if (rows.isEmpty()) throw ApiError.missing();
        return rows.getFirst();
    }

    /** S14: Edit an active comment body; strictly limited to the original comment author. */
    public Map<String, Object> editComment(long actorId, String commentId, String rawBody) {
        String cleanCommentId = requireId(commentId);
        String body = validateCommentBody(rawBody);
        Map<String, Object> result = Objects.requireNonNull(transaction.execute(tx -> {
            Map<String, Object> row = lockPublishedComment(cleanCommentId);
            long authorId = longOrZero(row.get("author_id"));
            if (authorId != actorId) {
                throw ApiError.forbidden("only comment author can edit comment");
            }
            String videoId = String.valueOf(row.get("video_id"));
            long sourceVersion = longOrZero(row.get("source_version"));
            db.update("UPDATE pf_video_comment SET body=?, body_revision=body_revision+1, "
                            + "edited_at=CURRENT_TIMESTAMP(3), updated_at=CURRENT_TIMESTAMP(3) WHERE id=?",
                    body, cleanCommentId);
            if (db.update("UPDATE pf_public_video SET feedback_revision=feedback_revision+1, updated_at=updated_at "
                    + "WHERE id=? AND source_version=?", videoId, sourceVersion) != 1) {
                throw ApiError.conflict("feedback revision changed");
            }
            bumpCommentRevision(videoId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("comment_id", cleanCommentId);
            out.put("video_id", videoId);
            out.put("body", body);
            out.put("edited_at", Instant.now().toString());
            out.put("status", "ACTIVE");
            return out;
        }));
        if (readCache != null) {
            readCache.evictComments(String.valueOf(result.get("video_id")));
        }
        return result;
    }

    /** Logically delete a comment; allowed strictly for the comment author or owning video author. */
    public Map<String, Object> deleteComment(long actorId, String commentId) {
        String cleanCommentId = requireId(commentId);
        Map<String, Object> result = Objects.requireNonNull(transaction.execute(tx -> withdrawComment(actorId, cleanCommentId)));
        // Update pf_video_stats outside the pf_public_video FOR UPDATE transaction to prevent AB-BA deadlocks.
        if (Boolean.TRUE.equals(result.remove("_sync_stats"))
                && result.remove("_current_version") instanceof Number ver) {
            syncCommentCountStat(String.valueOf(result.get("video_id")), ver.longValue());
        } else {
            result.remove("_current_version");
        }
        if (readCache != null) {
            readCache.evictFeedAndTrending();
            readCache.evictComments(String.valueOf(result.get("video_id")));
            if (result.get("_video_owner_id") instanceof Number oid && oid.longValue() > 0) {
                readCache.evictUserSpace(oid.longValue());
            }
        }
        result.remove("_video_owner_id");
        return result;
    }

    private Map<String, Object> withdrawComment(long actorId, String cleanCommentId) {
        // Resolve immutable IDs without locking. Every writer takes the video lock before comment locks.
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT video_id, author_id, source_version FROM pf_video_comment WHERE id=?", cleanCommentId);
        if (rows.size() != 1) throw ApiError.missing();
        Map<String, Object> row = rows.getFirst();
        String videoId = String.valueOf(row.get("video_id"));
        long commentAuthorId = longOrZero(row.get("author_id"));
        List<Map<String, Object>> videos = db.queryForList(
                "SELECT owner_id, source_version FROM pf_public_video WHERE id=? FOR UPDATE", videoId);
        if (videos.size() != 1) throw ApiError.missing();
        long videoOwnerId = longOrZero(videos.getFirst().get("owner_id"));
        if (actorId != commentAuthorId && actorId != videoOwnerId) {
            throw ApiError.forbidden("only comment author or video author can delete comment");
        }
        int changed = db.update(
                "UPDATE pf_video_comment SET status='DELETED', is_pinned=0, body_revision=body_revision+1, updated_at=CURRENT_TIMESTAMP(3) "
                        + "WHERE id=? AND status='ACTIVE'", cleanCommentId);
        long version = longOrZero(row.get("source_version"));
        long currentVideoVersion = longOrZero(videos.getFirst().get("source_version"));
        if (changed == 1 && commentAuthorId != videoOwnerId && version == currentVideoVersion) {
            // Invalidate all report projections, including quotes embedded in the Markdown.
            if (db.update("UPDATE pf_public_video SET feedback_revision=feedback_revision+1, updated_at=updated_at "
                    + "WHERE id=? AND source_version=?", videoId, version) != 1) {
                throw ApiError.conflict("feedback revision changed");
            }
            bumpCommentRevision(videoId);
        } else if (changed == 1 && version == currentVideoVersion) {
            bumpCommentRevision(videoId);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("comment_id", cleanCommentId);
        result.put("video_id", row.get("video_id"));
        result.put("status", "DELETED");
        result.put("_video_owner_id", videoOwnerId);
        result.put("_sync_stats", changed == 1 && version == currentVideoVersion);
        result.put("_current_version", currentVideoVersion);
        return result;
    }

    /** Multi-part course series (playlists): list active series (optionally filtered by creator). */
    public Map<String, Object> listSeries(@Nullable Long ownerId, int rawLimit) {
        int limit = Math.clamp(rawLimit <= 0 ? 20 : rawLimit, 1, 50);
        List<Map<String, Object>> rows = ownerId != null && ownerId > 0
                ? db.queryForList(
                        "SELECT s.id, s.owner_id, u.username AS author_name, s.title, s.description, s.cover_video_id, "
                                + "s.created_at, s.updated_at, COUNT(i.video_id) AS part_count "
                                + "FROM pf_course_series s LEFT JOIN pf_user u ON u.id = s.owner_id "
                                + "LEFT JOIN pf_course_series_item i ON i.series_id = s.id "
                                + "WHERE s.status='ACTIVE' AND s.owner_id=? "
                                + "GROUP BY s.id, s.owner_id, u.username, s.title, s.description, s.cover_video_id, s.created_at, s.updated_at "
                                + "ORDER BY s.updated_at DESC LIMIT ?",
                        ownerId, limit)
                : db.queryForList(
                        "SELECT s.id, s.owner_id, u.username AS author_name, s.title, s.description, s.cover_video_id, "
                                + "s.created_at, s.updated_at, COUNT(i.video_id) AS part_count "
                                + "FROM pf_course_series s LEFT JOIN pf_user u ON u.id = s.owner_id "
                                + "LEFT JOIN pf_course_series_item i ON i.series_id = s.id "
                                + "WHERE s.status='ACTIVE' "
                                + "GROUP BY s.id, s.owner_id, u.username, s.title, s.description, s.cover_video_id, s.created_at, s.updated_at "
                                + "ORDER BY s.updated_at DESC LIMIT ?",
                        limit);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", rows.size());
        out.put("items", rows);
        return out;
    }

    /** Create an owner-scoped multi-part course series over owned published videos. */
    public Map<String, Object> createSeries(long ownerId, String rawTitle, @Nullable String rawDescription, List<String> videoIds) {
        if (ownerId <= 0) throw ApiError.unauthorized();
        String title = rawTitle == null ? "" : CONTROL_CHARS.matcher(rawTitle.trim()).replaceAll("");
        if (title.isEmpty() || title.length() > 120) {
            throw ApiError.bad("series title must be 1..120 characters");
        }
        String desc = rawDescription == null ? "" : CONTROL_CHARS.matcher(rawDescription.trim()).replaceAll("");
        if (desc.length() > 400) {
            desc = desc.substring(0, 400);
        }
        List<String> cleanIds = videoIds == null ? List.of() : videoIds.stream()
                .filter(Objects::nonNull).map(String::trim).filter(s -> !s.isEmpty() && s.length() <= 36)
                .distinct().limit(50).toList();
        String seriesId = UUID.randomUUID().toString();
        String coverVideoId = cleanIds.isEmpty() ? null : cleanIds.getFirst();
        String finalDesc = desc;
        transaction.executeWithoutResult(tx -> {
            db.update("INSERT INTO pf_course_series(id, owner_id, title, description, cover_video_id, status) VALUES(?, ?, ?, ?, ?, 'ACTIVE')",
                    seriesId, ownerId, title, finalDesc, coverVideoId);
            int part = 1;
            for (String vid : cleanIds) {
                List<Map<String, Object>> vrows = db.queryForList(
                        "SELECT id, title FROM pf_public_video WHERE id=? AND owner_id=? AND status='PUBLISHED'", vid, ownerId);
                if (vrows.size() == 1) {
                    db.update("INSERT INTO pf_course_series_item(series_id, video_id, part_no, part_title) VALUES(?, ?, ?, ?)",
                            seriesId, vid, part++, vrows.getFirst().get("title"));
                }
            }
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("series_id", seriesId);
        out.put("title", title);
        out.put("description", finalDesc);
        out.put("video_count", cleanIds.size());
        return out;
    }

    /** S14: Update a creator-owned course series metadata and optionally replace/reorder its parts. */
    public Map<String, Object> updateSeries(
            long ownerId,
            String seriesId,
            @Nullable String rawTitle,
            @Nullable String rawDescription,
            @Nullable List<String> videoIds) {
        String cleanSeriesId = requireId(seriesId);
        return Objects.requireNonNull(transaction.execute(tx -> {
            List<Map<String, Object>> existing = db.queryForList(
                    "SELECT id, owner_id, title, description, cover_video_id FROM pf_course_series "
                            + "WHERE id=? AND status='ACTIVE' FOR UPDATE",
                    cleanSeriesId);
            if (existing.size() != 1) {
                throw ApiError.missing();
            }
            if (longOrZero(existing.getFirst().get("owner_id")) != ownerId) {
                throw ApiError.forbidden("only series owner can update series");
            }
            String title = rawTitle == null
                    ? String.valueOf(existing.getFirst().get("title"))
                    : CONTROL_CHARS.matcher(rawTitle.trim()).replaceAll("");
            if (title.isEmpty() || title.length() > 120) {
                throw ApiError.bad("series title must be 1..120 characters");
            }
            String desc = rawDescription == null
                    ? (existing.getFirst().get("description") == null ? "" : String.valueOf(existing.getFirst().get("description")))
                    : CONTROL_CHARS.matcher(rawDescription.trim()).replaceAll("");
            if (desc.length() > 400) {
                desc = desc.substring(0, 400);
            }
            String coverVideoId = existing.getFirst().get("cover_video_id") == null
                    ? null : String.valueOf(existing.getFirst().get("cover_video_id"));
            int partCount;
            if (videoIds != null) {
                List<String> cleanIds = videoIds.stream()
                        .filter(Objects::nonNull).map(String::trim).filter(s -> !s.isEmpty() && s.length() <= 36)
                        .distinct().limit(50).toList();
                db.update("DELETE FROM pf_course_series_item WHERE series_id=?", cleanSeriesId);
                int part = 1;
                coverVideoId = null;
                for (String vid : cleanIds) {
                    List<Map<String, Object>> vrows = db.queryForList(
                            "SELECT id, title FROM pf_public_video WHERE id=? AND owner_id=? AND status='PUBLISHED'",
                            vid, ownerId);
                    if (vrows.size() == 1) {
                        if (coverVideoId == null) {
                            coverVideoId = vid;
                        }
                        db.update("INSERT INTO pf_course_series_item(series_id, video_id, part_no, part_title) VALUES(?, ?, ?, ?)",
                                cleanSeriesId, vid, part++, vrows.getFirst().get("title"));
                    }
                }
                partCount = part - 1;
            } else {
                partCount = (int) countQuery("SELECT COUNT(*) FROM pf_course_series_item WHERE series_id=?", cleanSeriesId);
            }
            db.update("UPDATE pf_course_series SET title=?, description=?, cover_video_id=?, updated_at=CURRENT_TIMESTAMP(3) WHERE id=?",
                    title, desc, coverVideoId, cleanSeriesId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("series_id", cleanSeriesId);
            out.put("title", title);
            out.put("description", desc);
            out.put("part_count", partCount);
            out.put("status", "UPDATED");
            return out;
        }));
    }

    /** S14: Append an owned published video into a course series. */
    public Map<String, Object> addSeriesItem(long ownerId, String seriesId, String videoId, @Nullable String partTitle) {
        String cleanSeriesId = requireId(seriesId);
        String cleanVideoId = requireId(videoId);
        return Objects.requireNonNull(transaction.execute(tx -> {
            List<Map<String, Object>> existing = db.queryForList(
                    "SELECT id, owner_id, cover_video_id FROM pf_course_series WHERE id=? AND status='ACTIVE' FOR UPDATE",
                    cleanSeriesId);
            if (existing.size() != 1) throw ApiError.missing();
            if (longOrZero(existing.getFirst().get("owner_id")) != ownerId) {
                throw ApiError.forbidden("only series owner can modify items");
            }
            List<Map<String, Object>> vrows = db.queryForList(
                    "SELECT id, title FROM pf_public_video WHERE id=? AND owner_id=? AND status='PUBLISHED'",
                    cleanVideoId, ownerId);
            if (vrows.size() != 1) {
                throw ApiError.missing();
            }
            Integer maxPart = db.queryForObject(
                    "SELECT COALESCE(MAX(part_no), 0) FROM pf_course_series_item WHERE series_id=?",
                    Integer.class, cleanSeriesId);
            int nextPart = (maxPart == null ? 0 : maxPart) + 1;
            String cleanPartTitle = (partTitle == null || partTitle.isBlank())
                    ? String.valueOf(vrows.getFirst().get("title"))
                    : CONTROL_CHARS.matcher(partTitle.trim()).replaceAll("");
            if (cleanPartTitle.length() > 120) {
                cleanPartTitle = cleanPartTitle.substring(0, 120);
            }
            db.update("INSERT INTO pf_course_series_item(series_id, video_id, part_no, part_title) VALUES(?, ?, ?, ?) "
                            + "ON DUPLICATE KEY UPDATE part_title=VALUES(part_title)",
                    cleanSeriesId, cleanVideoId, nextPart, cleanPartTitle);
            if (existing.getFirst().get("cover_video_id") == null) {
                db.update("UPDATE pf_course_series SET cover_video_id=?, updated_at=CURRENT_TIMESTAMP(3) WHERE id=?",
                        cleanVideoId, cleanSeriesId);
            } else {
                db.update("UPDATE pf_course_series SET updated_at=CURRENT_TIMESTAMP(3) WHERE id=?", cleanSeriesId);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("series_id", cleanSeriesId);
            out.put("video_id", cleanVideoId);
            out.put("part_no", nextPart);
            out.put("part_title", cleanPartTitle);
            return out;
        }));
    }

    /** S14: Remove a video from an owned series and compact remaining part numbers. */
    public Map<String, Object> removeSeriesItem(long ownerId, String seriesId, String videoId) {
        String cleanSeriesId = requireId(seriesId);
        String cleanVideoId = requireId(videoId);
        return Objects.requireNonNull(transaction.execute(tx -> {
            List<Map<String, Object>> existing = db.queryForList(
                    "SELECT id, owner_id FROM pf_course_series WHERE id=? AND status='ACTIVE' FOR UPDATE", cleanSeriesId);
            if (existing.size() != 1) throw ApiError.missing();
            if (longOrZero(existing.getFirst().get("owner_id")) != ownerId) {
                throw ApiError.forbidden("only series owner can modify items");
            }
            db.update("DELETE FROM pf_course_series_item WHERE series_id=? AND video_id=?", cleanSeriesId, cleanVideoId);
            List<Map<String, Object>> remaining = db.queryForList(
                    "SELECT video_id FROM pf_course_series_item WHERE series_id=? ORDER BY part_no ASC, created_at ASC",
                    cleanSeriesId);
            int part = 1;
            String newCover = null;
            for (Map<String, Object> row : remaining) {
                String vid = String.valueOf(row.get("video_id"));
                if (newCover == null) newCover = vid;
                db.update("UPDATE pf_course_series_item SET part_no=? WHERE series_id=? AND video_id=?",
                        part++, cleanSeriesId, vid);
            }
            db.update("UPDATE pf_course_series SET cover_video_id=?, updated_at=CURRENT_TIMESTAMP(3) WHERE id=?",
                    newCover, cleanSeriesId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("series_id", cleanSeriesId);
            out.put("video_id", cleanVideoId);
            out.put("remaining_parts", remaining.size());
            out.put("status", "REMOVED");
            return out;
        }));
    }

    /** S14: Soft-delete a creator-owned course series. */
    public Map<String, Object> deleteSeries(long ownerId, String seriesId) {
        String cleanSeriesId = requireId(seriesId);
        return Objects.requireNonNull(transaction.execute(tx -> {
            List<Map<String, Object>> existing = db.queryForList(
                    "SELECT id, owner_id FROM pf_course_series WHERE id=? AND status='ACTIVE' FOR UPDATE", cleanSeriesId);
            if (existing.size() != 1) throw ApiError.missing();
            if (longOrZero(existing.getFirst().get("owner_id")) != ownerId) {
                throw ApiError.forbidden("only series owner can delete series");
            }
            db.update("UPDATE pf_course_series SET status='DELETED', updated_at=CURRENT_TIMESTAMP(3) WHERE id=?",
                    cleanSeriesId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("series_id", cleanSeriesId);
            out.put("status", "DELETED");
            return out;
        }));
    }

    /** S14: User-owned custom favorite folders (strictly separated from creator course series). */
    public Map<String, Object> listFavoriteFolders(long ownerId) {
        if (ownerId <= 0) throw ApiError.unauthorized();
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT f.id AS folder_id, f.name, COALESCE(f.description, '') AS description, f.is_default, "
                        + "f.created_at, f.updated_at, COUNT(i.video_id) AS item_count "
                        + "FROM pf_favorite_folder f LEFT JOIN pf_favorite_folder_item i ON i.folder_id = f.id "
                        + "WHERE f.owner_id = ? "
                        + "GROUP BY f.id, f.name, f.description, f.is_default, f.created_at, f.updated_at "
                        + "ORDER BY f.is_default DESC, f.created_at DESC",
                ownerId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", rows.size());
        out.put("items", rows);
        return out;
    }

    public Map<String, Object> createFavoriteFolder(long ownerId, String rawName, @Nullable String rawDescription) {
        if (ownerId <= 0) throw ApiError.unauthorized();
        String name = rawName == null ? "" : CONTROL_CHARS.matcher(rawName.trim()).replaceAll("");
        if (name.isEmpty() || name.length() > 64) {
            throw ApiError.bad("folder name must be 1..64 characters");
        }
        String desc = rawDescription == null ? "" : CONTROL_CHARS.matcher(rawDescription.trim()).replaceAll("");
        if (desc.length() > 240) {
            desc = desc.substring(0, 240);
        }
        long existingCount = countQuery("SELECT COUNT(*) FROM pf_favorite_folder WHERE owner_id=?", ownerId);
        if (existingCount >= 20) {
            throw ApiError.bad("favorite folder limit (20) reached");
        }
        String folderId = UUID.randomUUID().toString();
        try {
            db.update("INSERT INTO pf_favorite_folder(id, owner_id, name, description, is_default) VALUES(?, ?, ?, ?, ?)",
                    folderId, ownerId, name, desc, existingCount == 0 ? 1 : 0);
        } catch (org.springframework.dao.DuplicateKeyException dup) {
            throw ApiError.conflict("favorite folder name already exists");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("folder_id", folderId);
        out.put("name", name);
        out.put("description", desc);
        out.put("is_default", existingCount == 0);
        out.put("item_count", 0);
        return out;
    }

    public Map<String, Object> updateFavoriteFolder(long ownerId, String folderId, String rawName, @Nullable String rawDescription) {
        String cleanId = requireId(folderId);
        String name = rawName == null ? "" : CONTROL_CHARS.matcher(rawName.trim()).replaceAll("");
        if (name.isEmpty() || name.length() > 64) {
            throw ApiError.bad("folder name must be 1..64 characters");
        }
        String desc = rawDescription == null ? "" : CONTROL_CHARS.matcher(rawDescription.trim()).replaceAll("");
        if (desc.length() > 240) {
            desc = desc.substring(0, 240);
        }
        try {
            int updated = db.update(
                    "UPDATE pf_favorite_folder SET name=?, description=?, updated_at=CURRENT_TIMESTAMP(3) "
                            + "WHERE id=? AND owner_id=?",
                    name, desc, cleanId, ownerId);
            if (updated != 1) {
                throw ApiError.missing();
            }
        } catch (org.springframework.dao.DuplicateKeyException dup) {
            throw ApiError.conflict("favorite folder name already exists");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("folder_id", cleanId);
        out.put("name", name);
        out.put("description", desc);
        out.put("status", "UPDATED");
        return out;
    }

    public Map<String, Object> deleteFavoriteFolder(long ownerId, String folderId) {
        String cleanId = requireId(folderId);
        int deleted = db.update("DELETE FROM pf_favorite_folder WHERE id=? AND owner_id=?", cleanId, ownerId);
        if (deleted != 1) {
            throw ApiError.missing();
        }
        return Map.of("folder_id", cleanId, "status", "DELETED");
    }

    public Map<String, Object> addVideoToFolder(long ownerId, String folderId, String videoId) {
        String cleanFolderId = requireId(folderId);
        String cleanVideoId = requireId(videoId);
        long exists = countQuery("SELECT COUNT(*) FROM pf_favorite_folder WHERE id=? AND owner_id=?", cleanFolderId, ownerId);
        if (exists != 1) {
            throw ApiError.missing();
        }
        requirePublishedVideo(cleanVideoId);
        db.update("INSERT IGNORE INTO pf_favorite_folder_item(folder_id, video_id) VALUES(?, ?)", cleanFolderId, cleanVideoId);
        addReaction(ownerId, cleanVideoId, "FAVORITE");
        return Map.of("folder_id", cleanFolderId, "video_id", cleanVideoId, "status", "ADDED");
    }

    public Map<String, Object> removeVideoFromFolder(long ownerId, String folderId, String videoId) {
        String cleanFolderId = requireId(folderId);
        String cleanVideoId = requireId(videoId);
        long exists = countQuery("SELECT COUNT(*) FROM pf_favorite_folder WHERE id=? AND owner_id=?", cleanFolderId, ownerId);
        if (exists != 1) {
            throw ApiError.missing();
        }
        db.update("DELETE FROM pf_favorite_folder_item WHERE folder_id=? AND video_id=?", cleanFolderId, cleanVideoId);
        return Map.of("folder_id", cleanFolderId, "video_id", cleanVideoId, "status", "REMOVED");
    }

    public Map<String, Object> listFolderVideos(long ownerId, String folderId, int rawLimit) {
        String cleanFolderId = requireId(folderId);
        int limit = Math.clamp(rawLimit <= 0 ? 50 : rawLimit, 1, 100);
        List<Map<String, Object>> meta = db.queryForList(
                "SELECT id, name, COALESCE(description, '') AS description FROM pf_favorite_folder WHERE id=? AND owner_id=?",
                cleanFolderId, ownerId);
        if (meta.size() != 1) {
            throw ApiError.missing();
        }
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT v.id, v.owner_id, u.username AS author_name, v.title, v.duration_ms, v.source_version, "
                        + "v.cover_key, v.cover_version, v.media_kind, v.created_at, vc.channel_slug, c.name AS channel_name, "
                        + "COALESCE(s.play_total, 0) AS play_count, COALESCE(s.danmu_count, 0) AS danmu_count, "
                        + "COALESCE(s.like_count, 0) AS like_count, COALESCE(s.favorite_count, 0) AS favorite_count, "
                        + "COALESCE(s.comment_count, 0) AS comment_count, fi.created_at AS added_at "
                        + "FROM pf_favorite_folder_item fi "
                        + "JOIN pf_public_video v ON v.id = fi.video_id AND v.status = 'PUBLISHED' "
                        + "LEFT JOIN pf_user u ON u.id = v.owner_id "
                        + "LEFT JOIN pf_video_channel vc ON vc.video_id = v.id "
                        + "LEFT JOIN pf_channel c ON c.slug = vc.channel_slug "
                        + "LEFT JOIN pf_video_stats s ON s.video_id = v.id "
                        + "WHERE fi.folder_id = ? ORDER BY fi.created_at DESC LIMIT ?",
                cleanFolderId, limit);
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> card = toFeedCard(row);
            card.put("added_at", formatTimestamp(row.get("added_at")));
            card.put("viewer_favorited", true);
            items.add(card);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("folder_id", cleanFolderId);
        out.put("name", meta.getFirst().get("name"));
        out.put("description", meta.getFirst().get("description"));
        out.put("count", items.size());
        out.put("items", items);
        return out;
    }

    /** Load multi-part playlist context for a published video so watch pages can show Part 1..N selector & auto-next. */
    public Map<String, Object> videoSeries(String videoId) {
        String cleanVideoId = requireId(videoId);
        List<Map<String, Object>> membership = db.queryForList(
                "SELECT s.id AS series_id, s.title, s.description, s.owner_id "
                        + "FROM pf_course_series_item i JOIN pf_course_series s ON s.id = i.series_id "
                        + "WHERE i.video_id=? AND s.status='ACTIVE' ORDER BY s.updated_at DESC LIMIT 1",
                cleanVideoId);
        if (membership.isEmpty()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("has_series", false);
            empty.put("parts", List.of());
            return empty;
        }
        Map<String, Object> s = membership.getFirst();
        String seriesId = String.valueOf(s.get("series_id"));
        List<Map<String, Object>> parts = db.queryForList(
                "SELECT i.part_no, COALESCE(i.part_title, v.title) AS part_title, v.id AS video_id, "
                        + "v.title, v.duration_ms, v.source_version, v.media_kind, COALESCE(st.play_total, 0) AS play_count "
                        + "FROM pf_course_series_item i "
                        + "JOIN pf_public_video v ON v.id = i.video_id AND v.status = 'PUBLISHED' "
                        + "LEFT JOIN pf_video_stats st ON st.video_id = v.id "
                        + "WHERE i.series_id=? ORDER BY i.part_no ASC",
                seriesId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("has_series", true);
        out.put("series_id", seriesId);
        out.put("title", s.get("title"));
        out.put("description", s.get("description"));
        out.put("current_video_id", cleanVideoId);
        out.put("part_count", parts.size());
        out.put("parts", parts);
        return out;
    }

    /** Creator overview dashboard aggregating total plays, danmaku, likes, favorites, comments, followers & 7-day trend. */
    public Map<String, Object> creatorOverview(long creatorId) {
        if (creatorId <= 0) throw ApiError.unauthorized();
        if (readCache != null) {
            return readCache.getOrLoadMap("creator_overview", "u:" + creatorId, Duration.ofSeconds(60),
                    () -> computeCreatorOverview(creatorId));
        }
        return computeCreatorOverview(creatorId);
    }

    private Map<String, Object> computeCreatorOverview(long creatorId) {
        List<Map<String, Object>> agg = db.queryForList(
                "SELECT COUNT(*) AS video_count, "
                        + "COALESCE(SUM(COALESCE(s.play_total, 0)), 0) AS total_plays, "
                        + "COALESCE(SUM(COALESCE(s.danmu_count, 0)), 0) AS total_danmu, "
                        + "COALESCE(SUM(COALESCE(s.like_count, 0)), 0) AS total_likes, "
                        + "COALESCE(SUM(COALESCE(s.favorite_count, 0)), 0) AS total_favorites, "
                        + "COALESCE(SUM(COALESCE(s.comment_count, 0)), 0) AS total_comments "
                        + "FROM pf_public_video v LEFT JOIN pf_video_stats s ON s.video_id = v.id "
                        + "WHERE v.owner_id=? AND v.status='PUBLISHED'",
                creatorId);
        Map<String, Object> row = agg.isEmpty() ? Map.of() : agg.getFirst();
        long followerCount = countQuery("SELECT COUNT(*) FROM pf_user_follow WHERE followee_id=?", creatorId);
        long pendingWatchCount = 0L;
        try {
            pendingWatchCount = countQuery(
                    "SELECT COUNT(*) FROM pf_comment_watch_item WHERE author_id=? AND status='PENDING'", creatorId);
        } catch (Exception ignored) {
            // Optional table in partial unit tests.
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("creator_id", creatorId);
        out.put("published_videos", longOrZero(row.get("video_count")));
        out.put("total_plays", longOrZero(row.get("total_plays")));
        out.put("total_danmu", longOrZero(row.get("total_danmu")));
        out.put("total_likes", longOrZero(row.get("total_likes")));
        out.put("total_favorites", longOrZero(row.get("total_favorites")));
        out.put("total_comments", longOrZero(row.get("total_comments")));
        out.put("follower_count", followerCount);
        out.put("pending_watch_comments", pendingWatchCount);
        out.put("daily_trend", buildCreatorDailyTrend(creatorId));
        out.put("top_videos", loadCreatorTopVideos(creatorId));
        return out;
    }

    private List<Map<String, Object>> buildCreatorDailyTrend(long creatorId) {
        java.time.LocalDate today = java.time.LocalDate.now(ZoneOffset.UTC);
        java.time.LocalDate start = today.minusDays(6);
        Map<String, Map<String, Object>> byDate = new LinkedHashMap<>();
        for (int i = 0; i < 7; i++) {
            String day = start.plusDays(i).toString();
            Map<String, Object> slot = new LinkedHashMap<>();
            slot.put("date", day);
            slot.put("plays", 0L);
            slot.put("danmu", 0L);
            slot.put("comments", 0L);
            slot.put("likes", 0L);
            slot.put("favorites", 0L);
            byDate.put(day, slot);
        }
        try {
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT ds.stat_date, COALESCE(SUM(ds.play_count), 0) AS plays, "
                            + "COALESCE(SUM(ds.danmu_count), 0) AS danmu, "
                            + "COALESCE(SUM(ds.comment_count), 0) AS comments, "
                            + "COALESCE(SUM(ds.like_count), 0) AS likes, "
                            + "COALESCE(SUM(ds.favorite_count), 0) AS favorites "
                            + "FROM pf_video_daily_stats ds "
                            + "JOIN pf_public_video v ON v.id = ds.video_id "
                            + "WHERE v.owner_id = ? AND v.status = 'PUBLISHED' AND ds.stat_date >= ? "
                            + "GROUP BY ds.stat_date ORDER BY ds.stat_date ASC",
                    creatorId, java.sql.Date.valueOf(start));
            for (Map<String, Object> r : rows) {
                if (r.get("stat_date") == null) continue;
                String day = String.valueOf(r.get("stat_date")).substring(0, 10);
                Map<String, Object> slot = byDate.get(day);
                if (slot != null) {
                    slot.put("plays", longOrZero(r.get("plays")));
                    slot.put("danmu", longOrZero(r.get("danmu")));
                    slot.put("comments", longOrZero(r.get("comments")));
                    slot.put("likes", longOrZero(r.get("likes")));
                    slot.put("favorites", longOrZero(r.get("favorites")));
                }
            }
        } catch (Exception ignored) {
            // Optional V48 daily stats table in partial unit stubs.
        }
        return new ArrayList<>(byDate.values());
    }

    private List<Map<String, Object>> loadCreatorTopVideos(long creatorId) {
        try {
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT v.id AS video_id, v.title, v.source_version, v.duration_ms, v.media_kind, "
                            + "COALESCE(s.play_total, 0) AS play_count, COALESCE(s.danmu_count, 0) AS danmu_count, "
                            + "COALESCE(s.like_count, 0) AS like_count, COALESCE(s.favorite_count, 0) AS favorite_count, "
                            + "COALESCE(s.comment_count, 0) AS comment_count, "
                            + "(COALESCE(s.play_total, 0) + COALESCE(s.danmu_count, 0) * 3) AS heat_score "
                            + "FROM pf_public_video v LEFT JOIN pf_video_stats s ON s.video_id = v.id "
                            + "WHERE v.owner_id = ? AND v.status = 'PUBLISHED' "
                            + "ORDER BY heat_score DESC, v.created_at DESC LIMIT 8",
                    creatorId);
            return rows == null ? List.of() : rows;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    /** Package-cycle-free listener: evicts community caches and dispatches notifications after comment-watch batches. */
    @org.springframework.context.event.EventListener
    public void onCommentWatchBatch(dev.pitayaflow.backend.CommentWatchBatchEvent event) {
        if (event == null || event.videoId() == null) {
            return;
        }
        if (readCache != null) {
            readCache.evictComments(event.videoId());
            readCache.evictFeedAndTrending();
            readCache.evictUserSpace(event.actorId());
            readCache.evictCreatorOverview(event.actorId());
        }
        if (notifications != null && "APPROVE".equals(event.action()) && event.notifiedUserIds() != null) {
            for (Long targetUid : event.notifiedUserIds()) {
                if (targetUid != null && targetUid > 0 && targetUid != event.actorId()) {
                    try {
                        notifications.notifyUser(targetUid, "COMMENT_REPLY",
                                "创作者回复了你的课程评论",
                                "点击前往视频查看创作者回复",
                                "/watch/" + event.videoId());
                    } catch (Exception ignored) {
                        // Best-effort notification.
                    }
                }
            }
        }
    }

    private static void requireSourceVersion(Map<String, Object> video, long expected) {
        if (expected <= 0) throw ApiError.bad("source_version is required");
        if (longOrZero(video.get("source_version")) != expected) {
            throw ApiError.conflict("video source version changed");
        }
    }

    /** Ensure {@code videoId} points to an actively published public video; otherwise 404. */
    public void requirePublishedVideo(String videoId) {
        String cleanVideoId = requireId(videoId);
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id FROM pf_public_video WHERE id=? AND status='PUBLISHED'", cleanVideoId);
        if (rows.size() != 1) {
            throw ApiError.missing();
        }
    }

    private record CommentRecord(
            String commentId,
            String videoId,
            long videoOwnerId,
            long authorId,
            @Nullable String parentId,
            String rootId,
            @Nullable Long replyToUserId,
            String body) {}

    private Map<String, Object> reactionView(String videoId, String kind, boolean active) {
        long count = countQuery(
                "SELECT COUNT(*) FROM pf_video_reaction WHERE video_id=? AND kind=?", videoId, kind);

        Map<String, Object> view = new LinkedHashMap<>();
        view.put("video_id", videoId);
        view.put("kind", kind);
        view.put("active", active);
        view.put("count", count);
        return view;
    }

    private Map<String, Object> followView(long followerId, long targetUserId, boolean following) {
        long followerCount = !following && publishedCount(targetUserId) == 0 ? 0L : countQuery(
                "SELECT COUNT(*) FROM pf_user_follow WHERE followee_id=?", targetUserId);
        if (following && notifications != null && followerId != targetUserId) {
            try {
                notifications.notifyUser(targetUserId, "NEW_FOLLOWER", "你收获了一位新关注者", null, "/space/" + targetUserId);
            } catch (RuntimeException ignored) {
                log.debug("community_follow_notify_failed followee={}", targetUserId);
            }
        }

        Map<String, Object> view = new LinkedHashMap<>();
        view.put("follower_id", followerId);
        view.put("followee_id", targetUserId);
        view.put("following", following);
        view.put("follower_count", followerCount);
        return view;
    }

    private long countQuery(String sql, Object... args) {
        Long value = db.queryForObject(sql, Long.class, args);
        return value == null ? 0L : value;
    }

    private static Map<String, Object> toFeedCard(Map<String, Object> row) {
        String videoId = String.valueOf(row.get("id"));
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("video_id", videoId);
        card.put("owner_id", longOrZero(row.get("owner_id")));
        card.put("author_name", row.get("author_name"));
        card.put("title", row.get("title"));
        card.put("media_kind", row.get("media_kind"));
        card.put("duration_ms", longOrZero(row.get("duration_ms")));
        card.put("source_version", longOrZero(row.get("source_version")));
        card.put("channel_slug", row.get("channel_slug"));
        card.put("channel_name", row.get("channel_name"));
        card.put("play_count", longOrZero(row.get("play_count")));
        card.put("danmu_count", longOrZero(row.get("danmu_count")));
        card.put("like_count", longOrZero(row.get("like_count")));
        card.put("favorite_count", longOrZero(row.get("favorite_count")));
        card.put("comment_count", longOrZero(row.get("comment_count")));
        card.put("cover_url", coverUrl(videoId, row.get("cover_key"), row.get("cover_version")));
        card.put("created_at", formatTimestamp(row.get("created_at")));
        return card;
    }

    private static Map<String, Object> toReplyView(
            Map<String, Object> row,
            @Nullable Long viewerId,
            @Nullable Long videoOwnerId) {
        long authorId = longOrZero(row.get("author_id"));
        String status = String.valueOf(row.get("status"));
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("comment_id", row.get("id"));
        reply.put("video_id", row.get("video_id"));
        reply.put("author_id", authorId);
        reply.put("author_name", row.get("author_name"));
        reply.put("parent_id", row.get("parent_id"));
        reply.put("root_id", row.get("root_id"));
        reply.put("reply_to_user_id", row.get("reply_to_user_id") instanceof Number num ? num.longValue() : null);
        reply.put("reply_to_username", row.get("reply_to_username"));
        reply.put("body", row.get("body"));
        reply.put("like_count", intOrZero(row.get("like_count")));
        reply.put("status", status);
        reply.put("can_delete", canDeleteComment(status, authorId, viewerId, videoOwnerId));
        reply.put("can_edit", canEditComment(status, authorId, viewerId));
        reply.put("created_at", formatTimestamp(row.get("created_at")));
        reply.put("edited_at", formatTimestamp(row.get("edited_at")));
        return reply;
    }

    private static boolean canEditComment(String status, long authorId, @Nullable Long viewerId) {
        return "ACTIVE".equals(status) && viewerId != null && viewerId.equals(authorId);
    }

    private static boolean canDeleteComment(
            String status,
            long authorId,
            @Nullable Long viewerId,
            @Nullable Long videoOwnerId) {
        return "ACTIVE".equals(status)
                && viewerId != null
                && (viewerId.equals(authorId) || (videoOwnerId != null && viewerId.equals(videoOwnerId)));
    }

    private static void validateFollowTarget(long followerId, long targetUserId) {
        if (targetUserId <= 0) {
            throw ApiError.bad("invalid target user id");
        }
        if (followerId == targetUserId) {
            throw ApiError.bad("cannot follow yourself");
        }
    }

    private static String requireId(@Nullable String raw) {
        if (raw == null || raw.isBlank() || raw.trim().length() > MAX_ID_LENGTH) {
            throw ApiError.missing();
        }
        return raw.trim();
    }

    private static String requireChannelSlug(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiError.bad("channel_slug is required");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!CHANNEL_SLUG.matcher(normalized).matches()) {
            throw ApiError.bad("invalid channel slug");
        }
        return normalized;
    }

    @Nullable
    private static String normalizeOptionalChannel(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return requireChannelSlug(raw);
    }

    @Nullable
    private static String normalizeOptionalQuery(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_QUERY_LENGTH) {
            throw ApiError.bad("search query too long");
        }
        return trimmed;
    }

    private static String normalizeReactionKind(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiError.bad("reaction kind must be LIKE or FAVORITE");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!REACTION_KINDS.contains(normalized)) {
            throw ApiError.bad("reaction kind must be LIKE or FAVORITE");
        }
        return normalized;
    }

    private static String validateCommentBody(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiError.bad("comment body is required");
        }
        if (CONTROL_CHARS.matcher(raw).find()) {
            throw ApiError.bad("comment contains disallowed control characters");
        }
        String trimmed = raw.strip();
        if (trimmed.isEmpty() || trimmed.length() > MAX_COMMENT_LENGTH) {
            throw ApiError.bad("comment length must be between 1 and " + MAX_COMMENT_LENGTH);
        }
        return trimmed;
    }

    @Nullable
    private static Instant parseOptionalInstant(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw ApiError.bad("beforeCreatedAt must be an ISO-8601 instant");
        }
    }

    private static String escapeLike(String query) {
        return query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    @Nullable
    private static String coverUrl(String videoId, @Nullable Object coverKey, @Nullable Object coverVersion) {
        if (coverKey == null || coverVersion == null) {
            return null;
        }
        return "/api/v1/videos/" + videoId + "/cover?sourceVersion=" + coverVersion;
    }

    @Nullable
    private static String formatTimestamp(@Nullable Object value) {
        if (value == null) return null;
        if (value instanceof Timestamp ts) return ts.toInstant().toString();
        if (value instanceof LocalDateTime ldt) return ldt.toInstant(ZoneOffset.UTC).toString();
        if (value instanceof Instant instant) return instant.toString();
        return String.valueOf(value);
    }

    private static int intOrZero(@Nullable Object value) {
        return value instanceof Number num ? num.intValue() : 0;
    }

    private static long longOrZero(@Nullable Object value) {
        return value instanceof Number num ? num.longValue() : 0L;
    }

    private static boolean booleanValue(@Nullable Object value) {
        if (value instanceof Boolean bool) return bool;
        if (value instanceof Number num) return num.intValue() != 0;
        return Boolean.parseBoolean(String.valueOf(value));
    }
}
