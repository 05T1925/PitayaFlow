package dev.pitayaflow.backend.community;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.observability.PitayaMetrics;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Room-partitioned real-time danmu SSE fan-out broadcaster.
 *
 * <p>Each published video owns an isolated room with:
 * <ul>
 *   <li>an atomic per-room subscriber cap to bound open SSE descriptors;</li>
 *   <li>separate per-IP and per-room anonymous quotas so unauthenticated viewers cannot starve signed-in learners;</li>
 *   <li>a bounded micro-batch buffer drained on Spring's scheduled executor (no ad-hoc threads);</li>
 *   <li>automatic pruning of closed or broken emitters on send failure, timeout, or completion.</li>
 * </ul>
 */
@Service
public final class DanmuRoomBroadcaster {
    public static final int DEFAULT_MAX_ANON_PER_ROOM = 64;
    public static final int DEFAULT_MAX_ANON_PER_IP = 4;
    public static final int DEFAULT_MAX_TOTAL_SUBSCRIBERS = 2048;
    public static final int DEFAULT_MAX_USER_TOTAL = 8;
    public static final int DEFAULT_MAX_USER_PER_ROOM = 2;
    public static final String REDIS_DANMU_CHANNEL = "pf:danmu:broadcast";

    private static final Logger log = LoggerFactory.getLogger(DanmuRoomBroadcaster.class);
    private static final int MAX_VIDEO_ID_LENGTH = 36;
    private static final int MAX_CLIENT_IP_LENGTH = 64;
    private static final long FANOUT_TIMEOUT_MS = 3_000;
    private static final String VIDEO_WITHDRAWN = "VIDEO_WITHDRAWN";
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final int maxSubscribersPerRoom;
    private final int maxTotalSubscribers;
    private final long emitterTimeoutMs;
    private final int maxBatchSize;
    private final int maxPendingPerRoom;
    private final int maxAnonymousPerRoom;
    private final int maxAnonymousPerIp;
    private final int maxUserTotal;
    private final int maxUserPerRoom;
    private final LongFunction<SseEmitter> emitterFactory;
    @Nullable
    private final ExecutorService fanoutExecutor;
    @Nullable
    private final StringRedisTemplate redis;
    @Nullable
    private final ObjectMapper mapper;
    @Nullable
    private final PitayaMetrics metrics;
    private final String instanceId = UUID.randomUUID().toString();
    private final AtomicInteger totalSubscribers = new AtomicInteger(0);
    private final ConcurrentHashMap<String, Room> rooms = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> anonymousByIp = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, AtomicInteger> authenticatedByUser = new ConcurrentHashMap<>();
    @Value("${pf.role:api}")
    private String role = "api";

    @Autowired
    public DanmuRoomBroadcaster(
            @Value("${pf.community.danmu-max-subscribers-per-room:256}") int maxSubscribersPerRoom,
            @Value("${pf.community.danmu-max-total-subscribers:2048}") int maxTotalSubscribers,
            @Value("${pf.community.danmu-emitter-timeout-ms:300000}") long emitterTimeoutMs,
            @Value("${pf.community.danmu-max-batch-size:50}") int maxBatchSize,
            @Value("${pf.community.danmu-max-pending-per-room:500}") int maxPendingPerRoom,
            @Value("${pf.community.danmu-max-anon-per-room:64}") int maxAnonymousPerRoom,
            @Value("${pf.community.danmu-max-anon-per-ip:4}") int maxAnonymousPerIp,
            @Nullable StringRedisTemplate redis,
            @Nullable ObjectMapper mapper,
            @Nullable PitayaMetrics metrics) {
        this(maxSubscribersPerRoom, maxTotalSubscribers, emitterTimeoutMs, maxBatchSize, maxPendingPerRoom,
                maxAnonymousPerRoom, maxAnonymousPerIp, SseEmitter::new,
                Executors.newVirtualThreadPerTaskExecutor(), redis, mapper, metrics);
    }

    /** Test seam allowing custom caps and deterministic emitter stubs with default anonymous quotas. */
    public DanmuRoomBroadcaster(
            int maxSubscribersPerRoom,
            long emitterTimeoutMs,
            int maxBatchSize,
            int maxPendingPerRoom,
            LongFunction<SseEmitter> emitterFactory) {
        this(maxSubscribersPerRoom, DEFAULT_MAX_TOTAL_SUBSCRIBERS, emitterTimeoutMs, maxBatchSize, maxPendingPerRoom,
                Math.min(DEFAULT_MAX_ANON_PER_ROOM, Math.max(1, maxSubscribersPerRoom)),
                DEFAULT_MAX_ANON_PER_IP,
                emitterFactory, null);
    }

    /** Full test seam allowing explicit anonymous per-room and per-IP caps. */
    public DanmuRoomBroadcaster(
            int maxSubscribersPerRoom,
            long emitterTimeoutMs,
            int maxBatchSize,
            int maxPendingPerRoom,
            int maxAnonymousPerRoom,
            int maxAnonymousPerIp,
            LongFunction<SseEmitter> emitterFactory) {
        this(maxSubscribersPerRoom, DEFAULT_MAX_TOTAL_SUBSCRIBERS, emitterTimeoutMs, maxBatchSize, maxPendingPerRoom,
                maxAnonymousPerRoom, maxAnonymousPerIp, emitterFactory, null);
    }

    /** Test seam allowing an explicit global subscriber cap across all rooms. */
    public DanmuRoomBroadcaster(
            int maxSubscribersPerRoom,
            int maxTotalSubscribers,
            long emitterTimeoutMs,
            int maxBatchSize,
            int maxPendingPerRoom,
            int maxAnonymousPerRoom,
            int maxAnonymousPerIp,
            LongFunction<SseEmitter> emitterFactory,
            @Nullable ExecutorService fanoutExecutor) {
        this(maxSubscribersPerRoom, maxTotalSubscribers, emitterTimeoutMs, maxBatchSize, maxPendingPerRoom,
                maxAnonymousPerRoom, maxAnonymousPerIp, emitterFactory, fanoutExecutor, null, null);
    }

    /** Full constructor supporting Redis Pub/Sub cross-instance relay. */
    public DanmuRoomBroadcaster(
            int maxSubscribersPerRoom,
            int maxTotalSubscribers,
            long emitterTimeoutMs,
            int maxBatchSize,
            int maxPendingPerRoom,
            int maxAnonymousPerRoom,
            int maxAnonymousPerIp,
            LongFunction<SseEmitter> emitterFactory,
            @Nullable ExecutorService fanoutExecutor,
            @Nullable StringRedisTemplate redis,
            @Nullable ObjectMapper mapper) {
        this(maxSubscribersPerRoom, maxTotalSubscribers, emitterTimeoutMs, maxBatchSize, maxPendingPerRoom,
                maxAnonymousPerRoom, maxAnonymousPerIp, emitterFactory, fanoutExecutor, redis, mapper, null);
    }

    /** Full constructor supporting Redis Pub/Sub relay and Micrometer telemetry. */
    public DanmuRoomBroadcaster(
            int maxSubscribersPerRoom,
            int maxTotalSubscribers,
            long emitterTimeoutMs,
            int maxBatchSize,
            int maxPendingPerRoom,
            int maxAnonymousPerRoom,
            int maxAnonymousPerIp,
            LongFunction<SseEmitter> emitterFactory,
            @Nullable ExecutorService fanoutExecutor,
            @Nullable StringRedisTemplate redis,
            @Nullable ObjectMapper mapper,
            @Nullable PitayaMetrics metrics) {
        if (maxSubscribersPerRoom < 1 || maxTotalSubscribers < 1 || maxBatchSize < 1 || maxPendingPerRoom < 1
                || maxAnonymousPerRoom < 1 || maxAnonymousPerIp < 1) {
            throw new IllegalArgumentException("broadcaster limits must be positive");
        }
        this.maxSubscribersPerRoom = maxSubscribersPerRoom;
        this.maxTotalSubscribers = maxTotalSubscribers;
        this.emitterTimeoutMs = emitterTimeoutMs;
        this.maxBatchSize = maxBatchSize;
        this.maxPendingPerRoom = maxPendingPerRoom;
        this.maxAnonymousPerRoom = Math.min(maxAnonymousPerRoom, maxSubscribersPerRoom);
        this.maxAnonymousPerIp = maxAnonymousPerIp;
        this.maxUserTotal = DEFAULT_MAX_USER_TOTAL;
        this.maxUserPerRoom = DEFAULT_MAX_USER_PER_ROOM;
        this.emitterFactory = emitterFactory == null ? SseEmitter::new : emitterFactory;
        this.fanoutExecutor = fanoutExecutor;
        this.redis = redis;
        this.mapper = mapper;
        this.metrics = metrics;
    }

    /** Subscribe a viewer to the live danmu room for {@code videoId} (unauthenticated legacy seam). */
    public SseEmitter subscribe(String videoId) {
        return subscribe(videoId, null, null);
    }

    /**
     * Subscribe a viewer to the live danmu room for {@code videoId}.
     * Authenticated viewers ({@code viewerId != null}) bypass anonymous per-IP caps but are still bounded
     * by per-user global ({@value #DEFAULT_MAX_USER_TOTAL}) and per-room ({@value #DEFAULT_MAX_USER_PER_ROOM}) caps
     * so a single account cannot exhaust server SSE descriptors.
     */
    public SseEmitter subscribe(String videoId, @Nullable Long viewerId, @Nullable String clientIp) {
        return subscribe(videoId, viewerId, clientIp, 0L);
    }

    public SseEmitter subscribe(String videoId, @Nullable Long viewerId, @Nullable String clientIp, long sourceVersion) {
        String cleanVideoId = validateVideoId(videoId);
        boolean anonymous = viewerId == null;
        String ipKey = anonymous ? normalizeClientIp(clientIp) : null;
        if (!tryReserveGlobalSlot()) {
            if (metrics != null) metrics.recordDanmuSseRejected("global_limit");
            throw ApiError.tooManyRequests("danmu global subscriber limit reached");
        }
        if (anonymous && !tryReserveAnonymousIp(ipKey)) {
            releaseGlobalSlot();
            if (metrics != null) metrics.recordDanmuSseRejected("anon_ip_limit");
            throw ApiError.tooManyRequests("anonymous danmu stream limit reached");
        }
        if (!anonymous && !tryReserveAuthenticatedUser(viewerId)) {
            releaseGlobalSlot();
            if (metrics != null) metrics.recordDanmuSseRejected("user_global_limit");
            throw ApiError.tooManyRequests("user danmu stream limit reached");
        }
        SseEmitter emitter;
        try {
            emitter = emitterFactory.apply(emitterTimeoutMs);
        } catch (RuntimeException failure) {
            if (anonymous) {
                releaseAnonymousIp(ipKey);
            } else {
                releaseAuthenticatedUser(viewerId);
            }
            releaseGlobalSlot();
            throw failure;
        }

        final String[] rejection = new String[1];
        final Room[] joinedRoom = new Room[1];
        final int[] countSnapshot = new int[1];
        rooms.compute(cleanVideoId, (ignored, existing) -> {
            Room target = existing == null ? new Room() : existing;
            if (anonymous && !target.tryReserveAnonymousSlot(maxAnonymousPerRoom)) {
                rejection[0] = "anonymous danmu stream limit reached";
                return existing;
            }
            if (!anonymous && !target.tryReserveUserRoomSlot(viewerId, maxUserPerRoom)) {
                rejection[0] = "user room danmu stream limit reached";
                return existing;
            }
            if (!target.tryReserveSlot(maxSubscribersPerRoom)) {
                if (anonymous) {
                    target.releaseAnonymousSlot();
                } else {
                    target.releaseUserRoomSlot(viewerId);
                }
                rejection[0] = "danmu room subscriber limit reached";
                return existing;
            }
            target.subscribers.put(emitter, new Subscription(anonymous, ipKey, viewerId, new Object(), sourceVersion));
            joinedRoom[0] = target;
            countSnapshot[0] = target.subscriberCount.get();
            return target;
        });

        if (rejection[0] != null || joinedRoom[0] == null) {
            if (anonymous) {
                releaseAnonymousIp(ipKey);
            } else {
                releaseAuthenticatedUser(viewerId);
            }
            releaseGlobalSlot();
            if (metrics != null) metrics.recordDanmuSseRejected("room_limit");
            throw ApiError.tooManyRequests(rejection[0] == null ? "danmu room subscriber limit reached" : rejection[0]);
        }

        Room room = joinedRoom[0];
        emitter.onCompletion(() -> unsubscribe(cleanVideoId, room, emitter));
        emitter.onTimeout(() -> {
            unsubscribe(cleanVideoId, room, emitter);
            safeComplete(emitter);
        });
        emitter.onError(ex -> unsubscribe(cleanVideoId, room, emitter));

        Map<String, Object> hello = new LinkedHashMap<>();
        hello.put("video_id", cleanVideoId);
        hello.put("subscribers", countSnapshot[0]);
        try {
            sendEventSafely(cleanVideoId, room, emitter, SseEmitter.event().name("connected").data(hello));
        } catch (IOException | IllegalStateException failure) {
            unsubscribe(cleanVideoId, room, emitter);
            safeComplete(emitter);
            log.debug("danmu_sse_initial_send_failed video_id={} type={}",
                    cleanVideoId, failure.getClass().getSimpleName());
        }
        return emitter;
    }

    /**
     * Enqueue a newly accepted danmu payload into the room micro-batch buffer.
     *
     * <p>Returns {@code false} when the room has no active subscribers so quiet videos never
     * accumulate memory. When the buffer reaches {@code maxBatchSize}, a flush runs immediately.
     */
    public boolean publish(String videoId, Map<String, Object> danmuPayload) {
        if (videoId == null || videoId.isBlank() || danmuPayload == null) {
            return false;
        }
        String cleanVideoId = videoId.trim();
        Map<String, Object> sanitized = sanitizePayload(danmuPayload);
        boolean localDelivered = publishLocal(cleanVideoId, sanitized);
        boolean relayed = relay(Map.of("origin", instanceId, "video_id", cleanVideoId, "payload", sanitized));
        if (metrics != null) {
            metrics.recordDanmuPublished(relayed);
        }
        return localDelivered;
    }

    public int closeRoomOnWithdraw(String videoId, long sourceVersion) {
        String cleanVideoId = validateVideoId(videoId);
        int closed = closeRoomLocal(cleanVideoId, sourceVersion, VIDEO_WITHDRAWN);
        relay(Map.of("origin", instanceId, "kind", VIDEO_WITHDRAWN, "video_id", cleanVideoId,
                "source_version", sourceVersion, "reason", VIDEO_WITHDRAWN));
        return closed;
    }

    private int closeRoomLocal(String videoId, long withdrawnVersion, String reason) {
        Room room = rooms.get(videoId);
        if (room == null) return 0;
        room.discardThrough(withdrawnVersion);
        Map<String, Object> data = Map.of("video_id", videoId, "source_version", withdrawnVersion, "reason", reason);
        int closed = 0;
        for (var entry : room.subscribers.entrySet()) {
            Subscription sub = entry.getValue();
            if (sub.sourceVersion() > withdrawnVersion) continue;
            SseEmitter emitter = entry.getKey();
            synchronized (sub.sendLock()) {
                if (room.subscribers.get(emitter) != sub) continue;
                try {
                    emitter.send(SseEmitter.event().name("video_withdrawn").data(data));
                } catch (IOException | RuntimeException failure) {
                    log.debug("danmu_sse_withdraw_send_failed video_id={} type={}", videoId, failure.getClass().getSimpleName());
                } finally {
                    unsubscribe(videoId, room, emitter);
                    safeComplete(emitter);
                }
            }
            closed++;
        }
        // 与新订阅的 rooms.compute 互斥，最后一个旧连接离开后才可丢弃整队。
        pruneIfEmpty(videoId, room, true);
        return closed;
    }

    private boolean relay(Map<String, Object> wire) {
        if (redis == null || mapper == null) return false;
        try {
            redis.convertAndSend(REDIS_DANMU_CHANNEL, mapper.writeValueAsString(wire));
            return true;
        } catch (Exception ex) {
            log.debug("danmu_redis_publish_failed video_id={} type={}", wire.get("video_id"), ex.getClass().getSimpleName());
            return false;
        }
    }

    /** 处理其他实例转发的弹幕和撤回事件，忽略自身回送。 */
    public boolean onRedisBroadcastMessage(@Nullable String rawJson) {
        if (rawJson == null || rawJson.isBlank() || mapper == null) {
            return false;
        }
        try {
            Map<String, Object> envelope = mapper.readValue(rawJson, MAP_TYPE);
            String origin = envelope.get("origin") == null ? "" : String.valueOf(envelope.get("origin"));
            if (instanceId.equals(origin)) {
                return false;
            }
            String videoId = envelope.get("video_id") == null ? "" : String.valueOf(envelope.get("video_id")).trim();
            if (VIDEO_WITHDRAWN.equals(envelope.get("kind"))) {
                if (!(envelope.get("source_version") instanceof Number version) || version.longValue() < 1) return false;
                closeRoomLocal(validateVideoId(videoId), version.longValue(), VIDEO_WITHDRAWN);
                return true;
            }
            Object payloadObj = envelope.get("payload");
            if (videoId.isEmpty() || !(payloadObj instanceof Map<?, ?> rawMap)) {
                return false;
            }
            Map<String, Object> typed = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    typed.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            return publishLocal(videoId, Collections.unmodifiableMap(typed));
        } catch (Exception ex) {
            log.debug("danmu_redis_receive_invalid type={}", ex.getClass().getSimpleName());
            return false;
        }
    }

    String instanceId() {
        return instanceId;
    }

    private boolean publishLocal(String cleanVideoId, Map<String, Object> sanitized) {
        Room room = rooms.get(cleanVideoId);
        if (room == null || room.subscriberCount.get() <= 0) {
            return false;
        }
        int pending = room.enqueue(sanitized, maxPendingPerRoom);
        // Dispatch flush asynchronously on fanoutExecutor when available so HTTP write threads never block on slow SSE clients.
        if (pending >= maxBatchSize) {
            if (fanoutExecutor != null) {
                fanoutExecutor.execute(() -> flushRoom(cleanVideoId));
            } else {
                flushRoom(cleanVideoId);
            }
        }
        return true;
    }

    /**
     * Periodic 25s SSE heartbeat + live online presence push preventing reverse-proxy 60s idle disconnects.
     * Dispatches writes on {@code fanoutExecutor} with per-emitter serialization so slow clients cannot block
     * Spring's single scheduled thread or race with concurrent {@code danmu_batch} flushes.
     */
    @Scheduled(fixedDelayString = "${pf.community.danmu-heartbeat-ms:25000}")
    public int heartbeatAll() {
        if (!scheduledRoleActive() && !hasActiveSubscribers()) {
            return 0;
        }
        AtomicInteger pinged = new AtomicInteger(0);
        List<CompletableFuture<Void>> futures = fanoutExecutor != null ? new ArrayList<>() : null;
        for (Map.Entry<String, Room> entry : rooms.entrySet()) {
            String videoId = entry.getKey();
            Room room = entry.getValue();
            int count = room.subscriberCount.get();
            if (count <= 0 || room.subscribers.isEmpty()) {
                continue;
            }
            Map<String, Object> payload = Map.of("video_id", videoId, "online_viewers", count);
            for (SseEmitter emitter : List.copyOf(room.subscribers.keySet())) {
                Runnable task = () -> {
                    try {
                        if (sendEventSafely(videoId, room, emitter, SseEmitter.event().name("presence").data(payload))) {
                            pinged.incrementAndGet();
                        }
                    } catch (Exception ex) {
                        unsubscribe(videoId, room, emitter);
                        safeComplete(emitter);
                    }
                };
                if (futures != null) {
                    futures.add(CompletableFuture.runAsync(task, fanoutExecutor));
                } else {
                    task.run();
                }
            }
        }
        if (futures != null && !futures.isEmpty()) {
            try {
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                        .get(FANOUT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
                log.debug("danmu_sse_heartbeat_timeout targets={}", futures.size());
            }
        }
        return pinged.get();
    }

    /** Current online viewer presence summary for a published video room. */
    public Map<String, Object> presenceView(String videoId) {
        int online = subscriberCount(videoId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("video_id", videoId == null ? "" : videoId.trim());
        out.put("online_viewers", online);
        out.put("instance_id", instanceId);
        return out;
    }

    /** Periodic micro-batch flush managed by Spring's scheduled task executor (single flat fanout wave across rooms). */
    @Scheduled(fixedDelayString = "${pf.community.danmu-flush-ms:120}")
    public int flushAll() {
        if (!scheduledRoleActive() && !hasActiveSubscribers()) {
            return 0;
        }
        List<String> roomIds = List.copyOf(rooms.keySet());
        if (roomIds.isEmpty()) {
            return 0;
        }
        record PendingDelivery(String videoId, Room room, List<Map<String, Object>> batch, List<SseEmitter> targets) {}
        List<PendingDelivery> deliveries = new ArrayList<>();
        int totalFlushed = 0;
        for (String videoId : roomIds) {
            Room room = rooms.get(videoId);
            if (room == null || !room.flushing.compareAndSet(false, true)) {
                continue;
            }
            try {
                List<Map<String, Object>> batch = room.drain(maxBatchSize);
                if (batch.isEmpty() || room.subscribers.isEmpty()) {
                    pruneIfEmpty(videoId, room);
                    room.flushing.set(false);
                    continue;
                }
                deliveries.add(new PendingDelivery(videoId, room, batch, List.copyOf(room.subscribers.keySet())));
                totalFlushed += batch.size();
            } catch (RuntimeException ex) {
                room.flushing.set(false);
                throw ex;
            }
        }
        if (deliveries.isEmpty()) {
            return 0;
        }
        if (fanoutExecutor != null) {
            // Isolate per-room flushing flags so a single slow subscriber in Room A never blocks Room B.
            List<CompletableFuture<Void>> roomFutures = new ArrayList<>(deliveries.size());
            for (PendingDelivery d : deliveries) {
                List<CompletableFuture<Void>> emitterFutures = new ArrayList<>(d.targets().size());
                for (SseEmitter emitter : d.targets()) {
                    emitterFutures.add(CompletableFuture.runAsync(
                            () -> sendBatchToEmitter(d.videoId(), d.room(), emitter, d.batch()), fanoutExecutor));
                }
                CompletableFuture<Void> roomDone = CompletableFuture.allOf(emitterFutures.toArray(new CompletableFuture[0]))
                        .orTimeout(FANOUT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        .exceptionally(ex -> {
                            log.debug("danmu_sse_room_flush_timeout video_id={} targets={}",
                                    d.videoId(), d.targets().size());
                            return null;
                        })
                        .whenComplete((ignored, err) -> {
                            pruneIfEmpty(d.videoId(), d.room());
                            d.room().flushing.set(false);
                        });
                roomFutures.add(roomDone);
            }
            try {
                CompletableFuture.allOf(roomFutures.toArray(new CompletableFuture[0]))
                        .get(FANOUT_TIMEOUT_MS + 250L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
                log.debug("danmu_sse_flush_all_timeout rooms={}", roomFutures.size());
            }
        } else {
            try {
                for (PendingDelivery d : deliveries) {
                    for (SseEmitter emitter : d.targets()) {
                        sendBatchToEmitter(d.videoId(), d.room(), emitter, d.batch());
                    }
                }
            } finally {
                for (PendingDelivery d : deliveries) {
                    pruneIfEmpty(d.videoId(), d.room());
                    d.room().flushing.set(false);
                }
            }
        }
        return totalFlushed;
    }

    private boolean scheduledRoleActive() {
        return "api".equalsIgnoreCase(role) || "all".equalsIgnoreCase(role);
    }

    private boolean hasActiveSubscribers() {
        return totalSubscribers.get() > 0;
    }

    /** Drain up to {@code maxBatchSize} queued danmu items and fan out to all live subscribers. */
    public int flushRoom(String videoId) {
        if (videoId == null || videoId.isBlank()) {
            return 0;
        }
        String cleanVideoId = videoId.trim();
        Room room = rooms.get(cleanVideoId);
        if (room == null || !room.flushing.compareAndSet(false, true)) {
            return 0;
        }
        try {
            List<Map<String, Object>> batch = room.drain(maxBatchSize);
            if (batch.isEmpty()) {
                pruneIfEmpty(cleanVideoId, room);
                return 0;
            }
            if (room.subscribers.isEmpty()) {
                pruneIfEmpty(cleanVideoId, room);
                return 0;
            }
            List<SseEmitter> targets = List.copyOf(room.subscribers.keySet());
            if (fanoutExecutor != null && targets.size() > 1) {
                List<CompletableFuture<Void>> futures = new ArrayList<>(targets.size());
                for (SseEmitter emitter : targets) {
                    futures.add(CompletableFuture.runAsync(() -> sendBatchToEmitter(cleanVideoId, room, emitter, batch), fanoutExecutor));
                }
                try {
                    CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                            .get(FANOUT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (Exception ignored) {
                    log.debug("danmu_sse_fanout_timeout video_id={} subscribers={}", cleanVideoId, targets.size());
                }
            } else {
                for (SseEmitter emitter : targets) {
                    sendBatchToEmitter(cleanVideoId, room, emitter, batch);
                }
            }
            pruneIfEmpty(cleanVideoId, room);
            return batch.size();
        } finally {
            room.flushing.set(false);
        }
    }

    public int subscriberCount(String videoId) {
        if (videoId == null) return 0;
        Room room = rooms.get(videoId.trim());
        return room == null ? 0 : room.subscriberCount.get();
    }

    public int anonymousSubscriberCount(String videoId) {
        if (videoId == null) return 0;
        Room room = rooms.get(videoId.trim());
        return room == null ? 0 : room.anonymousCount.get();
    }

    public int anonymousIpConnectionCount(@Nullable String clientIp) {
        AtomicInteger counter = anonymousByIp.get(normalizeClientIp(clientIp));
        return counter == null ? 0 : counter.get();
    }

    public int pendingCount(String videoId) {
        if (videoId == null) return 0;
        Room room = rooms.get(videoId.trim());
        return room == null ? 0 : room.pendingCount();
    }

    public int activeRoomCount() {
        return rooms.size();
    }

    public int totalSubscriberCount() {
        return totalSubscribers.get();
    }

    private void sendBatchToEmitter(String cleanVideoId, Room room, SseEmitter emitter, List<Map<String, Object>> batch) {
        Subscription sub = room.subscribers.get(emitter);
        if (sub == null) return;
        // 撤回可能晚于出队。按订阅版本筛选后再用最后一条可见弹幕生成重连游标。
        var items = sub.sourceVersion() == 0L ? batch : batch.stream()
                .filter(item -> item.get("source_version") instanceof Number version && version.longValue() == sub.sourceVersion())
                .toList();
        if (items.isEmpty()) return;
        var envelope = Map.of("video_id", cleanVideoId, "count", items.size(), "items", items);
        try {
            var event = SseEmitter.event().name("danmu_batch").data(envelope).id(eventId(items.getLast()));
            sendEventSafely(cleanVideoId, room, emitter, event);
        } catch (IOException | IllegalStateException broken) {
            unsubscribe(cleanVideoId, room, emitter);
            safeComplete(emitter);
            log.debug("danmu_sse_subscriber_pruned video_id={} type={}",
                    cleanVideoId, broken.getClass().getSimpleName());
        }
    }

    /** Sends replay rows as individually identifiable events after a reconnect, holding the subscription sendLock. */
    public void sendRecovery(String videoId, SseEmitter emitter, List<Map<String, Object>> items) {
        String cleanVideoId = videoId == null ? "" : videoId.trim();
        Room room = rooms.get(cleanVideoId);
        for (Map<String, Object> item : items) {
            try {
                var event = SseEmitter.event().name("danmu").id(eventId(item)).data(item);
                if (!sendEventSafely(cleanVideoId, room, emitter, event)) return;
            } catch (IOException | IllegalStateException failure) {
                unsubscribeIfPresent(cleanVideoId, emitter);
                safeComplete(emitter);
                return;
            }
        }
    }

    public void sendRecovery(SseEmitter emitter, List<Map<String, Object>> items) {
        sendRecovery("", emitter, items);
    }

    public void sendVersionChanged(String videoId, SseEmitter emitter, long previousVersion, long currentVersion) {
        String cleanVideoId = videoId == null ? "" : videoId.trim();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("previous_version", previousVersion);
        payload.put("current_version", currentVersion);
        payload.put("action", "RELOAD_REQUIRED");
        try {
            sendEventSafely(cleanVideoId, rooms.get(cleanVideoId), emitter, SseEmitter.event().name("version_changed").data(payload));
        } catch (IOException | IllegalStateException failure) {
            unsubscribeIfPresent(cleanVideoId, emitter);
            safeComplete(emitter);
        }
    }

    public void sendVersionChanged(SseEmitter emitter, long previousVersion, long currentVersion) {
        sendVersionChanged("", emitter, previousVersion, currentVersion);
    }

    /** Explicitly releases room/quota state if stream setup fails after subscribe(). */
    public void unsubscribeIfPresent(String videoId, SseEmitter emitter) {
        if (videoId == null || videoId.isBlank() || emitter == null) {
            return;
        }
        String cleanVideoId = videoId.trim();
        Room room = rooms.get(cleanVideoId);
        if (room != null) {
            unsubscribe(cleanVideoId, room, emitter);
        } else {
            unsubscribe(cleanVideoId, emitter);
        }
    }

    public static String eventId(Map<?, ?> item) {
        Object version = item.get("source_version");
        Object playback = item.get("playback_ms");
        Object danmu = item.get("danmu_id");
        return "v" + String.valueOf(version) + ":" + String.valueOf(playback) + ":" + String.valueOf(danmu);
    }

    private boolean sendEventSafely(
            String videoId,
            @Nullable Room room,
            SseEmitter emitter,
            SseEmitter.SseEventBuilder event) throws IOException {
        if (videoId.isEmpty()) {
            emitter.send(event);
            return true;
        }
        Subscription sub = room == null ? null : room.subscribers.get(emitter);
        if (sub == null) return false;
        synchronized (sub.sendLock()) {
            if (rooms.get(videoId) != room || room.subscribers.get(emitter) != sub) return false;
            emitter.send(event);
            return true;
        }
    }

    private boolean tryReserveGlobalSlot() {
        while (true) {
            int current = totalSubscribers.get();
            if (current >= maxTotalSubscribers) {
                return false;
            }
            if (totalSubscribers.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    private void releaseGlobalSlot() {
        totalSubscribers.updateAndGet(current -> Math.max(0, current - 1));
    }

    @PreDestroy
    public void shutdown() {
        for (Map.Entry<String, Room> entry : rooms.entrySet()) {
            Room room = entry.getValue();
            for (SseEmitter emitter : room.subscribers.keySet()) {
                Subscription removed = room.subscribers.remove(emitter);
                if (removed != null) {
                    room.subscriberCount.updateAndGet(current -> Math.max(0, current - 1));
                    releaseGlobalSlot();
                    if (removed.anonymous()) {
                        room.releaseAnonymousSlot();
                        if (removed.clientIp() != null) {
                            releaseAnonymousIp(removed.clientIp());
                        }
                    } else if (removed.viewerId() != null) {
                        room.releaseUserRoomSlot(removed.viewerId());
                        releaseAuthenticatedUser(removed.viewerId());
                    }
                    safeComplete(emitter);
                }
            }
            room.clearPending();
            room.userRoomCounts.clear();
        }
        rooms.clear();
        anonymousByIp.clear();
        authenticatedByUser.clear();
        totalSubscribers.set(0);
        if (fanoutExecutor != null) {
            fanoutExecutor.shutdown();
            try {
                if (!fanoutExecutor.awaitTermination(3, TimeUnit.SECONDS)) {
                    fanoutExecutor.shutdownNow();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                fanoutExecutor.shutdownNow();
            }
        }
    }

    private void unsubscribe(String videoId, SseEmitter emitter) {
        Room room = rooms.get(videoId);
        if (room != null) {
            unsubscribe(videoId, room, emitter);
        }
    }

    private void unsubscribe(String videoId, Room room, SseEmitter emitter) {
        Subscription removed = room.subscribers.remove(emitter);
        if (removed != null) {
            room.subscriberCount.updateAndGet(current -> Math.max(0, current - 1));
            releaseGlobalSlot();
            if (removed.anonymous()) {
                room.releaseAnonymousSlot();
                if (removed.clientIp() != null) {
                    releaseAnonymousIp(removed.clientIp());
                }
            } else if (removed.viewerId() != null) {
                room.releaseUserRoomSlot(removed.viewerId());
                releaseAuthenticatedUser(removed.viewerId());
            }
        }
        pruneIfEmpty(videoId, room);
    }

    private boolean tryReserveAuthenticatedUser(long userId) {
        AtomicBoolean reserved = new AtomicBoolean(false);
        authenticatedByUser.compute(userId, (ignored, existing) -> {
            int current = existing == null ? 0 : existing.get();
            if (current >= maxUserTotal) {
                return existing;
            }
            reserved.set(true);
            if (existing == null) {
                return new AtomicInteger(1);
            }
            existing.incrementAndGet();
            return existing;
        });
        return reserved.get();
    }

    private void releaseAuthenticatedUser(long userId) {
        authenticatedByUser.computeIfPresent(userId, (ignored, existing) -> {
            int next = existing.decrementAndGet();
            return next <= 0 ? null : existing;
        });
    }

    public int authenticatedUserConnectionCount(long userId) {
        AtomicInteger counter = authenticatedByUser.get(userId);
        return counter == null ? 0 : counter.get();
    }

    private boolean tryReserveAnonymousIp(String ipKey) {
        AtomicBoolean reserved = new AtomicBoolean(false);
        anonymousByIp.compute(ipKey, (ignored, existing) -> {
            int current = existing == null ? 0 : existing.get();
            if (current >= maxAnonymousPerIp) {
                return existing;
            }
            reserved.set(true);
            if (existing == null) {
                return new AtomicInteger(1);
            }
            existing.incrementAndGet();
            return existing;
        });
        return reserved.get();
    }

    private void releaseAnonymousIp(String ipKey) {
        anonymousByIp.computeIfPresent(ipKey, (ignored, existing) -> {
            int next = existing.decrementAndGet();
            return next <= 0 ? null : existing;
        });
    }

    private static String normalizeClientIp(@Nullable String clientIp) {
        if (clientIp == null || clientIp.isBlank()) {
            return "unknown";
        }
        String trimmed = clientIp.trim();
        return trimmed.length() > MAX_CLIENT_IP_LENGTH ? trimmed.substring(0, MAX_CLIENT_IP_LENGTH) : trimmed;
    }

    private void pruneIfEmpty(String videoId, Room room) {
        pruneIfEmpty(videoId, room, false);
    }

    private void pruneIfEmpty(String videoId, Room room, boolean discardPending) {
        rooms.computeIfPresent(videoId, (ignored, current) -> {
            if (current != room || current.subscriberCount.get() != 0 || !current.subscribers.isEmpty()) {
                return current;
            }
            if (!discardPending && current.pendingCount() > 0) return current;
            if (discardPending) current.clearPending();
            return null;
        });
    }

    private static void safeComplete(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (IllegalStateException ignored) {
            log.trace("danmu_sse_already_completed");
        }
    }

    private static Map<String, Object> sanitizePayload(Map<String, Object> raw) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                copy.put(entry.getKey(), entry.getValue());
            }
        }
        return Collections.unmodifiableMap(copy);
    }

    private static String validateVideoId(String videoId) {
        if (videoId == null || videoId.isBlank() || videoId.trim().length() > MAX_VIDEO_ID_LENGTH) {
            throw ApiError.missing();
        }
        return videoId.trim();
    }

    private record Subscription(boolean anonymous, @Nullable String clientIp, @Nullable Long viewerId,
                                Object sendLock, long sourceVersion) {}

    private static final class Room {
        final ConcurrentHashMap<SseEmitter, Subscription> subscribers = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, AtomicInteger> userRoomCounts = new ConcurrentHashMap<>();
        final AtomicInteger subscriberCount = new AtomicInteger(0);
        final AtomicInteger anonymousCount = new AtomicInteger(0);
        private final ArrayDeque<Map<String, Object>> pending = new ArrayDeque<>();
        final AtomicBoolean flushing = new AtomicBoolean(false);

        boolean tryReserveUserRoomSlot(long userId, int maxPerRoom) {
            AtomicBoolean reserved = new AtomicBoolean(false);
            userRoomCounts.compute(userId, (ignored, existing) -> {
                int current = existing == null ? 0 : existing.get();
                if (current >= maxPerRoom) {
                    return existing;
                }
                reserved.set(true);
                if (existing == null) {
                    return new AtomicInteger(1);
                }
                existing.incrementAndGet();
                return existing;
            });
            return reserved.get();
        }

        void releaseUserRoomSlot(long userId) {
            userRoomCounts.computeIfPresent(userId, (ignored, existing) -> {
                int next = existing.decrementAndGet();
                return next <= 0 ? null : existing;
            });
        }

        boolean tryReserveSlot(int maxSubscribers) {
            while (true) {
                int current = subscriberCount.get();
                if (current >= maxSubscribers) {
                    return false;
                }
                if (subscriberCount.compareAndSet(current, current + 1)) {
                    return true;
                }
            }
        }

        boolean tryReserveAnonymousSlot(int maxAnonymous) {
            while (true) {
                int current = anonymousCount.get();
                if (current >= maxAnonymous) {
                    return false;
                }
                if (anonymousCount.compareAndSet(current, current + 1)) {
                    return true;
                }
            }
        }

        void releaseAnonymousSlot() {
            anonymousCount.updateAndGet(current -> Math.max(0, current - 1));
        }

        synchronized int pendingCount() {
            return pending.size();
        }

        synchronized void clearPending() {
            pending.clear();
        }

        synchronized void discardThrough(long withdrawnVersion) {
            pending.removeIf(item -> item.get("source_version") instanceof Number version
                    && version.longValue() <= withdrawnVersion);
        }

        synchronized int enqueue(Map<String, Object> item, int maxPending) {
            if (pending.size() == maxPending) pending.removeFirst();
            pending.addLast(item);
            return pending.size();
        }

        synchronized List<Map<String, Object>> drain(int limit) {
            List<Map<String, Object>> drained = new ArrayList<>(Math.min(limit, pending.size()));
            while (drained.size() < limit && !pending.isEmpty()) {
                drained.add(pending.removeFirst());
            }
            return drained;
        }
    }
}
