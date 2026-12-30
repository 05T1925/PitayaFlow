package dev.pitayaflow.backend.interview;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import java.util.ArrayList;
import java.util.Collections;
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
 * Zero-LLM deterministic Track-A analytics for technical interview preparation:
 * 1) Single-session speech-flow telemetry (CPM, talk-time ratio, long pauses, filler density,
 *    turn-taking response latency P50/P95, overlap/interruption detection, per-turn pacing curve,
 *    and deterministic STAR keyword/quantification cues);
 * 2) Cross-session longitudinal weakness radar and single-query trend series across the
 *    authenticated user's review reports (explicitly {@code scoring_enabled=false}).
 */
@Service
public final class InterviewAnalyticsService {
    private static final long LONG_PAUSE_THRESHOLD_MS = 3_000L;
    private static final long SLOW_RESPONSE_THRESHOLD_MS = 3_500L;
    private static final long OVERLAP_THRESHOLD_MS = -200L;
    private static final Pattern FILLER_PATTERN = Pattern.compile(
            "(嗯+|呃+|啊+|就是说|然后呢?|那个|其实|怎么说呢|\\b(?:um+|uh+|like|basically|you know)\\b)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern STAR_SITUATION = Pattern.compile(
            "(背景|场景|当时|业务上|面临|原有|历史|线上遇到|原本)");
    private static final Pattern STAR_TASK = Pattern.compile(
            "(负责|目标|需要解决|痛点|瓶颈|挑战|要求|指标要求)");
    private static final Pattern STAR_ACTION = Pattern.compile(
            "(我设计|我实现|通过|采用|重构|引入|优化|改造|排查|拆解|对比|方案|落地)");
    private static final Pattern STAR_RESULT = Pattern.compile(
            "(提升|降低|减少|降到|提高|节省|达到|稳定在|最终|收益|压到|缩短)");
    private static final Pattern QUANTIFIED_RESULT = Pattern.compile(
            "\\d+(?:\\.\\d+)?\\s*(?:%|ms|毫秒|秒|s|倍|x|×|qps|tps|万|千|亿|gb|mb)",
            Pattern.CASE_INSENSITIVE);

    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    @org.springframework.lang.Nullable
    private final InterviewGapCourseLinkService courseLinks;

    @org.springframework.beans.factory.annotation.Autowired
    public InterviewAnalyticsService(
            JdbcTemplate db,
            ObjectMapper mapper,
            @org.springframework.lang.Nullable InterviewGapCourseLinkService courseLinks) {
        this.db = db;
        this.mapper = mapper;
        this.courseLinks = courseLinks;
    }

    public InterviewAnalyticsService(JdbcTemplate db, ObjectMapper mapper) {
        this(db, mapper, null);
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
        metrics.put("scoring_enabled", false);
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
        String lastSpeakerRole = null;
        long lastInterviewerEndMs = -1L;

        List<Long> responseLatencies = new ArrayList<>();
        List<Map<String, Object>> slowResponses = new ArrayList<>();
        List<Map<String, Object>> overlapInterruptions = new ArrayList<>();
        List<Map<String, Object>> pacingSeries = new ArrayList<>();
        List<Integer> turnCpms = new ArrayList<>();

        int situationHits = 0;
        int taskHits = 0;
        int actionHits = 0;
        int resultHits = 0;
        int quantifiedResultHits = 0;

        if (segments != null && segments.isArray()) {
            for (JsonNode seg : segments) {
                String segId = seg.path("id").asText("");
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
                    if ("INTERVIEWER".equals(lastSpeakerRole) && lastInterviewerEndMs >= 0L) {
                        long delta = start - lastInterviewerEndMs;
                        if (delta >= 0L) {
                            responseLatencies.add(delta);
                            if (delta >= SLOW_RESPONSE_THRESHOLD_MS && slowResponses.size() < 15) {
                                Map<String, Object> sr = new LinkedHashMap<>();
                                sr.put("segment_id", segId);
                                sr.put("interviewer_end_ms", lastInterviewerEndMs);
                                sr.put("candidate_start_ms", start);
                                sr.put("latency_ms", delta);
                                slowResponses.add(sr);
                            }
                        } else if (delta < OVERLAP_THRESHOLD_MS && overlapInterruptions.size() < 15) {
                            Map<String, Object> ov = new LinkedHashMap<>();
                            ov.put("segment_id", segId);
                            ov.put("interviewer_end_ms", lastInterviewerEndMs);
                            ov.put("candidate_start_ms", start);
                            ov.put("overlap_ms", -delta);
                            overlapInterruptions.add(ov);
                        }
                    }

                    candidateMs += span;
                    candidateSegments++;
                    String compact = text.replaceAll("[\\s\\p{Punct}，。！？、；：“”‘’（）【】]", "");
                    int chars = compact.length();
                    candidateChars += chars;
                    if (span >= 1_500L && chars >= 6) {
                        int turnCpm = (int) Math.round(chars / (span / 60_000.0));
                        turnCpms.add(turnCpm);
                        if (pacingSeries.size() < 60) {
                            Map<String, Object> pt = new LinkedHashMap<>();
                            pt.put("segment_id", segId);
                            pt.put("start_ms", start);
                            pt.put("end_ms", end);
                            pt.put("chars", chars);
                            pt.put("cpm", turnCpm);
                            pacingSeries.add(pt);
                        }
                    }
                    Matcher m = FILLER_PATTERN.matcher(text);
                    while (m.find()) {
                        String token = m.group(1).toLowerCase(Locale.ROOT);
                        fillerCounts.merge(token, 1, Integer::sum);
                        fillerTotal++;
                    }
                    if (STAR_SITUATION.matcher(text).find()) {
                        situationHits++;
                    }
                    if (STAR_TASK.matcher(text).find()) {
                        taskHits++;
                    }
                    if (STAR_ACTION.matcher(text).find()) {
                        actionHits++;
                    }
                    if (STAR_RESULT.matcher(text).find()) {
                        resultHits++;
                    }
                    if (QUANTIFIED_RESULT.matcher(text).find()) {
                        quantifiedResultHits++;
                    }
                    lastSpeakerRole = "ME";
                } else if ("INTERVIEWER".equals(role)) {
                    interviewerMs += span;
                    lastSpeakerRole = "INTERVIEWER";
                    lastInterviewerEndMs = end;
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

        Long latencyP50 = percentile(responseLatencies, 0.50);
        Long latencyP95 = percentile(responseLatencies, 0.95);

        Integer cpmMin = turnCpms.isEmpty() ? null : Collections.min(turnCpms);
        Integer cpmMax = turnCpms.isEmpty() ? null : Collections.max(turnCpms);
        Double cpmStddev = computeStddev(turnCpms);
        Map<String, Object> fastestTurn = pacingSeries.stream()
                .max(Comparator.comparingInt(p -> ((Number) p.get("cpm")).intValue())).orElse(null);
        Map<String, Object> slowestTurn = pacingSeries.stream()
                .min(Comparator.comparingInt(p -> ((Number) p.get("cpm")).intValue())).orElse(null);

        int coveredDims = (situationHits > 0 ? 1 : 0) + (taskHits > 0 ? 1 : 0)
                + (actionHits > 0 ? 1 : 0) + (resultHits > 0 ? 1 : 0);
        double quantifiedRatio = candidateSegments > 0
                ? Math.round((quantifiedResultHits * 1000.0) / candidateSegments) / 1000.0
                : 0.0;
        Map<String, Object> starCoverage = new LinkedHashMap<>();
        starCoverage.put("method", "DETERMINISTIC_KEYWORD_CUE");
        starCoverage.put("scoring_enabled", false);
        starCoverage.put("situation_hits", situationHits);
        starCoverage.put("task_hits", taskHits);
        starCoverage.put("action_hits", actionHits);
        starCoverage.put("result_hits", resultHits);
        starCoverage.put("quantified_result_hits", quantifiedResultHits);
        starCoverage.put("quantified_result_ratio", quantifiedRatio);
        starCoverage.put("covered_dimensions", coveredDims);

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
        if (!overlapInterruptions.isEmpty()) {
            tips.add("检测到 " + overlapInterruptions.size() + " 次抢话/重叠发言（>200ms），建议在面试官完整收尾后再回应。");
        }
        if (candidateSegments >= 2 && quantifiedResultHits == 0) {
            tips.add("暂未检测到量化结果词（如 %/ms/QPS/倍），建议用数据锚定架构优化收益。");
        }
        if (candidateTalkRatio != null && candidateTalkRatio < 0.45) {
            tips.add("候选人发言时长占比偏低（" + Math.round(candidateTalkRatio * 100) + "%），可主动展开指标与取舍细节。");
        }
        if (tips.isEmpty()) {
            tips.add("语速、停顿与发言占比整体平稳，可继续聚焦逐题事实依据与追问深度。");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scoring_enabled", false);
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
        result.put("response_latency_p50_ms", latencyP50);
        result.put("response_latency_p95_ms", latencyP95);
        result.put("slow_responses", slowResponses);
        result.put("overlap_count", overlapInterruptions.size());
        result.put("overlap_interruptions", overlapInterruptions);
        result.put("pacing_series", pacingSeries);
        result.put("cpm_min", cpmMin);
        result.put("cpm_max", cpmMax);
        result.put("cpm_stddev", cpmStddev);
        result.put("fastest_turn", fastestTurn);
        result.put("slowest_turn", slowestTurn);
        result.put("star_coverage", starCoverage);
        result.put("tips", tips);
        return result;
    }

    /** Aggregates cross-session weakness patterns and longitudinal speech trends in O(1) batch queries. */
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

        // Single batch query (zero N+1) for latest transcript segments across all matched sessions.
        Map<String, List<Map<String, Object>>> segmentsByMedia = fetchSegmentsBatch(ownerId, new ArrayList<>(latestPerMedia.keySet()));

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
            String mid = String.valueOf(row.get("media_id"));
            List<Map<String, Object>> segs = segmentsByMedia.getOrDefault(mid, List.of());
            Map<String, Object> flow = segs.isEmpty() ? null : computeSpeechFlowFromRows(segs);

            Map<String, Object> sessionSummary = new LinkedHashMap<>();
            sessionSummary.put("media_id", mid);
            sessionSummary.put("filename", row.get("filename"));
            sessionSummary.put("task_id", row.get("task_id"));
            sessionSummary.put("question_count", qCount);
            sessionSummary.put("answered_count", answered);
            sessionSummary.put("answered_rate", qCount > 0 ? Math.round((answered * 1000.0) / qCount) / 1000.0 : 0.0);
            sessionSummary.put("gap_count", gapCount);
            sessionSummary.put("created_at", String.valueOf(row.get("created_at")));
            if (flow != null) {
                sessionSummary.put("chars_per_minute", flow.get("chars_per_minute"));
                sessionSummary.put("filler_per_100_chars", flow.get("filler_per_100_chars"));
                sessionSummary.put("long_pause_count", flow.get("long_pause_count"));
                sessionSummary.put("response_latency_p50_ms", flow.get("response_latency_p50_ms"));
                @SuppressWarnings("unchecked")
                Map<String, Object> star = (Map<String, Object>) flow.get("star_coverage");
                sessionSummary.put("quantified_result_hits", star == null ? 0 : star.get("quantified_result_hits"));
            }
            sessions.add(sessionSummary);
        }

        List<Map<String, Object>> trendSeries = new ArrayList<>(sessions);
        Collections.reverse(trendSeries);
        Map<String, Object> trendDeltas = computeTrendDeltas(trendSeries);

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
        out.put("scoring_enabled", false);
        out.put("session_count", sessions.size());
        out.put("total_questions", totalQuestions);
        out.put("status_distribution", statusTotals);
        out.put("top_weaknesses", topWeaknesses);
        out.put("sessions", sessions);
        out.put("trend_series", trendSeries);
        out.put("trend_deltas", trendDeltas);
        return out;
    }

    /**
     * S14: Deterministic daily study-plan generator bridging private interview weakness radar,
     * SM-2 learning cards due today, and matching public course evidence segments (zero LLM, zero scoring).
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> studyPlan(long ownerId) {
        Map<String, Object> radar = weaknessRadar(ownerId);
        List<Map<String, Object>> weaknesses = radar.get("top_weaknesses") instanceof List<?> list
                ? (List<Map<String, Object>>) list : List.of();
        long dueCardsCount = 0L;
        List<Map<String, Object>> dueCards = List.of();
        try {
            Long cnt = db.queryForObject(
                    "SELECT COUNT(*) FROM pf_learning_card WHERE owner_id = ? "
                            + "AND (next_review_at IS NULL OR next_review_at <= NOW(3))",
                    Long.class, ownerId);
            dueCardsCount = cnt == null ? 0L : cnt;
            dueCards = db.queryForList(
                    "SELECT id, video_id, question, note, source_kind, start_ms, next_review_at, "
                            + "mastery_level, review_count, interview_media_id, interview_question_id "
                            + "FROM pf_learning_card WHERE owner_id = ? "
                            + "AND (next_review_at IS NULL OR next_review_at <= NOW(3)) "
                            + "ORDER BY next_review_at ASC, id ASC LIMIT 8",
                    ownerId);
        } catch (Exception ignored) {
            dueCardsCount = 0L;
            dueCards = List.of();
        }

        List<Map<String, Object>> tasks = new ArrayList<>();
        int step = 1;
        if (dueCardsCount > 0) {
            Map<String, Object> cardTask = new LinkedHashMap<>();
            cardTask.put("step", step++);
            cardTask.put("kind", "REVIEW_DUE_CARDS");
            cardTask.put("title", "完成今日到期 " + dueCardsCount + " 张间隔复习学习卡");
            cardTask.put("target_route", "/cards");
            cardTask.put("due_count", dueCardsCount);
            cardTask.put("estimated_minutes", Math.min(30, (int) Math.max(5, dueCardsCount * 3)));
            tasks.add(cardTask);
        }

        List<Map<String, Object>> recommendedCourses = new ArrayList<>();
        for (Map<String, Object> w : weaknesses.stream().limit(5).toList()) {
            String gap = String.valueOf(w.get("gap"));
            int occ = w.get("occurrences") instanceof Number n ? n.intValue() : 1;
            List<Map<String, Object>> matches = List.of();
            if (courseLinks != null) {
                try {
                    Map<String, Object> linked = courseLinks.findByQuery(gap, 2);
                    if (linked.get("items") instanceof List<?> rawItems) {
                        matches = (List<Map<String, Object>>) rawItems;
                    }
                } catch (Exception ignored) {
                    matches = List.of();
                }
            }
            Map<String, Object> gapTask = new LinkedHashMap<>();
            gapTask.put("step", step++);
            gapTask.put("kind", "CLOSE_INTERVIEW_GAP");
            gapTask.put("gap", gap);
            gapTask.put("occurrences", occ);
            gapTask.put("title", "针对高频薄弱点补强：" + gap + "（出现 " + occ + " 次）");
            gapTask.put("estimated_minutes", 15);
            if (!matches.isEmpty()) {
                Map<String, Object> top = matches.getFirst();
                gapTask.put("recommended_video_id", top.get("video_id"));
                gapTask.put("recommended_video_title", top.get("video_title"));
                gapTask.put("recommended_start_ms", top.get("start_ms"));
                gapTask.put("target_route", "/watch/" + top.get("video_id"));
                recommendedCourses.addAll(matches);
            } else {
                gapTask.put("target_route", "/community");
            }
            tasks.add(gapTask);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", "SERVER_DETERMINISTIC");
        out.put("scoring_enabled", false);
        out.put("due_cards_count", dueCardsCount);
        out.put("due_cards_preview", dueCards);
        out.put("weakness_count", weaknesses.size());
        out.put("total_estimated_minutes", tasks.stream()
                .mapToInt(t -> t.get("estimated_minutes") instanceof Number n ? n.intValue() : 0).sum());
        out.put("tasks", tasks);
        out.put("recommended_courses", recommendedCourses.stream().limit(6).toList());
        return out;
    }

    private Map<String, List<Map<String, Object>>> fetchSegmentsBatch(long ownerId, List<String> mediaIds) {
        if (mediaIds.isEmpty()) {
            return Map.of();
        }
        String placeholders = String.join(",", Collections.nCopies(mediaIds.size(), "?"));
        Object[] params = new Object[mediaIds.size() + 1];
        params[0] = ownerId;
        for (int i = 0; i < mediaIds.size(); i++) {
            params[i + 1] = mediaIds.get(i);
        }
        List<Map<String, Object>> segRows;
        try {
            segRows = db.queryForList(
                    "SELECT m.id AS media_id, seg.segment_id, seg.start_ms, seg.end_ms, seg.text_content, seg.role_name "
                            + "FROM pf_media m "
                            + "JOIN pf_transcript_source s ON s.media_id = m.id AND s.media_version = m.content_version "
                            + "JOIN pf_transcript_segment seg ON seg.source_id = s.id AND seg.revision = s.current_revision "
                            + "WHERE m.owner_id = ? AND m.status = 'ACTIVE' AND m.id IN (" + placeholders + ") "
                            + "ORDER BY m.id ASC, seg.start_ms ASC, seg.segment_id ASC",
                    params);
        } catch (Exception ignored) {
            return Map.of();
        }
        Map<String, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
        for (Map<String, Object> r : segRows) {
            if (r.get("media_id") != null) {
                grouped.computeIfAbsent(String.valueOf(r.get("media_id")), k -> new ArrayList<>()).add(r);
            }
        }
        return grouped;
    }

    private static Map<String, Object> computeTrendDeltas(List<Map<String, Object>> chronological) {
        Map<String, Object> deltas = new LinkedHashMap<>();
        if (chronological.size() < 2) {
            deltas.put("comparable_sessions", chronological.size());
            return deltas;
        }
        Map<String, Object> first = chronological.getFirst();
        Map<String, Object> last = chronological.getLast();
        deltas.put("comparable_sessions", chronological.size());
        deltas.put("answered_rate_delta", round3(num(last.get("answered_rate")) - num(first.get("answered_rate"))));
        if (first.get("filler_per_100_chars") instanceof Number f1 && last.get("filler_per_100_chars") instanceof Number f2) {
            deltas.put("filler_per_100_delta", round2(f2.doubleValue() - f1.doubleValue()));
        }
        if (first.get("chars_per_minute") instanceof Number c1 && last.get("chars_per_minute") instanceof Number c2) {
            deltas.put("cpm_delta", c2.intValue() - c1.intValue());
        }
        if (first.get("long_pause_count") instanceof Number p1 && last.get("long_pause_count") instanceof Number p2) {
            deltas.put("long_pause_delta", p2.intValue() - p1.intValue());
        }
        return deltas;
    }

    private static Long percentile(List<Long> values, double p) {
        if (values.isEmpty()) {
            return null;
        }
        List<Long> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int idx = (int) Math.ceil(p * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, idx)));
    }

    private static Double computeStddev(List<Integer> values) {
        if (values.size() < 2) {
            return null;
        }
        double mean = values.stream().mapToInt(Integer::intValue).average().orElse(0.0);
        double variance = values.stream().mapToDouble(v -> (v - mean) * (v - mean)).average().orElse(0.0);
        return Math.round(Math.sqrt(variance) * 10.0) / 10.0;
    }

    private static double num(Object v) {
        return v instanceof Number n ? n.doubleValue() : 0.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
