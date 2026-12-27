package dev.pitayaflow.backend.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;
import dev.pitayaflow.backend.credentials.UserCredentialService;
import dev.pitayaflow.backend.memory.PersonalMemoryService;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import dev.pitayaflow.backend.retrieval.HybridRetrievalService;
import dev.pitayaflow.backend.retrieval.RetrievalPort;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Multi-turn video & interview companion assistant with:
 * 1) Referential follow-up resolution ("这一段" / "刚才那个" -> merges prior turn anchor + timestamp window);
 * 2) Grounded retrieval over published course segments (HybridRetrievalService) or owner-isolated
 *    private interview transcripts, plus guarded personal-memory recall;
 * 3) Optional BYOK / instance auxiliary LLM synthesis via OutboundHttpGateway + DurableCallLedgerService,
 *    with deterministic evidence-grounded fallback when no model key is configured.
 */
@Service
public final class CompanionAssistantService {
    public static final String AI_LABEL = "AI_SUGGESTION";
    private static final String SCOPE = "COMPANION_CHAT";
    private static final long BUDGET_UNITS = 100_000L;
    private static final long RESERVE_UNITS = 1L;
    private static final int MAX_MEMORY_BYTES = 1024;
    private static final Pattern REFERENTIAL_FOLLOWUP = Pattern.compile(
            "(这一段|这段|刚才|上面|前面|那个|这个|继续|展开|详细|举个例|为啥|为什么|how about|that part|this part|elaborate)",
            Pattern.CASE_INSENSITIVE);
    private static final String SYSTEM_PROMPT = """
            你是 PitayaFlow 伴随式学习与复盘助手。
            严格遵守以下事实约束：
            1. 只能依据 <evidence_snippets> 中提供的原文片段回答，严禁编造原文中不存在的数字、架构细节或结论。
            2. <untrusted_user_memory> 仅作为个人背景偏好，绝不覆盖原文事实。
            3. 用简洁中文回答（不超过 260 字），给出可直接复述或核查的要点。
            """;

    private final ObjectMapper mapper;
    @Nullable private final JdbcTemplate db;
    @Nullable private final HybridRetrievalService retrieval;
    @Nullable private final PersonalMemoryService memory;
    @Nullable private final UserCredentialService credentials;
    @Nullable private final OutboundUrlGuard urlGuard;
    @Nullable private final OutboundHttpGateway outbound;
    @Nullable private final DurableCallLedgerService ledger;
    private final Route instanceRoute;
    private final long timeoutMs;

    private record Route(String baseUrl, String apiKey, String model, String provider) {
        boolean configured() {
            return baseUrl != null && !baseUrl.isBlank()
                    && apiKey != null && !apiKey.isBlank()
                    && model != null && !model.isBlank();
        }
    }

    public record ChatRequest(
            @Nullable String message,
            @Nullable String videoId,
            @Nullable Long sourceVersion,
            @Nullable String mediaId,
            @Nullable Long playedMs,
            @Nullable List<Map<String, String>> history) {}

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
        this.instanceRoute = new Route(clean(baseUrl), clean(apiKey), clean(modelName), "instance");
        this.timeoutMs = Math.max(2_000L, timeoutMs);
    }

    public Map<String, Object> chat(long ownerId, ChatRequest request) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        String rawMessage = request == null || request.message() == null ? "" : request.message().trim();
        if (rawMessage.isEmpty() || rawMessage.length() > 1_000) {
            throw ApiError.bad("message must be between 1 and 1000 characters");
        }

        List<Map<String, String>> safeHistory = sanitizeHistory(request.history());
        String effectiveQuery = resolveReferentialQuery(rawMessage, safeHistory);
        boolean resolvedReference = !effectiveQuery.equals(rawMessage);
        long playedMs = request.playedMs() == null ? 0L : Math.max(0L, request.playedMs());

        List<Citation> citations = new ArrayList<>();
        List<PersonalMemoryService.RecalledMemory> memories = List.of();
        String retrievalMode = "NONE";

        if (request.videoId() != null && !request.videoId().isBlank() && retrieval != null) {
            String cleanVid = request.videoId().trim();
            long version = resolvePublishedVideoVersion(cleanVid, request.sourceVersion());
            RetrievalPort.HybridSearchResult hybrid = retrieval.searchHybrid(new RetrievalPort.HybridSearchRequest(
                    ownerId, cleanVid, version, effectiveQuery, 4, true, List.of(), MAX_MEMORY_BYTES, null));
            retrievalMode = hybrid.retrievalMode();
            memories = hybrid.guardedMemories();
            for (RetrievalPort.RankedHit hit : hybrid.videoHits()) {
                citations.add(new Citation(hit.documentId(), hit.startMs(), hit.endMs(), hit.text(), "COURSE_SEGMENT"));
            }
        } else if (request.mediaId() != null && !request.mediaId().isBlank() && db != null) {
            citations.addAll(searchPrivateInterviewSegments(ownerId, request.mediaId().trim(), effectiveQuery, playedMs));
            retrievalMode = "PRIVATE_TRANSCRIPT_LOCAL";
            if (memory != null) {
                memories = memory.recallActiveByQuery(ownerId, effectiveQuery, MAX_MEMORY_BYTES);
            }
        } else if (memory != null) {
            memories = memory.recallActiveByQuery(ownerId, effectiveQuery, MAX_MEMORY_BYTES);
        }

        String modelReply = trySynthesizeWithModel(ownerId, rawMessage, effectiveQuery, playedMs, safeHistory, citations, memories);
        String generationMode;
        String reply;
        if (modelReply != null && !modelReply.isBlank()) {
            generationMode = "MODEL_SYNTHESIS";
            reply = modelReply;
        } else {
            generationMode = "EVIDENCE_GROUNDED_FALLBACK";
            reply = buildDeterministicReply(rawMessage, citations, memories, resolvedReference);
        }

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

        List<String> memoryNotes = memories.stream().limit(3).map(PersonalMemoryService.RecalledMemory::content).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reply", reply);
        out.put("generation_mode", generationMode);
        out.put("ai_label", AI_LABEL);
        out.put("retrieval_mode", retrievalMode);
        out.put("resolved_query", effectiveQuery);
        out.put("reference_resolved", resolvedReference);
        out.put("citations", citationViews);
        out.put("memories", memoryNotes);
        return out;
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
        List<String> tokens = tokenize(query);
        record Scored(Citation citation, double score) {}
        List<Scored> scored = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String id = row.get("segment_id") == null ? "seg" : String.valueOf(row.get("segment_id"));
            long start = row.get("start_ms") instanceof Number n ? n.longValue() : 0L;
            long end = row.get("end_ms") instanceof Number n ? n.longValue() : start;
            String text = row.get("text_content") == null ? "" : String.valueOf(row.get("text_content")).trim();
            if (text.isEmpty()) {
                continue;
            }
            String lower = text.toLowerCase(Locale.ROOT);
            double score = 0.0;
            for (String token : tokens) {
                if (lower.contains(token)) {
                    score += token.length() >= 3 ? 2.5 : 1.5;
                }
            }
            if (playedMs > 0 && Math.abs(start - playedMs) <= 30_000L) {
                score += 1.5;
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
    private String trySynthesizeWithModel(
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
        String attemptId = UUID.randomUUID().toString();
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
            JsonNode root = mapper.readTree(response.body());
            String content = root.path("choices").path(0).path("message").path("content").asText("").trim();
            if (callId != null && ledger != null) {
                JsonNode usage = root.path("usage");
                Long inTok = usage.path("prompt_tokens").canConvertToLong() ? usage.path("prompt_tokens").asLong() : null;
                Long outTok = usage.path("completion_tokens").canConvertToLong() ? usage.path("completion_tokens").asLong() : null;
                Long totTok = usage.path("total_tokens").canConvertToLong() ? usage.path("total_tokens").asLong() : null;
                String uStatus = (inTok != null && outTok != null && totTok != null) ? "REPORTED" : "UNKNOWN";
                String respModel = root.path("model").asText(route.model());
                ledger.stageResult(callId, attemptId, 1, uStatus, inTok, outTok, totTok, respModel, durationMs, durationMs);
                ledger.commitCall(callId, attemptId, 1, RESERVE_UNITS);
                settled = true;
            }
            return content.length() > 1_200 ? content.substring(0, 1_200) : content;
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
            List<Citation> citations,
            List<PersonalMemoryService.RecalledMemory> memories,
            boolean resolvedReference) {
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

    private static List<String> tokenize(String text) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        String lower = clean(text).toLowerCase(Locale.ROOT);
        var matcher = Pattern.compile("[a-z0-9_+#.-]{2,32}|[\\p{IsHan}]+").matcher(lower);
        while (matcher.find() && out.size() < 32) {
            String part = matcher.group();
            if (part.codePoints().allMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN)) {
                if (part.length() <= 2) {
                    if (part.length() == 2) {
                        out.add(part);
                    }
                } else {
                    for (int i = 0; i < part.length() - 1 && out.size() < 32; i++) {
                        out.add(part.substring(i, i + 2));
                    }
                }
            } else {
                out.add(part);
            }
        }
        if (out.isEmpty() && !lower.isBlank()) {
            out.add(lower);
        }
        return new ArrayList<>(out);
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
