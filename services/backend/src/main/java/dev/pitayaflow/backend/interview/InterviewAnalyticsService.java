package dev.pitayaflow.backend.interview;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Zero-LLM deterministic analytics for technical interview preparation:
 * 1) Single-session speech-flow metrics (CPM/WPM, talk-time ratio, long pauses, filler words);
 * 2) Cross-session longitudinal weakness radar across the authenticated user's review reports.
 */
@Service
public final class InterviewAnalyticsService {
    private static final long LONG_PAUSE_THRESHOLD_MS = 3_000L;
    private static final Pattern FILLER_PATTERN = Pattern.compile(
            "(嗯+|呃+|啊+|就是说|然后呢?|那个|其实|怎么说呢|\\b(?:um+|uh+|like|basically|you know)\\b)",
            Pattern.CASE_INSENSITIVE);

    private final JdbcTemplate db;
    private final ObjectMapper mapper;

    public InterviewAnalyticsService(JdbcTemplate db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    /** Computes deterministic speech-flow telemetry from the latest saved transcript revision. */
    public Map<String, Object> speechFlow(long ownerId, String mediaId) {
        List<Map<String, Object>> metaRows = db.queryForList(
                "SELECT m.filename, m.duration_ms, s.id AS source_id, s.current_revision AS revision "
                        + "FROM pf_media m "
                        + "JOIN pf_transcript_source s ON s.media_id = m.id AND s.media_version = m.content_version "
                        + "WHERE m.id = ? AND m.owner_id = ? AND m.status = 'ACTIVE'",
                mediaId, ownerId);
        if (metaRows.size() != 1) {
            throw ApiError.missing();
        }
        Map<String, Object> row = metaRows.getFirst();
        String sourceId = String.valueOf(row.get("source_id"));
        long revision = ((Number) row.get("revision")).longValue();
        List<Map<String, Object>> segRows = db.queryForList(
                "SELECT segment_id, start_ms, end_ms, text_content, role_name "
                        + "FROM pf_transcript_segment "
                        + "WHERE source_id = ? AND revision = ? "
                        + "ORDER BY start_ms ASC, segment_id ASC",
                sourceId, revision);
        Map<String, Object> metrics = computeSpeechFlowFromRows(segRows);
        metrics.put("media_id", mediaId);
        metrics.put("filename", row.get("filename"));
        metrics.put("duration_ms", row.get("duration_ms") instanceof Number n ? n.longValue() : 0L);
        metrics.put("revision", revision);
        metrics.put("source", "SERVER_DETERMINISTIC");
        return metrics;
    }

    /** Computes speech-flow telemetry directly from normalized {@code pf_transcript_segment} rows. */
    public Map<String, Object> computeSpeechFlowFromRows(List<Map<String, Object>> rows) {
        var array = mapper.createArrayNode();
        if (rows != null) {
            for (Map<String, Object> r : rows) {
                var node = mapper.createObjectNode();
                node.put("id", r.get("segment_id") == null ? "" : String.valueOf(r.get("segment_id")));
                node.put("start_ms", r.get("start_ms") instanceof Number n ? n.longValue() : 0L);
                node.put("end_ms", r.get("end_ms") instanceof Number n ? n.longValue() : 0L);
                node.put("role", r.get("role_name") == null ? "UNKNOWN" : String.valueOf(r.get("role_name")));
                node.put("text", r.get("text_content") == null ? "" : String.valueOf(r.get("text_content")));
                array.add(node);
            }
        }
        return computeSpeechFlow(array);
    }

    /** Pure deterministic calculation seam (unit-testable without JDBC). */
    public static Map<String, Object> computeSpeechFlow(JsonNode segments) {
        long candidateMs = 0L;
        long interviewerMs = 0L;
        long unknownMs = 0L;
        int candidateChars = 0;
        int candidateSegments = 0;
        int fillerTotal = 0;
        Map<String, Integer> fillerCounts = new LinkedHashMap<>();
        List<Map<String, Object>> longPauses = new ArrayList<>();
        long maxPauseMs = 0L;
        long prevEndMs = -1L;

        if (segments != null && segments.isArray()) {
            for (JsonNode seg : segments) {
                long start = seg.has("startMs") ? seg.path("startMs").asLong(0L) : seg.path("start_ms").asLong(0L);
                long end = seg.has("endMs") ? seg.path("endMs").asLong(start) : seg.path("end_ms").asLong(start);
                long span = Math.max(0L, end - start);
                String role = seg.path("role").asText("UNKNOWN").toUpperCase(Locale.ROOT);
                String text = seg.path("text").asText("");

                if (prevEndMs >= 0 && start - prevEndMs >= LONG_PAUSE_THRESHOLD_MS) {
                    long gap = start - prevEndMs;
                    maxPauseMs = Math.max(maxPauseMs, gap);
                    if (longPauses.size() < 20) {
                        Map<String, Object> pause = new LinkedHashMap<>();
                        pause.put("start_ms", prevEndMs);
                        pause.put("end_ms", start);
                        pause.put("gap_ms", gap);
                        pause.put("before_role", role);
                        longPauses.add(pause);
                    }
                }
                prevEndMs = Math.max(prevEndMs, end);

                if ("ME".equals(role)) {
                    candidateMs += span;
                    candidateSegments++;
                    String compact = text.replaceAll("[\\s\\p{Punct}，。！？、；：“”‘’（）【】]", "");
                    candidateChars += compact.length();
                    Matcher m = FILLER_PATTERN.matcher(text);
                    while (m.find()) {
                        String token = m.group(1).toLowerCase(Locale.ROOT);
                        fillerCounts.merge(token, 1, Integer::sum);
                        fillerTotal++;
                    }
                } else if ("INTERVIEWER".equals(role)) {
                    interviewerMs += span;
                } else {
                    unknownMs += span;
                }
            }
        }

        double candidateMinutes = candidateMs / 60_000.0;
        Integer charsPerMinute = candidateMs >= 1_000L
                ? (int) Math.round(candidateChars / Math.max(0.016, candidateMinutes))
                : null;
        long knownMs = candidateMs + interviewerMs;
        Double candidateTalkRatio = knownMs > 0
                ? Math.round((candidateMs * 1000.0) / knownMs) / 1000.0
                : null;
        double fillerPer100Chars = candidateChars > 0
                ? Math.round((fillerTotal * 10000.0) / candidateChars) / 100.0
                : 0.0;

        List<Map<String, Object>> topFillers = fillerCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()))
                .limit(6)
                .map(e -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("token", e.getKey());
                    item.put("count", e.getValue());
                    return item;
                })
                .toList();

        List<String> tips = new ArrayList<>();
        if (charsPerMinute != null && charsPerMinute > 260) {
            tips.add("语速偏快（约 " + charsPerMinute + " 字/分），关键架构权衡与指标建议刻意停顿半拍。");
        } else if (charsPerMinute != null && charsPerMinute < 130) {
            tips.add("语速偏缓（约 " + charsPerMinute + " 字/分），可提前用结论先行模板压缩铺垫。");
        }
        if (fillerPer100Chars >= 3.5) {
            tips.add("口头禅密度偏高（每百字 " + fillerPer100Chars + " 次），可用 1 秒静默替代「嗯/然后/就是」。");
        }
        if (longPauses.size() >= 3) {
            tips.add("检测到 " + longPauses.size() + " 处超过 3 秒的长停顿，建议结合对应时间点复盘卡壳原因。");
        }
        if (candidateTalkRatio != null && candidateTalkRatio < 0.45) {
            tips.add("候选人发言时长占比偏低（" + Math.round(candidateTalkRatio * 100) + "%），可主动展开指标与取舍细节。");
        }
        if (tips.isEmpty()) {
            tips.add("语速、停顿与发言占比整体平稳，可继续聚焦逐题事实依据与追问深度。");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("candidate_ms", candidateMs);
        result.put("interviewer_ms", interviewerMs);
        result.put("unknown_ms", unknownMs);
        result.put("candidate_segments", candidateSegments);
        result.put("candidate_chars", candidateChars);
        result.put("chars_per_minute", charsPerMinute);
        result.put("candidate_talk_ratio", candidateTalkRatio);
        result.put("filler_count", fillerTotal);
        result.put("filler_per_100_chars", fillerPer100Chars);
        result.put("top_fillers", topFillers);
        result.put("long_pause_count", longPauses.size());
        result.put("max_pause_ms", maxPauseMs);
        result.put("long_pauses", longPauses);
        result.put("tips", tips);
        return result;
    }

    /** Aggregates cross-session weakness patterns across the owner's latest succeeded review per media. */
    public Map<String, Object> weaknessRadar(long ownerId) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT j.media_id, m.filename, j.id AS task_id, j.result_json, r.created_at "
                        + "FROM pf_job j "
                        + "JOIN pf_media m ON m.id = j.media_id AND m.owner_id = j.owner_id AND m.status = 'ACTIVE' "
                        + "JOIN pf_review_result r ON r.job_id = j.id "
                        + "WHERE j.owner_id = ? AND j.operation = 'REVIEW' AND j.status = 'SUCCEEDED' "
                        + "ORDER BY r.created_at DESC LIMIT 50",
                ownerId);
        // Keep latest succeeded report per media_id for fair cross-session longitudinal comparison.
        Map<String, Map<String, Object>> latestPerMedia = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String mid = String.valueOf(row.get("media_id"));
            latestPerMedia.putIfAbsent(mid, row);
        }

        Map<String, Integer> statusTotals = new LinkedHashMap<>();
        for (String st : List.of("answered", "too_brief", "no_answer", "declined", "uncertain")) {
            statusTotals.put(st, 0);
        }
        Map<String, Integer> recurringGaps = new LinkedHashMap<>();
        List<Map<String, Object>> sessions = new ArrayList<>();
        int totalQuestions = 0;

        for (Map<String, Object> row : latestPerMedia.values()) {
            JsonNode root;
            try {
                root = mapper.readTree(String.valueOf(row.get("result_json")));
            } catch (Exception ignored) {
                continue;
            }
            JsonNode qs = root.path("questions");
            if (!qs.isArray()) {
                continue;
            }
            int qCount = qs.size();
            int answered = 0;
            int gapCount = 0;
            for (JsonNode q : qs) {
                String st = q.path("status").asText("uncertain");
                statusTotals.merge(st, 1, Integer::sum);
                if ("answered".equals(st)) {
                    answered++;
                }
                JsonNode gaps = q.path("gaps");
                if (gaps.isArray()) {
                    for (JsonNode g : gaps) {
                        String text = g.asText("").trim();
                        if (!text.isEmpty()) {
                            gapCount++;
                            String key = text.length() > 48 ? text.substring(0, 48) : text;
                            recurringGaps.merge(key, 1, Integer::sum);
                        }
                    }
                }
            }
            totalQuestions += qCount;
            Map<String, Object> sessionSummary = new LinkedHashMap<>();
            sessionSummary.put("media_id", row.get("media_id"));
            sessionSummary.put("filename", row.get("filename"));
            sessionSummary.put("task_id", row.get("task_id"));
            sessionSummary.put("question_count", qCount);
            sessionSummary.put("answered_count", answered);
            sessionSummary.put("answered_rate", qCount > 0 ? Math.round((answered * 1000.0) / qCount) / 1000.0 : 0.0);
            sessionSummary.put("gap_count", gapCount);
            sessionSummary.put("created_at", String.valueOf(row.get("created_at")));
            sessions.add(sessionSummary);
        }

        List<Map<String, Object>> topWeaknesses = recurringGaps.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()))
                .limit(10)
                .map(e -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("gap", e.getKey());
                    item.put("occurrences", e.getValue());
                    return item;
                })
                .toList();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", "SERVER_DETERMINISTIC");
        out.put("session_count", sessions.size());
        out.put("total_questions", totalQuestions);
        out.put("status_distribution", statusTotals);
        out.put("top_weaknesses", topWeaknesses);
        out.put("sessions", sessions);
        return out;
    }
}
