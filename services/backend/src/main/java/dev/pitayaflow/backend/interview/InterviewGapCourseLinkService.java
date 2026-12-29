package dev.pitayaflow.backend.interview;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.retrieval.LexicalTokenizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/** Resolves a private interview gap against the current, published public-course facts. */
@Service
public final class InterviewGapCourseLinkService {
    private static final int DEFAULT_MAX_RESULTS = 5;
    private static final int MAX_QUERY_CHARS = 500;
    private static final int MAX_TERMS = 48;
    private static final int MAX_CANDIDATE_SCAN = 2000;
    private static final int MAX_SNIPPET_CHARS = 240;

    @Nullable
    private final JdbcTemplate db;

    @Autowired
    public InterviewGapCourseLinkService(@Nullable JdbcTemplate db) {
        this.db = db;
    }

    public Map<String, Object> findForOwnedMedia(long ownerId, String mediaId, @Nullable String questionId,
                                                   @Nullable String questionText, @Nullable List<String> gaps,
                                                   @Nullable Integer maxResults) {
        if (ownerId <= 0) throw ApiError.unauthorized();
        if (db == null) throw ApiError.serviceUnavailable("gap course retrieval unavailable");
        String cleanMediaId = mediaId == null ? "" : mediaId.trim();
        if (cleanMediaId.isEmpty() || cleanMediaId.length() > 64) throw ApiError.missing();
        Integer owned = db.queryForObject("SELECT COUNT(*) FROM pf_media WHERE id=? AND owner_id=? AND status='ACTIVE'",
                Integer.class, cleanMediaId, ownerId);
        if (owned == null || owned != 1) throw ApiError.missing();

        String cleanQuestionId = questionId == null ? null : questionId.trim();
        if (cleanQuestionId != null && !cleanQuestionId.isEmpty()
                && !cleanQuestionId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw ApiError.bad("question_id is invalid");
        }
        String queryText = queryText(questionText, gaps);
        int limit = maxResults == null || maxResults <= 0 ? DEFAULT_MAX_RESULTS : Math.min(maxResults, 10);
        List<String> terms = extractTerms(queryText);
        List<Map<String, Object>> items = terms.isEmpty() ? List.of() : rankCandidates(terms, limit);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("media_id", cleanMediaId);
        out.put("question_id", cleanQuestionId == null || cleanQuestionId.isBlank() ? null : cleanQuestionId);
        out.put("query_terms_count", terms.size());
        out.put("retrieval_mode", "LEXICAL_DETERMINISTIC");
        out.put("items", items);
        return out;
    }

    /** S14: Read-only gap-to-course matcher reusable by study-plan analytics and companion assistant tools. */
    public Map<String, Object> findByQuery(@Nullable String rawQuery, int maxResults) {
        if (db == null || rawQuery == null || rawQuery.isBlank()) {
            return Map.of("query", rawQuery == null ? "" : rawQuery, "items", List.of());
        }
        String bounded = rawQuery.strip();
        if (bounded.length() > MAX_QUERY_CHARS) {
            bounded = bounded.substring(0, MAX_QUERY_CHARS);
        }
        int limit = Math.clamp(maxResults <= 0 ? DEFAULT_MAX_RESULTS : maxResults, 1, 10);
        List<String> terms = extractTerms(bounded);
        List<Map<String, Object>> items = terms.isEmpty() ? List.of() : rankCandidates(terms, limit);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", bounded);
        out.put("query_terms_count", terms.size());
        out.put("retrieval_mode", "LEXICAL_DETERMINISTIC");
        out.put("items", items);
        return out;
    }

    private String queryText(String questionText, List<String> gaps) {
        StringBuilder all = new StringBuilder();
        appendBounded(all, questionText);
        if (gaps != null) {
            for (String gap : gaps) {
                appendBounded(all, gap);
            }
        }
        return all.toString();
    }

    private static void appendBounded(StringBuilder out, String value) {
        if (value == null || value.isBlank() || out.length() >= MAX_QUERY_CHARS) return;
        if (out.length() > 0) out.append(' ');
        out.append(value.strip(), 0, Math.min(value.strip().length(), MAX_QUERY_CHARS - out.length()));
    }

    private static List<String> extractTerms(String raw) {
        return LexicalTokenizer.extractBigramsAndTerms(raw, MAX_TERMS);
    }

    private List<Map<String, Object>> rankCandidates(List<String> terms, int limit) {
        List<Map<String, Object>> rows = List.of();
        boolean fulltextExecuted = false;
        String booleanQuery = LexicalTokenizer.toOptionalBooleanQuery(terms, 8);
        if (!booleanQuery.isBlank()) {
            try {
                rows = db.queryForList(
                        "SELECT v.id AS video_id,v.title AS video_title,v.source_version,v.evidence_revision,s.id AS segment_id,"
                                + "s.start_ms,s.end_ms,s.source_type,s.text_content AS snippet "
                                + "FROM pf_public_video v JOIN pf_video_segment s ON s.video_id=v.id "
                                + "AND s.source_version=v.source_version "
                                + "WHERE v.status='PUBLISHED' AND s.source_type IN ('NARRATION','VISUAL','OCR','ASR') "
                                + "AND COALESCE(s.origin, '') NOT IN ('KEYFRAME','OCR_EMPTY','OCR_FAILED') "
                                + "AND (MATCH(s.text_content) AGAINST(? IN BOOLEAN MODE) "
                                + "OR MATCH(v.title) AGAINST(? IN BOOLEAN MODE)) "
                                + "ORDER BY (MATCH(s.text_content) AGAINST(? IN BOOLEAN MODE) "
                                + "+ MATCH(v.title) AGAINST(? IN BOOLEAN MODE)) DESC, s.start_ms ASC LIMIT 200",
                        booleanQuery, booleanQuery, booleanQuery, booleanQuery);
                fulltextExecuted = true;
            } catch (DataAccessException ignored) {
                rows = List.of();
            }
        }
        // Only fall back to bounded table scan when FULLTEXT is unavailable (stub DB / syntax fallback),
        // never on legitimate 0-hit FULLTEXT queries!
        if (!fulltextExecuted) {
            rows = db.queryForList(
                    "SELECT v.id AS video_id,v.title AS video_title,v.source_version,v.evidence_revision,s.id AS segment_id,"
                            + "s.start_ms,s.end_ms,s.source_type,s.text_content AS snippet "
                            + "FROM pf_public_video v JOIN pf_video_segment s ON s.video_id=v.id "
                            + "AND s.source_version=v.source_version "
                            + "WHERE v.status='PUBLISHED' AND s.source_type IN ('NARRATION','VISUAL','OCR','ASR') "
                            + "AND COALESCE(s.origin, '') NOT IN ('KEYFRAME','OCR_EMPTY','OCR_FAILED') "
                            + "ORDER BY v.id,s.start_ms,s.id LIMIT " + MAX_CANDIDATE_SCAN);
        }
        if (rows.isEmpty()) {
            return List.of();
        }
        List<String> docs = new ArrayList<>(rows.size());
        long totalLen = 0L;
        for (Map<String, Object> row : rows) {
            String hay = String.valueOf(row.get("video_title")) + " " + String.valueOf(row.get("snippet"));
            docs.add(hay);
            totalLen += hay.length();
        }
        double avgDocLen = Math.max(1.0, totalLen / (double) docs.size());
        Map<String, Integer> df = LexicalTokenizer.documentFrequencies(terms, docs);

        List<Scored> scored = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = rows.get(i);
            String haystack = docs.get(i).toLowerCase(Locale.ROOT);
            List<String> matched = terms.stream().filter(haystack::contains).toList();
            if (!matched.isEmpty()) {
                double bm25 = LexicalTokenizer.bm25Score(terms, docs.get(i), df, docs.size(), avgDocLen);
                scored.add(new Scored(row, matched, bm25));
            }
        }
        scored.sort(Comparator.comparingDouble(Scored::bm25).reversed()
                .thenComparingInt((Scored item) -> item.matched().size()).reversed()
                .thenComparing(item -> String.valueOf(item.row().get("video_id")))
                .thenComparingLong(item -> ((Number) item.row().get("start_ms")).longValue())
                .thenComparingLong(item -> ((Number) item.row().get("segment_id")).longValue()));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Scored item : scored.stream().limit(limit).toList()) {
            Map<String, Object> row = item.row();
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("video_id", row.get("video_id"));
            view.put("video_title", row.get("video_title"));
            view.put("source_version", row.get("source_version"));
            view.put("evidence_revision", row.get("evidence_revision"));
            view.put("segment_id", row.get("segment_id"));
            view.put("start_ms", row.get("start_ms"));
            view.put("end_ms", row.get("end_ms"));
            view.put("source_type", row.get("source_type"));
            view.put("snippet", clipSnippet(row.get("snippet")));
            view.put("matched_terms", item.matched());
            out.add(view);
        }
        return List.copyOf(out);
    }

    private static String clipSnippet(@Nullable Object raw) {
        String text = raw == null ? "" : String.valueOf(raw).strip();
        if (text.length() <= MAX_SNIPPET_CHARS) return text;
        return text.substring(0, MAX_SNIPPET_CHARS - 1) + "…";
    }

    private record Scored(Map<String, Object> row, List<String> matched, double bm25) {}
}
