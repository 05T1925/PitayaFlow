package dev.pitayaflow.backend.multimodal;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/** Builds deterministic, version-bound reports with server-enforced mode sections and evidence links. */
@Service
public final class VideoModeReportService {
    private static final String SCHEMA_VERSION = "s15-mode-report-v1";
    private static final Map<String, List<String>> REQUIRED_SECTIONS = Map.of(
            "GENERAL", List.of("summary", "chapters", "takeaways", "evidence"),
            "STUDY", List.of("objectives", "concepts", "pitfalls", "quiz", "anchors"),
            "AUDIT", List.of("claims", "grounding", "conflicts", "verdict"),
            "CREATOR", List.of("hook", "density", "audience", "actions"));

    private final JdbcTemplate db;
    private final AnalysisModeRouter router;
    private final TemporalVideoContextService contextService;
    private final EvidenceVerificationService verifier;
    private final ObjectMapper mapper;

    @Autowired
    public VideoModeReportService(
            JdbcTemplate db,
            AnalysisModeRouter router,
            TemporalVideoContextService contextService,
            EvidenceVerificationService verifier,
            ObjectMapper mapper) {
        this.db = db;
        this.router = router;
        this.contextService = contextService;
        this.verifier = verifier;
        this.mapper = mapper;
    }

    public VideoModeReportService(
            JdbcTemplate db,
            AnalysisModeRouter router,
            TemporalVideoContextService contextService,
            EvidenceVerificationService verifier) {
        this(db, router, contextService, verifier, new ObjectMapper());
    }

    public Map<String, Object> generateReport(String videoId, @Nullable Long viewerId, String rawMode, String goal) {
        return generateReport(videoId, viewerId, rawMode, goal, null);
    }

    public Map<String, Object> generateReport(
            String videoId, @Nullable Long viewerId, String rawMode, String goal, @Nullable String runId) {
        AnalysisModeRouter.RouteDecision route = router.route(goal, rawMode);
        String mode = route.mode().name();
        Map<String, Object> video = visibleVideo(videoId);
        TemporalVideoContext context = contextService.assembleContext(videoId, viewerId);
        return generateReportFromSnapshot(videoId, viewerId, mode, goal, runId, video, context, Map.of(), "READY");
    }

    /** Persist the final report from the same frozen context and Critic verdict used by the loop. */
    public Map<String, Object> generateReport(
            String videoId,
            @Nullable Long viewerId,
            String rawMode,
            String goal,
            @Nullable String runId,
            Map<String, Object> frozenVideo,
            TemporalVideoContext frozenContext,
            Map<String, Object> criticVerdict,
            String status) {
        AnalysisModeRouter.RouteDecision route = router.route(goal, rawMode);
        return generateReportFromSnapshot(videoId, viewerId, route.mode().name(), goal, runId,
                frozenVideo, frozenContext, criticVerdict, status);
    }

    private Map<String, Object> generateReportFromSnapshot(
            String videoId,
            @Nullable Long viewerId,
            String mode,
            String goal,
            @Nullable String runId,
            Map<String, Object> video,
            TemporalVideoContext context,
            Map<String, Object> criticVerdict,
            String requestedStatus) {
        List<TemporalVideoContext.Unit> units = context.units();
        if (units.isEmpty()) {
            throw ApiError.conflict("video evidence context is empty");
        }
        Map<String, Object> sections = buildSections(mode, goal, units);
        validateSections(mode, sections);
        List<Map<String, Object>> bindings = evidenceBindings(units);
        Map<String, Object> verification = criticVerdict == null || criticVerdict.isEmpty()
                ? verifyEvidence(units) : new LinkedHashMap<>(criticVerdict);
        String reportId = UUID.randomUUID().toString();
        long sourceVersion = number(video.get("source_version"));
        long evidenceVersion = number(context.coverage().get("evidence_version"));
        String reportStatus = "PARTIAL".equalsIgnoreCase(requestedStatus) ? "PARTIAL" : "READY";
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("report_id", reportId);
        report.put("video_id", videoId);
        report.put("owner_id", video.get("owner_id"));
        report.put("requester_id", viewerId);
        report.put("visibility", "PRIVATE");
        report.put("run_id", runId);
        report.put("source_version", sourceVersion);
        report.put("evidence_version", evidenceVersion);
        report.put("mode", mode);
        report.put("schema_version", SCHEMA_VERSION);
        report.put("status", reportStatus);
        report.put("title", String.valueOf(video.getOrDefault("title", "视频分析报告")));
        report.put("summary", summary(mode, goal, units.size()));
        report.put("sections", sections);
        report.put("evidence_bindings", bindings);
        report.put("coverage", context.coverage());
        report.put("verification", verification);
        report.put("ai_label", "DETERMINISTIC_STRUCTURED");
        report.put("advisory_disclaimer", "这是基于已绑定视频证据的结构化建议，需由创作者或学习者自行核验。");
        persist(report, videoId, sourceVersion, evidenceVersion, video, viewerId, runId, reportStatus);
        return report;
    }

    public List<Map<String, Object>> listReports(String videoId, @Nullable Long viewerId) {
        Map<String, Object> video = visibleVideo(videoId);
        long sourceVersion = number(video.get("source_version"));
        try {
            db.update("UPDATE pf_video_mode_report SET status='STALE',updated_at=CURRENT_TIMESTAMP(3) "
                    + "WHERE video_id=? AND source_version<>? AND status IN ('READY','PARTIAL')", videoId, sourceVersion);
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT id,video_id,owner_id,requester_id,visibility,run_id,source_version,evidence_version,mode,"
                            + "schema_version,status,title,summary,sections_json,evidence_bindings_json,coverage_json,created_at,updated_at "
                            + "FROM pf_video_mode_report WHERE video_id=? AND status IN ('READY','PARTIAL') AND (requester_id=? OR visibility='PUBLIC' "
                            + "OR (requester_id IS NULL AND owner_id=?)) ORDER BY created_at DESC,id DESC",
                    videoId, viewerId, viewerId);
            List<Map<String, Object>> out = new ArrayList<>(rows.size());
            for (Map<String, Object> row : rows) {
                Map<String, Object> report = new LinkedHashMap<>();
                report.put("report_id", row.get("id"));
                report.put("video_id", row.get("video_id"));
                report.put("owner_id", row.get("owner_id"));
                report.put("requester_id", row.get("requester_id"));
                report.put("visibility", row.get("visibility"));
                report.put("run_id", row.get("run_id"));
                report.put("source_version", row.get("source_version"));
                report.put("evidence_version", row.get("evidence_version"));
                report.put("mode", row.get("mode"));
                report.put("schema_version", row.get("schema_version"));
                report.put("status", row.get("status"));
                report.put("title", row.get("title"));
                report.put("summary", row.get("summary"));
                report.put("sections", readJson(row.get("sections_json"), Map.of()));
                report.put("evidence_bindings", readJson(row.get("evidence_bindings_json"), List.of()));
                report.put("coverage", readJson(row.get("coverage_json"), Map.of()));
                report.put("ai_label", "DETERMINISTIC_STRUCTURED");
                report.put("advisory_disclaimer", "这是基于已绑定视频证据的结构化建议，需由创作者或学习者自行核验。");
                report.put("created_at", row.get("created_at"));
                report.put("updated_at", row.get("updated_at"));
                out.add(report);
            }
            return out;
        } catch (DataAccessException unavailable) {
            return List.of();
        }
    }

    private void persist(Map<String, Object> report, String videoId, long sourceVersion, long evidenceVersion,
            Map<String, Object> video, @Nullable Long requesterId, @Nullable String runId, String status) {
        try {
            db.update("INSERT INTO pf_video_mode_report(id,video_id,owner_id,requester_id,visibility,run_id,"
                            + "source_version,evidence_version,mode,schema_version,status,title,summary,sections_json,"
                            + "evidence_bindings_json,coverage_json) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    report.get("report_id"), videoId, video.get("owner_id"), requesterId, "PRIVATE", runId,
                    sourceVersion, evidenceVersion, report.get("mode"), SCHEMA_VERSION, status,
                    report.get("title"), report.get("summary"),
                    writeJson(report.get("sections")), writeJson(report.get("evidence_bindings")), writeJson(report.get("coverage")));
        } catch (DataAccessException unavailable) {
            throw ApiError.serviceUnavailable("video report persistence failed");
        }
    }

    private Map<String, Object> visibleVideo(String videoId) {
        if (videoId == null || videoId.isBlank() || videoId.strip().length() > 36) throw ApiError.missing();
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id,owner_id,title,source_version,status FROM pf_public_video WHERE id=?", videoId.strip());
        if (rows.size() != 1 || !"PUBLISHED".equals(rows.getFirst().get("status"))) throw ApiError.missing();
        return rows.getFirst();
    }

    private Map<String, Object> buildSections(String mode, String goal, List<TemporalVideoContext.Unit> units) {
        Map<String, Object> sections = new LinkedHashMap<>();
        List<String> names = REQUIRED_SECTIONS.get(mode);
        for (int index = 0; index < names.size(); index++) {
            String name = names.get(index);
            TemporalVideoContext.Unit unit = units.get(index % units.size());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("label", name);
            item.put("content", contentFor(name, goal, List.of(unit)));
            item.put("evidence", binding(unit));
            sections.put(name, List.of(item));
        }
        return sections;
    }

    private static Object contentFor(String section, String goal, List<TemporalVideoContext.Unit> units) {
        String text = units.isEmpty() ? "暂无可绑定证据" : units.getFirst().text();
        long startMs = units.isEmpty() ? 0L : units.getFirst().startMs();
        String window = units.isEmpty() ? "00:00-00:00" : timeWindow(units.getFirst());
        return switch (section) {
            case "summary" -> "围绕" + safeGoal(goal) + "整理当前视频证据。";
            case "chapters" -> "从 " + units.size() + " 个时序单元生成章节线索。";
            case "takeaways", "concepts", "objectives", "anchors" -> text;
            case "pitfalls" -> "需结合绑定片段复核潜在误解。";
            case "quiz" -> Map.of(
                    "question", "请根据 " + window + " 的原文复述关键概念",
                    "time_window", window,
                    "reference_points", text,
                    "timestamp_ms", startMs);
            case "claims" -> Map.of("check_item", "原文论断是否完整", "quote", text);
            case "grounding" -> Map.of("check_item", "引用是否落在真实时间窗", "quote", text,
                    "timestamp_ms", startMs);
            case "conflicts" -> Map.of("risk", "需核对否定、数值和前后语义冲突", "evidence", text);
            case "verdict" -> Map.of("verdict", "以服务端证据核验结果为准", "evidence", text);
            case "hook" -> Map.of("timestamp_ms", startMs, "script", text);
            case "density" -> Map.of("timestamp_ms", startMs, "beat", "按该时间窗推进信息");
            case "audience" -> Map.of("timestamp_ms", startMs, "note", "观众反馈需与视频证据分开核验");
            case "actions" -> Map.of("timestamp_ms", startMs, "action", "保留可追溯的编辑行动项");
            default -> text;
        };
    }

    private Map<String, Object> verifyEvidence(List<TemporalVideoContext.Unit> units) {
        List<EvidenceVerificationService.SourceSegment> segments = units.stream()
                .filter(unit -> !"VISUAL_KEYFRAME".equals(unit.sourceKind()))
                .map(unit -> new EvidenceVerificationService.SourceSegment(
                        unit.unitId(), unit.sourceKind(), unit.text(), unit.startMs(), unit.endMs()))
                .toList();
        if (segments.isEmpty()) return Map.of("status", EvidenceVerificationService.STATUS_INSUFFICIENT);
        EvidenceVerificationService.SourceSegment first = segments.getFirst();
        EvidenceVerificationService.VerificationReport report = verifier.verifyClaims(segments, List.of(
                new EvidenceVerificationService.ClaimAssertion("report-claim-1", first.segmentId(),
                        first.text(), "该时间窗支持核对的内容是：" + first.text(), null)));
        return Map.of("status", report.supportedCount() > 0 ? EvidenceVerificationService.STATUS_SUPPORTED
                        : EvidenceVerificationService.STATUS_INSUFFICIENT,
                "claim_binding_rate", report.claimBindingRate(), "citation_match_rate", report.citationMatchRate());
    }

    private static List<Map<String, Object>> evidenceBindings(List<TemporalVideoContext.Unit> units) {
        return units.stream().map(VideoModeReportService::binding).toList();
    }

    private static Map<String, Object> binding(@Nullable TemporalVideoContext.Unit unit) {
        Map<String, Object> binding = new LinkedHashMap<>();
        binding.put("unit_id", unit == null ? "UNAVAILABLE" : unit.unitId());
        binding.put("start_ms", unit == null ? -1L : unit.startMs());
        binding.put("end_ms", unit == null ? -1L : unit.endMs());
        binding.put("source_kind", unit == null ? "UNKNOWN" : unit.sourceKind());
        if (unit != null && unit.asrSegmentId() != null) binding.put("asr_segment_id", unit.asrSegmentId());
        if (unit != null && unit.ocrSegmentId() != null) binding.put("ocr_segment_id", unit.ocrSegmentId());
        return binding;
    }

    private static void validateSections(String mode, Map<String, Object> sections) {
        for (String required : REQUIRED_SECTIONS.get(mode)) {
            if (!sections.containsKey(required) || !(sections.get(required) instanceof List<?> list) || list.isEmpty()) {
                throw new IllegalStateException("required report section missing: " + required);
            }
        }
    }

    private static String summary(String mode, String goal, int units) {
        return mode + " 模式已基于 " + units + " 个时序证据单元生成，目标为" + safeGoal(goal) + "。";
    }

    private static String safeGoal(String goal) {
        return goal == null || goal.isBlank() ? "视频理解" : goal.strip().substring(0, Math.min(goal.strip().length(), 120));
    }

    private static String timeWindow(TemporalVideoContext.Unit unit) {
        return unit.startMs() + "ms-" + unit.endMs() + "ms";
    }

    private String writeJson(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (Exception failure) { throw new IllegalStateException("report JSON serialization failed", failure); }
    }

    private Object readJson(Object value, Object fallback) {
        try {
            if (value == null || String.valueOf(value).isBlank()) return fallback;
            return mapper.readValue(String.valueOf(value), new TypeReference<Object>() {});
        } catch (Exception failure) {
            return Map.of("status", "CORRUPT", "error", failure.getClass().getSimpleName());
        }
    }

    private static long number(Object value) { return value instanceof Number n ? n.longValue() : 0L; }
}
