package dev.pitayaflow.backend.search;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.observability.PitayaMetrics;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
    private static final Pattern TOKEN = Pattern.compile("[a-z0-9_+#.-]{2,32}|[\\p{IsHan}]{2,16}");
    private static final Set<String> SCOPES = Set.of("all", "videos", "segments", "interviews");

    private final JdbcTemplate db;
    @Nullable
    private final PitayaMetrics metrics;

    private record QueryOutcome(List<Map<String, Object>> rows, boolean usedFulltext) {}

    @Autowired
    public GlobalSearchService(JdbcTemplate db, @Nullable PitayaMetrics metrics) {
        this.db = db;
        this.metrics = metrics;
    }

    public GlobalSearchService(JdbcTemplate db) {
        this(db, null);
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

        boolean usedFulltext = false;
        boolean fellBackToLike = false;

        List<Map<String, Object>> videos = List.of();
        if ("all".equals(scope) || "videos".equals(scope)) {
            QueryOutcome vOut = searchVideos(booleanQuery, likePattern, limit);
            videos = vOut.rows();
            usedFulltext |= vOut.usedFulltext();
            fellBackToLike |= !vOut.usedFulltext();
        }

        List<Map<String, Object>> segments = List.of();
        if ("all".equals(scope) || "segments".equals(scope)) {
            QueryOutcome sOut = searchSegments(query, booleanQuery, likePattern, limit);
            segments = sOut.rows();
            usedFulltext |= sOut.usedFulltext();
            fellBackToLike |= !sOut.usedFulltext();
        }

        List<Map<String, Object>> interviews = (viewerId != null && viewerId > 0
                && ("all".equals(scope) || "interviews".equals(scope)))
                ? searchOwnedInterviews(viewerId, query, likePattern, limit) : List.of();

        String engine = (usedFulltext && !fellBackToLike) ? "MYSQL_NGRAM_FULLTEXT" : "LIKE_FALLBACK";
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

    /** Lightweight prefix/keyword autocomplete suggestions across published titles and channels. */
    public Map<String, Object> suggest(String rawQuery, @Nullable Integer rawLimit) {
        String query = normalizeQuery(rawQuery);
        int limit = rawLimit == null || rawLimit <= 0 ? 8 : Math.min(rawLimit, 15);
        LinkedHashSet<String> suggestions = new LinkedHashSet<>();
        if (!query.isEmpty()) {
            String booleanQuery = toBooleanFulltextQuery(query);
            List<Map<String, Object>> rows = List.of();
            if (!booleanQuery.isEmpty()) {
                try {
                    rows = db.queryForList(
                            "SELECT title FROM pf_public_video "
                                    + "WHERE status = 'PUBLISHED' AND MATCH(title) AGAINST(? IN BOOLEAN MODE) "
                                    + "ORDER BY created_at DESC LIMIT ?",
                            booleanQuery, limit);
                } catch (DataAccessException ex) {
                    log.debug("search_suggest_ft_fallback type={}", ex.getClass().getSimpleName());
                }
            }
            if (rows.isEmpty() && booleanQuery.isEmpty()) {
                rows = db.queryForList(
                        "SELECT title FROM pf_public_video "
                                + "WHERE status = 'PUBLISHED' AND title LIKE ? ESCAPE '\\\\' "
                                + "ORDER BY created_at DESC LIMIT ?",
                        "%" + escapeLike(query) + "%", limit);
            }
            for (Map<String, Object> r : rows) {
                if (r.get("title") != null) {
                    suggestions.add(String.valueOf(r.get("title")));
                }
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
                        "SELECT v.id AS video_id, v.title, v.duration_ms, v.source_version, v.owner_id, "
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
                "SELECT v.id AS video_id, v.title, v.duration_ms, v.source_version, v.owner_id, "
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
                        "SELECT s.id AS segment_id, v.id AS video_id, v.title AS video_title, v.source_version, "
                                + "s.start_ms, s.end_ms, s.source_type, s.text_content AS snippet, "
                                + "MATCH(s.text_content) AGAINST(? IN BOOLEAN MODE) AS score "
                                + "FROM pf_video_segment s JOIN pf_public_video v "
                                + "ON v.id = s.video_id AND v.source_version = s.source_version "
                                + "WHERE v.status = 'PUBLISHED' AND s.source_type IN ('NARRATION','VISUAL') "
                                + "AND MATCH(s.text_content) AGAINST(? IN BOOLEAN MODE) "
                                + "ORDER BY score DESC, s.start_ms ASC LIMIT ?",
                        booleanQuery, booleanQuery, limit);
                return new QueryOutcome(clipSnippets(ftRows, query), true);
            } catch (DataAccessException ex) {
                log.debug("search_segments_ft_fallback type={}", ex.getClass().getSimpleName());
            }
        }
        List<Map<String, Object>> likeRows = db.queryForList(
                "SELECT s.id AS segment_id, v.id AS video_id, v.title AS video_title, v.source_version, "
                        + "s.start_ms, s.end_ms, s.source_type, s.text_content AS snippet, 1.0 AS score "
                        + "FROM pf_video_segment s JOIN pf_public_video v "
                        + "ON v.id = s.video_id AND v.source_version = s.source_version "
                        + "WHERE v.status = 'PUBLISHED' AND s.source_type IN ('NARRATION','VISUAL') "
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
            try {
                List<Map<String, Object>> byTranscript = db.queryForList(
                        "SELECT m.id AS media_id, m.filename, m.kind, m.duration_ms, m.created_at, "
                                + "seg.start_ms AS matched_start_ms, seg.text_content AS matched_snippet "
                                + "FROM pf_media m "
                                + "JOIN pf_transcript_source s ON s.media_id = m.id AND s.media_version = m.content_version "
                                + "JOIN pf_transcript_segment seg ON seg.source_id = s.id AND seg.revision = s.current_revision "
                                + "WHERE m.owner_id = ? AND m.status = 'ACTIVE' "
                                + "AND seg.text_content LIKE ? ESCAPE '\\\\' "
                                + "ORDER BY m.created_at DESC, seg.start_ms ASC LIMIT ?",
                        viewerId, likePattern, limit);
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
            } catch (DataAccessException ex) {
                log.debug("search_interview_transcript_skipped type={}", ex.getClass().getSimpleName());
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
        String norm = Normalizer.normalize(raw == null ? "" : raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        LinkedHashSet<String> tokens = new LinkedHashSet<>();
        Matcher matcher = TOKEN.matcher(norm);
        while (matcher.find() && tokens.size() < 8) {
            String tok = matcher.group().replaceAll("[+\\-<>()~*\"@]", "").trim();
            if (tok.length() >= 2) {
                tokens.add(tok);
            }
        }
        if (tokens.isEmpty()) {
            return "";
        }
        List<String> clauses = new ArrayList<>(tokens.size());
        for (String tok : tokens) {
            clauses.add("+" + tok);
        }
        return String.join(" ", clauses);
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
