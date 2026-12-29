package dev.pitayaflow.backend;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * One video's writes already serialize on the stats row. Keep excess callers outside the
 * connection pool, leaving room for publication and other videos. This is local backpressure,
 * never the authority for cross-process rate limits, idempotency, ownership or version checks.
 */
final class DanmuAdmission {
    private static final class Room {
        final Semaphore permits = new Semaphore(4, true);
        int users; // accessed only within compute for this key
    }

    private final ConcurrentHashMap<String, Room> rooms = new ConcurrentHashMap<>();

    <T> T submit(String videoId, Supplier<T> work) {
        Room room = rooms.compute(videoId, (key, current) -> {
            Room bound = current == null ? new Room() : current;
            bound.users++;
            return bound;
        });
        boolean acquired = false;
        try {
            acquired = room.permits.tryAcquire(8, TimeUnit.SECONDS);
            if (!acquired) throw ApiError.serviceUnavailable("DANMU_BUSY");
            return work.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw ApiError.serviceUnavailable("DANMU_BUSY");
        } finally {
            if (acquired) room.permits.release();
            rooms.compute(videoId, (key, current) -> --room.users == 0 ? null : room);
        }
    }
}
