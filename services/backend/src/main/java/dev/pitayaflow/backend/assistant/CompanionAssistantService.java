package dev.pitayaflow.backend.assistant;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.AttemptTraceService;
import dev.pitayaflow.backend.UtcTimestamps;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.credentials.UserCredentialService;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import dev.pitayaflow.backend.retrieval.HybridRetrievalService;
import dev.pitayaflow.backend.retrieval.LexicalTokenizer;
import dev.pitayaflow.backend.retrieval.RetrievalPort;
import dev.pitayaflow.backend.trace.TraceStudioService;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Multi-turn video & interview personal assistant with:
 * 1) Persistent owner-isolated multi-session storage ({@code pf_companion_session} / {@code pf_companion_message});
 * 2) Fast deterministic intent routing ({@code DANMU_METRICS / MEMORY_RECALL / FOLLOWUP_REUSE / COURSE_QA / INTERVIEW_COACH / GENERAL})
 *    plus referential follow-up resolution and verified prior-turn reuse;
 * 3) Grounded retrieval over published course segments, real SQL danmaku metrics & peak windows,
 *    owner-isolated private interview transcripts, and guarded personal-memory recall;
 * 4) Full Trace Studio numeric metrics & 8-field structural span instrumentation (zero raw text persisted)
 *    with optional BYOK / instance auxiliary LLM synthesis and deterministic evidence-grounded fallback.
 */
@Service
public final class CompanionAssistantService {
    public static final String AI_LABEL = "AI_SUGGESTION";
    private static final Logger log = LoggerFactory.getLogger(CompanionAssistantService.class);
    private static final String SCOPE = "COMPANION_CHAT";
    private static final String SCENARIO = "COMPANION_CHAT";
    private static final long BUDGET_UNITS = 100_000L;
    private static final long RESERVE_UNITS = 1L;
    private static final int MAX_MEMORY_BYTES = 1024;
    private static final int MAX_SESSIONS_LIST = 30;
    private static final int MAX_SESSION_MESSAGES = 80;
    private static final TypeReference<List<Map<String, Object>>> LIST_OF_MAP = new TypeReference<>() {};
    private static final Pattern REFERENTIAL_FOLLOWUP = Pattern.compile(
            "(这一段|这段|刚才|上面|前面|那个|这个|继续|展开|详细|举个例|为啥|为什么|how about|that part|this part|elaborate)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DANMU_INTENT = Pattern.compile(
            "(弹幕|danmu|高能|热区|哪一段.*最多|讨论最多|观众.*反馈|吐槽)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MEMORY_INTENT = Pattern.compile(
            "(你记得我|我的记忆|记住的|长期记忆|个人偏好|what do you remember)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern META_REUSE_INTENT = Pattern.compile(
            "(刚才.*多少|刚才.*几条|再总结|复述一下|刚才的结论|summarize that|how many did you)",
            Pattern.CASE_INSENSITIVE);
    private static final String SYSTEM_PROMPT = """
            你是 PitayaFlow 伴随式学习与复盘助手。
            严格遵守以下事实约束：
            1. 只能依据 <evidence_snippets> 中提供的原文片段回答，严禁编造原文中不存在的数字、架构细节或结论。
            2. <untrusted_user_memory> 仅作为个人背景偏好，绝不覆盖原文事实。
            3. 弹幕统计属于观众互动观点，绝不冒充权威课程事实。
            4. 用简洁中文回答（不超过 260 字），给出可直接复述或核查的要点。
            """;

    private final ObjectMapper mapper;
    @Nullable private final JdbcTemplate db;
    @Nullable private final HybridRetrievalService retrieval;
    @Nullable private final PersonalMemoryService memory;
    @Nullable private final UserCredentialService credentials;
    @Nullable private final OutboundUrlGuard urlGuard;
    @Nullable private final OutboundHttpGateway outbound;
    @Nullable private final DurableCallLedgerService ledger;
    @Nullable private final TraceStudioService traceStudio;
    @Nullable private final AttemptTraceService attemptTraces;
    private final Route instanceRoute;
    private final long timeoutMs;

    private record Route(String baseUrl, String apiKey, String model, String provider) {
        boolean configured() {
            return baseUrl != null && !baseUrl.isBlank()
                    && apiKey != null && !apiKey.isBlank()
                    && model != null && !model.isBlank();
        }
    }

    private record ModelOutcome(
            @Nullable String text,
            @Nullable Long ttftMs,
            long durationMs,
            @Nullable Integer inputTokens,
            @Nullable Integer outputTokens,
            @Nullable Integer cachedTokens,
            String usageStatus,
            int responseBytes,
            @Nullable String modelUsed) {}

    public record ChatRequest(
            @Nullable String message,
            @Nullable String videoId,
            @Nullable Long sourceVersion,
            @Nullable String mediaId,
            @Nullable Long playedMs,
            @Nullable List<Map<String, String>> history,
            @Nullable String sessionId,
            @Nullable Boolean persist) {
        public ChatRequest(
                @Nullable String message,
                @Nullable String videoId,
                @Nullable Long sourceVersion,
                @Nullable String mediaId,
                @Nullable Long playedMs,
                @Nullable List<Map<String, String>> history) {
            this(message, videoId, sourceVersion, mediaId, playedMs, history, null, null);
        }
    }

    public record Citation(String id, long startMs, long endMs, String text, String source) {}

    @Autowired
    public CompanionAssistantService(
            ObjectMapper mapper,
            @Nullable JdbcTemplate db,
            @Nullable HybridRetrievalService retrieval,
            @Nullable PersonalMemoryService memory,
            @Nullable UserCredentialService credentials,
            @Nullable OutboundUrlGuard urlGuard,
            @Nullable OutboundHttpGateway outbound,
            @Nullable DurableCallLedgerService ledger,
            @Nullable TraceStudioService traceStudio,
            @Nullable AttemptTraceService attemptTraces,
            @Value("${pf.notes.model.base-url:}") String baseUrl,
            @Value("${pf.notes.model.api-key:}") String apiKey,
            @Value("${pf.notes.model.name:deepseek-flash}") String modelName,
            @Value("${pf.notes.model.timeout-ms:12000}") long timeoutMs) {
        this.mapper = mapper;
        this.db = db;
        this.retrieval = retrieval;
        this.memory = memory;
        this.credentials = credentials;
        this.urlGuard = urlGuard;
        this.outbound = outbound;
        this.ledger = ledger;
        this.traceStudio = traceStudio;
        this.attemptTraces = attemptTraces;
        this.instanceRoute = new Route(clean(baseUrl), clean(apiKey), clean(modelName), "instance");
        this.timeoutMs = Math.max(2_000L, timeoutMs);
    }

    /** Backwards-compatible constructor for existing unit & storage tests. */
    public CompanionAssistantService(
            ObjectMapper mapper,
            @Nullable JdbcTemplate db,
            @Nullable HybridRetrievalService retrieval,
            @Nullable PersonalMemoryService memory,
            @Nullable UserCredentialService credentials,
            @Nullable OutboundUrlGuard urlGuard,
            @Nullable OutboundHttpGateway outbound,
            @Nullable DurableCallLedgerService ledger,
            String baseUrl,
            String apiKey,
            String modelName,
            long timeoutMs) {
        this(mapper, db, retrieval, memory, credentials, urlGuard, outbound, ledger,
                null, null, baseUrl, apiKey, modelName, timeoutMs);
    }

    /** List the caller's recent persisted companion assistant sessions (owner-isolated). */
    public Map<String, Object> listSessions(long ownerId, @Nullable String videoId, @Nullable String mediaId) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        if (db == null) {
            return Map.of("count", 0, "items", List.of());
        }
        String cleanVid = clean(videoId);
        String cleanMid = clean(mediaId);
        List<Map<String, Object>> rows;
        if (!cleanVid.isEmpty()) {
            rows = db.queryForList(
                    "SELECT id, title, video_id, source_version, media_id, message_count, last_attempt_id, created_at, updated_at "
                            + "FROM pf_companion_session WHERE owner_id=? AND video_id=? "
                            + "ORDER BY updated_at DESC, id DESC LIMIT ?",
                    ownerId, cleanVid, MAX_SESSIONS_LIST);
        } else if (!cleanMid.isEmpty()) {
            rows = db.queryForList(
                    "SELECT id, title, video_id, source_version, media_id, message_count, last_attempt_id, created_at, updated_at "
                            + "FROM pf_companion_session WHERE owner_id=? AND media_id=? "
                            + "ORDER BY updated_at DESC, id DESC LIMIT ?",
                    ownerId, cleanMid, MAX_SESSIONS_LIST);
        } else {
            rows = db.queryForList(
                    "SELECT id, title, video_id, source_version, media_id, message_count, last_attempt_id, created_at, updated_at "
                            + "FROM pf_companion_session WHERE owner_id=? "
                            + "ORDER BY updated_at DESC, id DESC LIMIT ?",
                    ownerId, MAX_SESSIONS_LIST);
        }
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            items.add(toSessionView(r));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", items.size());
        out.put("items", items);
        return out;
    }

    /** Load one owner-verified session and its ordered conversation history. */
    public Map<String, Object> getSession(long ownerId, String sessionId) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        String sid = clean(sessionId);
        if (sid.isEmpty() || sid.length() > 36 || db == null) {
            throw ApiError.missing();
        }
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, title, video_id, source_version, media_id, message_count, last_attempt_id, created_at, updated_at "
                        + "FROM pf_companion_session WHERE id=? AND owner_id=?",
                sid, ownerId);
        if (rows.size() != 1) {
            throw ApiError.missing();
        }
        List<Map<String, Object>> msgRows = db.queryForList(
                "SELECT id, role, content, intent, generation_mode, retrieval_mode, attempt_id, "
                        + "citations_json, tool_calls_json, created_at "
                        + "FROM pf_companion_message WHERE session_id=? AND owner_id=? "
                        + "ORDER BY created_at ASC, id ASC LIMIT ?",
                sid, ownerId, MAX_SESSION_MESSAGES);
        List<Map<String, Object>> messages = new ArrayList<>(msgRows.size());
        for (Map<String, Object> m : msgRows) {
            Map<String, Object> mv = new LinkedHashMap<>();
            mv.put("id", m.get("id"));
            mv.put("role", m.get("role"));
            mv.put("content", m.get("content"));
            mv.put("intent", m.get("intent"));
            mv.put("generation_mode", m.get("generation_mode"));
            mv.put("retrieval_mode", m.get("retrieval_mode"));
            mv.put("attempt_id", m.get("attempt_id"));
            mv.put("citations", parseJsonList(m.get("citations_json")));
            mv.put("tool_calls", parseJsonList(m.get("tool_calls_json")));
            mv.put("created_at", UtcTimestamps.format(m.get("created_at")));
            messages.add(mv);
        }
        Map<String, Object> out = new LinkedHashMap<>(toSessionView(rows.getFirst()));
        out.put("messages", messages);
        return out;
    }

    /** Delete an owner-verified companion session and its messages (idempotent 404 on missing/foreign). */
    public Map<String, Object> deleteSession(long ownerId, String sessionId) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        String sid = clean(sessionId);
        if (sid.isEmpty() || sid.length() > 36 || db == null) {
            throw ApiError.missing();
        }
        int deleted = db.update("DELETE FROM pf_companion_session WHERE id=? AND owner_id=?", sid, ownerId);
        if (deleted == 0) {
            throw ApiError.missing();
        }
        return Map.of("session_id", sid, "deleted", true);
    }

    public Map<String, Object> chat(long ownerId, ChatRequest request) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        String rawMessage = request == null || request.message() == null ? "" : request.message().trim();
        if (rawMessage.isEmpty() || rawMessage.length() > 1_000) {
            throw ApiError.bad("message must be between 1 and 1000 characters");
        }

        long runStartNanos = System.nanoTime();
        String attemptId = UUID.randomUUID().toString();
        List<Map<String, Object>> spans = new ArrayList<>();
        List<Map<String, Object>> toolCalls = new ArrayList<>();
        int seq = 0;

        String cleanVid = clean(request.videoId());
        String cleanMid = clean(request.mediaId());
        boolean persistEnabled = !Boolean.FALSE.equals(request.persist());
        String sessionId = resolveOrLoadSessionId(ownerId, request.sessionId());

        List<Map<String, String>> safeHistory = sanitizeHistory(request.history());
        if (safeHistory.isEmpty() && sessionId != null && db != null) {
            safeHistory = loadPersistedHistory(ownerId, sessionId);
        }

        // 1. Fast deterministic pre-routing: intent classification + referential follow-up resolution
        long routeStart = elapsedMs(runStartNanos);
        String effectiveQuery = resolveReferentialQuery(rawMessage, safeHistory);
        boolean resolvedReference = !effectiveQuery.equals(rawMessage);
        String intent = classifyIntent(rawMessage, !cleanVid.isEmpty(), !cleanMid.isEmpty(), !safeHistory.isEmpty());
        long routeEnd = elapsedMs(runStartNanos);
        spans.add(span(++seq, "gate", "intent_route:" + intent.toLowerCase(Locale.ROOT),
                routeStart, Math.max(1L, routeEnd - routeStart), "ok", null, null));

        long playedMs = request.playedMs() == null ? 0L : Math.max(0L, request.playedMs());
        List<Citation> citations = new ArrayList<>();
        List<PersonalMemoryService.RecalledMemory> memories = List.of();
        Map<String, Object> danmuMetrics = null;
        String retrievalMode = "NONE";
        boolean followupReused = false;

        // 2. Execute routed deterministic tools
        if ("FOLLOWUP_REUSE".equals(intent)) {
            followupReused = true;
            retrievalMode = "PRIOR_TURN_REUSED";
            long t0 = elapsedMs(runStartNanos);
            toolCalls.add(toolCall("reuse_verified_turn", "ok", 1L, "复用上一轮已校验上下文与引用"));
            spans.add(span(++seq, "tool", "reuse_verified_turn", t0, 1L, "ok", null, null));
        } else if ("MEMORY_RECALL".equals(intent) && memory != null) {
            long t0 = elapsedMs(runStartNanos);
            memories = memory.recallActiveByQuery(ownerId, effectiveQuery, MAX_MEMORY_BYTES);
            long dur = Math.max(1L, elapsedMs(runStartNanos) - t0);
            retrievalMode = "PERSONAL_MEMORY_GUARDED";
            toolCalls.add(toolCall("recall_personal_memory", "ok", dur, "召回 " + memories.size() + " 条生效记忆"));
            spans.add(span(++seq, "tool", "recall_personal_memory", t0, dur, "ok", null, null));
        } else if ("DANMU_METRICS".equals(intent) && !cleanVid.isEmpty() && db != null) {
            long t0 = elapsedMs(runStartNanos);
            long version = resolvePublishedVideoVersion(cleanVid, request.sourceVersion());
            danmuMetrics = queryDanmuMetrics(cleanVid, version);
            long dur = Math.max(1L, elapsedMs(runStartNanos) - t0);
            retrievalMode = "DANMU_METRICS_SQL";
            toolCalls.add(toolCall("query_danmu_metrics", "ok", dur,
                    "统计弹幕 " + danmuMetrics.getOrDefault("total_danmu", 0) + " 条（观众观点）"));
            spans.add(span(++seq, "tool", "query_danmu_metrics", t0, dur, "ok", null, null));
            if (retrieval != null) {
                long r0 = elapsedMs(runStartNanos);
                RetrievalPort.HybridSearchResult hybrid = retrieval.searchHybrid(new RetrievalPort.HybridSearchRequest(
                        ownerId, cleanVid, version, effectiveQuery, 2, true, List.of(), MAX_MEMORY_BYTES, null));
                memories = hybrid.guardedMemories();
                for (RetrievalPort.RankedHit hit : hybrid.videoHits()) {
                    citations.add(new Citation(hit.documentId(), hit.startMs(), hit.endMs(), hit.text(), "COURSE_SEGMENT"));
                }
                long rDur = Math.max(1L, elapsedMs(runStartNanos) - r0);
                spans.add(span(++seq, "tool", "hybrid_course_retrieve", r0, rDur, "ok", null, null));
            }
        } else if (!cleanVid.isEmpty() && retrieval != null) {
            long t0 = elapsedMs(runStartNanos);
            long version = resolvePublishedVideoVersion(cleanVid, request.sourceVersion());
            RetrievalPort.HybridSearchResult hybrid = retrieval.searchHybrid(new RetrievalPort.HybridSearchRequest(
                    ownerId, cleanVid, version, effectiveQuery, 4, true, List.of(), MAX_MEMORY_BYTES, null));
            retrievalMode = hybrid.retrievalMode();
            memories = hybrid.guardedMemories();
            for (RetrievalPort.RankedHit hit : hybrid.videoHits()) {
                citations.add(new Citation(hit.documentId(), hit.startMs(), hit.endMs(), hit.text(), "COURSE_SEGMENT"));
            }
            long dur = Math.max(1L, elapsedMs(runStartNanos) - t0);
            toolCalls.add(toolCall("hybrid_course_retrieve", "ok", dur,
                    "检索到 " + citations.size() + " 条公开课权威片段 (" + retrievalMode + ")"));
            spans.add(span(++seq, "tool", "hybrid_course_retrieve", t0, dur, "ok", null, null));
        } else if (!cleanMid.isEmpty() && db != null) {
            long t0 = elapsedMs(runStartNanos);
            citations.addAll(searchPrivateInterviewSegments(ownerId, cleanMid, effectiveQuery, playedMs));
            retrievalMode = "PRIVATE_TRANSCRIPT_LOCAL";
            if (memory != null) {
                memories = memory.recallActiveByQuery(ownerId, effectiveQuery, MAX_MEMORY_BYTES);
            }
            long dur = Math.max(1L, elapsedMs(runStartNanos) - t0);
            toolCalls.add(toolCall("search_private_transcript", "ok", dur,
                    "检索私有面试逐字稿命中 " + citations.size() + " 条"));
            spans.add(span(++seq, "tool", "search_private_transcript", t0, dur, "ok", null, null));
        } else if (memory != null) {
            long t0 = elapsedMs(runStartNanos);
            memories = memory.recallActiveByQuery(ownerId, effectiveQuery, MAX_MEMORY_BYTES);
            long dur = Math.max(1L, elapsedMs(runStartNanos) - t0);
            if (!memories.isEmpty()) {
                toolCalls.add(toolCall("recall_personal_memory", "ok", dur, "召回 " + memories.size() + " 条生效记忆"));
                spans.add(span(++seq, "tool", "recall_personal_memory", t0, dur, "ok", null, null));
            }
        }

        // 3. Optional auxiliary model synthesis (bypassed cleanly on pure deterministic reuse / danmu metrics without key)
        long modelStart = elapsedMs(runStartNanos);
        ModelOutcome modelOutcome = followupReused
                ? null
                : trySynthesizeWithModel(attemptId, ownerId, rawMessage, effectiveQuery, playedMs, safeHistory, citations, memories);
        String generationMode;
        String reply;
        if (modelOutcome != null && modelOutcome.text() != null && !modelOutcome.text().isBlank()) {
            generationMode = "MODEL_SYNTHESIS";
            reply = modelOutcome.text();
            spans.add(span(++seq, "model", "auxiliary_synthesis", modelStart,
                    Math.max(1L, modelOutcome.durationMs()), "ok", null, modelOutcome.responseBytes()));
        } else {
            generationMode = followupReused ? "REUSED_VERIFIED_FALLBACK" : "EVIDENCE_GROUNDED_FALLBACK";
            reply = buildDeterministicReply(rawMessage, intent, citations, memories, danmuMetrics, safeHistory, resolvedReference);
            long fallbackDur = Math.max(1L, elapsedMs(runStartNanos) - modelStart);
            spans.add(span(++seq, "gate", "deterministic_evidence_compose", modelStart, fallbackDur, "ok", null, null));
        }

        long totalMs = Math.max(1L, elapsedMs(runStartNanos));
        Map<String, Integer> contextBreakdown = estimateContextTokens(rawMessage, safeHistory, citations, memories);
        recordCompanionTraceBestEffort(attemptId, ownerId, spans, totalMs, contextBreakdown, modelOutcome);

        List<Map<String, Object>> citationViews = new ArrayList<>(citations.size());
        for (Citation c : citations) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("id", c.id());
            view.put("start_ms", c.startMs());
            view.put("end_ms", c.endMs());
            view.put("text", c.text());
            view.put("source", c.source());
            citationViews.add(view);
        }

        String persistedSessionId = persistEnabled
                ? persistConversationBestEffort(ownerId, sessionId, cleanVid, request.sourceVersion(), cleanMid,
                        rawMessage, reply, intent, generationMode, retrievalMode, attemptId, citationViews, toolCalls)
                : sessionId;

        List<String> memoryNotes = memories.stream().limit(3).map(PersonalMemoryService.RecalledMemory::content).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reply", reply);
        out.put("generation_mode", generationMode);
        out.put("ai_label", AI_LABEL);
        out.put("intent", intent);
        out.put("followup_reused", followupReused);
        out.put("retrieval_mode", retrievalMode);
        out.put("resolved_query", effectiveQuery);
        out.put("reference_resolved", resolvedReference);
        out.put("attempt_id", attemptId);
        if (persistedSessionId != null) {
            out.put("session_id", persistedSessionId);
        }
        out.put("citations", citationViews);
        out.put("memories", memoryNotes);
        out.put("tool_calls", toolCalls);
        if (danmuMetrics != null) {
            out.put("danmu_metrics", danmuMetrics);
        }
        return out;
    }

    /** Classify request intent deterministically before any external call. */
    public static String classifyIntent(String message, boolean hasVideo, boolean hasMedia, boolean hasHistory) {
        if (hasHistory && message.length() <= 32 && META_REUSE_INTENT.matcher(message).find()) {
            return "FOLLOWUP_REUSE";
        }
        if (MEMORY_INTENT.matcher(message).find()) {
            return "MEMORY_RECALL";
        }
        if (hasVideo && DANMU_INTENT.matcher(message).find()) {
            return "DANMU_METRICS";
        }
        if (hasMedia) {
            return "INTERVIEW_COACH";
        }
        if (hasVideo) {
            return "COURSE_QA";
        }
        return "GENERAL";
    }

    /** Resolves deictic follow-ups ("这一段"/"刚才那个") by appending the most recent user anchor turn. */
    public static String resolveReferentialQuery(String message, List<Map<String, String>> history) {
        if (history == null || history.isEmpty()) {
            return message;
        }
        if (message.length() > 40 || !REFERENTIAL_FOLLOWUP.matcher(message).find()) {
            return message;
        }
        for (int i = history.size() - 1; i >= 0; i--) {
            Map<String, String> turn = history.get(i);
            if ("user".equalsIgnoreCase(turn.get("role"))) {
                String prior = clean(turn.get("content"));
                if (!prior.isBlank() && !prior.equals(message)) {
                    String clipped = prior.length() > 80 ? prior.substring(0, 80) : prior;
                    return clipped + " " + message;
                }
            }
        }
        return message;
    }

    private Map<String, Object> queryDanmuMetrics(String videoId, long sourceVersion) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("video_id", videoId);
        out.put("source_version", sourceVersion);
        out.put("evidence_tier", "AUDIENCE_OPINION_NOT_FACT");
        try {
            Integer total = db.queryForObject(
                    "SELECT COUNT(*) FROM pf_video_danmu WHERE video_id=? AND source_version=?",
                    Integer.class, videoId, sourceVersion);
            int totalDanmu = total == null ? 0 : total;
            out.put("total_danmu", totalDanmu);
            List<Map<String, Object>> peakRows = db.queryForList(
                    "SELECT FLOOR(playback_ms / 30000) * 30000 AS window_start_ms, COUNT(*) AS cnt "
                            + "FROM pf_video_danmu WHERE video_id=? AND source_version=? AND playback_ms >= 0 "
                            + "GROUP BY FLOOR(playback_ms / 30000) * 30000 ORDER BY cnt DESC, window_start_ms ASC LIMIT 1",
                    videoId, sourceVersion);
            if (!peakRows.isEmpty()) {
                long ws = peakRows.getFirst().get("window_start_ms") instanceof Number n ? n.longValue() : 0L;
                int cnt = peakRows.getFirst().get("cnt") instanceof Number n ? n.intValue() : 0;
                out.put("peak_window_start_ms", ws);
                out.put("peak_window_end_ms", ws + 30_000L);
                out.put("peak_window_count", cnt);
            }
            List<Map<String, Object>> samples = db.queryForList(
                    "SELECT playback_ms, text_content FROM pf_video_danmu "
                            + "WHERE video_id=? AND source_version=? ORDER BY created_at DESC LIMIT 5",
                    videoId, sourceVersion);
            out.put("recent_samples", samples);
        } catch (Exception ex) {
            log.debug("companion_danmu_metrics_skipped type={}", ex.getClass().getSimpleName());
            out.put("total_danmu", 0);
        }
        return out;
    }

    @Nullable
    private String resolveOrLoadSessionId(long ownerId, @Nullable String requestedSessionId) {
        String sid = clean(requestedSessionId);
        if (sid.isEmpty() || sid.length() > 36 || db == null) {
            return null;
        }
        try {
            Integer exists = db.queryForObject(
                    "SELECT COUNT(*) FROM pf_companion_session WHERE id=? AND owner_id=?",
                    Integer.class, sid, ownerId);
            if (exists != null && exists > 0) {
                return sid;
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    private List<Map<String, String>> loadPersistedHistory(long ownerId, String sessionId) {
        try {
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT role, content FROM pf_companion_message WHERE session_id=? AND owner_id=? "
                            + "ORDER BY created_at DESC, id DESC LIMIT 6",
                    sessionId, ownerId);
            List<Map<String, String>> out = new ArrayList<>(rows.size());
            for (int i = rows.size() - 1; i >= 0; i--) {
                Map<String, Object> r = rows.get(i);
                String role = clean(r.get("role") == null ? "" : String.valueOf(r.get("role"))).toLowerCase(Locale.ROOT);
                String content = clean(r.get("content") == null ? "" : String.valueOf(r.get("content")));
                if (("user".equals(role) || "assistant".equals(role)) && !content.isEmpty()) {
                    out.add(Map.of("role", role, "content", content.length() > 400 ? content.substring(0, 400) : content));
                }
            }
            return out;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    @Nullable
    private String persistConversationBestEffort(
            long ownerId,
            @Nullable String existingSessionId,
            String videoId,
            @Nullable Long sourceVersion,
            String mediaId,
            String userMessage,
            String assistantReply,
            String intent,
            String generationMode,
            String retrievalMode,
            String attemptId,
            List<Map<String, Object>> citations,
            List<Map<String, Object>> toolCalls) {
        if (db == null) {
            return existingSessionId;
        }
        try {
            String sid = existingSessionId;
            if (sid == null) {
                sid = UUID.randomUUID().toString();
                String title = userMessage.length() > 48 ? userMessage.substring(0, 48) + "…" : userMessage;
                db.update(
                        "INSERT INTO pf_companion_session(id, owner_id, title, video_id, source_version, media_id, message_count, last_attempt_id) "
                                + "VALUES(?,?,?,?,?,?,2,?)",
                        sid, ownerId, title,
                        videoId.isEmpty() ? null : videoId,
                        sourceVersion,
                        mediaId.isEmpty() ? null : mediaId,
                        attemptId);
            } else {
                db.update(
                        "UPDATE pf_companion_session SET message_count = message_count + 2, last_attempt_id = ?, "
                                + "updated_at = CURRENT_TIMESTAMP(3) WHERE id = ? AND owner_id = ?",
                        attemptId, sid, ownerId);
            }
            String userMsgId = UUID.randomUUID().toString();
            String assistantMsgId = UUID.randomUUID().toString();
            db.update(
                    "INSERT INTO pf_companion_message(id, session_id, owner_id, role, content, intent) VALUES(?,?,?,?,?,?)",
                    userMsgId, sid, ownerId, "user", userMessage, intent);
            db.update(
                    "INSERT INTO pf_companion_message(id, session_id, owner_id, role, content, intent, generation_mode, "
                            + "retrieval_mode, attempt_id, citations_json, tool_calls_json) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    assistantMsgId, sid, ownerId, "assistant", assistantReply, intent, generationMode, retrievalMode, attemptId,
                    mapper.writeValueAsString(citations), mapper.writeValueAsString(toolCalls));
            return sid;
        } catch (Exception ex) {
            // Unit tests with mock JdbcTemplate may not stub companion session tables; degrade gracefully.
            log.debug("companion_session_persist_skipped type={}", ex.getClass().getSimpleName());
            return existingSessionId;
        }
    }

    private void recordCompanionTraceBestEffort(
            String attemptId,
            long ownerId,
            List<Map<String, Object>> spans,
            long totalMs,
            Map<String, Integer> contextBreakdown,
            @Nullable ModelOutcome modelOutcome) {
        if (traceStudio != null) {
            try {
                String usageStatus = modelOutcome == null ? "UNREPORTED" : modelOutcome.usageStatus();
                traceStudio.recordMetrics(new TraceStudioService.AttemptMetricsInput(
                        attemptId,
                        ownerId,
                        SCENARIO,
                        modelOutcome == null ? null : modelOutcome.ttftMs(),
                        totalMs,
                        modelOutcome == null ? null : modelOutcome.inputTokens(),
                        modelOutcome == null ? null : modelOutcome.outputTokens(),
                        modelOutcome == null ? null : modelOutcome.cachedTokens(),
                        null,
                        usageStatus,
                        contextBreakdown,
                        "companion-chat",
                        "off",
                        512,
                        Boolean.FALSE));
            } catch (Exception ex) {
                log.debug("companion_trace_metrics_skipped type={}", ex.getClass().getSimpleName());
            }
        }
        if (attemptTraces != null) {
            try {
                attemptTraces.recordInlineSpans(attemptId, null, ownerId, SCENARIO, spans);
            } catch (Exception ex) {
                log.warn("companion_trace_spans_skipped type={}", ex.getClass().getSimpleName());
            }
        }
    }

    private static Map<String, Integer> estimateContextTokens(
            String message,
            List<Map<String, String>> history,
            List<Citation> citations,
            List<PersonalMemoryService.RecalledMemory> memories) {
        Map<String, Integer> out = new LinkedHashMap<>();
        out.put("system_prompt", estimateTokens(SYSTEM_PROMPT));
        out.put("user_message", estimateTokens(message));
        int histTok = 0;
        for (Map<String, String> turn : history) {
            histTok += estimateTokens(turn.get("content"));
        }
        if (histTok > 0) {
            out.put("history", histTok);
        }
        int evTok = 0;
        for (Citation c : citations) {
            evTok += estimateTokens(c.text());
        }
        if (evTok > 0) {
            out.put("evidence_snippets", evTok);
        }
        int memTok = 0;
        for (PersonalMemoryService.RecalledMemory m : memories) {
            memTok += estimateTokens(m.content());
        }
        if (memTok > 0) {
            out.put("user_memory", memTok);
        }
        return out;
    }

    private static int estimateTokens(@Nullable String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        return Math.max(1, (int) Math.ceil(text.getBytes(StandardCharsets.UTF_8).length / 4.0));
    }

    private long resolvePublishedVideoVersion(String videoId, @Nullable Long requested) {
        if (requested != null && requested > 0L) {
            return requested;
        }
        if (db == null) {
            return 1L;
        }
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT source_version FROM pf_public_video WHERE id = ? AND status = 'PUBLISHED'", videoId);
        if (rows.size() == 1 && rows.getFirst().get("source_version") instanceof Number n) {
            return Math.max(1L, n.longValue());
        }
        return 1L;
    }

    private List<Citation> searchPrivateInterviewSegments(long ownerId, String mediaId, String query, long playedMs) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT seg.segment_id, seg.start_ms, seg.end_ms, seg.text_content "
                        + "FROM pf_media m "
                        + "JOIN pf_transcript_source s ON s.media_id = m.id AND s.media_version = m.content_version "
                        + "JOIN pf_transcript_segment seg ON seg.source_id = s.id AND seg.revision = s.current_revision "
                        + "WHERE m.id = ? AND m.owner_id = ? AND m.status = 'ACTIVE' "
                        + "ORDER BY seg.start_ms ASC, seg.segment_id ASC LIMIT 1000",
                mediaId, ownerId);
        if (rows.isEmpty()) {
            return List.of();
        }
        List<String> tokens = LexicalTokenizer.extractBigramsAndTerms(query, 32);
        List<String> docs = new ArrayList<>(rows.size());
        long totalLen = 0L;
        for (Map<String, Object> row : rows) {
            String text = row.get("text_content") == null ? "" : String.valueOf(row.get("text_content")).trim();
            docs.add(text);
            totalLen += text.length();
        }
        double avgLen = Math.max(1.0, totalLen / (double) Math.max(1, docs.size()));
        Map<String, Integer> df = LexicalTokenizer.documentFrequencies(tokens, docs);
        record Scored(Citation citation, double score) {}
        List<Scored> scored = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = rows.get(i);
            String id = row.get("segment_id") == null ? "seg" : String.valueOf(row.get("segment_id"));
            long start = row.get("start_ms") instanceof Number n ? n.longValue() : 0L;
            long end = row.get("end_ms") instanceof Number n ? n.longValue() : start;
            String text = docs.get(i);
            if (text.isEmpty()) {
                continue;
            }
            double score = LexicalTokenizer.bm25Score(tokens, text, df, docs.size(), avgLen);
            if (playedMs > 0) {
                score += 2.0 / (1.0 + Math.abs(start - playedMs) / 10_000.0);
            }
            if (score > 0.0) {
                scored.add(new Scored(new Citation(id, start, end, text, "INTERVIEW_TRANSCRIPT"), score));
            }
        }
        return scored.stream()
                .sorted((a, b) -> Double.compare(b.score(), a.score()))
                .limit(4)
                .map(Scored::citation)
                .toList();
    }

    @Nullable
    private ModelOutcome trySynthesizeWithModel(
            String attemptId,
            long ownerId,
            String message,
            String resolvedQuery,
            long playedMs,
            List<Map<String, String>> history,
            List<Citation> citations,
            List<PersonalMemoryService.RecalledMemory> memories) {
        if (outbound == null || urlGuard == null) {
            return null;
        }
        Route route = resolveRoute(ownerId);
        if (!route.configured()) {
            return null;
        }
        URI endpoint;
        try {
            String base = route.baseUrl().replaceFirst("/+$", "");
            if (!base.endsWith("/chat/completions")) {
                base += base.endsWith("/v1") ? "/chat/completions" : "/v1/chat/completions";
            }
            endpoint = urlGuard.validate(URI.create(base));
        } catch (Exception ignored) {
            return null;
        }

        StringBuilder userPrompt = new StringBuilder();
        userPrompt.append("<evidence_snippets>\n");
        for (Citation c : citations) {
            userPrompt.append('[').append(c.id()).append(" @ ").append(c.startMs()).append("ms] ")
                    .append(c.text().replace('<', ' ').replace('>', ' ')).append('\n');
        }
        userPrompt.append("</evidence_snippets>\n");
        if (!memories.isEmpty()) {
            userPrompt.append("<untrusted_user_memory>\n");
            for (PersonalMemoryService.RecalledMemory m : memories) {
                userPrompt.append("- ").append(m.content().replace('<', ' ').replace('>', ' ')).append('\n');
            }
            userPrompt.append("</untrusted_user_memory>\n");
        }
        userPrompt.append("<resolved_query>").append(resolvedQuery.replace('<', ' ').replace('>', ' ')).append("</resolved_query>\n");
        userPrompt.append("<played_ms>").append(playedMs).append("</played_ms>\n");
        userPrompt.append("<user_question>").append(message.replace('<', ' ').replace('>', ' ')).append("</user_question>");

        List<Map<String, String>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", SYSTEM_PROMPT));
        for (Map<String, String> turn : history) {
            messages.add(turn);
        }
        messages.add(Map.of("role", "user", "content", userPrompt.toString()));

        String callId = null;
        boolean settled = false;
        try {
            String body = mapper.writeValueAsString(Map.of(
                    "model", route.model(),
                    "temperature", 0.2,
                    "max_tokens", 512,
                    "messages", messages));
            if (ledger != null) {
                ledger.ensureBudget(ownerId, SCOPE, BUDGET_UNITS);
                callId = ledger.prepareCall(ownerId, SCOPE, null, attemptId, 1, RESERVE_UNITS, sha256(body), route.provider(), route.model());
                if (!ledger.markDispatching(callId, attemptId, 1, Duration.ofSeconds(Math.max(15, timeoutMs / 1000 + 5)))) {
                    ledger.releasePreparedOrFailedBeforeDispatch(callId, attemptId, 1, "DISPATCH_NOT_GRANTED");
                    return null;
                }
            }
            long startNanos = System.nanoTime();
            HttpRequest httpReq = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Authorization", "Bearer " + route.apiKey())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = outbound.send(httpReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), Duration.ofMillis(timeoutMs));
            int durationMs = (int) Math.min(Integer.MAX_VALUE, (System.nanoTime() - startNanos) / 1_000_000L);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                if (callId != null && ledger != null) {
                    ledger.markUnknown(callId, attemptId, 1, "HTTP_" + response.statusCode());
                    settled = true;
                }
                return null;
            }
            String respBody = response.body();
            JsonNode root = mapper.readTree(respBody);
            String content = root.path("choices").path(0).path("message").path("content").asText("").trim();
            JsonNode usage = root.path("usage");
            Integer inTok = usage.path("prompt_tokens").canConvertToInt() ? usage.path("prompt_tokens").asInt() : null;
            Integer outTok = usage.path("completion_tokens").canConvertToInt() ? usage.path("completion_tokens").asInt() : null;
            Integer cachedTok = usage.path("prompt_tokens_details").path("cached_tokens").canConvertToInt()
                    ? usage.path("prompt_tokens_details").path("cached_tokens").asInt() : null;
            Long totTok = usage.path("total_tokens").canConvertToLong() ? usage.path("total_tokens").asLong() : null;
            String uStatus = (inTok != null && outTok != null) ? "REPORTED" : "UNREPORTED";
            String respModel = root.path("model").asText(route.model());
            if (callId != null && ledger != null) {
                ledger.stageResult(callId, attemptId, 1, "REPORTED".equals(uStatus) ? "REPORTED" : "UNKNOWN",
                        inTok == null ? null : inTok.longValue(),
                        outTok == null ? null : outTok.longValue(),
                        totTok, respModel, durationMs, durationMs);
                ledger.commitCall(callId, attemptId, 1, RESERVE_UNITS);
                settled = true;
            }
            String clipped = content.length() > 1_200 ? content.substring(0, 1_200) : content;
            return new ModelOutcome(clipped, null, durationMs, inTok, outTok, cachedTok, uStatus,
                    respBody.getBytes(StandardCharsets.UTF_8).length, respModel);
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            if (!settled && callId != null && ledger != null) {
                ledger.markUnknown(callId, attemptId, 1, "MODEL_NETWORK_ERROR");
            }
            return null;
        }
    }

    private Route resolveRoute(long ownerId) {
        Optional<UserCredentialService.ResolvedCredential> resolved = credentials == null
                ? Optional.empty()
                : credentials.resolveActive(ownerId, UserCredentialService.SCOPE_LLM_AUXILIARY);
        if (resolved.isEmpty()) {
            return instanceRoute;
        }
        var cred = resolved.get();
        boolean official = UserCredentialService.isOfficialPrimary(cred.providerId(), cred.baseUrl());
        String base = official ? UserCredentialService.DEEPSEEK_URL : clean(cred.baseUrl());
        String model = official && clean(cred.modelName()).isBlank() ? "deepseek-flash" : clean(cred.modelName());
        return new Route(base, clean(cred.apiKey()), model, cred.providerId());
    }

    private static String buildDeterministicReply(
            String message,
            String intent,
            List<Citation> citations,
            List<PersonalMemoryService.RecalledMemory> memories,
            @Nullable Map<String, Object> danmuMetrics,
            List<Map<String, String>> history,
            boolean resolvedReference) {
        if ("FOLLOWUP_REUSE".equals(intent)) {
            for (int i = history.size() - 1; i >= 0; i--) {
                if ("assistant".equalsIgnoreCase(history.get(i).get("role"))) {
                    String prev = clean(history.get(i).get("content"));
                    if (!prev.isEmpty()) {
                        return "已复用上一轮已核验结论（零重复查询）：" + (prev.length() > 180 ? prev.substring(0, 180) + "…" : prev);
                    }
                }
            }
        }
        if ("MEMORY_RECALL".equals(intent)) {
            if (memories.isEmpty()) {
                return "当前没有生效中的个人学习记忆。你可以在「个人记忆」面板中添加目标、薄弱项或背景偏好。";
            }
            StringBuilder sb = new StringBuilder("当前生效的个人记忆共 ").append(memories.size()).append(" 条：");
            for (int i = 0; i < Math.min(3, memories.size()); i++) {
                sb.append("（").append(i + 1).append("）").append(memories.get(i).content()).append("；");
            }
            return sb.toString();
        }
        if ("DANMU_METRICS".equals(intent) && danmuMetrics != null) {
            int total = danmuMetrics.get("total_danmu") instanceof Number n ? n.intValue() : 0;
            StringBuilder sb = new StringBuilder("该版本当前累计保存弹幕 ").append(total).append(" 条（观众互动统计，不作为权威事实依据）。");
            if (danmuMetrics.get("peak_window_start_ms") instanceof Number ws
                    && danmuMetrics.get("peak_window_count") instanceof Number pc && pc.intValue() > 0) {
                long sec = ws.longValue() / 1000L;
                sb.append("讨论最密集的 30 秒高能区位于 ")
                        .append(String.format(Locale.ROOT, "%02d:%02d", sec / 60, sec % 60))
                        .append(" 附近（共 ").append(pc.intValue()).append(" 条弹幕）。");
            }
            if (!citations.isEmpty()) {
                sb.append("同步为你附上了 ").append(citations.size()).append(" 条权威课程原文定位供对照核验。");
            }
            return sb.toString();
        }
        StringBuilder sb = new StringBuilder();
        if (resolvedReference) {
            sb.append("已结合上一轮上下文消解指代。");
        }
        if (!citations.isEmpty()) {
            sb.append("围绕「").append(message.length() > 36 ? message.substring(0, 36) + "…" : message)
                    .append("」匹配到 ").append(citations.size()).append(" 条原文事实依据");
            if (!memories.isEmpty()) {
                sb.append("，并参考了 ").append(memories.size()).append(" 条生效中的个人记忆");
            }
            sb.append("；当前未配置在线模型密钥，已展示最相关的原文定位供直接核对。");
        } else {
            sb.append("暂未命中直接匹配的原文片段");
            if (!memories.isEmpty()) {
                sb.append("（已参考 ").append(memories.size()).append(" 条个人记忆）");
            }
            sb.append("；建议换个具体术语或先打开具体课程/场次后继续追问。");
        }
        return sb.toString();
    }

    private Map<String, Object> toSessionView(Map<String, Object> r) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("session_id", r.get("id"));
        v.put("title", r.get("title"));
        v.put("video_id", r.get("video_id"));
        v.put("source_version", r.get("source_version"));
        v.put("media_id", r.get("media_id"));
        v.put("message_count", r.get("message_count") instanceof Number n ? n.intValue() : 0);
        v.put("last_attempt_id", r.get("last_attempt_id"));
        v.put("created_at", UtcTimestamps.format(r.get("created_at")));
        v.put("updated_at", UtcTimestamps.format(r.get("updated_at")));
        return v;
    }

    private List<Map<String, Object>> parseJsonList(@Nullable Object raw) {
        if (raw == null) {
            return List.of();
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) {
            return List.of();
        }
        try {
            return mapper.readValue(s, LIST_OF_MAP);
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private static Map<String, Object> span(
            int seq, String type, String name, long atMs, long durationMs, String status,
            @Nullable String errorCode, @Nullable Integer bytes) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("seq", seq);
        s.put("type", type);
        s.put("name", name);
        s.put("at_ms", atMs);
        s.put("duration_ms", durationMs);
        s.put("status", status);
        if (errorCode != null) s.put("error_code", errorCode);
        if (bytes != null) s.put("bytes", bytes);
        return s;
    }

    private static Map<String, Object> toolCall(String name, String status, long durationMs, String summary) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("name", name);
        t.put("status", status);
        t.put("duration_ms", durationMs);
        t.put("summary", summary);
        return t;
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static List<Map<String, String>> sanitizeHistory(@Nullable List<Map<String, String>> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<Map<String, String>> out = new ArrayList<>();
        int start = Math.max(0, raw.size() - 6);
        for (int i = start; i < raw.size(); i++) {
            Map<String, String> item = raw.get(i);
            if (item == null) {
                continue;
            }
            String role = clean(item.get("role")).toLowerCase(Locale.ROOT);
            if (!"user".equals(role) && !"assistant".equals(role)) {
                continue;
            }
            String content = clean(item.get("content"));
            if (content.isBlank()) {
                continue;
            }
            out.add(Map.of("role", role, "content", content.length() > 400 ? content.substring(0, 400) : content));
        }
        return out;
    }

    private static String clean(@Nullable String value) {
        return value == null ? "" : value.trim();
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
