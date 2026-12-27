package dev.pitayaflow.backend;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * PF-REPORT-01 A: fail at startup when the database session is not pinned to UTC.
 *
 * <p>{@link DbClock} can only be correct if the connection string carries the time-zone parameters,
 * and a connection string is the kind of thing that gets copied without them. The check runs once,
 * after the context (and Flyway) are up, and names the missing parameters in the error.
 */
@Component
final class DbTimeGuard {
    private final JdbcTemplate db;

    DbTimeGuard(JdbcTemplate db) {
        this.db = db;
    }

    @EventListener(ApplicationReadyEvent.class)
    void verifySessionZone() {
        DbClock.requireUtcSession(db);
    }
}
