package dev.pitayaflow.backend.multimodal;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.VideoSegmentOrigin;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import dev.pitayaflow.backend.evidence.SentenceClaimAuditService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** Bounded Planner, Executor, Critic loop for version-bound public video analysis. */
@Service
public final class VideoAgentLoopService {
    private static final int MAX_ROUND = 2;
    private static final Logger log = LoggerFactory.getLogger(VideoAgentLoopService.class);

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final ObjectMapper mapper;
    private final AnalysisModeRouter router;
    private final TemporalVideoContextService contextService;
    private final VideoModeReportService reportService;
    private final EvidenceVerificationService verifier;
    @Nullable
    private final SentenceClaimAuditService sentenceAudit;
    private final AtomicLong markFailedPersistenceFailures = new AtomicLong();

    public VideoAgentLoopService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            AnalysisModeRouter router,
            TemporalVideoContextService contextService,
            VideoModeReportService reportService,
            EvidenceVerificationService verifier) {
        this(db, transaction, mapper, router, contextService, reportService, verifier, null);
    }

    @Autowired
    public VideoAgentLoopService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            ObjectMapper mapper,
            AnalysisModeRouter router,
            TemporalVideoContextService contextService,
            VideoModeReportService reportService,
            EvidenceVerificationService verifier,
            @Nullable SentenceClaimAuditService sentenceAudit) {
        this.db = db;
        this.transaction = transaction;
        this.mapper = mapper;
        this.router = router;
        this.contextService = contextService;
        this.reportService = reportService;
        this.verifier = verifier;
        this.sentenceAudit = sentenceAudit;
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
        TemporalVideoContext context = contextService.evidence(videoId, sourceVersion, evidenceRevision);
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
        List<TemporalVideoContext.Unit> ranked = VideoEvidenceSelection.rank(goal, context.units());
        List<TemporalVideoContext.Unit> selected = List.of();
        try {
            for (int roundNo = 0; roundNo <= MAX_ROUND; roundNo++) {
                Instant started = Instant.now();
                int previousSize = selected.size();
                selected = VideoEvidenceSelection.expand(ranked, selected, missingWindows);
                int newEvidence = selected.size() - previousSize;
                if (newEvidence == 0) break;
                Map<String, Object> plan = plan(goal, resolvedMode, selected, missingWindows, roundNo);
                Map<String, Object> execution = execute(resolvedMode, goal, selected, roundNo);
                List<Map<String, Object>> bindings = bindings(selected, roundNo);
                missingWindows = missingWindows(context);
                Map<String, Object> critic = critic(goal, route, execution, selected, missingWindows, roundNo);
                totalClaims = intValue(critic.get("total_claim_count"));
                verifiedClaims = intValue(critic.get("verified_claim_count"));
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
                boolean exhausted = selected.size() == ranked.size() || roundNo == MAX_ROUND;
                if (accepted || exhausted) {
                    if (!accepted || verifiedClaims < totalClaims || !missingWindows.isEmpty()) {
                        status = "PARTIAL";
                    }
                    break;
                }
            }

            String finalStatus = status;
            int finalVerified = verifiedClaims;
            int finalTotal = totalClaims;
            int finalRounds = roundCount;
            int unverified = Math.max(0, totalClaims - verifiedClaims);
            Map<String, Object> verdict = finalCritic;
            TemporalVideoContext snapshot = new TemporalVideoContext(selected, context.coverage());
            Map<String, Object> report = transaction.execute(state -> {
                Map<String, Object> saved = reportService.generateReport(
                        videoId, requesterId, resolvedMode, goal, runId, video, snapshot, verdict, finalStatus);
                updateRun(runId, String.valueOf(saved.get("report_id")), finalStatus, finalRounds,
                        finalVerified, finalTotal, unverified);
                return saved;
            });
            if (report == null) throw ApiError.serviceUnavailable("analysis report unavailable");
            String reportId = String.valueOf(report.get("report_id"));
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
            markFailed(runId, videoId, failure);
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
        Map<String, Object> current = loadPublishedVideo(videoId);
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
                if (number(run.get("source_version")) != number(current.get("source_version"))
                        || number(run.get("evidence_revision")) != number(current.get("evidence_revision"))) {
                    run.put("status", "STALE");
                }
                run.put("rounds", roundsByRun.getOrDefault(String.valueOf(run.get("run_id")), List.of()));
            }
            return runs;
        } catch (DataAccessException unavailable) {
            throw ApiError.serviceUnavailable("video analysis history unavailable");
        }
    }

    private Map<String, Object> plan(
            String goal, String mode, List<TemporalVideoContext.Unit> selected, List<Map<String, Object>> missing, int roundNo) {
        List<Map<String, Object>> windows = new ArrayList<>();
        if (missing.isEmpty()) {
            for (TemporalVideoContext.Unit unit : selected) {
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
            String mode, String goal, List<TemporalVideoContext.Unit> selected, int roundNo) {
        List<Map<String, Object>> sections = new ArrayList<>();
        List<String> required = router.route(goal, mode).outline().stream()
                .map(AnalysisModeRouter.OutlineSection::id).toList();
        for (int i = 0; i < required.size(); i++) {
            TemporalVideoContext.Unit unit = selected.get(Math.min(i, selected.size() - 1));
            Map<String, Object> section = new LinkedHashMap<>();
            section.put("section", required.get(i));
            section.put("content", unit.text());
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
            String goal, AnalysisModeRouter.RouteDecision route, Map<String, Object> execution,
            List<TemporalVideoContext.Unit> selected, List<Map<String, Object>> missing, int roundNo) {
        double goalCoverage = VideoEvidenceSelection.coverage(goal, selected);
        List<EvidenceVerificationService.SourceSegment> segments = selected.stream()
                .map(VideoAgentLoopService::evidenceSegment).toList();
        List<EvidenceVerificationService.ClaimAssertion> claims = selected.stream()
                .map(unit -> new EvidenceVerificationService.ClaimAssertion("round-" + roundNo + "-" + unit.unitId(),
                        unit.unitId(), unit.text(), unit.text(), null)).toList();
        EvidenceVerificationService.VerificationReport verification = verifier.verifyClaims(segments, claims);
        int verifiedCount = verification.supportedCount();
        int claimDenominator = claims.size();
        double effectiveBindingRate = claimDenominator == 0 ? 0.0
                : Math.min(1.0, (double) verifiedCount / claimDenominator);
        boolean requiredComplete = execution.get("sections") instanceof List<?> sections && sections.size() == route.outline().size();
        boolean accepted = requiredComplete && missing.isEmpty() && effectiveBindingRate >= 0.75
                && (goal.isBlank() || goalCoverage >= 0.25);
        Map<String, Object> verdict = new LinkedHashMap<>();
        verdict.put("accepted", accepted);
        verdict.put("goal_keyword_coverage", goalCoverage);
        verdict.put("required_sections_complete", requiredComplete);
        verdict.put("claim_binding_rate", effectiveBindingRate);
        verdict.put("verified_claim_count", verifiedCount);
        verdict.put("verification_scope", "EXTRACTIVE_QUOTES");
        verdict.put("asr_verified_count", supported(verification, "ASR"));
        verdict.put("ocr_verified_count", supported(verification, "OCR"));
        verdict.put("manual_narration_verified_count", supported(verification, "MANUAL"));
        verdict.put("imported_caption_verified_count", verification.verdicts().stream()
                .filter(item -> VideoSegmentOrigin.IMPORTED_CAPTION_ORIGINS.contains(item.sourceType())
                        && EvidenceVerificationService.STATUS_SUPPORTED.equals(item.status())).count());
        if (sentenceAudit != null && execution.get("sections") instanceof List<?> sections) {
            List<SentenceClaimAuditService.SentenceClaim> answers = new ArrayList<>();
            for (Object value : sections) {
                if (!(value instanceof Map<?, ?> section) || !(section.get("content") instanceof String text)
                        || text.isBlank()) continue;
                List<String> ids = section.get("evidence") instanceof Map<?, ?> binding
                        && binding.get("unit_id") instanceof String id ? List.of(id) : List.of();
                answers.add(new SentenceClaimAuditService.SentenceClaim(text, ids));
            }
            if (!answers.isEmpty()) {
                var cited = segments.stream().map(segment -> new SentenceClaimAuditService.CitedSegment(
                        segment.segmentId(), segment.sourceType(), segment.text(), segment.startMs(), segment.endMs())).toList();
                var audit = sentenceAudit.auditClaims(answers, cited);
                if (audit.insufficientCount() > 0) {
                    audit = sentenceAudit.supplement(audit, cited, roundNo < MAX_ROUND ? 1 : 0);
                }
                verdict.put("sentence_claim_audit", audit);
            }
        }
        verdict.put("total_claim_count", claimDenominator);
        verdict.put("missing_windows", missing);
        verdict.put("direction", accepted ? "收敛" : (roundNo < MAX_ROUND ? "按缺失时间窗定向补检" : "达到补检上限，保留未核验标记"));
        return verdict;
    }

    private static EvidenceVerificationService.SourceSegment evidenceSegment(TemporalVideoContext.Unit unit) {
        String type = "OCR".equals(unit.sourceKind()) ? "VISUAL" : "NARRATION";
        String origin = unit.origin() == null ? unit.sourceKind() : unit.origin();
        String source = VideoSegmentOrigin.evidenceSourceType(type, origin);
        return new EvidenceVerificationService.SourceSegment(
                unit.unitId(), source, unit.text(), unit.startMs(), unit.endMs());
    }

    private static List<Map<String, Object>> missingWindows(TemporalVideoContext context) {
        Object raw = context.coverage().get("unsampled_gaps");
        if (raw instanceof List<?> list) return castMaps(list);
        return List.of();
    }

    private static long supported(EvidenceVerificationService.VerificationReport result, String source) {
        return result.verdicts().stream().filter(verdict -> source.equals(verdict.sourceType())
                && EvidenceVerificationService.STATUS_SUPPORTED.equals(verdict.status())).count();
    }

    private static List<Map<String, Object>> bindings(List<TemporalVideoContext.Unit> units, int roundNo) {
        return units.stream().map(unit -> {
            Map<String, Object> out = binding(unit);
            out.put("round_no", roundNo);
            out.put("quote", unit.text());
            out.put("claim", unit.text());
            return out;
        }).toList();
    }

    private static Map<String, Object> binding(TemporalVideoContext.Unit unit) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("unit_id", unit.unitId());
        out.put("start_ms", unit.startMs());
        out.put("end_ms", unit.endMs());
        out.put("source_kind", unit.sourceKind());
        if (unit.origin() != null) out.put("origin", VideoSegmentOrigin.wire(unit.origin()));
        if (unit.timePrecision() != null) {
            out.put("time_precision", VideoSegmentOrigin.resolveTimePrecision(unit.origin(), unit.timePrecision()));
        }
        if (unit.asrSegmentId() != null) out.put("asr_segment_id", unit.asrSegmentId());
        if (unit.ocrSegmentId() != null) out.put("ocr_segment_id", unit.ocrSegmentId());
        return out;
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
        int saved = db.update("UPDATE pf_video_analysis_run SET report_id=?,status=?,total_rounds=?,verified_claim_count=?,"
                        + "total_claim_count=?,unverified_claim_count=?,updated_at=CURRENT_TIMESTAMP(3) WHERE run_id=? AND status='RUNNING'",
                reportId, status, rounds, verified, total, unverified, runId);
        if (saved != 1) throw ApiError.conflict("analysis run no longer active");
    }

    private void markFailed(String runId, String videoId, RuntimeException originalFailure) {
        RuntimeException persistenceFailure = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                db.update("UPDATE pf_video_analysis_run SET status='FAILED',updated_at=CURRENT_TIMESTAMP(3) WHERE run_id=?", runId);
                return;
            } catch (RuntimeException failure) {
                persistenceFailure = failure;
                if (attempt == 0) {
                    log.warn("video_agent_mark_failed_retry run_id={} video_id={} type={}",
                            runId, videoId, failure.getClass().getSimpleName());
                    try {
                        Thread.sleep(25L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
        markFailedPersistenceFailures.incrementAndGet();
        if (persistenceFailure != null) {
            originalFailure.addSuppressed(persistenceFailure);
            String failureCode = originalFailure instanceof ApiError api && api.getReason() != null
                    ? api.getReason() : originalFailure.getClass().getSimpleName();
            log.error("video_agent_mark_failed_persistence_failed run_id={} video_id={} failure_code={}",
                    runId, videoId, failureCode, persistenceFailure);
        }
    }

    long markFailedPersistenceFailures() {
        return markFailedPersistenceFailures.get();
    }

    private Map<String, Object> loadPublishedVideo(String videoId) {
        if (videoId == null || videoId.isBlank() || videoId.strip().length() > 36) throw ApiError.missing();
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id,owner_id,title,source_version,evidence_revision,status FROM pf_public_video WHERE id=?", videoId.strip());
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

}
