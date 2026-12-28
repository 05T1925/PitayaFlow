package dev.pitayaflow.backend.evidence;

import dev.pitayaflow.backend.ApiError;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Multi-mode analysis router ({@code GENERAL}, {@code STUDY}, {@code AUDIT}, {@code CREATOR})
 * and incremental missing-branch repair planner that prevents incomplete context from entering
 * the vector index.
 */
@Service
public final class AnalysisModeRouter {
    public enum AnalysisMode {
        GENERAL,
        STUDY,
        AUDIT,
        CREATOR
    }

    public record OutlineSection(String id, String title, String focus) {}

    public record RouteDecision(
            AnalysisMode mode,
            String matchedBy,
            List<String> matchedKeywords,
            double confidence,
            List<OutlineSection> outline,
            List<String> allowedFactSources,
            List<String> advisorySources) {}

    public record BranchCoverage(
            boolean asrComplete,
            boolean ocrComplete,
            boolean vectorComplete,
            long evidenceVersion) {}

    public record RepairPlan(
            long evidenceVersion,
            boolean repairRequired,
            boolean vectorIndexAllowed,
            @Nullable String blockedReason,
            List<String> reusedBranches,
            List<String> immediateBranches,
            List<String> deferredBranches) {}

    private static final Map<AnalysisMode, List<String>> MODE_KEYWORDS = Map.of(
            AnalysisMode.AUDIT, List.of(
                    "核查", "核验", "事实核查", "证据校验", "勘误", "纠错", "打假", "真伪",
                    "有没有说错", "论断", "矛盾", "fact check", "fact-check", "audit", "verify", "contradiction"),
            AnalysisMode.CREATOR, List.of(
                    "完播率", "弹幕情绪", "节奏", "脚本", "剪辑", "钩子", "留存", "创作者",
                    "运营", "标题优化", "选题", "观众反馈", "creator", "retention", "pacing", "hook", "script"),
            AnalysisMode.STUDY, List.of(
                    "复习", "考点", "笔记", "知识点", "闪卡", "习题", "学习大纲", "背诵",
                    "刷题", "面试准备", "公式", "自测", "study", "exam", "flashcard", "quiz", "notes"));

    private static final List<String> FACT_SOURCES = List.of(
            "ASR", "MANUAL_NARRATION", "OCR", "VISUAL_KEYFRAME", "ASR+OCR", "MATERIAL");

    public RouteDecision route(@Nullable String prompt) {
        return route(prompt, null);
    }

    public RouteDecision route(@Nullable String prompt, @Nullable String explicitMode) {
        if (explicitMode != null && !explicitMode.isBlank() && !"AUTO".equalsIgnoreCase(explicitMode.trim())) {
            AnalysisMode parsed = parseMode(explicitMode);
            return buildDecision(parsed, "EXPLICIT", List.of(parsed.name()), 1.0);
        }

        String normalized = prompt == null ? "" : prompt.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return buildDecision(AnalysisMode.GENERAL, "DEFAULT", List.of(), 0.5);
        }

        Map<AnalysisMode, List<String>> hits = new EnumMap<>(AnalysisMode.class);
        for (AnalysisMode candidate : List.of(AnalysisMode.AUDIT, AnalysisMode.CREATOR, AnalysisMode.STUDY)) {
            List<String> matched = new ArrayList<>();
            for (String keyword : MODE_KEYWORDS.get(candidate)) {
                if (normalized.contains(keyword)) {
                    matched.add(keyword);
                }
            }
            if (!matched.isEmpty()) {
                hits.put(candidate, matched);
            }
        }

        if (hits.isEmpty()) {
            return buildDecision(AnalysisMode.GENERAL, "DEFAULT", List.of(), 0.5);
        }

        // Priority tie-break when scores match: AUDIT > STUDY > CREATOR.
        AnalysisMode best = AnalysisMode.GENERAL;
        List<String> bestHits = List.of();
        for (AnalysisMode candidate : List.of(AnalysisMode.AUDIT, AnalysisMode.STUDY, AnalysisMode.CREATOR)) {
            List<String> candidateHits = hits.getOrDefault(candidate, List.of());
            if (candidateHits.size() > bestHits.size()) {
                best = candidate;
                bestHits = candidateHits;
            }
        }

        double confidence = Math.min(0.95, 0.70 + 0.08 * bestHits.size());
        return buildDecision(best, "KEYWORD_INTENT", List.copyOf(bestHits), confidence);
    }

    /**
     * Compute an incremental branch repair plan:
     * <ul>
     *   <li>Reuses already-healthy extraction branches ({@code ASR}, {@code OCR}).</li>
     *   <li>Schedules only missing extraction branches immediately.</li>
     *   <li>Refuses vector indexing ({@code vectorIndexAllowed=false}) whenever either {@code ASR}
     *       or {@code OCR} is incomplete, deferring {@code VECTOR} until full evidence exists.</li>
     * </ul>
     */
    public RepairPlan computeRepairPlan(BranchCoverage current) {
        if (current == null || current.evidenceVersion() < 1) {
            throw ApiError.bad("evidenceVersion must be >= 1");
        }

        boolean contextComplete = current.asrComplete() && current.ocrComplete();
        List<String> reused = new ArrayList<>();
        List<String> immediate = new ArrayList<>();
        List<String> deferred = new ArrayList<>();

        if (current.asrComplete()) {
            reused.add("ASR");
        } else {
            immediate.add("ASR");
        }

        if (current.ocrComplete()) {
            reused.add("OCR");
        } else {
            immediate.add("OCR");
        }

        if (!contextComplete) {
            deferred.add("VECTOR");
            return new RepairPlan(
                    current.evidenceVersion(),
                    true,
                    false,
                    "INCOMPLETE_EVIDENCE_CONTEXT",
                    List.copyOf(reused),
                    List.copyOf(immediate),
                    List.copyOf(deferred));
        }

        if (current.vectorComplete()) {
            reused.add("VECTOR");
            return new RepairPlan(
                    current.evidenceVersion(),
                    false,
                    true,
                    null,
                    List.copyOf(reused),
                    List.of(),
                    List.of());
        }

        immediate.add("VECTOR");
        return new RepairPlan(
                current.evidenceVersion(),
                true,
                true,
                null,
                List.copyOf(reused),
                List.copyOf(immediate),
                List.of());
    }

    private static AnalysisMode parseMode(String raw) {
        try {
            return AnalysisMode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw ApiError.bad("mode must be one of GENERAL, STUDY, AUDIT, CREATOR");
        }
    }

    private static RouteDecision buildDecision(
            AnalysisMode mode, String matchedBy, List<String> matchedKeywords, double confidence) {
        List<String> advisory = mode == AnalysisMode.CREATOR ? List.of("DANMU", "COMMENT") : List.of();
        return new RouteDecision(
                mode,
                matchedBy,
                matchedKeywords,
                confidence,
                outlineFor(mode),
                FACT_SOURCES,
                advisory);
    }

    private static List<OutlineSection> outlineFor(AnalysisMode mode) {
        return switch (mode) {
            case GENERAL -> List.of(
                    new OutlineSection("summary", "核心摘要", "概括主旨与关键结论"),
                    new OutlineSection("chapters", "时间线章节", "按时间锚点分段梳理脉络"),
                    new OutlineSection("takeaways", "关键要点", "提炼可复用事实与结论"),
                    new OutlineSection("evidence", "引用证据索引", "绑定 ASR/OCR/材料原始片段"));
            case STUDY -> List.of(
                    new OutlineSection("objectives", "学习目标与前置概念", "明确掌握边界与依赖概念"),
                    new OutlineSection("concepts", "核心知识点拆解", "按概念、原理与例子结构化展开"),
                    new OutlineSection("pitfalls", "易错点", "提炼高频误区"),
                    new OutlineSection("quiz", "真实时间轴自测", "基于原片时间窗生成题目与参考要点"),
                    new OutlineSection("anchors", "原片证据锚点", "为每条知识点绑定时间戳原文"));
            case AUDIT -> List.of(
                    new OutlineSection("claims", "待核验论断清单", "逐条拆解可证伪的事实主张"),
                    new OutlineSection("grounding", "原文与画面证据对照", "完整句边界比对 ASR/OCR/材料"),
                    new OutlineSection("conflicts", "冲突与疑点标注", "标记否定截断、数值篡改、反义与假设漂移"),
                    new OutlineSection("verdict", "可信度结论", "给出支持率、矛盾项与无法评价项"));
            case CREATOR -> List.of(
                    new OutlineSection("hook", "开场钩子与节奏分析", "评估前 30 秒吸引力与信息推进节奏"),
                    new OutlineSection("density", "信息密度与转折点", "定位高信息段与冗长片段"),
                    new OutlineSection("audience", "弹幕与评论情绪参考", "仅作受众反馈参考，绝不作为知识事实源"),
                    new OutlineSection("actions", "剪辑与表达优化建议", "提供可落地的结构与口播改进动作"));
        };
    }
}
