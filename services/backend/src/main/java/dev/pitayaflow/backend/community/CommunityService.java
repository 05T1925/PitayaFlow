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
import java.util.Comparator;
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
    // Before V27 a reply could designate an unrelated account. Only resolve public participants.
    private static final String COMMENT_SNAPSHOT_SQL = """
            SELECT c.id, c.video_id, c.author_id, u.username AS author_name,
                   c.parent_id, c.root_id, ru.id AS reply_to_user_id, ru.username AS reply_to_username,
                   c.body, c.like_count, c.status, c.created_at, c.updated_at
            FROM pf_video_comment c
            LEFT JOIN pf_user u ON u.id = c.author_id AND c.status = 'ACTIVE'
            LEFT JOIN pf_user ru ON ru.id = c.reply_to_user_id AND EXISTS (
                SELECT 1 FROM pf_video_comment participant
                WHERE participant.video_id=c.video_id AND participant.source_version=c.source_version
                AND participant.root_id=c.root_id AND participant.author_id=c.reply_to_user_id
                AND participant.status='ACTIVE'
            )
            WHERE c.video_id=? AND c.source_version=?
            """;

    public static final int FEED_DEFAULT_LIMIT = 20;
    public static final int FEED_MAX_LIMIT = 100;
    public static final int HISTORY_LIMIT = 30;
    public static final Set<String> REACTION_KINDS = Set.of("LIKE", "FAVORITE");

    private static final Logger log = LoggerFactory.getLogger(CommunityService.class);
    private static final int MAX_ID_LENGTH = 36;
    private static final int MAX_QUERY_LENGTH = 100;
    private static final int MAX_COMMENT_LENGTH = 1000;
    private static final int COMMENT_FETCH_LIMIT = 500;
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
        if ((beforeCreatedAt == null) != (beforeId == null)) {
            throw ApiError.bad("beforeCreatedAt and beforeId must be given together");
        }

        // Hot anonymous page-1 discovery feed (no search filter, no cursor) served from Redis read-through cache.
        if (readCache != null && viewerId == null && normalizedChannel == null && normalizedQuery == null
                && beforeCreatedAt == null && limit == FEED_DEFAULT_LIMIT) {
            String cacheSuffix = "default:" + sort + ":" + limit;
            return readCache.getOrLoadMap("community_feed", cacheSuffix, Duration.ofSeconds(20),
                    () -> queryFeedUncached(null, null, null, null, limit, null, sort));
        }
        return queryFeedUncached(normalizedChannel, normalizedQuery, beforeCreatedAt, beforeId, limit, viewerId, sort);
    }

    private Map<String, Object> queryFeedUncached(
            @Nullable String normalizedChannel,
            @Nullable String normalizedQuery,
            @Nullable Instant beforeCreatedAt,
            @Nullable String beforeId,
            int limit,
            @Nullable Long viewerId,
            String sort) {
        String ftQuery = normalizedQuery == null ? "" : toFulltextBooleanQuery(normalizedQuery);
        List<Map<String, Object>> rows;
        if (normalizedQuery != null && !ftQuery.isEmpty()) {
            try {
                rows = executeFeedQuery(normalizedChannel, normalizedQuery, ftQuery, beforeCreatedAt, beforeId, limit, sort, true);
            } catch (DataAccessException ex) {
                log.debug("community_feed_ft_fallback type={}", ex.getClass().getSimpleName());
                rows = executeFeedQuery(normalizedChannel, normalizedQuery, "", beforeCreatedAt, beforeId, limit, sort, false);
            }
        } else {
            rows = executeFeedQuery(normalizedChannel, normalizedQuery, "", beforeCreatedAt, beforeId, limit, sort, false);
        }

        boolean hasMore = rows.size() > limit;
        List<Map<String, Object>> kept = hasMore ? rows.subList(0, limit) : rows;

        Map<String, Long> likeCounts = new LinkedHashMap<>();
        Map<String, Long> favoriteCounts = new LinkedHashMap<>();
        Map<String, Long> commentCounts = new LinkedHashMap<>();
        if (!kept.isEmpty()) {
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
        } else {
            page.put("next_before_created_at", null);
            page.put("next_before_id", null);
        }
        page.put("items", items);
        return page;
    }

    private List<Map<String, Object>> executeFeedQuery(
            @Nullable String normalizedChannel,
            @Nullable String normalizedQuery,
            String ftQuery,
            @Nullable Instant beforeCreatedAt,
            @Nullable String beforeId,
            int limit,
            String sort,
            boolean useFulltext) {
        StringBuilder sql = new StringBuilder(
                "SELECT v.id, v.owner_id, u.username AS author_name, v.title, v.duration_ms, v.source_version, "
                        + "v.cover_key, v.cover_version, v.created_at, "
                        + "vc.channel_slug, c.name AS channel_name, "
                        + "COALESCE(s.play_total, 0) AS play_count, COALESCE(s.danmu_count, 0) AS danmu_count "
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
        }
        switch (sort) {
            case "plays" -> sql.append(" ORDER BY play_count DESC, v.created_at DESC, v.id DESC LIMIT ?");
            case "danmu" -> sql.append(" ORDER BY danmu_count DESC, v.created_at DESC, v.id DESC LIMIT ?");
            case "hot" -> sql.append(" ORDER BY (COALESCE(s.play_total, 0) + COALESCE(s.danmu_count, 0) * 3) DESC, v.created_at DESC LIMIT ?");
            default -> sql.append(" ORDER BY v.created_at DESC, v.id DESC LIMIT ?");
        }
        args.add(limit + 1);
        return db.queryForList(sql.toString(), args.toArray());
    }

    /** Bilibili-style Hot Learning Leaderboard ranked by play + 3*danmaku engagement score (Redis cached). */
    public Map<String, Object> trending(int rawLimit) {
        int limit = Math.clamp(rawLimit <= 0 ? 10 : rawLimit, 1, 20);
        if (readCache != null && (limit == 6 || limit == 10 || limit == 20)) {
            return readCache.getOrLoadMap("community_trending", "top" + limit, Duration.ofSeconds(30),
                    () -> queryTrendingUncached(limit));
        }
        return queryTrendingUncached(limit);
    }

    private Map<String, Object> queryTrendingUncached(int limit) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT v.id, v.owner_id, u.username AS author_name, v.title, v.duration_ms, v.source_version, "
                        + "v.cover_key, v.cover_version, v.created_at, "
                        + "vc.channel_slug, c.name AS channel_name, "
                        + "COALESCE(s.play_total, 0) AS play_count, COALESCE(s.danmu_count, 0) AS danmu_count, "
                        + "(COALESCE(s.play_total, 0) + COALESCE(s.danmu_count, 0) * 3) AS heat_score "
                        + "FROM pf_public_video v "
                        + "LEFT JOIN pf_user u ON u.id = v.owner_id "
                        + "LEFT JOIN pf_video_channel vc ON vc.video_id = v.id "
                        + "LEFT JOIN pf_channel c ON c.slug = vc.channel_slug "
                        + "LEFT JOIN pf_video_stats s ON s.video_id = v.id "
                        + "WHERE v.status = 'PUBLISHED' "
                        + "ORDER BY heat_score DESC, v.created_at DESC LIMIT ?",
                limit);
        Map<String, Long> likeCounts = new LinkedHashMap<>();
        Map<String, Long> favoriteCounts = new LinkedHashMap<>();
        Map<String, Long> commentCounts = new LinkedHashMap<>();
        if (!rows.isEmpty()) {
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
                        + "v.status, v.cover_key, v.cover_version, v.created_at, "
                        + "vc.channel_slug, c.name AS channel_name, "
                        + "COALESCE(s.play_total, 0) AS play_count, COALESCE(s.danmu_count, 0) AS danmu_count "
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
        if (!rows.isEmpty()) {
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
     * Bilibili-style high-energy progress bar density histogram: aggregates danmaku density across
     * {@code buckets} equal timeline bins in a single SQL query (Redis cached for 15s).
     */
    public Map<String, Object> danmuDensity(String videoId, @Nullable Long requestedVersion, int rawBuckets) {
        String cleanVideoId = requireId(videoId);
        int buckets = Math.clamp(rawBuckets <= 0 ? 60 : rawBuckets, 10, 120);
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
        if (readCache != null && buckets == 60) {
            String key = cleanVideoId + ":v" + currentVersion + ":b" + buckets;
            return readCache.getOrLoadMap("danmu_density", key, Duration.ofSeconds(15),
                    () -> queryDanmuDensityUncached(cleanVideoId, currentVersion, durationMs, buckets));
        }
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
            readCache.evictUserSpace(ownerId);
        }
        return result;
    }

    /** Idempotently add a {@code LIKE} or {@code FAVORITE} reaction on a published video. */
    public Map<String, Object> addReaction(long ownerId, String videoId, String rawKind) {
        String cleanVideoId = requireId(videoId);
        String kind = normalizeReactionKind(rawKind);
        requirePublishedVideo(cleanVideoId);
        db.update(
                "INSERT INTO pf_video_reaction(owner_id, video_id, kind) VALUES(?, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE kind=VALUES(kind)",
                ownerId, cleanVideoId, kind);
        if (readCache != null) {
            readCache.evictFeedAndTrending();
        }
        return reactionView(cleanVideoId, kind, true);
    }

    /** Idempotently remove a {@code LIKE} or {@code FAVORITE} reaction on a published video. */
    public Map<String, Object> removeReaction(long ownerId, String videoId, String rawKind) {
        String cleanVideoId = requireId(videoId);
        String kind = normalizeReactionKind(rawKind);
        requirePublishedVideo(cleanVideoId);
        db.update(
                "DELETE FROM pf_video_reaction WHERE owner_id=? AND video_id=? AND kind=?",
                ownerId, cleanVideoId, kind);
        if (readCache != null) {
            readCache.evictFeedAndTrending();
        }
        return reactionView(cleanVideoId, kind, false);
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
     * Public creator profile space: uses batch GROUP BY engagement aggregation (eliminating
     * 3N correlated subqueries) and Redis read-through caching for anonymous visitors.
     */
    public Map<String, Object> userSpace(long targetUserId, @Nullable Long viewerId) {
        if (targetUserId <= 0) {
            throw ApiError.missing();
        }
        if (readCache != null && viewerId == null) {
            return readCache.getOrLoadMap("user_space", "anon:" + targetUserId, Duration.ofSeconds(20),
                    () -> profileSnapshot(targetUserId, null));
        }
        return profileSnapshot(targetUserId, viewerId);
    }

    private Map<String, Object> profileSnapshot(long targetUserId, @Nullable Long viewerId) {
        long publicVideoCount = publishedCount(targetUserId);
        if (publicVideoCount == 0 && (viewerId == null || viewerId != targetUserId)) {
            throw ApiError.missing();
        }
        List<Map<String, Object>> users = db.queryForList(
                "SELECT id, username, created_at FROM pf_user WHERE id=?", targetUserId);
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
                        + "v.cover_key, v.cover_version, v.created_at, "
                        + "vc.channel_slug, c.name AS channel_name, "
                        + "COALESCE(s.play_total, 0) AS play_count, COALESCE(s.danmu_count, 0) AS danmu_count "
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
        if (!videoRows.isEmpty()) {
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
        space.put("public_video_count", publicVideoCount);
        space.put("follower_count", followerCount);
        space.put("following_count", followingCount);
        space.put("viewer_following", viewerFollowing);
        space.put("videos", videos);
        return space;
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

    /** Return the caller's 30 most recent watch-history entries. */
    public List<Map<String, Object>> listWatchHistory(long ownerId) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT h.video_id, h.source_version, h.position_ms, h.duration_ms, h.completed, h.updated_at, "
                        + "v.title, v.status AS video_status, v.cover_key, v.cover_version "
                        + "FROM pf_watch_history h "
                        + "LEFT JOIN pf_public_video v ON v.id = h.video_id AND v.source_version=h.source_version "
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
            item.put("cover_url", published ? coverUrl(vid, row.get("cover_key"), row.get("cover_version")) : null);
            item.put("position_ms", longOrZero(row.get("position_ms")));
            item.put("duration_ms", longOrZero(row.get("duration_ms")));
            item.put("completed", booleanValue(row.get("completed")));
            item.put("updated_at", formatTimestamp(row.get("updated_at")));
            items.add(item);
        }
        return items;
    }

    /** Load the two-level nested comment tree (top-level comments + ordered replies) for a published video. */
    public Map<String, Object> listComments(String videoId) {
        return listComments(videoId, null);
    }

    /** Load the two-level nested comment tree with per-comment {@code can_delete} authorization flags. */
    public Map<String, Object> listComments(String videoId, @Nullable Long viewerId) {
        String cleanVideoId = requireId(videoId);
        return Objects.requireNonNull(transaction.execute(tx -> commentSnapshot(cleanVideoId, viewerId)));
    }

    private Map<String, Object> commentSnapshot(String cleanVideoId, @Nullable Long viewerId) {
        List<Map<String, Object>> videos = db.queryForList(
                "SELECT id, owner_id, source_version FROM pf_public_video WHERE id=? AND status='PUBLISHED'",
                cleanVideoId);
        if (videos.size() != 1) {
            throw ApiError.missing();
        }
        long sourceVersion = longOrZero(videos.getFirst().get("source_version"));
        Long videoOwnerId = videos.getFirst().get("owner_id") instanceof Number num ? num.longValue() : null;

        List<Map<String, Object>> recentRows = db.queryForList(
                COMMENT_SNAPSHOT_SQL + "ORDER BY c.created_at DESC, c.id DESC LIMIT ?",
                cleanVideoId, sourceVersion, COMMENT_FETCH_LIMIT);

        List<Map<String, Object>> rows = new ArrayList<>(recentRows);
        rows.sort(Comparator
                .comparing((Map<String, Object> r) -> {
                    String ts = formatTimestamp(r.get("created_at"));
                    return ts == null ? "" : ts;
                })
                .thenComparing(r -> String.valueOf(r.get("id"))));

        Map<String, Map<String, Object>> rootRows = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> repliesByRoot = new LinkedHashMap<>();
        int totalActive = 0;

        for (Map<String, Object> row : rows) {
            String id = String.valueOf(row.get("id"));
            Object parentObj = row.get("parent_id");
            String status = String.valueOf(row.get("status"));
            boolean active = "ACTIVE".equals(status);
            if (active) {
                totalActive++;
            }
            if (parentObj == null) {
                rootRows.put(id, row);
            } else if (active) {
                String rootId = String.valueOf(row.get("root_id"));
                repliesByRoot.computeIfAbsent(rootId, ignored -> new ArrayList<>())
                        .add(toReplyView(row, viewerId, videoOwnerId));
            }
        }

        List<String> missingRoots = new ArrayList<>();
        for (String rootId : repliesByRoot.keySet()) {
            if (!rootRows.containsKey(rootId)) {
                missingRoots.add(rootId);
            }
        }
        if (!missingRoots.isEmpty()) {
            String placeholders = String.join(",", Collections.nCopies(missingRoots.size(), "?"));
            Object[] rootArgs = new Object[2 + missingRoots.size()];
            rootArgs[0] = cleanVideoId;
            rootArgs[1] = sourceVersion;
            for (int i = 0; i < missingRoots.size(); i++) {
                rootArgs[2 + i] = missingRoots.get(i);
            }
            List<Map<String, Object>> fetchedRoots = db.queryForList(
                    COMMENT_SNAPSHOT_SQL + "AND c.id IN (" + placeholders + ")",
                    rootArgs);
            for (Map<String, Object> fetched : fetchedRoots) {
                String rootId = String.valueOf(fetched.get("id"));
                if (!rootRows.containsKey(rootId)) {
                    rootRows.put(rootId, fetched);
                    if ("ACTIVE".equals(fetched.get("status"))) {
                        totalActive++;
                    }
                }
            }
        }

        List<Map<String, Object>> tree = new ArrayList<>();
        List<Map<String, Object>> orderedRoots = new ArrayList<>(rootRows.values());
        orderedRoots.sort(Comparator
                .comparing((Map<String, Object> r) -> {
                    String ts = formatTimestamp(r.get("created_at"));
                    return ts == null ? "" : ts;
                })
                .thenComparing(r -> String.valueOf(r.get("id")))
                .reversed());
        for (Map<String, Object> root : orderedRoots) {
            String rootId = String.valueOf(root.get("id"));
            String status = String.valueOf(root.get("status"));
            long rootAuthorId = longOrZero(root.get("author_id"));
            List<Map<String, Object>> replies = repliesByRoot.getOrDefault(rootId, List.of());
            if (!"ACTIVE".equals(status) && replies.isEmpty()) {
                continue;
            }
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("comment_id", rootId);
            node.put("video_id", cleanVideoId);
            node.put("author_id", "ACTIVE".equals(status) ? rootAuthorId : null);
            node.put("author_name", root.get("author_name"));
            node.put("parent_id", null);
            node.put("root_id", rootId);
            node.put("body", "ACTIVE".equals(status) ? root.get("body") : "该评论已删除");
            node.put("like_count", intOrZero(root.get("like_count")));
            node.put("status", status);
            node.put("can_delete", canDeleteComment(status, rootAuthorId, viewerId, videoOwnerId));
            node.put("created_at", formatTimestamp(root.get("created_at")));
            node.put("reply_count", replies.size());
            node.put("replies", replies);
            tree.add(node);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("video_id", cleanVideoId);
        response.put("source_version", sourceVersion);
        response.put("count", tree.size());
        response.put("total_active", totalActive);
        response.put("items", tree);
        return response;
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
                    "SELECT id, owner_id, source_version FROM pf_public_video WHERE id=? AND status='PUBLISHED' FOR SHARE",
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

            return new CommentRecord(commentId, cleanVideoId, videoOwnerId, authorId, parentId, rootId, effectiveReplyTo, body);
        }), "postComment transaction returned null");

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
                            "/workbench");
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

        if (readCache != null) {
            readCache.evictFeedAndTrending();
            readCache.evictUserSpace(saved.videoOwnerId());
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

    /** Logically delete a comment; allowed strictly for the comment author or owning video author. */
    public Map<String, Object> deleteComment(long actorId, String commentId) {
        String cleanCommentId = requireId(commentId);
        return Objects.requireNonNull(transaction.execute(tx -> withdrawComment(actorId, cleanCommentId)));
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
                "UPDATE pf_video_comment SET status='DELETED', updated_at=CURRENT_TIMESTAMP(3) "
                        + "WHERE id=? AND status='ACTIVE'", cleanCommentId);
        long version = longOrZero(row.get("source_version"));
        if (changed == 1 && commentAuthorId != videoOwnerId
                && version == longOrZero(videos.getFirst().get("source_version"))) {
            // Invalidate all report projections, including quotes embedded in the Markdown.
            if (db.update("UPDATE pf_public_video SET feedback_revision=feedback_revision+1, updated_at=updated_at "
                    + "WHERE id=? AND source_version=?", videoId, version) != 1) {
                throw ApiError.conflict("feedback revision changed");
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("comment_id", cleanCommentId);
        result.put("video_id", row.get("video_id"));
        result.put("status", "DELETED");
        return result;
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
        reply.put("created_at", formatTimestamp(row.get("created_at")));
        return reply;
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
