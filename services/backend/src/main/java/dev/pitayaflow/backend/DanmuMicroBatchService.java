package dev.pitayaflow.backend;

import dev.pitayaflow.backend.community.DanmuRoomBroadcaster;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** Queues high-concurrency danmu writes and applies them in deterministic video-ordered batches. */
@Service
public final class DanmuMicroBatchService {
    private static final int DEFAULT_BATCH_SIZE = 200;
    private static final int MAX_PENDING = 10_000;
    private static final long CALIBRATION_INTERVAL_NANOS = 2_000_000_000L;
    private static final int LEASE_SECONDS = 10;
    private static final java.util.regex.Pattern UUID_PATTERN = java.util.regex.Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final java.util.regex.Pattern COLOR_PATTERN = java.util.regex.Pattern.compile("^#[0-9a-fA-F]{6}$");
    private static final java.util.Set<String> MODES = java.util.Set.of("scroll", "top", "bottom");

    public record BatchEvent(long sourceVersion, long playbackMs, String text, String clientEventId,
            @Nullable String color, @Nullable String mode) {}

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    @Nullable
    private final DanmuRoomBroadcaster broadcaster;
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final AtomicLong pendingEstimate = new AtomicLong();
    private final AtomicLong lastCalibrationNanos = new AtomicLong();
    private final AtomicLong lastCalibrationEstimate = new AtomicLong();
    @Value("${pf.role:api}")
    private String role = "api";
    @Value("${pf.danmu.max-pending:10000}")
    private int maxPending = MAX_PENDING;

    @Autowired
    public DanmuMicroBatchService(
            JdbcTemplate db, TransactionTemplate transaction, @Nullable DanmuRoomBroadcaster broadcaster) {
        this.db = db;
        this.transaction = transaction;
        this.broadcaster = broadcaster;
    }

    public DanmuMicroBatchService(JdbcTemplate db, TransactionTemplate transaction) {
        this(db, transaction, null);
    }

    DanmuMicroBatchService(
            JdbcTemplate db, TransactionTemplate transaction, @Nullable DanmuRoomBroadcaster broadcaster, int maxPending) {
        this.db = db;
        this.transaction = transaction;
        this.broadcaster = broadcaster;
        this.maxPending = Math.max(1, maxPending);
    }

    /** Enqueues one idempotent event without taking the video statistics row lock. */
    public Map<String, Object> enqueue(
            String videoId,
            long senderId,
            long sourceVersion,
            long playbackMs,
            String text,
            String clientEventId,
            @Nullable String rawColor,
            @Nullable String rawMode) {
        return enqueueBatch(videoId, senderId, List.of(new BatchEvent(
                sourceVersion, playbackMs, text, clientEventId, rawColor, rawMode))).getFirst();
    }

    public List<Map<String, Object>> enqueueBatch(String videoId, long senderId, List<BatchEvent> events) {
        String cleanVideoId = requireVideoId(videoId);
        if (senderId <= 0 || events == null || events.isEmpty() || events.size() > 500) {
            throw ApiError.bad("invalid danmu event");
        }
        List<PreparedEvent> prepared = new ArrayList<>(events.size());
        Map<Long, Map<String, Object>> versions = new TreeMap<>();
        for (BatchEvent event : events) {
            if (event == null || event.sourceVersion() <= 0 || event.playbackMs() < 0) {
                throw ApiError.bad("invalid danmu event");
            }
            String cleanText = requireText(event.text());
            String eventId = requireEventId(event.clientEventId());
            String color = normalizeColor(event.color());
            String mode = normalizeMode(event.mode());
            prepared.add(new PreparedEvent(event.sourceVersion(), event.playbackMs(), cleanText, eventId, color, mode));
            versions.putIfAbsent(event.sourceVersion(), Map.of());
        }
        Map<Long, Map<String, Object>> videoByVersion = lookupVideoVersions(cleanVideoId, versions.keySet());
        for (PreparedEvent event : prepared) {
            Map<String, Object> video = videoByVersion.get(event.sourceVersion());
            if (video == null || !"PUBLISHED".equals(video.get("status"))) throw ApiError.missing();
            if (event.playbackMs() > ((Number) video.get("duration_ms")).longValue()) {
                throw ApiError.bad("invalid playback time");
            }
        }
        List<String> digests = prepared.stream().map(event -> digest(cleanVideoId, senderId, event.sourceVersion(),
                event.playbackMs(), event.text(), event.eventId(), event.color(), event.mode())).toList();
        AtomicInteger reserved = new AtomicInteger();
        try {
            return java.util.Objects.requireNonNull(transaction.execute(status -> enqueuePreparedBatch(
                    cleanVideoId, senderId, prepared, digests, reserved)));
        } catch (DuplicateKeyException concurrent) {
            releaseReservations(reserved.get());
            List<Map<String,Object>> replayed = new ArrayList<>(prepared.size());
            for (int i = 0; i < prepared.size(); i++) {
                PreparedEvent event = prepared.get(i);
                replayed.add(enqueuePrepared(cleanVideoId, senderId, event, digests.get(i)));
            }
            return replayed;
        } catch (RuntimeException failure) {
            releaseReservations(reserved.get());
            throw failure;
        }
    }

    private Map<String, Object> enqueuePrepared(
            String cleanVideoId, long senderId, PreparedEvent event, String digest) {
        try {
            Map<String, Object> result = transaction.execute(status -> insertOrReplay(
                    cleanVideoId, senderId, event.sourceVersion(), event.playbackMs(), event.text(), event.eventId(),
                    event.color(), event.mode(), digest));
            if (result == null) {
                throw new IllegalStateException("danmu ingest transaction returned null");
            }
            return result;
        } catch (DuplicateKeyException duplicate) {
            return replayOrConflict(cleanVideoId, senderId, event.eventId(), digest);
        }
    }

    private record PreparedEvent(long sourceVersion, long playbackMs, String text, String eventId, String color, String mode) {}

    private List<Map<String,Object>> enqueuePreparedBatch(String videoId, long senderId, List<PreparedEvent> events,
            List<String> digests, AtomicInteger reserved) {
        Map<String, Integer> firstByEventId = new LinkedHashMap<>();
        for (int i = 0; i < events.size(); i++) {
            Integer first = firstByEventId.putIfAbsent(events.get(i).eventId(), i);
            if (first != null && !digests.get(first).equals(digests.get(i))) {
                throw ApiError.conflict("clientEventId already used for a different danmu");
            }
        }
        List<String> uniqueEventIds = new ArrayList<>(firstByEventId.keySet());
        String placeholders = placeholders(uniqueEventIds.size());
        List<Object> args = new ArrayList<>(); args.add(videoId); args.add(senderId);
        args.addAll(uniqueEventIds);
        List<Map<String,Object>> existingRows = db.queryForList(
                "SELECT ingest_id,payload_digest,status,assigned_danmu_id,client_event_id FROM pf_danmu_ingest "
                        + "WHERE video_id=? AND sender_id=? AND client_event_id IN (" + placeholders + ")", args.toArray());
        Map<String,Map<String,Object>> existing = new HashMap<>();
        for (Map<String,Object> row : existingRows) existing.put(String.valueOf(row.get("client_event_id")), row);
        List<Object[]> inserts = new ArrayList<>();
        for (String eventId : uniqueEventIds) {
            int i = firstByEventId.get(eventId);
            PreparedEvent event = events.get(i); Map<String,Object> row = existing.get(eventId);
            if (row != null) {
                if (!digests.get(i).equals(String.valueOf(row.get("payload_digest")))) {
                    throw ApiError.conflict("clientEventId already used for a different danmu");
                }
                continue;
            }
            reservePendingSlot();
            reserved.incrementAndGet();
            inserts.add(new Object[] {videoId, senderId, event.eventId(), event.sourceVersion(), digests.get(i),
                    event.playbackMs(), event.text(), event.color(), event.mode()});
        }
        if (!inserts.isEmpty()) {
            db.batchUpdate(
                    "INSERT INTO pf_danmu_ingest(video_id,sender_id,client_event_id,source_version,payload_digest,playback_ms,text_content,color,mode,status) VALUES(?,?,?,?,?,?,?,?,?,'PENDING')",
                    inserts);
        }
        List<Object> lookup = new ArrayList<>(); lookup.add(videoId); lookup.add(senderId);
        lookup.addAll(uniqueEventIds);
        List<Map<String,Object>> rows = db.queryForList(
                "SELECT ingest_id,payload_digest,status,assigned_danmu_id,client_event_id FROM pf_danmu_ingest "
                        + "WHERE video_id=? AND sender_id=? AND client_event_id IN (" + placeholders + ")", lookup.toArray());
        Map<String,Map<String,Object>> byId = new HashMap<>();
        for (Map<String,Object> row : rows) byId.put(String.valueOf(row.get("client_event_id")), row);
        List<Map<String,Object>> out = new ArrayList<>(events.size());
        for (int i = 0; i < events.size(); i++) {
            Map<String,Object> row = byId.get(events.get(i).eventId());
            if (row == null) throw new IllegalStateException("danmu ingest row missing after batch insert");
            out.add(replay(row, videoId, senderId, events.get(i).eventId(), digests.get(i)));
        }
        return out;
    }

    private void releaseReservations(int count) {
        if (count > 0) {
            pendingEstimate.updateAndGet(value -> Math.max(0L, value - count));
        }
    }

    /** Claims and applies one batch. The broadcaster is called only after the transaction commits. */
    public int flushPendingBatch(int maxBatchSize) {
        int batchSize = Math.clamp(maxBatchSize <= 0 ? DEFAULT_BATCH_SIZE : maxBatchSize, 1, DEFAULT_BATCH_SIZE * 4);
        List<Map<String, Object>> broadcasts = new ArrayList<>();
        Integer applied = transaction.execute(status -> applyBatch(batchSize, broadcasts));
        int count = applied == null ? 0 : applied;
        if (count > 0) {
            pendingEstimate.updateAndGet(value -> Math.max(0L, value - count));
            lastCalibrationEstimate.updateAndGet(value -> Math.max(0L, value - count));
        }
        for (Map<String, Object> payload : broadcasts) {
            if (broadcaster != null) {
                broadcaster.publish(String.valueOf(payload.get("video_id")), payload);
            }
        }
        return count;
    }

    @Scheduled(fixedDelay = 25)
    public void scheduledFlush() {
        if (!"api".equalsIgnoreCase(role) && !"all".equalsIgnoreCase(role)) {
            return;
        }
        flushPendingBatch(DEFAULT_BATCH_SIZE);
    }

    /** Refreshes the in-memory estimate for maintenance and tests that write directly to the table. */
    public long refreshPendingEstimate() {
        long exact = countPending();
        pendingEstimate.set(exact);
        lastCalibrationEstimate.set(exact);
        lastCalibrationNanos.set(System.nanoTime());
        return exact;
    }

    @PreDestroy
    public void stop() {
        if (!stopping.compareAndSet(false, true)) {
            return;
        }
        for (int attempt = 0; attempt < 100; attempt++) {
            int drained = flushPendingBatch(DEFAULT_BATCH_SIZE);
            if (drained == 0) {
                break;
            }
        }
    }

    private Map<String, Object> insertOrReplay(
            String videoId, long senderId, long sourceVersion, long playbackMs, String text,
            String eventId, String color, String mode, String digest) {
        List<Map<String, Object>> existing = db.queryForList(
                "SELECT ingest_id,payload_digest,status,assigned_danmu_id FROM pf_danmu_ingest "
                        + "WHERE video_id=? AND sender_id=? AND client_event_id=?",
                videoId, senderId, eventId);
        if (!existing.isEmpty()) {
            return replay(existing.getFirst(), videoId, senderId, eventId, digest);
        }
        reservePendingSlot();
        boolean inserted = false;
        try {
            db.update(
                    "INSERT INTO pf_danmu_ingest(video_id,sender_id,client_event_id,source_version,payload_digest,"
                            + "playback_ms,text_content,color,mode,status) VALUES(?,?,?,?,?,?,?,?,?,'PENDING')",
                    videoId, senderId, eventId, sourceVersion, digest, playbackMs, text, color, mode);
            Long ingestId = db.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            inserted = true;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ingest_id", ingestId);
            out.put("video_id", videoId);
            out.put("sender_id", senderId);
            out.put("client_event_id", eventId);
            out.put("status", "PENDING");
            return out;
        } finally {
            if (!inserted) {
                pendingEstimate.updateAndGet(value -> Math.max(0L, value - 1));
            }
        }
    }

    private Map<String, Object> replayOrConflict(String videoId, long senderId, String eventId, String digest) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT ingest_id,payload_digest,status,assigned_danmu_id FROM pf_danmu_ingest "
                        + "WHERE video_id=? AND sender_id=? AND client_event_id=?",
                videoId, senderId, eventId);
        if (rows.isEmpty()) {
            throw new IllegalStateException("danmu ingest duplicate without persisted row");
        }
        return replay(rows.getFirst(), videoId, senderId, eventId, digest);
    }

    private Map<String, Object> replay(Map<String, Object> row, String videoId, long senderId, String eventId, String digest) {
        if (!digest.equals(String.valueOf(row.get("payload_digest")))) {
            throw ApiError.conflict("clientEventId already used for a different danmu");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ingest_id", row.get("ingest_id"));
        out.put("video_id", videoId);
        out.put("sender_id", senderId);
        out.put("client_event_id", eventId);
        out.put("status", row.get("status"));
        if (row.get("assigned_danmu_id") != null) {
            out.put("danmu_id", row.get("assigned_danmu_id"));
        }
        return out;
    }

    private int applyBatch(int batchSize, List<Map<String, Object>> broadcasts) {
        List<Map<String, Object>> claimed = db.queryForList(
                "SELECT ingest_id,video_id,sender_id,client_event_id,source_version,payload_digest,playback_ms,"
                + "text_content,color,mode FROM pf_danmu_ingest WHERE (status='PENDING' "
                        + "OR (status='PROCESSING' AND lease_until<NOW(3))) "
                        + "AND (lease_until IS NULL OR lease_until<NOW(3)) ORDER BY ingest_id "
                        + "LIMIT ? FOR UPDATE SKIP LOCKED",
                batchSize);
        if (claimed.isEmpty()) {
            return 0;
        }
        db.update("UPDATE pf_danmu_ingest SET status='PROCESSING',attempts=attempts+1,"
                        + "lease_until=DATE_ADD(NOW(3),INTERVAL ? SECOND) WHERE ingest_id IN ("
                        + placeholders(claimed.size()) + ")",
                leaseSecondsAndIds(claimed));
        Map<String, List<Map<String, Object>>> byVideo = new TreeMap<>();
        for (Map<String, Object> row : claimed) {
            byVideo.computeIfAbsent(String.valueOf(row.get("video_id")), ignored -> new ArrayList<>()).add(row);
        }
        int applied = 0;
        // Direct sends and deletions already lock stats before touching the publication and danmu.
        // Take the same locks in video order before any shared video locks or inserts in this batch.
        db.queryForList("SELECT video_id FROM pf_video_stats FORCE INDEX (PRIMARY) WHERE video_id IN ("
                + placeholders(byVideo.size()) + ") ORDER BY video_id FOR UPDATE", String.class, byVideo.keySet().toArray());
        Map<String, Map<String, Object>> currentVideos = lookupVideos(byVideo.keySet());
        for (Map.Entry<String, List<Map<String, Object>>> entry : byVideo.entrySet()) {
            List<Map<String, Object>> rows = entry.getValue();
            Map<String, Object> currentVideo = currentVideos.get(entry.getKey());
            if (currentVideo == null || !"PUBLISHED".equals(currentVideo.get("status"))) {
                markStaleDropped(rows);
                applied += rows.size();
                continue;
            }
            List<Map<String, Object>> validRows = new ArrayList<>();
            List<Map<String, Object>> staleRows = new ArrayList<>();
            long currentVersion = ((Number) currentVideo.get("source_version")).longValue();
            for (Map<String, Object> row : rows) {
                if (((Number) row.get("source_version")).longValue() == currentVersion) validRows.add(row);
                else staleRows.add(row);
            }
            if (!staleRows.isEmpty()) {
                markStaleDropped(staleRows);
                applied += staleRows.size();
            }
            rows = validRows;
            if (rows.isEmpty()) continue;
            rows.sort(Comparator.comparingLong(row -> ((Number) row.get("ingest_id")).longValue()));
            List<Object[]> values = rows.stream().map(row -> new Object[] {
                row.get("video_id"), row.get("source_version"), row.get("sender_id"), row.get("playback_ms"),
                row.get("text_content"), row.get("color"), row.get("mode"), row.get("client_event_id")
            }).toList();
            int[] insertedCounts = db.batchUpdate("INSERT IGNORE INTO pf_video_danmu(video_id,source_version,sender_id,playback_ms,"
                    + "text_content,color,mode,client_event_id) VALUES(?,?,?,?,?,?,?,?)", values);
            List<Object> lookupArgs = new ArrayList<>(rows.size() + 1);
            lookupArgs.add(entry.getKey());
            for (Map<String, Object> row : rows) {
                lookupArgs.add(row.get("client_event_id"));
            }
            List<Map<String, Object>> idRows = db.queryForList(
                    "SELECT id,sender_id,client_event_id FROM pf_video_danmu WHERE video_id=? AND client_event_id IN ("
                            + placeholders(rows.size()) + ")",
                    lookupArgs.toArray());
            Map<String, Long> danmuIdByKey = new HashMap<>(idRows.size() * 2);
            for (Map<String, Object> idRow : idRows) {
                if (idRow.get("id") != null) {
                    danmuIdByKey.put(idRow.get("sender_id") + ":" + idRow.get("client_event_id"),
                            ((Number) idRow.get("id")).longValue());
                }
            }
            int delta = 0;
            List<Object[]> markAppliedArgs = new ArrayList<>(rows.size());
            for (int i = 0; i < rows.size(); i++) {
                Map<String, Object> row = rows.get(i);
                Long danmuId = danmuIdByKey.get(row.get("sender_id") + ":" + row.get("client_event_id"));
                if (danmuId == null) {
                    throw new IllegalStateException("danmu row missing after micro-batch insert");
                }
                markAppliedArgs.add(new Object[] {danmuId, row.get("ingest_id")});
                if (insertedCounts != null && i < insertedCounts.length && insertedCounts[i] > 0) {
                    delta++;
                }
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("danmu_id", danmuId);
                payload.put("video_id", row.get("video_id"));
                payload.put("source_version", row.get("source_version"));
                payload.put("sender_id", row.get("sender_id"));
                payload.put("playback_ms", row.get("playback_ms"));
                payload.put("text", row.get("text_content"));
                payload.put("color", row.get("color"));
                payload.put("mode", row.get("mode"));
                if (insertedCounts != null && i < insertedCounts.length && insertedCounts[i] > 0) {
                    broadcasts.add(payload);
                }
                applied++;
            }
            int[] markedCounts = db.batchUpdate("UPDATE pf_danmu_ingest SET status='APPLIED',assigned_danmu_id=?,"
                    + "applied_at=NOW(3),lease_until=NULL WHERE ingest_id=? AND status='PROCESSING'", markAppliedArgs);
            for (int m : markedCounts) {
                if (m != 1) {
                    throw new IllegalStateException("danmu ingest state changed during apply");
                }
            }
            if (delta > 0) {
                if (db.update("UPDATE pf_video_stats SET danmu_count=(SELECT COUNT(*) FROM pf_video_danmu WHERE video_id=?),"
                        + "danmu_revision=danmu_revision+1 WHERE video_id=?", entry.getKey(), entry.getKey()) != 1) {
                    throw new IllegalStateException("video stats row missing during danmu micro-batch");
                }
                db.update("INSERT INTO pf_video_daily_stats(video_id,stat_date,danmu_count) VALUES(?,CURRENT_DATE(),?) "
                        + "ON DUPLICATE KEY UPDATE danmu_count=danmu_count+VALUES(danmu_count)", entry.getKey(), delta);
            }
        }
        return applied;
    }

    private Map<String, Object> lookupVideo(String videoId) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT status,source_version,duration_ms FROM pf_public_video WHERE id=?", videoId);
        if (rows.size() != 1) {
            throw ApiError.missing();
        }
        return rows.getFirst();
    }

    private Map<Long, Map<String, Object>> lookupVideoVersions(String videoId, Set<Long> versions) {
        Map<Long, Map<String, Object>> out = new TreeMap<>();
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT status,source_version,duration_ms FROM pf_public_video WHERE id=?", videoId);
        if (rows.size() != 1) throw ApiError.missing();
        Map<String, Object> row = rows.getFirst();
        long version = ((Number) row.get("source_version")).longValue();
        for (Long requested : versions) {
            if (requested == version) {
                out.put(requested, row);
            }
        }
        return out;
    }

    private Map<String, Map<String, Object>> lookupVideos(Set<String> videoIds) {
        if (videoIds.isEmpty()) return Map.of();
        Map<String, Map<String, Object>> out = new HashMap<>();
        for (String videoId : new TreeSet<>(videoIds)) {
            List<Map<String,Object>> rows = db.queryForList(
                    "SELECT id,status,source_version,duration_ms FROM pf_public_video WHERE id=? FOR SHARE", videoId);
            if (!rows.isEmpty()) out.put(videoId, rows.getFirst());
        }
        return out;
    }

    private void markStaleDropped(List<Map<String, Object>> rows) {
        if (rows.isEmpty()) return;
        db.batchUpdate("UPDATE pf_danmu_ingest SET status='STALE_DROPPED',lease_until=NULL,applied_at=NOW(3) "
                        + "WHERE ingest_id=? AND status='PROCESSING'",
                rows, rows.size(), (ps, row) -> ps.setObject(1, row.get("ingest_id")));
    }

    private int countPending() {
        Integer count = db.queryForObject(
                "SELECT COUNT(*) FROM pf_danmu_ingest WHERE status IN ('PENDING','PROCESSING')", Integer.class);
        return count == null ? 0 : count;
    }

    private void reservePendingSlot() {
        long now = System.nanoTime();
        long estimate = pendingEstimate.get();
        long nearThreshold = (maxPending * 4L) / 5L;
        if (lastCalibrationNanos.get() == 0L
                || now - lastCalibrationNanos.get() >= CALIBRATION_INTERVAL_NANOS
                || (estimate >= nearThreshold && lastCalibrationEstimate.get() < nearThreshold)) {
            estimate = refreshPendingEstimate();
        }
        while (true) {
            estimate = pendingEstimate.get();
            if (estimate >= maxPending) {
                long exact = countPending();
                lastCalibrationNanos.set(System.nanoTime());
                lastCalibrationEstimate.set(exact);
                if (exact >= maxPending) {
                    pendingEstimate.set(exact);
                    throw ApiError.tooManyRequests("danmu ingest queue is full");
                }
                pendingEstimate.compareAndSet(estimate, exact);
                continue;
            }
            if (pendingEstimate.compareAndSet(estimate, estimate + 1L)) {
                return;
            }
        }
    }

    private static Object[] leaseSecondsAndIds(List<Map<String, Object>> rows) {
        Object[] args = new Object[rows.size() + 1];
        args[0] = LEASE_SECONDS;
        for (int i = 0; i < rows.size(); i++) {
            args[i + 1] = rows.get(i).get("ingest_id");
        }
        return args;
    }

    private static String placeholders(int count) {
        return String.join(",", java.util.Collections.nCopies(count, "?"));
    }

    private static String requireVideoId(String raw) {
        if (raw == null || raw.isBlank() || raw.strip().length() > 36) {
            throw ApiError.missing();
        }
        return raw.strip();
    }

    private static String requireText(String raw) {
        if (raw == null || raw.isBlank() || raw.strip().length() > 160) {
            throw ApiError.bad("invalid danmu text");
        }
        return raw.strip();
    }

    private static String requireEventId(String raw) {
        if (raw == null || !UUID_PATTERN.matcher(raw).matches()) {
            throw ApiError.bad("clientEventId must be a UUID");
        }
        return raw.toLowerCase(Locale.ROOT);
    }

    private static String normalizeColor(@Nullable String raw) {
        return raw == null || raw.isBlank() || !COLOR_PATTERN.matcher(raw.strip()).matches()
                ? "#FFFFFF" : raw.strip().toUpperCase(Locale.ROOT);
    }

    private static String normalizeMode(@Nullable String raw) {
        String mode = raw == null || raw.isBlank() ? "scroll" : raw.strip().toLowerCase(Locale.ROOT);
        return MODES.contains(mode) ? mode : "scroll";
    }

    private static String digest(String videoId, long senderId, long sourceVersion, long playbackMs, String text,
            String eventId, String color, String mode) {
        String value = String.join("|", videoId, String.valueOf(senderId), String.valueOf(sourceVersion),
                String.valueOf(playbackMs), text, eventId, color, mode);
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(64);
            for (byte item : bytes) {
                out.append(String.format(Locale.ROOT, "%02x", item));
            }
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }
}
