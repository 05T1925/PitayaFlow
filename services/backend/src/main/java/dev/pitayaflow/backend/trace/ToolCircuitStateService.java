package dev.pitayaflow.backend.trace;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/** Persists consecutive tool failures across attempts, with a bounded local fallback for old schemas. */
@Service
public final class ToolCircuitStateService {
    private static final int MAX_FALLBACK_ENTRIES = 4096;
    private static final ConcurrentHashMap<Key, State> FALLBACK = new ConcurrentHashMap<>();
    @Nullable
    private final JdbcTemplate db;

    public ToolCircuitStateService(@Nullable JdbcTemplate db) {
        this.db = db;
    }

    public record State(
            String taskId,
            String toolName,
            long ownerId,
            int consecutiveFailures,
            int circuitThreshold,
            @Nullable String lastErrorCode,
            @Nullable Instant lastFailureAt,
            long stateVersion) {
        public boolean tripped() {
            return consecutiveFailures >= circuitThreshold;
        }
    }

    private record Key(String taskId, String toolName) {}

    public Optional<State> loadState(String taskId, String toolName) {
        Key key = key(taskId, toolName);
        if (db == null) return Optional.ofNullable(FALLBACK.get(key));
        try {
            var rows = db.queryForList(
                    "SELECT task_id, tool_name, owner_id, consecutive_failures, circuit_threshold, "
                            + "last_error_code, last_failure_at, state_version "
                            + "FROM pf_tool_failure_state WHERE task_id=? AND tool_name=?",
                    key.taskId(), key.toolName());
            if (rows.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(toState(rows.getFirst()));
        } catch (DataAccessException missingTable) {
            return Optional.ofNullable(FALLBACK.get(key));
        }
    }

    public State recordFailure(long ownerId, String taskId, String toolName, String errorCode, int threshold) {
        Key key = key(taskId, toolName);
        int safeThreshold = Math.max(1, threshold);
        String safeError = errorCode == null || errorCode.isBlank() ? "TOOL_ERROR" : errorCode.trim();
        if (db == null) return fallbackFailure(ownerId, key, safeError, safeThreshold);
        try {
            db.update(
                    "INSERT INTO pf_tool_failure_state(task_id, tool_name, owner_id, consecutive_failures, "
                            + "circuit_threshold, last_error_code, last_failure_at, state_version) "
                            + "VALUES(?,?,?,?,?,?,CURRENT_TIMESTAMP(3),1) "
                            + "ON DUPLICATE KEY UPDATE owner_id=VALUES(owner_id), "
                            + "consecutive_failures=consecutive_failures+1, circuit_threshold=VALUES(circuit_threshold), "
                            + "last_error_code=VALUES(last_error_code), last_failure_at=VALUES(last_failure_at), "
                            + "state_version=state_version+1",
                    key.taskId(), key.toolName(), ownerId, 1, safeThreshold, safeError);
            return loadState(key.taskId(), key.toolName()).orElseGet(
                    () -> fallbackFailure(ownerId, key, safeError, safeThreshold));
        } catch (DataAccessException missingTable) {
            return fallbackFailure(ownerId, key, safeError, safeThreshold);
        }
    }

    public State recordSuccess(String taskId, String toolName) {
        Key key = key(taskId, toolName);
        if (db == null) {
            FALLBACK.remove(key);
            return new State(key.taskId(), key.toolName(), 0L, 0, 1, null, null, 0L);
        }
        try {
            db.update(
                    "UPDATE pf_tool_failure_state SET consecutive_failures=0, last_error_code=NULL, "
                            + "last_failure_at=NULL, state_version=state_version+1 WHERE task_id=? AND tool_name=?",
                    key.taskId(), key.toolName());
            return loadState(key.taskId(), key.toolName()).orElseGet(
                    () -> new State(key.taskId(), key.toolName(), 0L, 0, 1, null, null, 0L));
        } catch (DataAccessException missingTable) {
            FALLBACK.remove(key);
        }
        return new State(key.taskId(), key.toolName(), 0L, 0, 1, null, null, 0L);
    }

    public boolean isTripped(String taskId, String toolName) {
        return loadState(taskId, toolName).map(State::tripped).orElse(false);
    }

    private State fallbackFailure(long ownerId, Key key, String errorCode, int threshold) {
        State next = FALLBACK.compute(key, (ignored, previous) -> {
            int count = previous == null ? 1 : previous.consecutiveFailures() + 1;
            long version = previous == null ? 1L : previous.stateVersion() + 1L;
            return new State(key.taskId(), key.toolName(), ownerId, count, threshold, errorCode, Instant.now(), version);
        });
        trimFallback();
        return next;
    }

    private void trimFallback() {
        if (FALLBACK.size() <= MAX_FALLBACK_ENTRIES) return;
        int remove = FALLBACK.size() - MAX_FALLBACK_ENTRIES;
        for (Key key : FALLBACK.keySet()) {
            FALLBACK.remove(key);
            if (--remove <= 0) return;
        }
    }

    private static State toState(Map<String, Object> row) {
        Object failureAt = row.get("last_failure_at");
        Instant instant = failureAt instanceof Timestamp timestamp
                ? timestamp.toInstant()
                : failureAt instanceof java.util.Date date ? date.toInstant() : null;
        return new State(
                String.valueOf(row.get("task_id")),
                String.valueOf(row.get("tool_name")),
                number(row.get("owner_id")),
                (int) number(row.get("consecutive_failures")),
                Math.max(1, (int) number(row.get("circuit_threshold"))),
                row.get("last_error_code") == null ? null : String.valueOf(row.get("last_error_code")),
                instant,
                number(row.get("state_version")));
    }

    private static long number(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    private static Key key(String taskId, String toolName) {
        String task = taskId == null ? "" : taskId.trim();
        String tool = toolName == null ? "" : toolName.trim();
        if (task.isEmpty() || task.length() > 64 || tool.isEmpty() || tool.length() > 64) {
            throw new IllegalArgumentException("taskId and toolName must be 1..64 characters");
        }
        return new Key(task, tool);
    }
}
