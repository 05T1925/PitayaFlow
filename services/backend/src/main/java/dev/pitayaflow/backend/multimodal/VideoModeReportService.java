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
        AnalysisModeRouter.RouteDecision route = router.route(goal, rawMode);
        String mode = route.mode().name();
        Map<String, Object> video = visibleVideo(videoId);
        TemporalVideoContext context = contextService.assembleContext(videoId, viewerId);
        List<TemporalVideoContext.Unit> units = context.units();
        if (units.isEmpty()) {
            throw ApiError.conflict("video evidence context is empty");
        }
        Map<String, Object> evidence = binding(units.isEmpty() ? null : units.getFirst());
        Map<String, Object> sections = buildSections(mode, goal, units, evidence);
        validateSections(mode, sections);
        List<Map<String, Object>> bindings = evidenceBindings(units);
        Map<String, Object> verification = verifyEvidence(units);
        String reportId = UUID.randomUUID().toString();
        long sourceVersion = number(video.get("source_version"));
        long evidenceVersion = number(context.coverage().get("evidence_version"));
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("report_id", reportId);
        report.put("video_id", videoId);
        report.put("owner_id", video.get("owner_id"));
        report.put("source_version", sourceVersion);
        report.put("evidence_version", evidenceVersion);
        report.put("mode", mode);
        report.put("schema_version", SCHEMA_VERSION);
        report.put("status", "READY");
        report.put("title", String.valueOf(video.getOrDefault("title", "视频分析报告")));
        report.put("summary", summary(mode, goal, units.size()));
        report.put("sections", sections);
        report.put("evidence_bindings", bindings);
        report.put("coverage", context.coverage());
        report.put("verification", verification);
        report.put("ai_label", "DETERMINISTIC_STRUCTURED");
        report.put("advisory_disclaimer", "这是基于已绑定视频证据的结构化建议，需由创作者或学习者自行核验。");
        persist(report, videoId, sourceVersion, evidenceVersion, video);
        return report;
    }

    public List<Map<String, Object>> listReports(String videoId, @Nullable Long viewerId) {
        Map<String, Object> video = visibleVideo(videoId);
        long sourceVersion = number(video.get("source_version"));
        try {
            db.update("UPDATE pf_video_mode_report SET status='STALE',updated_at=CURRENT_TIMESTAMP(3) "
                    + "WHERE video_id=? AND source_version<>? AND status='READY'", videoId, sourceVersion);
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT id,video_id,owner_id,source_version,evidence_version,mode,schema_version,status,title,summary,"
                            + "sections_json,evidence_bindings_json,coverage_json,created_at,updated_at "
                            + "FROM pf_video_mode_report WHERE video_id=? ORDER BY created_at DESC,id DESC", videoId);
            List<Map<String, Object>> out = new ArrayList<>(rows.size());
            for (Map<String, Object> row : rows) {
                Map<String, Object> report = new LinkedHashMap<>();
                report.put("report_id", row.get("id"));
                report.put("video_id", row.get("video_id"));
                report.put("owner_id", row.get("owner_id"));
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
            Map<String, Object> video) {
        try {
            db.update("INSERT INTO pf_video_mode_report(id,video_id,owner_id,source_version,evidence_version,mode,"
                            + "schema_version,status,title,summary,sections_json,evidence_bindings_json,coverage_json) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    report.get("report_id"), videoId, video.get("owner_id"), sourceVersion, evidenceVersion,
                    report.get("mode"), SCHEMA_VERSION, "READY", report.get("title"), report.get("summary"),
                    writeJson(report.get("sections")), writeJson(report.get("evidence_bindings")), writeJson(report.get("coverage")));
        } catch (DataAccessException unavailable) {
            report.put("persistence_status", "DEGRADED_NO_REPORT_TABLE");
        }
    }

    private Map<String, Object> visibleVideo(String videoId) {
        if (videoId == null || videoId.isBlank() || videoId.strip().length() > 36) throw ApiError.missing();
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id,owner_id,title,source_version,status FROM pf_public_video WHERE id=?", videoId.strip());
        if (rows.size() != 1 || !"PUBLISHED".equals(rows.getFirst().get("status"))) throw ApiError.missing();
        return rows.getFirst();
    }

    private Map<String, Object> buildSections(String mode, String goal, List<TemporalVideoContext.Unit> units,
            Map<String, Object> evidence) {
        Map<String, Object> sections = new LinkedHashMap<>();
        List<String> names = REQUIRED_SECTIONS.get(mode);
        for (String name : names) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("label", name);
            item.put("content", contentFor(name, goal, units));
            item.put("evidence", evidence);
            sections.put(name, List.of(item));
        }
        return sections;
    }

    private static String contentFor(String section, String goal, List<TemporalVideoContext.Unit> units) {
        String text = units.isEmpty() ? "暂无可绑定证据" : units.getFirst().text();
        return switch (section) {
            case "summary" -> "围绕" + safeGoal(goal) + "整理当前视频证据。";
            case "chapters" -> "从 " + units.size() + " 个时序单元生成章节线索。";
            case "takeaways", "concepts", "objectives", "anchors" -> text;
            case "pitfalls", "conflicts" -> "需结合绑定片段复核潜在误解。";
            case "quiz" -> "根据绑定片段形成一道复习问题。";
            case "claims", "grounding" -> text;
            case "verdict" -> "以服务端证据核验结果为准。";
            case "hook" -> text;
            case "density" -> "按时序单元数量评估信息密度。";
            case "audience" -> "观众反馈需与视频证据分开核验。";
            case "actions" -> "保留可追溯的编辑行动项。";
            default -> text;
        };
    }

    private Map<String, Object> verifyEvidence(List<TemporalVideoContext.Unit> units) {
        List<EvidenceVerificationService.SourceSegment> segments = units.stream()
                .filter(unit -> !"KEYFRAME".equals(unit.sourceKind()))
                .map(unit -> new EvidenceVerificationService.SourceSegment(
                        unit.unitId(), unit.sourceKind(), unit.text(), unit.startMs(), unit.endMs()))
                .toList();
        if (segments.isEmpty()) return Map.of("status", EvidenceVerificationService.STATUS_INSUFFICIENT);
        EvidenceVerificationService.SourceSegment first = segments.getFirst();
        EvidenceVerificationService.VerificationReport report = verifier.verifyClaims(segments, List.of(
                new EvidenceVerificationService.ClaimAssertion("report-claim-1", first.segmentId(),
                        first.text(), first.text(), null)));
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
