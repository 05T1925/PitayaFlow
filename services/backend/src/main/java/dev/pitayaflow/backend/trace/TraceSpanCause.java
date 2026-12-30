package dev.pitayaflow.backend.trace;

import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.lang.Nullable;

/** Structural cancellation metadata shared by trace ingestion and historical DAG reads. */
public final class TraceSpanCause {
    private static final Set<String> REASONS = Set.of(
            "CIRCUIT_OPEN", "BUDGET_EXHAUSTED", "USER_CANCELLED", "OUT_OF_SCOPE", "NOT_EXECUTED");
    private static final Pattern BLOCKER = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private TraceSpanCause() {}

    public static boolean isReason(@Nullable String value) {
        return value != null && REASONS.contains(value);
    }

    public static boolean isBlocker(@Nullable String value) {
        return value != null && BLOCKER.matcher(value).matches();
    }

    public static boolean isLegacyCode(@Nullable String value) {
        if (value == null) return false;
        int split = value.indexOf(':');
        return split < 0 ? isReason(value) : isReason(value.substring(0, split)) && isBlocker(value.substring(split + 1));
    }
}
