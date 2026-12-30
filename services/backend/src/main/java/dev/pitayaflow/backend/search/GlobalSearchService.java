package dev.pitayaflow.backend.search;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.VideoSegmentOrigin;
import dev.pitayaflow.backend.community.CommunityReadCache;
import dev.pitayaflow.backend.observability.PitayaMetrics;
import dev.pitayaflow.backend.retrieval.LexicalTokenizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Single-database global search powered by MySQL 8.4 native FULLTEXT ngram indexes
 * with honest engine reporting, snippet clipping, autocomplete suggestions, and strict
 * owner isolation across public videos, multimodal segments, and private interview transcripts.
 */
@Service
public final class GlobalSearchService {
    private static final Logger log = LoggerFactory.getLogger(GlobalSearchService.class);
    private static final int MAX_QUERY_CHARS = 120;
    private static final int MAX_LIMIT = 30;
    private static final int DEFAULT_LIMIT = 10;
    private static final int SNIPPET_MAX_CHARS = 160;
    private static final long SUGGEST_CACHE_TTL_SECONDS = 15L;
    private static final long PUBLIC_SEARCH_CACHE_TTL_SECONDS = 15L;
    private static final Set<String> SCOPES = Set.of("all", "videos", "segments", "interviews");

    private final JdbcTemplate db;
    @Nullable
    private final PitayaMetrics metrics;
    @Nullable
    private final CommunityReadCache readCache;

    private record QueryOutcome(List<Map<String, Object>> rows, boolean usedFulltext) {}

    @Autowired
    public GlobalSearchService(
            JdbcTemplate db,
            @Nullable PitayaMetrics metrics,
            @Nullable CommunityReadCache readCache) {
        this.db = db;
        this.metrics = metrics;
        this.readCache = readCache;
    }

    public GlobalSearchService(JdbcTemplate db, @Nullable PitayaMetrics metrics) {
        this(db, metrics, null);
    }

    public GlobalSearchService(JdbcTemplate db) {
        this(db, null, null);
    }

    public Map<String, Object> search(
            @Nullable Long viewerId,
            String rawQuery,
            @Nullable String rawScope,
            @Nullable Integer rawLimit) {
        long startNanos = System.nanoTime();
        String query = normalizeQuery(rawQuery);
        if (query.isEmpty()) {
            throw ApiError.bad("search query is required");
        }
        String scope = rawScope == null || rawScope.isBlank() ? "all" : rawScope.trim().toLowerCase(Locale.ROOT);
        if (!SCOPES.contains(scope)) {
            throw ApiError.bad("invalid search scope");
        }
        int limit = rawLimit == null || rawLimit <= 0 ? DEFAULT_LIMIT : Math.min(rawLimit, MAX_LIMIT);
        String booleanQuery = toBooleanFulltextQuery(query);
        String likePattern = "%" + escapeLike(query) + "%";

        boolean needVideos = "all".equals(scope) || "videos".equals(scope);
        boolean needSegments = "all".equals(scope) || "segments".equals(scope);

        List<Map<String, Object>> videos = List.of();
        List<Map<String, Object>> segments = List.of();
        String engine = "LIKE_FALLBACK";

        if (needVideos || needSegments) {
            String pubScope = (needVideos && needSegments) ? "pub_all" : (needVideos ? "videos" : "segments");
            Map<String, Object> publicResult = loadPublicSearchCached(pubScope, query, booleanQuery, likePattern, limit, needVideos, needSegments);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> cachedVideos = (List<Map<String, Object>>) publicResult.getOrDefault("videos", List.of());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> cachedSegments = (List<Map<String, Object>>) publicResult.getOrDefault("segments", List.of());
            videos = cachedVideos;
            segments = cachedSegments;
            engine = String.valueOf(publicResult.getOrDefault("engine", "LIKE_FALLBACK"));
        }

        // Private interview search is NEVER shared in public Redis cache; strictly owner-isolated per request.
        List<Map<String, Object>> interviews = (viewerId != null && viewerId > 0
                && ("all".equals(scope) || "interviews".equals(scope)))
                ? searchOwnedInterviews(viewerId, query, likePattern, limit) : List.of();

        int totalHits = videos.size() + segments.size() + interviews.size();
        if (metrics != null) {
            metrics.recordSearch(engine, System.nanoTime() - startNanos, totalHits);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", query);
        out.put("scope", scope);
        out.put("engine", engine);
        out.put("videos", videos);
        out.put("segments", segments);
        out.put("interviews", interviews);
        out.put("total_hits", totalHits);
        return out;
    }

    private Map<String, Object> loadPublicSearchCached(
            String pubScope,
            String query,
            String booleanQuery,
            String likePattern,
            int limit,
            boolean needVideos,
            boolean needSegments) {
        if (readCache != null) {
            String cacheKey = pubScope + ":g" + readCache.publicSearchGeneration() + ":"
                    + CommunityReadCache.hashKeyPart(query.toLowerCase(Locale.ROOT)) + ":" + limit;
            Map<String, Object> result = readCache.getOrLoadMap(
                    "global_search",
                    cacheKey,
                    Duration.ofSeconds(PUBLIC_SEARCH_CACHE_TTL_SECONDS),
                    () -> executePublicSearch(query, booleanQuery, likePattern, limit, needVideos, needSegments));
            result = revalidatePublishedSearch(result);
            int hitCount = (result.get("videos") instanceof List<?> vl ? vl.size() : 0)
                    + (result.get("segments") instanceof List<?> sl ? sl.size() : 0);
            if (hitCount > 0) {
                readCache.recordHotSearch(query);
            }
            return result;
        }
        return executePublicSearch(query, booleanQuery, likePattern, limit, needVideos, needSegments);
    }

    private Map<String, Object> executePublicSearch(
            String query,
            String booleanQuery,
            String likePattern,
            int limit,
            boolean needVideos,
            boolean needSegments) {
        boolean usedFulltext = false;
        boolean fellBackToLike = false;
        List<Map<String, Object>> videos = List.of();
        if (needVideos) {
            QueryOutcome vOut = searchVideos(booleanQuery, likePattern, limit);
            videos = vOut.rows();
            usedFulltext |= vOut.usedFulltext();
            fellBackToLike |= !vOut.usedFulltext();
        }
        List<Map<String, Object>> segments = List.of();
        if (needSegments) {
            QueryOutcome sOut = searchSegments(query, booleanQuery, likePattern, limit);
            segments = sOut.rows();
            usedFulltext |= sOut.usedFulltext();
            fellBackToLike |= !sOut.usedFulltext();
        }
        String engine = (usedFulltext && !fellBackToLike) ? "MYSQL_NGRAM_FULLTEXT" : "LIKE_FALLBACK";
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("engine", engine);
        out.put("videos", videos);
        out.put("segments", segments);
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String,Object> revalidatePublishedSearch(Map<String,Object> cached) {
        Set<String> ids = new LinkedHashSet<>();
        for (String key : List.of("videos", "segments")) {
            Object raw = cached.get(key);
            if (raw instanceof List<?> rows) {
                for (Object value : rows) {
                    if (value instanceof Map<?,?> row && row.get("video_id") != null) ids.add(String.valueOf(row.get("video_id")));
                }
            }
        }
        if (ids.isEmpty()) return cached;
        try {
            String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
            List<Map<String,Object>> rows = db.queryForList(
                    "SELECT id,source_version FROM pf_public_video WHERE status='PUBLISHED' AND id IN (" + placeholders + ")",
                    ids.toArray());
            Map<String,Long> visible = new java.util.HashMap<>();
            for (Map<String,Object> row : rows) visible.put(String.valueOf(row.get("id")), ((Number) row.get("source_version")).longValue());
            Map<String,Object> out = new LinkedHashMap<>(cached);
            for (String key : List.of("videos", "segments")) {
                Object raw = cached.get(key);
                if (!(raw instanceof List<?> list)) continue;
                List<Map<String,Object>> filtered = new ArrayList<>();
                for (Object value : list) {
                    if (!(value instanceof Map<?,?> row)) continue;
                    String id = row.get("video_id") == null ? "" : String.valueOf(row.get("video_id"));
                    long version = row.get("source_version") instanceof Number number ? number.longValue() : -1L;
                    Long current = visible.get(id);
                    if (current != null && version >= 0 && current == version) filtered.add((Map<String,Object>) row);
                }
                out.put(key, filtered);
            }
            return out;
        } catch (DataAccessException error) {
            log.warn("public_search_cache_revalidation_failed type={}", error.getClass().getSimpleName());
            Map<String,Object> empty = new LinkedHashMap<>(cached);
            empty.put("videos", List.of()); empty.put("segments", List.of());
            return empty;
        }
    }

    /** Lightweight prefix/keyword autocomplete suggestions across published titles and channels. */
    public Map<String, Object> suggest(String rawQuery, @Nullable Integer rawLimit) {
        String query = normalizeQuery(rawQuery);
        int limit = rawLimit == null || rawLimit <= 0 ? 8 : Math.min(rawLimit, 15);
        if (query.isEmpty()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("query", "");
            empty.put("items", List.of());
            return empty;
        }
        String cacheKey = "g" + (readCache == null ? 0L : readCache.publicSearchGeneration()) + ":"
                + CommunityReadCache.hashKeyPart(query.toLowerCase(Locale.ROOT)) + ":" + limit;
        if (readCache != null) {
            return readCache.getOrLoadMap("search_suggest", cacheKey, Duration.ofSeconds(SUGGEST_CACHE_TTL_SECONDS),
                    () -> loadSuggest(query, limit));
        }
        return loadSuggest(query, limit);
    }

    /** Public trending search queries ranked by Redis ZSET hits (falls back to popular channel names when cold). */
    public Map<String, Object> trendingQueries(@Nullable Integer rawLimit) {
        int limit = rawLimit == null || rawLimit <= 0 ? 8 : Math.min(rawLimit, 15);
        List<Map<String, Object>> items = readCache != null ? readCache.topHotSearches(limit) : List.of();
        String source = "REDIS_ZSET";
        if (items.isEmpty()) {
            source = "CHANNEL_SEED";
            try {
                List<Map<String, Object>> channels = db.queryForList(
                        "SELECT name FROM pf_channel ORDER BY sort_order ASC LIMIT ?", limit);
                List<Map<String, Object>> seeded = new ArrayList<>(channels.size());
                int rank = 1;
                for (Map<String, Object> ch : channels) {
                    if (ch.get("name") == null) continue;
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("rank", rank++);
                    entry.put("query", String.valueOf(ch.get("name")));
                    entry.put("score", 0L);
                    seeded.add(entry);
                }
                items = seeded;
            } catch (DataAccessException ex) {
                log.debug("hot_search_seed_skipped type={}", ex.getClass().getSimpleName());
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", source);
        out.put("count", items.size());
        out.put("items", items);
        return out;
    }

    private Map<String, Object> loadSuggest(String query, int limit) {
        LinkedHashSet<String> suggestions = new LinkedHashSet<>();
        String likePattern = "%" + escapeLike(query) + "%";
        try {
            List<Map<String, Object>> channels = db.queryForList(
                    "SELECT name FROM pf_channel WHERE name LIKE ? ESCAPE '\\\\' OR slug LIKE ? ESCAPE '\\\\' "
                            + "ORDER BY sort_order ASC LIMIT 4",
                    likePattern, likePattern);
            for (Map<String, Object> ch : channels) {
                if (suggestions.size() >= limit) {
                    break;
                }
                if (ch.get("name") != null) {
                    suggestions.add(String.valueOf(ch.get("name")));
                }
            }
        } catch (DataAccessException ex) {
            log.debug("search_suggest_channel_skipped type={}", ex.getClass().getSimpleName());
        }

        String booleanQuery = toBooleanFulltextQuery(query);
        List<Map<String, Object>> rows = List.of();
        boolean ftSucceeded = false;
        if (!booleanQuery.isEmpty()) {
            try {
                rows = db.queryForList(
                        "SELECT title FROM pf_public_video "
                                + "WHERE status = 'PUBLISHED' AND MATCH(title) AGAINST(? IN BOOLEAN MODE) "
                                + "ORDER BY created_at DESC LIMIT ?",
                        booleanQuery, limit);
                ftSucceeded = true;
            } catch (DataAccessException ex) {
                log.debug("search_suggest_ft_fallback type={}", ex.getClass().getSimpleName());
            }
        }
        if (rows.isEmpty() && (!ftSucceeded || booleanQuery.isEmpty())) {
            rows = db.queryForList(
                    "SELECT title FROM pf_public_video "
                            + "WHERE status = 'PUBLISHED' AND title LIKE ? ESCAPE '\\\\' "
                            + "ORDER BY created_at DESC LIMIT ?",
                    likePattern, limit);
        }
        for (Map<String, Object> r : rows) {
            if (suggestions.size() >= limit) {
                break;
            }
            if (r.get("title") != null) {
                suggestions.add(String.valueOf(r.get("title")));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", query);
        out.put("items", new ArrayList<>(suggestions));
        return out;
    }

    private QueryOutcome searchVideos(String booleanQuery, String likePattern, int limit) {
        if (!booleanQuery.isEmpty()) {
            try {
                // Do NOT fall back to full-table LIKE on legitimate 0-hit FULLTEXT results;
                // only fall back when FULLTEXT is unavailable (short 1-char query or stub DB).
                List<Map<String, Object>> ftRows = db.queryForList(
                        "SELECT v.id AS video_id, v.title, v.duration_ms, v.source_version, v.owner_id, v.media_kind, "
                                + "COALESCE(u.display_name, u.username, '') AS author_name, "
                                + "MATCH(v.title) AGAINST(? IN BOOLEAN MODE) AS score "
                                + "FROM pf_public_video v LEFT JOIN pf_user u ON u.id = v.owner_id "
                                + "WHERE v.status = 'PUBLISHED' AND MATCH(v.title) AGAINST(? IN BOOLEAN MODE) "
                                + "ORDER BY score DESC, v.created_at DESC LIMIT ?",
                        booleanQuery, booleanQuery, limit);
                return new QueryOutcome(ftRows, true);
            } catch (DataAccessException ex) {
                log.debug("search_videos_ft_fallback type={}", ex.getClass().getSimpleName());
            }
        }
        List<Map<String, Object>> likeRows = db.queryForList(
                "SELECT v.id AS video_id, v.title, v.duration_ms, v.source_version, v.owner_id, v.media_kind, "
                        + "COALESCE(u.display_name, u.username, '') AS author_name, 1.0 AS score "
                        + "FROM pf_public_video v LEFT JOIN pf_user u ON u.id = v.owner_id "
                        + "WHERE v.status = 'PUBLISHED' AND v.title LIKE ? ESCAPE '\\\\' "
                        + "ORDER BY v.created_at DESC LIMIT ?",
                likePattern, limit);
        return new QueryOutcome(likeRows, false);
    }

    private QueryOutcome searchSegments(String query, String booleanQuery, String likePattern, int limit) {
        if (!booleanQuery.isEmpty()) {
            try {
                List<Map<String, Object>> ftRows = db.queryForList(
                        "SELECT s.id AS segment_id, v.id AS video_id, v.title AS video_title, v.source_version, v.media_kind, v.duration_ms, "
                                + "s.start_ms, s.end_ms, s.source_type, s.origin, s.time_precision, s.text_content AS snippet, "
                                + "MATCH(s.text_content) AGAINST(? IN BOOLEAN MODE) AS score "
                                + "FROM pf_video_segment s JOIN pf_public_video v "
                                + "ON v.id = s.video_id AND v.source_version = s.source_version "
                                + "WHERE v.status = 'PUBLISHED' AND " + VideoSegmentOrigin.QUOTABLE_SQL + " "
                                + "AND MATCH(s.text_content) AGAINST(? IN BOOLEAN MODE) "
                                + "ORDER BY score DESC, s.start_ms ASC LIMIT ?",
                        booleanQuery, booleanQuery, limit);
                return new QueryOutcome(clipSnippets(ftRows, query), true);
            } catch (DataAccessException ex) {
                log.debug("search_segments_ft_fallback type={}", ex.getClass().getSimpleName());
            }
        }
        List<Map<String, Object>> likeRows = db.queryForList(
                "SELECT s.id AS segment_id, v.id AS video_id, v.title AS video_title, v.source_version, v.media_kind, v.duration_ms, "
                        + "s.start_ms, s.end_ms, s.source_type, s.origin, s.time_precision, s.text_content AS snippet, 1.0 AS score "
                        + "FROM pf_video_segment s JOIN pf_public_video v "
                        + "ON v.id = s.video_id AND v.source_version = s.source_version "
                        + "WHERE v.status = 'PUBLISHED' AND " + VideoSegmentOrigin.QUOTABLE_SQL + " "
                        + "AND s.text_content LIKE ? ESCAPE '\\\\' "
                        + "ORDER BY s.start_ms ASC LIMIT ?",
                likePattern, limit);
        return new QueryOutcome(clipSnippets(likeRows, query), false);
    }

    private List<Map<String, Object>> searchOwnedInterviews(
            long viewerId, String query, String likePattern, int limit) {
        List<Map<String, Object>> byFile = db.queryForList(
                "SELECT m.id AS media_id, m.filename, m.kind, m.duration_ms, m.created_at "
                        + "FROM pf_media m WHERE m.owner_id = ? AND m.status = 'ACTIVE' "
                        + "AND m.filename LIKE ? ESCAPE '\\\\' "
                        + "ORDER BY m.created_at DESC LIMIT ?",
                viewerId, likePattern, limit);
        LinkedHashMap<String, Map<String, Object>> merged = new LinkedHashMap<>();
        for (Map<String, Object> row : byFile) {
            String mid = String.valueOf(row.get("media_id"));
            merged.put(mid, new LinkedHashMap<>(row));
        }
        if (merged.size() < limit) {
            int scanWindow = Math.min(200, Math.max(limit * 8, 40));
            String booleanQuery = toBooleanFulltextQuery(query);
            List<Map<String, Object>> byTranscript = List.of();
            boolean ftTried = false;
            if (!booleanQuery.isEmpty()) {
                try {
                    byTranscript = db.queryForList(
                            "SELECT m.id AS media_id, m.filename, m.kind, m.duration_ms, m.created_at, "
                                    + "seg.start_ms AS matched_start_ms, seg.text_content AS matched_snippet "
                                    + "FROM pf_media m "
                                    + "JOIN pf_transcript_source s ON s.media_id = m.id AND s.media_version = m.content_version "
                                    + "JOIN pf_transcript_segment seg ON seg.source_id = s.id AND seg.revision = s.current_revision "
                                    + "WHERE m.owner_id = ? AND m.status = 'ACTIVE' "
                                    + "AND MATCH(seg.text_content) AGAINST(? IN BOOLEAN MODE) "
                                    + "ORDER BY m.created_at DESC, seg.start_ms ASC LIMIT ?",
                            viewerId, booleanQuery, scanWindow);
                    ftTried = true;
                } catch (DataAccessException ex) {
                    log.debug("search_interview_ft_fallback type={}", ex.getClass().getSimpleName());
                }
            }
            if (!ftTried) {
                try {
                    byTranscript = db.queryForList(
                            "SELECT m.id AS media_id, m.filename, m.kind, m.duration_ms, m.created_at, "
                                    + "seg.start_ms AS matched_start_ms, seg.text_content AS matched_snippet "
                                    + "FROM pf_media m "
                                    + "JOIN pf_transcript_source s ON s.media_id = m.id AND s.media_version = m.content_version "
                                    + "JOIN pf_transcript_segment seg ON seg.source_id = s.id AND seg.revision = s.current_revision "
                                    + "WHERE m.owner_id = ? AND m.status = 'ACTIVE' "
                                    + "AND seg.text_content LIKE ? ESCAPE '\\\\' "
                                    + "ORDER BY m.created_at DESC, seg.start_ms ASC LIMIT ?",
                            viewerId, likePattern, scanWindow);
                } catch (DataAccessException ex) {
                    log.debug("search_interview_transcript_skipped type={}", ex.getClass().getSimpleName());
                }
            }
            for (Map<String, Object> row : byTranscript) {
                if (merged.size() >= limit) {
                    break;
                }
                String mid = String.valueOf(row.get("media_id"));
                Map<String, Object> entry = merged.computeIfAbsent(mid, k -> {
                    Map<String, Object> base = new LinkedHashMap<>();
                    base.put("media_id", row.get("media_id"));
                    base.put("filename", row.get("filename"));
                    base.put("kind", row.get("kind"));
                    base.put("duration_ms", row.get("duration_ms"));
                    base.put("created_at", row.get("created_at"));
                    return base;
                });
                if (!entry.containsKey("matched_snippet") && row.get("matched_snippet") != null) {
                    entry.put("matched_start_ms", row.get("matched_start_ms"));
                    entry.put("matched_snippet", clipAround(String.valueOf(row.get("matched_snippet")), query));
                }
            }
        }
        return new ArrayList<>(merged.values());
    }

    private static List<Map<String, Object>> clipSnippets(List<Map<String, Object>> rows, String query) {
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            Object raw = copy.get("snippet");
            if (raw != null) {
                copy.put("snippet", clipAround(String.valueOf(raw), query));
            }
            String rawOrigin = copy.get("origin") == null ? null : String.valueOf(copy.get("origin"));
            String rawPrecision = copy.get("time_precision") == null ? null : String.valueOf(copy.get("time_precision"));
            copy.put("origin", VideoSegmentOrigin.wire(rawOrigin));
            copy.put("time_precision", VideoSegmentOrigin.resolveTimePrecision(rawOrigin, rawPrecision));
            out.add(copy);
        }
        return out;
    }

    static String clipAround(String text, String query) {
        if (text.length() <= SNIPPET_MAX_CHARS) {
            return text;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        String qLower = query.toLowerCase(Locale.ROOT);
        int pos = lower.indexOf(qLower);
        if (pos < 0 && qLower.length() >= 2) {
            pos = lower.indexOf(qLower.substring(0, 2));
        }
        int start = pos < 0 ? 0 : Math.max(0, pos - 40);
        int end = Math.min(text.length(), start + SNIPPET_MAX_CHARS);
        String slice = text.substring(start, end).strip();
        return (start > 0 ? "…" : "") + slice + (end < text.length() ? "…" : "");
    }

    public static String toBooleanFulltextQuery(String raw) {
        return LexicalTokenizer.toBooleanFulltextQuery(raw);
    }

    private static String normalizeQuery(@Nullable String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.strip();
        return trimmed.length() > MAX_QUERY_CHARS ? trimmed.substring(0, MAX_QUERY_CHARS) : trimmed;
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
