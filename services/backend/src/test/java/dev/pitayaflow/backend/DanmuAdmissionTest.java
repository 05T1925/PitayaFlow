package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class DanmuAdmissionTest {
    @Test void saturatedVideoDoesNotOccupyAnotherRoomAndFailureReleasesThePermit() throws Exception {
        var admission = new DanmuAdmission();
        var entered = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(6);
        try {
            for (int n = 0; n < 4; n++) {
                pool.submit(() -> admission.submit("busy", () -> {
                    entered.countDown();
                    try {
                        return release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException stop) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }));
            }
            assertTrue(entered.await(4, TimeUnit.SECONDS));
            var waiting = new CountDownLatch(1);
            var queued = pool.submit(() -> {
                waiting.countDown();
                return admission.submit("busy", () -> "delivered");
            });
            assertTrue(waiting.await(2, TimeUnit.SECONDS));
            assertEquals("available", pool.submit(() -> admission.submit("other", () -> "available"))
                    .get(2, TimeUnit.SECONDS));
            assertFalse(queued.isDone());
            release.countDown();
            assertEquals("delivered", queued.get(4, TimeUnit.SECONDS));
            for (int n = 0; n < 5; n++) {
                assertThrows(IllegalStateException.class, () -> admission.submit("busy", () -> {
                    throw new IllegalStateException("transaction failed");
                }));
            }
            assertTrue(admission.submit("busy", () -> Boolean.TRUE).booleanValue());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test void interruptedWaitRefusesBeforeRunningTheTransaction() {
        var admission = new DanmuAdmission();
        Thread.currentThread().interrupt();
        try {
            ApiError error = assertThrows(ApiError.class, () -> admission.submit("busy", () -> "unexpected"));
            assertEquals(503, error.getStatusCode().value());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
}
