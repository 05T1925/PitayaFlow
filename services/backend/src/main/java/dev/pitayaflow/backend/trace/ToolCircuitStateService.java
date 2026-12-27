package dev.pitayaflow.backend.trace;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/** Persists fenced tool outcomes while keeping parameter corrections separate from execution failures. */
@Service
public final class ToolCircuitStateService {
    private static final int MAX_FALLBACK_ENTRIES = 4096;
    private static final int DEFAULT_PARAM_CORRECTION_LIMIT = 5;
    private static final ConcurrentHashMap<Key, State> FALLBACK = new ConcurrentHashMap<>();
    @Nullable
    private final JdbcTemplate db;

    public ToolCircuitStateService(@Nullable JdbcTemplate db) {
        this.db = db;
    }

    public enum FailureClass {
        EXECUTION_FAILURE,
        PARAM_CORRECTION,
        POLICY_DENIAL,
        CANCELLED
    }

    public record State(
            String taskId,
            String toolName,
            long ownerId,
            int consecutiveFailures,
            int circuitThreshold,
            @Nullable String lastErrorCode,
            @Nullable Instant lastFailureAt,
            long stateVersion,
            String attemptId,
            String batchId,
            long eventSeq,
            FailureClass failureClass,
            int paramCorrectionCount) {
        /** Compatibility constructor for callers that only know the pre-S16 state shape. */
        public State(
                String taskId,
                String toolName,
                long ownerId,
                int consecutiveFailures,
                int circuitThreshold,
                @Nullable String lastErrorCode,
                @Nullable Instant lastFailureAt,
                long stateVersion) {
            this(taskId, toolName, ownerId, consecutiveFailures, circuitThreshold, lastErrorCode, lastFailureAt,
                    stateVersion, "", "", 0L, FailureClass.EXECUTION_FAILURE, 0);
        }

        public boolean tripped() {
            return consecutiveFailures >= circuitThreshold;
        }

        public boolean paramCorrectionExhausted(int limit) {
            return paramCorrectionCount >= Math.max(1, limit);
        }
    }

    public record Outcome(boolean applied, State state) {}

    private record Key(String taskId, String toolName) {}

    public Optional<State> loadState(String taskId, String toolName) {
        Key key = key(taskId, toolName);
        if (db == null) {
            return Optional.ofNullable(FALLBACK.get(key));
        }
        try {
            var rows = db.queryForList(
                    "SELECT task_id, tool_name, owner_id, consecutive_failures, circuit_threshold, "
                            + "last_error_code, last_failure_at, state_version, attempt_id, batch_id, event_seq, "
                            + "failure_class, param_correction_count FROM pf_tool_failure_state "
                            + "WHERE task_id=? AND tool_name=?",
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
        return recordOutcome(ownerId, taskId, toolName, "", "", 0L, FailureClass.EXECUTION_FAILURE, null,
                errorCode, threshold).state();
    }

    public Outcome recordOutcome(
            long ownerId,
            String taskId,
            String toolName,
            String attemptId,
            String batchId,
            long eventSeq,
            FailureClass failureClass,
            @Nullable Long expectedVersion) {
        return recordOutcome(ownerId, taskId, toolName, attemptId, batchId, eventSeq, failureClass, expectedVersion,
                failureClass.name(), 3);
    }

    public Outcome recordOutcome(
            long ownerId,
            String taskId,
            String toolName,
            String attemptId,
            String batchId,
            long eventSeq,
            FailureClass failureClass,
            @Nullable Long expectedVersion,
            String errorCode,
            int threshold) {
        if (failureClass == null) {
            throw new IllegalArgumentException("failureClass is required");
        }
        Key key = key(taskId, toolName);
        String safeAttempt = cleanToken(attemptId);
        String safeBatch = cleanToken(batchId);
        int safeThreshold = Math.max(1, threshold);
        String safeError = errorCode == null || errorCode.isBlank() ? failureClass.name() : errorCode.trim();
        if (eventSeq < 0) {
            throw new IllegalArgumentException("eventSeq must be non-negative");
        }
        if (db == null) {
            State current = FALLBACK.get(key);
            if (current == null && expectedVersion != null && expectedVersion != 0L) {
                return new Outcome(false,
                        new State(key.taskId(), key.toolName(), ownerId, 0, safeThreshold, null, null, 0L));
            }
            if (current != null && !accepts(current, safeAttempt, eventSeq, expectedVersion)) {
                return new Outcome(false, current);
            }
            State next = nextState(current, ownerId, key, safeAttempt, safeBatch, eventSeq, failureClass, safeError,
                    safeThreshold);
            FALLBACK.put(key, next);
            trimFallback();
            return new Outcome(true, next);
        }
        try {
            State current = loadState(key.taskId(), key.toolName()).orElse(null);
            if (current == null && expectedVersion != null && expectedVersion != 0L) {
                return new Outcome(false,
                        new State(key.taskId(), key.toolName(), ownerId, 0, safeThreshold, null, null, 0L));
            }
            if (current != null && !accepts(current, safeAttempt, eventSeq, expectedVersion)) {
                return new Outcome(false, current);
            }
            int changed;
            if (current == null) {
                try {
                    changed = db.update(
                            "INSERT INTO pf_tool_failure_state(task_id,tool_name,owner_id,consecutive_failures,"
                                    + "circuit_threshold,last_error_code,last_failure_at,state_version,session_key,"
                                    + "attempt_id,batch_id,event_seq,failure_class,param_correction_count) "
                                    + "VALUES(?,?,?,CASE WHEN ?='EXECUTION_FAILURE' THEN 1 ELSE 0 END,?,?,"
                                    + "CURRENT_TIMESTAMP(3),1,?,?,?,?,?,CASE WHEN ?='PARAM_CORRECTION' THEN 1 ELSE 0 END)",
                            key.taskId(), key.toolName(), ownerId, failureClass.name(), safeThreshold, safeError,
                            key.taskId(), safeAttempt, safeBatch, eventSeq, failureClass.name(), failureClass.name());
                } catch (DataAccessException duplicateOrOldSchema) {
                    State latest = loadState(key.taskId(), key.toolName()).orElse(null);
                    if (latest == null) {
                        throw duplicateOrOldSchema;
                    }
                    return new Outcome(false, latest);
                }
            } else {
                changed = db.update(
                        "UPDATE pf_tool_failure_state SET owner_id=?, "
                                + "consecutive_failures=CASE WHEN ?='EXECUTION_FAILURE' THEN consecutive_failures+1 ELSE consecutive_failures END, "
                                + "circuit_threshold=?, last_error_code=?, last_failure_at=CURRENT_TIMESTAMP(3), "
                                + "attempt_id=?, batch_id=?, event_seq=?, failure_class=?, "
                                + "param_correction_count=CASE WHEN ?='PARAM_CORRECTION' THEN param_correction_count+1 ELSE param_correction_count END, "
                                + "state_version=state_version+1 WHERE task_id=? AND tool_name=? AND state_version=?",
                        ownerId, failureClass.name(), safeThreshold, safeError, safeAttempt, safeBatch, eventSeq,
                        failureClass.name(), failureClass.name(), key.taskId(), key.toolName(), current.stateVersion());
            }
            State saved = loadState(key.taskId(), key.toolName()).orElse(null);
            if (changed != 1 || saved == null) {
                State latest = saved == null ? current : saved;
                if (latest == null) {
                    latest = new State(key.taskId(), key.toolName(), ownerId, 0, safeThreshold, null, null, 0L);
                }
                return new Outcome(false, latest);
            }
            return new Outcome(true, saved);
        } catch (DataAccessException missingTable) {
            State current = FALLBACK.get(key);
            if (current != null && !accepts(current, safeAttempt, eventSeq, expectedVersion)) {
                return new Outcome(false, current);
            }
            State next = nextState(current, ownerId, key, safeAttempt, safeBatch, eventSeq, failureClass, safeError,
                    safeThreshold);
            FALLBACK.put(key, next);
            trimFallback();
            return new Outcome(true, next);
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
                    "UPDATE pf_tool_failure_state SET consecutive_failures=0, param_correction_count=0, "
                            + "last_error_code=NULL, last_failure_at=NULL, failure_class='EXECUTION_FAILURE', "
                            + "state_version=state_version+1 WHERE task_id=? AND tool_name=?",
                    key.taskId(), key.toolName());
            return loadState(key.taskId(), key.toolName()).orElseGet(
                    () -> new State(key.taskId(), key.toolName(), 0L, 0, 1, null, null, 0L));
        } catch (DataAccessException missingTable) {
            FALLBACK.remove(key);
            return new State(key.taskId(), key.toolName(), 0L, 0, 1, null, null, 0L);
        }
    }

    public boolean isTripped(String taskId, String toolName) {
        return loadState(taskId, toolName).map(State::tripped).orElse(false);
    }

    public boolean isParamCorrectionExhausted(String taskId, String toolName) {
        return isParamCorrectionExhausted(taskId, toolName, DEFAULT_PARAM_CORRECTION_LIMIT);
    }

    public boolean isParamCorrectionExhausted(String taskId, String toolName, int limit) {
        return loadState(taskId, toolName).map(state -> state.paramCorrectionExhausted(limit)).orElse(false);
    }

    public Map<String, Object> snapshotForBridge(String taskId, String toolName) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        State state = loadState(taskId, toolName).orElse(null);
        if (state == null) {
            snapshot.put("task_id", taskId);
            snapshot.put("tool_name", toolName);
            snapshot.put("state_version", 0L);
            snapshot.put("attempt_id", "");
            snapshot.put("batch_id", "");
            snapshot.put("event_seq", 0L);
            snapshot.put("failure_class", FailureClass.EXECUTION_FAILURE.name());
            snapshot.put("param_correction_count", 0);
            snapshot.put("consecutive_failures", 0);
            snapshot.put("circuit_threshold", 3);
            return snapshot;
        }
        snapshot.put("task_id", state.taskId());
        snapshot.put("tool_name", state.toolName());
        snapshot.put("owner_id", state.ownerId());
        snapshot.put("consecutive_failures", state.consecutiveFailures());
        snapshot.put("circuit_threshold", state.circuitThreshold());
        snapshot.put("state_version", state.stateVersion());
        snapshot.put("attempt_id", state.attemptId());
        snapshot.put("batch_id", state.batchId());
        snapshot.put("event_seq", state.eventSeq());
        snapshot.put("failure_class", state.failureClass().name());
        snapshot.put("param_correction_count", state.paramCorrectionCount());
        return snapshot;
    }

    private static boolean accepts(State current, String attemptId, long eventSeq, @Nullable Long expectedVersion) {
        if (expectedVersion != null && current.stateVersion() != expectedVersion) {
            return false;
        }
        if (attemptId.isEmpty()) {
            return current.attemptId().isEmpty();
        }
        if (current.attemptId().isEmpty()) {
            return true;
        }
        if (attemptId.equals(current.attemptId())) {
            return eventSeq > current.eventSeq();
        }
        return expectedVersion != null;
    }

    private static State nextState(
            @Nullable State current,
            long ownerId,
            Key key,
            String attemptId,
            String batchId,
            long eventSeq,
            FailureClass failureClass,
            String errorCode,
            int threshold) {
        int failures = current == null ? 0 : current.consecutiveFailures();
        int corrections = current == null ? 0 : current.paramCorrectionCount();
        if (failureClass == FailureClass.EXECUTION_FAILURE) {
            failures++;
        } else if (failureClass == FailureClass.PARAM_CORRECTION) {
            corrections++;
        }
        long version = current == null ? 1L : current.stateVersion() + 1L;
        return new State(key.taskId(), key.toolName(), ownerId, failures, threshold, errorCode, Instant.now(), version,
                attemptId, batchId, eventSeq, failureClass, corrections);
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
        String failureText = String.valueOf(row.getOrDefault("failure_class", FailureClass.EXECUTION_FAILURE.name()));
        FailureClass failureClass;
        try {
            failureClass = FailureClass.valueOf(failureText);
        } catch (IllegalArgumentException invalidClass) {
            failureClass = FailureClass.EXECUTION_FAILURE;
        }
        return new State(
                String.valueOf(row.get("task_id")),
                String.valueOf(row.get("tool_name")),
                number(row.get("owner_id")),
                (int) number(row.get("consecutive_failures")),
                Math.max(1, (int) number(row.get("circuit_threshold"))),
                row.get("last_error_code") == null ? null : String.valueOf(row.get("last_error_code")),
                instant,
                Math.max(1L, number(row.get("state_version"))),
                String.valueOf(row.getOrDefault("attempt_id", "")),
                String.valueOf(row.getOrDefault("batch_id", "")),
                number(row.get("event_seq")),
                failureClass,
                (int) number(row.get("param_correction_count")));
    }

    private static long number(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    private static String cleanToken(String value) {
        String token = value == null ? "" : value.trim();
        if (token.length() > 64) throw new IllegalArgumentException("fence token must be at most 64 characters");
        return token;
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
