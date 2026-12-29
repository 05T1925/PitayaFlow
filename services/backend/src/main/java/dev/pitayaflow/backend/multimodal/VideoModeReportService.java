package dev.pitayaflow.backend.multimodal;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/** Builds deterministic, version-bound reports with server-enforced mode sections and evidence links. */
@Service
public final class VideoModeReportService {
    private static final String SCHEMA_VERSION = "s19-mode-report-v2";
    private record Revision(@Nullable String parent, int number, @Nullable String feedback) {
        private static final Revision FIRST = new Revision(null, 1, null);
    }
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
        TemporalVideoContext context = contextService.evidence(videoId, number(video.get("source_version")),
                number(video.get("evidence_revision")));
        return generateReportFromSnapshot(videoId, viewerId, mode, goal, runId, video, context, Map.of(), "READY", Revision.FIRST);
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
                frozenVideo, frozenContext, criticVerdict, status, Revision.FIRST);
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
            String requestedStatus, Revision revision) {
        List<TemporalVideoContext.Unit> units = VideoEvidenceSelection.rank(goal, context.units());
        if (units.isEmpty()) {
            throw ApiError.conflict("video evidence context is empty");
        }
        ReportSections sections = buildSections(mode, units);
        validateSections(mode, sections.items());
        boolean direct = criticVerdict == null || criticVerdict.isEmpty();
        List<TemporalVideoContext.Unit> cited = direct ? sections.cited() : units;
        List<Map<String, Object>> bindings = evidenceBindings(cited);
        Map<String, Object> verification = direct ? verifyEvidence(cited) : new LinkedHashMap<>(criticVerdict);
        String reportId = UUID.randomUUID().toString();
        long sourceVersion = number(video.get("source_version"));
        long evidenceVersion = number(context.coverage().get("evidence_revision"));
        if (evidenceVersion < 1 || number(video.get("evidence_revision")) != evidenceVersion
                || sourceVersion != number(context.coverage().get("source_version"))) {
            throw ApiError.conflict("video evidence revision changed during analysis");
        }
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
        report.put("evidence_revision", evidenceVersion);
        report.put("parent_report_id", revision.parent());
        report.put("revision_no", revision.number());
        report.put("feedback", revision.feedback());
        report.put("mode", mode);
        report.put("schema_version", SCHEMA_VERSION);
        report.put("status", reportStatus);
        report.put("title", String.valueOf(video.getOrDefault("title", "视频分析报告")));
        report.put("summary", summary(mode, goal, cited.size()));
        report.put("sections", sections.items());
        report.put("evidence_bindings", bindings);
        report.put("coverage", context.coverage());
        report.put("verification", verification);
        report.put("ai_label", "DETERMINISTIC_STRUCTURED");
        report.put("advisory_disclaimer", "这是基于已绑定视频证据的结构化建议，需由创作者或学习者自行核验。");
        persist(report, videoId, sourceVersion, evidenceVersion, video, viewerId, runId, reportStatus);
        return report;
    }

    public List<Map<String, Object>> listReports(String videoId, @Nullable Long viewerId) {
        return readReports(videoId, viewerId, null);
    }

    public Map<String, Object> detail(String videoId, @Nullable Long viewerId, String reportId) {
        if (reportId == null || reportId.isBlank() || reportId.length() > 36) throw ApiError.missing();
        List<Map<String, Object>> rows = readReports(videoId, viewerId, reportId);
        if (rows.size() != 1) throw ApiError.missing();
        return rows.getFirst();
    }

    /** Feedback is a new retrieval goal. It never enters the pool of quotes or changes an old report. */
    public Map<String, Object> revise(String videoId, long viewerId, String reportId, String input) {
        String feedback = input == null ? "" : input.strip();
        if (feedback.isEmpty() || feedback.codePointCount(0, feedback.length()) > 120) {
            throw ApiError.bad("feedback must be 1 to 120 characters");
        }
        Map<String, Object> parent = detail(videoId, viewerId, reportId);
        if (number(parent.get("requester_id")) != viewerId) throw ApiError.missing();
        if ("STALE".equals(parent.get("status"))) throw ApiError.conflict("report evidence is stale");
        Map<String, Object> video = visibleVideo(videoId);
        TemporalVideoContext context = contextService.evidence(videoId, number(parent.get("source_version")),
                number(parent.get("evidence_revision")));
        Revision revision = new Revision(reportId, Math.toIntExact(number(parent.get("revision_no")) + 1), feedback);
        try {
            return generateReportFromSnapshot(videoId, viewerId, String.valueOf(parent.get("mode")), feedback,
                    null, video, context, Map.of(), String.valueOf(parent.get("status")), revision);
        } catch (DuplicateKeyException duplicate) {
            List<Map<String, Object>> children = db.queryForList(
                    "SELECT id,feedback FROM pf_video_mode_report WHERE parent_report_id=? AND requester_id=? AND video_id=?",
                    reportId, viewerId, videoId);
            if (children.size() == 1 && feedback.equals(children.getFirst().get("feedback"))) {
                return detail(videoId, viewerId, String.valueOf(children.getFirst().get("id")));
            }
            throw ApiError.conflict("report already revised, open the latest revision");
        }
    }

    private List<Map<String, Object>> readReports(String videoId, @Nullable Long viewerId, @Nullable String reportId) {
        visibleVideo(videoId);
        try {
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT r.id AS report_id,r.video_id,r.owner_id,r.requester_id,r.visibility,r.run_id,r.source_version,"
                            + "r.evidence_version,r.evidence_version AS evidence_revision,r.mode,r.schema_version,"
                            + "CASE WHEN r.source_version<>v.source_version OR r.evidence_version<>v.evidence_revision "
                            + "THEN 'STALE' ELSE r.status END AS status,r.title,r.summary,r.sections_json,"
                            + "r.evidence_bindings_json,r.coverage_json,r.verification_json,r.parent_report_id,"
                            + "r.revision_no,r.feedback,r.created_at,r.updated_at FROM pf_video_mode_report r "
                            + "JOIN pf_public_video v ON v.id=r.video_id AND v.status='PUBLISHED' "
                            + "WHERE r.video_id=? AND r.status IN ('READY','PARTIAL','STALE') AND (r.requester_id=? "
                            + "OR r.visibility='PUBLIC' OR (r.requester_id IS NULL AND r.owner_id=?)) "
                            + "AND (? IS NULL OR r.id=?) ORDER BY r.created_at DESC,r.id DESC",
                    videoId, viewerId, viewerId, reportId, reportId);
            for (Map<String, Object> report : rows) {
                report.put("sections", readJson(report.remove("sections_json"), Map.of()));
                report.put("evidence_bindings", readJson(report.remove("evidence_bindings_json"), List.of()));
                report.put("coverage", readJson(report.remove("coverage_json"), Map.of()));
                report.put("verification", readJson(report.remove("verification_json"), Map.of("status", "UNRECORDED")));
                report.put("ai_label", "DETERMINISTIC_STRUCTURED");
                report.put("advisory_disclaimer", "这是基于已绑定视频证据的结构化建议，需由创作者或学习者自行核验。");
            }
            return rows;
        } catch (DataAccessException unavailable) {
            throw ApiError.serviceUnavailable("video report history unavailable");
        }
    }

    private void persist(Map<String, Object> report, String videoId, long sourceVersion, long evidenceVersion,
            Map<String, Object> video, @Nullable Long requesterId, @Nullable String runId, String status) {
        try {
            int inserted = db.update("INSERT INTO pf_video_mode_report(id,video_id,owner_id,requester_id,visibility,run_id,"
                            + "source_version,evidence_version,mode,schema_version,status,title,summary,sections_json,"
                            + "evidence_bindings_json,coverage_json,verification_json,parent_report_id,revision_no,feedback) "
                            + "SELECT ?,v.id,v.owner_id,?,'PRIVATE',?,v.source_version,v.evidence_revision,?,?,?,?,?,?,?,?,?,?,?,? "
                            + "FROM pf_public_video v WHERE v.id=? AND v.status='PUBLISHED' AND v.owner_id=? "
                            + "AND v.source_version=? AND v.evidence_revision=? FOR SHARE",
                    report.get("report_id"), requesterId, runId, report.get("mode"), SCHEMA_VERSION, status,
                    report.get("title"), report.get("summary"), writeJson(report.get("sections")),
                    writeJson(report.get("evidence_bindings")), writeJson(report.get("coverage")),
                    writeJson(report.get("verification")), report.get("parent_report_id"), report.get("revision_no"),
                    report.get("feedback"), videoId, video.get("owner_id"), sourceVersion, evidenceVersion);
            if (inserted != 1) throw ApiError.conflict("video evidence revision changed during analysis");
        } catch (DuplicateKeyException duplicate) {
            throw duplicate;
        } catch (DataAccessException unavailable) {
            throw ApiError.serviceUnavailable("video report persistence failed");
        }
    }

    private Map<String, Object> visibleVideo(String videoId) {
        if (videoId == null || videoId.isBlank() || videoId.strip().length() > 36) throw ApiError.missing();
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id,owner_id,title,source_version,evidence_revision,status FROM pf_public_video WHERE id=?", videoId.strip());
        if (rows.size() != 1 || !"PUBLISHED".equals(rows.getFirst().get("status"))) throw ApiError.missing();
        return rows.getFirst();
    }

    private record ReportSections(Map<String, Object> items, List<TemporalVideoContext.Unit> cited) {}

    private ReportSections buildSections(String mode, List<TemporalVideoContext.Unit> units) {
        Map<String, Object> sections = new LinkedHashMap<>();
        LinkedHashSet<TemporalVideoContext.Unit> cited = new LinkedHashSet<>();
        List<String> names = REQUIRED_SECTIONS.get(mode);
        for (String name : names) {
            List<TemporalVideoContext.Unit> highlights = units.stream().limit(3).toList();
            if ("chapters".equals(name)) {
                highlights = VideoEvidenceSelection.chapters(units);
            }
            cited.addAll(highlights);
            List<Map<String, Object>> items = new ArrayList<>();
            for (TemporalVideoContext.Unit unit : highlights) {
                items.add(Map.of("label", name, "content", contentFor(name, unit), "evidence", binding(unit)));
            }
            sections.put(name, items);
        }
        return new ReportSections(sections, List.copyOf(cited));
    }

    private static Object contentFor(String section, TemporalVideoContext.Unit unit) {
        String text = unit.text();
        long startMs = unit.startMs();
        String window = timeWindow(unit);
        return switch (section) {
            case "summary" -> "原文摘录 · " + text;
            case "chapters" -> window + " · " + text;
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
        EvidenceVerificationService.VerificationReport report = verifier.verifyClaims(segments, segments.stream()
                .map(unit -> new EvidenceVerificationService.ClaimAssertion("report-" + unit.segmentId(),
                        unit.segmentId(), unit.text(), unit.text(), null)).toList());
        return Map.of("status", report.supportedCount() == report.verdicts().size() ? EvidenceVerificationService.STATUS_SUPPORTED
                        : EvidenceVerificationService.STATUS_INSUFFICIENT,
                "verified_claim_count", report.supportedCount(), "total_claim_count", report.verdicts().size(),
                "verification_scope", "EXTRACTIVE_QUOTES", "claim_binding_rate", report.claimBindingRate(), "citation_match_rate", report.citationMatchRate());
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
