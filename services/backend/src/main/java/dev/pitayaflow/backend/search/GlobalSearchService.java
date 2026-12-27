package dev.pitayaflow.backend.search;

import dev.pitayaflow.backend.ApiError;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Single-database global search powered by MySQL 8.4 native FULLTEXT ngram indexes
 * with automatic LIKE fallback and strict owner isolation on private interview media.
 */
@Service
public final class GlobalSearchService {
    private static final int MAX_QUERY_CHARS = 120;
    private static final int MAX_LIMIT = 30;
    private static final int DEFAULT_LIMIT = 10;
    private static final Pattern TOKEN = Pattern.compile("[a-z0-9_+#.-]{2,32}|[\\p{IsHan}]{2,16}");
    private static final Set<String> SCOPES = Set.of("all", "videos", "segments", "interviews");

    private final JdbcTemplate db;

    @Autowired
    public GlobalSearchService(JdbcTemplate db) {
        this.db = db;
    }

    public Map<String, Object> search(@Nullable Long viewerId, String rawQuery, @Nullable String rawScope, @Nullable Integer rawLimit) {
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

        List<Map<String, Object>> videos = ("all".equals(scope) || "videos".equals(scope))
                ? searchVideos(booleanQuery, likePattern, limit) : List.of();
        List<Map<String, Object>> segments = ("all".equals(scope) || "segments".equals(scope))
                ? searchSegments(booleanQuery, likePattern, limit) : List.of();
        List<Map<String, Object>> interviews = (viewerId != null && viewerId > 0
                && ("all".equals(scope) || "interviews".equals(scope)))
                ? searchOwnedInterviews(viewerId, likePattern, limit) : List.of();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", query);
        out.put("scope", scope);
        out.put("engine", booleanQuery.isEmpty() ? "LIKE_FALLBACK" : "MYSQL_NGRAM_FULLTEXT");
        out.put("videos", videos);
        out.put("segments", segments);
        out.put("interviews", interviews);
        out.put("total_hits", videos.size() + segments.size() + interviews.size());
        return out;
    }

    private List<Map<String, Object>> searchVideos(String booleanQuery, String likePattern, int limit) {
        if (!booleanQuery.isEmpty()) {
            try {
                List<Map<String, Object>> ftRows = db.queryForList(
                        "SELECT v.id AS video_id, v.title, v.duration_ms, v.source_version, v.owner_id, "
                                + "COALESCE(u.display_name, u.username, '') AS author_name, "
                                + "MATCH(v.title) AGAINST(? IN BOOLEAN MODE) AS score "
                                + "FROM pf_public_video v LEFT JOIN pf_user u ON u.id = v.owner_id "
                                + "WHERE v.status = 'PUBLISHED' AND MATCH(v.title) AGAINST(? IN BOOLEAN MODE) "
                                + "ORDER BY score DESC, v.created_at DESC LIMIT ?",
                        booleanQuery, booleanQuery, limit);
                if (!ftRows.isEmpty()) {
                    return ftRows;
                }
            } catch (DataAccessException ignored) {
                // Fall back to LIKE for short tokens or test stubs lacking FULLTEXT parser support.
            }
        }
        return db.queryForList(
                "SELECT v.id AS video_id, v.title, v.duration_ms, v.source_version, v.owner_id, "
                        + "COALESCE(u.display_name, u.username, '') AS author_name, 1.0 AS score "
                        + "FROM pf_public_video v LEFT JOIN pf_user u ON u.id = v.owner_id "
                        + "WHERE v.status = 'PUBLISHED' AND v.title LIKE ? ESCAPE '\\\\' "
                        + "ORDER BY v.created_at DESC LIMIT ?",
                likePattern, limit);
    }

    private List<Map<String, Object>> searchSegments(String booleanQuery, String likePattern, int limit) {
        if (!booleanQuery.isEmpty()) {
            try {
                List<Map<String, Object>> ftRows = db.queryForList(
                        "SELECT s.id AS segment_id, v.id AS video_id, v.title AS video_title, v.source_version, "
                                + "s.start_ms, s.end_ms, s.source_type, s.text_content AS snippet, "
                                + "MATCH(s.text_content) AGAINST(? IN BOOLEAN MODE) AS score "
                                + "FROM pf_video_segment s JOIN pf_public_video v "
                                + "ON v.id = s.video_id AND v.source_version = s.source_version "
                                + "WHERE v.status = 'PUBLISHED' AND s.source_type IN ('NARRATION','VISUAL','OCR','ASR') "
                                + "AND MATCH(s.text_content) AGAINST(? IN BOOLEAN MODE) "
                                + "ORDER BY score DESC, s.start_ms ASC LIMIT ?",
                        booleanQuery, booleanQuery, limit);
                if (!ftRows.isEmpty()) {
                    return ftRows;
                }
            } catch (DataAccessException ignored) {
                // Fall back cleanly.
            }
        }
        return db.queryForList(
                "SELECT s.id AS segment_id, v.id AS video_id, v.title AS video_title, v.source_version, "
                        + "s.start_ms, s.end_ms, s.source_type, s.text_content AS snippet, 1.0 AS score "
                        + "FROM pf_video_segment s JOIN pf_public_video v "
                        + "ON v.id = s.video_id AND v.source_version = s.source_version "
                        + "WHERE v.status = 'PUBLISHED' AND s.source_type IN ('NARRATION','VISUAL','OCR','ASR') "
                        + "AND s.text_content LIKE ? ESCAPE '\\\\' "
                        + "ORDER BY s.start_ms ASC LIMIT ?",
                likePattern, limit);
    }

    private List<Map<String, Object>> searchOwnedInterviews(long viewerId, String likePattern, int limit) {
        return db.queryForList(
                "SELECT m.id AS media_id, m.filename, m.kind, m.duration_ms, m.created_at "
                        + "FROM pf_media m WHERE m.owner_id = ? AND m.status = 'ACTIVE' "
                        + "AND m.filename LIKE ? ESCAPE '\\\\' "
                        + "ORDER BY m.created_at DESC LIMIT ?",
                viewerId, likePattern, limit);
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
            clauses.add(tok);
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
