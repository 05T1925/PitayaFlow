package dev.pitayaflow.backend;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import org.springframework.lang.Nullable;

/** Formats database and in-memory timestamp values uniformly as ISO-8601 UTC instants. */
public final class UtcTimestamps {
    private static final DateTimeFormatter SQL_DATETIME = new DateTimeFormatterBuilder()
            .appendPattern("yyyy-MM-dd['T'][' ']HH:mm:ss")
            .optionalStart()
            .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
            .optionalEnd()
            .toFormatter();

    private UtcTimestamps() {}

    @Nullable
    public static String format(@Nullable Object value) {
        if (value == null) return null;
        if (value instanceof Instant instant) return instant.toString();
        if (value instanceof Timestamp ts) return ts.toInstant().toString();
        if (value instanceof LocalDateTime ldt) return ldt.toInstant(ZoneOffset.UTC).toString();
        if (value instanceof OffsetDateTime odt) return odt.toInstant().toString();
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) return null;
        try {
            return Instant.parse(text).toString();
        } catch (Exception ignored) {
            return parseSqlDateTime(text);
        }
    }

    private static String parseSqlDateTime(String text) {
        try {
            return LocalDateTime.parse(text, SQL_DATETIME).toInstant(ZoneOffset.UTC).toString();
        } catch (Exception ignored) {
            return text;
        }
    }
}
