package dev.pitayaflow.backend.multimodal;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** Bounded Planner, Executor, Critic loop for version-bound public video analysis. */
@Service
public final class VideoAgentLoopService {
    private static final int MAX_ROUND = 2;

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final ObjectMapper mapper;
    private final AnalysisModeRouter router;
    private final TemporalVideoContextService contextService;
    private final VideoModeReportService reportService;
    private final EvidenceVerificationService verifier;

    @Autowired
    public VideoAgentLoopService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            AnalysisModeRouter router,
            TemporalVideoContextService contextService,
            VideoModeReportService reportService,
            EvidenceVerificationService verifier) {
        this.db = db;
        this.transaction = transaction;
        this.mapper = mapper;
        this.router = router;
        this.contextService = contextService;
        this.reportService = reportService;
        this.verifier = verifier;
    }

    public Map<String, Object> analyze(
            String videoId, long requesterId, @Nullable String rawGoal, @Nullable String rawMode) {
        if (requesterId <= 0) {
            throw ApiError.unauthorized();
        }
        String goal = normalizeGoal(rawGoal);
        String requestedMode = normalizeRequestedMode(rawMode);
        AnalysisModeRouter.RouteDecision route = router.route(goal, requestedMode);
        String resolvedMode = route.mode().name();
        String routeReason = routeReason(requestedMode, route);
        Map<String, Object> video = loadPublishedVideo(videoId);
        long sourceVersion = number(video.get("source_version"));
        long evidenceRevision = Math.max(1L, number(video.get("evidence_revision")));
        TemporalVideoContext context = contextService.assembleContext(
                videoId, requesterId, sourceVersion, evidenceRevision);
        if (context.units().isEmpty()) {
            throw ApiError.conflict("video evidence context is empty");
        }
        String runId = UUID.randomUUID().toString();
        insertRun(runId, videoId, requesterId, sourceVersion, evidenceRevision, goal, requestedMode,
                resolvedMode, routeReason);

        List<Map<String, Object>> rounds = new ArrayList<>();
        List<Map<String, Object>> missingWindows = List.of();
        int verifiedClaims = 0;
        int totalClaims = 0;
        int roundCount = 0;
        String status = "READY";
        Map<String, Object> finalCritic = Map.of();
        Set<String> seenEvidenceIds = new HashSet<>();
        try {
            for (int roundNo = 0; roundNo <= MAX_ROUND; roundNo++) {
                Instant started = Instant.now();
                Map<String, Object> plan = plan(goal, resolvedMode, context, missingWindows, roundNo);
                List<TemporalVideoContext.Unit> selected = selectUnits(context.units(), missingWindows);
                Map<String, Object> execution = execute(resolvedMode, goal, selected, context.units(), roundNo);
                List<Map<String, Object>> bindings = bindings(selected, roundNo);
                Map<String, Object> critic = critic(goal, route, plan, execution, bindings, context, roundNo);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> nextMissing = (List<Map<String, Object>>) critic.get("missing_windows");
                missingWindows = List.copyOf(nextMissing);
                totalClaims = Math.max(totalClaims, intValue(critic.get("total_claim_count")));
                verifiedClaims = Math.max(verifiedClaims, intValue(critic.get("verified_claim_count")));
                int newEvidence = 0;
                for (TemporalVideoContext.Unit unit : selected) {
                    if (seenEvidenceIds.add(unit.unitId())) newEvidence++;
                }
                critic.put("new_evidence_count", newEvidence);
                finalCritic = critic;
                long durationMs = Math.max(0L, Duration.between(started, Instant.now()).toMillis());
                Map<String, Object> round = new LinkedHashMap<>();
                round.put("round_no", roundNo);
                round.put("plan", plan);
                round.put("executor_output", execution);
                round.put("claim_bindings", bindings);
                round.put("critic_verdict", critic);
                round.put("missing_windows", missingWindows);
                round.put("duration_ms", durationMs);
                rounds.add(round);
                persistRound(runId, roundNo, plan, execution, bindings, critic, missingWindows, durationMs);
                roundCount = roundNo + 1;
                boolean accepted = Boolean.TRUE.equals(critic.get("accepted"));
                boolean noNewEvidence = roundNo > 0 && newEvidence == 0;
                if (accepted || noNewEvidence || roundNo >= MAX_ROUND) {
                    if (!accepted || verifiedClaims < totalClaims || !missingWindows.isEmpty()) {
                        status = "PARTIAL";
                    }
                    break;
                }
            }

            Map<String, Object> report = reportService.generateReport(
                    videoId, requesterId, resolvedMode, goal, runId, video, context, finalCritic, status);
            String reportId = String.valueOf(report.get("report_id"));
            int unverified = Math.max(0, totalClaims - verifiedClaims);
            updateRun(runId, reportId, status, roundCount, verifiedClaims, totalClaims, unverified);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("run_id", runId);
            response.put("report_id", reportId);
            response.put("video_id", videoId);
            response.put("requester_id", requesterId);
            response.put("source_version", sourceVersion);
            response.put("evidence_revision", evidenceRevision);
            response.put("goal", goal);
            response.put("requested_mode", requestedMode);
            response.put("resolved_mode", resolvedMode);
            response.put("route_reason", routeReason);
            response.put("status", status);
            response.put("total_rounds", roundCount);
            response.put("verified_claim_count", verifiedClaims);
            response.put("total_claim_count", totalClaims);
            response.put("unverified_claim_count", unverified);
            response.put("ai_advisory", true);
            response.put("rounds", rounds);
            response.put("final_report", report);
            return response;
        } catch (RuntimeException failure) {
            markFailed(runId);
            throw failure;
        }
    }

    public List<Map<String, Object>> listRuns(String videoId, long requesterId) {
        return listRuns(videoId, requesterId, 0, 20);
    }

    public List<Map<String, Object>> listRuns(String videoId, long requesterId, int page, int pageSize) {
        if (requesterId <= 0) {
            throw ApiError.unauthorized();
        }
        if (page < 0) throw ApiError.bad("page must be non-negative");
        int boundedPageSize = pageSize <= 0 ? 20 : Math.min(50, pageSize);
        long offset = Math.multiplyExact((long) page, boundedPageSize);
        loadPublishedVideo(videoId);
        try {
            List<Map<String, Object>> runs = db.queryForList(
                    "SELECT run_id,video_id,requester_id,source_version,evidence_revision,goal,requested_mode,"
                            + "resolved_mode,route_reason,status,total_rounds,verified_claim_count,total_claim_count,"
                            + "unverified_claim_count,report_id,created_at,updated_at FROM pf_video_analysis_run "
                            + "WHERE video_id=? AND requester_id=? ORDER BY created_at DESC,run_id DESC LIMIT ? OFFSET ?",
                    videoId, requesterId, boundedPageSize, offset);
            if (runs.isEmpty()) return runs;
            String placeholders = String.join(",", java.util.Collections.nCopies(runs.size(), "?"));
            List<Object> roundArgs = new ArrayList<>(runs.size());
            for (Map<String, Object> run : runs) roundArgs.add(run.get("run_id"));
            List<Map<String, Object>> roundRows = db.queryForList(
                    "SELECT run_id,round_no,duration_ms,critic_verdict_json,missing_windows_json,created_at "
                            + "FROM pf_video_analysis_round WHERE run_id IN (" + placeholders + ") ORDER BY round_no ASC",
                    roundArgs.toArray());
            Map<String, List<Map<String, Object>>> roundsByRun = new HashMap<>();
            for (Map<String, Object> summary : roundRows) {
                summary.put("critic_verdict", readJson(summary.get("critic_verdict_json"), Map.of()));
                summary.put("missing_windows", readJson(summary.get("missing_windows_json"), List.of()));
                summary.remove("critic_verdict_json");
                summary.remove("missing_windows_json");
                roundsByRun.computeIfAbsent(String.valueOf(summary.get("run_id")), key -> new ArrayList<>()).add(summary);
            }
            for (Map<String, Object> run : runs) {
                run.put("rounds", roundsByRun.getOrDefault(String.valueOf(run.get("run_id")), List.of()));
            }
            return runs;
        } catch (DataAccessException unavailable) {
            throw ApiError.serviceUnavailable("video analysis history unavailable");
        }
    }

    private Map<String, Object> plan(
            String goal, String mode, TemporalVideoContext context, List<Map<String, Object>> missing, int roundNo) {
        List<Map<String, Object>> windows = new ArrayList<>();
        if (missing.isEmpty()) {
            for (TemporalVideoContext.Unit unit : context.units()) {
                windows.add(Map.of("start_ms", unit.startMs(), "end_ms", unit.endMs()));
            }
        } else {
            windows.addAll(missing);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("round_no", roundNo);
        out.put("goal", goal);
        out.put("resolved_mode", mode);
        out.put("subtasks", List.of("按时间窗检索原文", "绑定证据来源", "核对必需栏目"));
        out.put("required_sections", router.route(goal, mode).outline().stream()
                .map(AnalysisModeRouter.OutlineSection::id).toList());
        out.put("target_windows", windows);
        return out;
    }

    private Map<String, Object> execute(
            String mode, String goal, List<TemporalVideoContext.Unit> selected,
            List<TemporalVideoContext.Unit> allUnits, int roundNo) {
        List<Map<String, Object>> sections = new ArrayList<>();
        List<String> required = router.route(goal, mode).outline().stream()
                .map(AnalysisModeRouter.OutlineSection::id).toList();
        List<TemporalVideoContext.Unit> source = selected.isEmpty() ? allUnits : selected;
        for (int i = 0; i < required.size(); i++) {
            TemporalVideoContext.Unit unit = source.get(i % source.size());
            Map<String, Object> section = new LinkedHashMap<>();
            section.put("section", required.get(i));
            section.put("content", contentFor(mode, required.get(i), goal, unit));
            section.put("evidence", binding(unit));
            sections.add(section);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("round_no", roundNo);
        out.put("mode", mode);
        out.put("sections", sections);
        return out;
    }

    private Map<String, Object> critic(
            String goal, AnalysisModeRouter.RouteDecision route, Map<String, Object> plan,
            Map<String, Object> execution, List<Map<String, Object>> bindings,
            TemporalVideoContext context, int roundNo) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sections = (List<Map<String, Object>>) execution.get("sections");
        int total = sections.size();
        double goalCoverage = goalCoverage(goal, context);
        List<EvidenceVerificationService.SourceSegment> asrAndOcrSegments = context.units().stream()
                .filter(unit -> EvidenceVerificationService.ALLOWED_SOURCE_TYPES.contains(unit.sourceKind()))
                .map(unit -> new EvidenceVerificationService.SourceSegment(
                        unit.unitId(), unit.sourceKind(), unit.text(), unit.startMs(), unit.endMs()))
                .toList();
        Map<String, TemporalVideoContext.Unit> unitsById = new HashMap<>();
        context.units().forEach(unit -> unitsById.put(unit.unitId(), unit));
        List<EvidenceVerificationService.ClaimAssertion> executorClaims = new ArrayList<>();
        for (Map<String, Object> section : sections) {
            Object evidence = section.get("evidence");
            String unitId = evidence instanceof Map<?, ?> map ? String.valueOf(map.get("unit_id")) : "";
            TemporalVideoContext.Unit unit = unitsById.get(unitId);
            String quote = unit == null ? "" : unit.text();
            String assertion = section.get("content") == null ? "" : String.valueOf(section.get("content"));
            executorClaims.add(new EvidenceVerificationService.ClaimAssertion(
                    "round-" + roundNo + "-" + section.getOrDefault("section", "claim"),
                    unitId, quote, assertion, null));
        }
        EvidenceVerificationService.VerificationReport verification = verifier.verifyClaims(asrAndOcrSegments, executorClaims);
        int verifiedCount = verification.supportedCount();
        int claimDenominator = executorClaims.size();
        double effectiveBindingRate = claimDenominator == 0 ? 0.0
                : Math.min(1.0, (double) verifiedCount / claimDenominator);
        List<Map<String, Object>> missing = missingWindows(context);
        boolean requiredComplete = sections.size() >= route.outline().size();
        boolean accepted = requiredComplete && missing.isEmpty() && effectiveBindingRate >= 0.75
                && (goal.isBlank() || goalCoverage >= 0.25);
        Map<String, Object> verdict = new LinkedHashMap<>();
        verdict.put("accepted", accepted);
        verdict.put("goal_keyword_coverage", goalCoverage);
        verdict.put("required_sections_complete", requiredComplete);
        verdict.put("claim_binding_rate", effectiveBindingRate);
        verdict.put("verified_claim_count", verifiedCount);
        verdict.put("asr_verified_count", verifiedCount);
        verdict.put("manual_narration_verified_count", 0);
        verdict.put("total_claim_count", claimDenominator);
        verdict.put("missing_windows", missing);
        verdict.put("direction", accepted ? "收敛" : (roundNo < MAX_ROUND ? "按缺失时间窗定向补检" : "达到补检上限，保留未核验标记"));
        return verdict;
    }

    private static List<Map<String, Object>> missingWindows(TemporalVideoContext context) {
        Object raw = context.coverage().get("unsampled_gaps");
        if (raw instanceof List<?> list) return castMaps(list);
        return List.of();
    }

    private static List<TemporalVideoContext.Unit> selectUnits(
            List<TemporalVideoContext.Unit> units, List<Map<String, Object>> windows) {
        if (windows.isEmpty()) return units;
        List<TemporalVideoContext.Unit> selected = new ArrayList<>();
        for (TemporalVideoContext.Unit unit : units) {
            for (Map<String, Object> window : windows) {
                long start = number(window.get("start_ms"));
                long end = number(window.get("end_ms"));
                if (unit.startMs() < end && start < unit.endMs()) {
                    selected.add(unit);
                    break;
                }
            }
        }
        return selected;
    }

    private static List<Map<String, Object>> bindings(List<TemporalVideoContext.Unit> units, int roundNo) {
        return units.stream().map(unit -> {
            Map<String, Object> out = binding(unit);
            out.put("round_no", roundNo);
            out.put("quote", unit.text());
            out.put("claim", null);
            return out;
        }).toList();
    }

    private static Map<String, Object> binding(TemporalVideoContext.Unit unit) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("unit_id", unit.unitId());
        out.put("start_ms", unit.startMs());
        out.put("end_ms", unit.endMs());
        out.put("source_kind", unit.sourceKind());
        if (unit.asrSegmentId() != null) out.put("asr_segment_id", unit.asrSegmentId());
        if (unit.ocrSegmentId() != null) out.put("ocr_segment_id", unit.ocrSegmentId());
        return out;
    }

    private static String contentFor(String mode, String section, String goal, TemporalVideoContext.Unit unit) {
        String evidence = unit.text();
        return switch (mode) {
            case "STUDY" -> "" + section + "：围绕" + safeGoal(goal) + "，依据 " + evidence
                    + "。自测题请回到 " + unit.startMs() + "ms-" + unit.endMs() + "ms 核对。";
            case "AUDIT" -> "" + section + "：核对原文“" + evidence + "”，缺口需回到该时间窗复查。";
            case "CREATOR" -> "" + section + "：在 " + unit.startMs() + "ms 以该片段“" + evidence + "”推进节奏。";
            default -> "" + section + "：基于 " + unit.startMs() + "ms-" + unit.endMs() + "ms 的原文“" + evidence + "”。";
        };
    }

    private void insertRun(
            String runId, String videoId, long requesterId, long sourceVersion, long evidenceRevision,
            String goal, String requestedMode, String resolvedMode, String routeReason) {
        try {
            db.update("INSERT INTO pf_video_analysis_run(run_id,video_id,requester_id,source_version,evidence_revision,"
                            + "goal,requested_mode,resolved_mode,route_reason,status) VALUES(?,?,?,?,?,?,?,?,?,'RUNNING')",
                    runId, videoId, requesterId, sourceVersion, evidenceRevision, goal, requestedMode, resolvedMode, routeReason);
        } catch (DataAccessException unavailable) {
            throw ApiError.serviceUnavailable("video analysis run persistence failed");
        }
    }

    private void persistRound(
            String runId, int roundNo, Map<String, Object> plan, Map<String, Object> execution,
            List<Map<String, Object>> bindings, Map<String, Object> critic,
            List<Map<String, Object>> missing, long durationMs) {
        db.update("INSERT INTO pf_video_analysis_round(run_id,round_no,plan_json,executor_output_json,claim_bindings_json,"
                        + "critic_verdict_json,missing_windows_json,duration_ms) VALUES(?,?,?,?,?,?,?,?)",
                runId, roundNo, writeJson(plan), writeJson(execution), writeJson(bindings), writeJson(critic),
                writeJson(missing), durationMs);
    }

    private void updateRun(
            String runId, String reportId, String status, int rounds, int verified, int total, int unverified) {
        db.update("UPDATE pf_video_analysis_run SET report_id=?,status=?,total_rounds=?,verified_claim_count=?,"
                        + "total_claim_count=?,unverified_claim_count=?,updated_at=CURRENT_TIMESTAMP(3) WHERE run_id=?",
                reportId, status, rounds, verified, total, unverified, runId);
    }

    private void markFailed(String runId) {
        try {
            db.update("UPDATE pf_video_analysis_run SET status='FAILED',updated_at=CURRENT_TIMESTAMP(3) WHERE run_id=?", runId);
        } catch (RuntimeException ignored) {
            // Preserve the original controlled failure.
        }
    }

    private Map<String, Object> loadPublishedVideo(String videoId) {
        if (videoId == null || videoId.isBlank() || videoId.strip().length() > 36) throw ApiError.missing();
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id,owner_id,source_version,evidence_revision,status FROM pf_public_video WHERE id=?", videoId.strip());
        if (rows.size() != 1 || !"PUBLISHED".equals(rows.getFirst().get("status"))) throw ApiError.missing();
        return rows.getFirst();
    }

    private static String normalizeGoal(String rawGoal) {
        if (rawGoal == null || rawGoal.isBlank()) return "";
        String goal = rawGoal.strip();
        return goal.substring(0, Math.min(goal.length(), 400));
    }

    private static String normalizeRequestedMode(String rawMode) {
        if (rawMode == null || rawMode.isBlank()) return "AUTO";
        String mode = rawMode.strip().toUpperCase();
        if (!List.of("AUTO", "GENERAL", "STUDY", "AUDIT", "CREATOR").contains(mode)) {
            throw ApiError.bad("mode must be one of AUTO, GENERAL, STUDY, AUDIT, CREATOR");
        }
        return mode;
    }

    private static String routeReason(String requestedMode, AnalysisModeRouter.RouteDecision route) {
        if (!"AUTO".equals(requestedMode)) return "显式指定 " + route.mode().name() + " 模式";
        if ("KEYWORD_INTENT".equals(route.matchedBy())) {
            return "根据目标关键词命中" + route.mode().name() + "模式：" + String.join("、", route.matchedKeywords());
        }
        return "目标未命中专用模式关键词，回退 GENERAL";
    }

    private static double goalCoverage(String goal, TemporalVideoContext context) {
        if (goal.isBlank()) return 1.0;
        String text = context.units().stream().map(TemporalVideoContext.Unit::text).reduce("", (a, b) -> a + " " + b);
        String[] words = goal.toLowerCase().split("\\s+");
        int matched = 0;
        for (String word : words) {
            if (!word.isBlank() && text.toLowerCase().contains(word)) {
                matched++;
            }
        }
        return words.length == 0 ? 1.0 : (double) matched / words.length;
    }

    private String writeJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception failure) {
            throw new IllegalStateException("video analysis JSON serialization failed", failure);
        }
    }

    private Object readJson(Object value, Object fallback) {
        try {
            return value == null ? fallback : mapper.readValue(String.valueOf(value), Object.class);
        } catch (Exception failure) {
            return fallback;
        }
    }

    private static List<Map<String, Object>> castMaps(List<?> raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object value : raw) if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((key, item) -> copy.put(String.valueOf(key), item));
            out.add(copy);
        }
        return out;
    }

    private static int intValue(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }

    private static long number(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    private static String safeGoal(String goal) {
        return goal.isBlank() ? "视频内容" : goal;
    }
}
