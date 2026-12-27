package dev.pitayaflow.backend;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * PF-REPORT-01 A: the one place where a database time becomes a number the API can send.
 *
 * <p>Before this class, {@code QuestionReviewService} called {@code Timestamp#getTime()} from three
 * places and assumed the answer was the real instant. It is only the real instant when the driver
 * and the server agree on the zone: MySQL stores {@code TIMESTAMP} as UTC and converts it to the
 * <em>session</em> zone on read, while the driver converts that wall clock to epoch millis using
 * <em>its own</em> idea of the zone. With a UTC server (the container default) and a
 * {@code Asia/Shanghai} JVM, the driver treated 10:31 UTC as 10:31 local, so every stored instant
 * came back eight hours early and the waiting screen said "已用 28801 秒".
 *
 * <p>Two things follow, and both live here:
 * <ul>
 *   <li>{@link #REQUIRED_URL_PARAMS} pins the driver and the session to UTC. It goes into every
 *       connection string, and {@link #requireUtcSession} refuses to start the process when a
 *       connection string forgot it.</li>
 *   <li>{@link #epochMillis} is the single conversion used by the API. Nothing subtracts an offset,
 *       and the web client has no compensation of its own.</li>
 * </ul>
 */
final class DbClock {
    /** Session zone the driver is told to force; also what every connection string must produce. */
    static final String SESSION_ZONE = "+00:00";
    /** Query parameters that make {@link #SESSION_ZONE} true for both the driver and the server. */
    static final String REQUIRED_URL_PARAMS = "connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";

    private DbClock() {}

    /**
     * Epoch millis of a stored timestamp, or {@code null} when the column was null.
     *
     * <p>{@code Timestamp#getTime()} is correct only because the connection pinned the session zone
     * to UTC; {@link #requireUtcSession} is what makes that true rather than hopeful. A
     * {@link LocalDateTime} is accepted for callers that read a zone-less column, and is interpreted
     * as UTC because that is what the pinned session stores.
     */
    static Long epochMillis(Object value) {
        if (value instanceof Timestamp stamp) return stamp.getTime();
        if (value instanceof LocalDateTime local) return local.toInstant(ZoneOffset.UTC).toEpochMilli();
        return null;
    }

    /**
     * Refuse to run against a session that is not UTC.
     *
     * <p>This is the guard behind the whole class: a missing {@code connectionTimeZone} parameter
     * cannot be noticed by reading the code, because the offset depends on the deployment's server
     * zone (UTC in the container, the host zone in a local {@code mysqld}). Failing at startup with
     * the parameter name in the message is cheaper than a user seeing an eight-hour timer.
     *
     * @throws IllegalStateException when {@code @@session.time_zone} is not {@code +00:00}
     */
    static void requireUtcSession(JdbcTemplate db) {
        String zone = db.queryForObject("SELECT @@session.time_zone", String.class);
        if (SESSION_ZONE.equals(zone)) return;
        throw new IllegalStateException("PF-DB-ZONE 数据库会话时区是 " + zone + "，必须是 " + SESSION_ZONE
                + "；连接串缺少 " + REQUIRED_URL_PARAMS + "（缺了它，数据库时间会按 JVM 时区解释，界面会出现 8 小时误差）");
    }
}
