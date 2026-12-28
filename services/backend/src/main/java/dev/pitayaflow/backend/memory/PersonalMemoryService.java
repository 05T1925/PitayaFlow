package dev.pitayaflow.backend.memory;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.UtcTimestamps;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Host-owned personal long-term memory backed by {@code pf_memory_item} and {@code pf_memory_audit}.
 *
 * <p>Models have no direct write tool to this store; all mutations happen through user-authenticated
 * host endpoints with monotonic version increments. {@link #recallGuarded} re-validates ownership,
 * {@code ACTIVE} status, and exact version against the database so paused, revoked, or stale
 * memories can never flow back from caches or vector indices.
 */
@Service
public final class PersonalMemoryService {
    private static final Logger log = LoggerFactory.getLogger(PersonalMemoryService.class);
    public static final Set<String> CATEGORIES = Set.of("GOAL", "PREFERENCE", "WEAKNESS", "BACKGROUND");
    public static final Set<String> PRIORITIES = Set.of("PINNED", "ON_DEMAND");
    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_PAUSED = "PAUSED";
    public static final String STATUS_REVOKED = "REVOKED";

    private static final int MAX_FACT_KEY_LENGTH = 128;
    private static final int MAX_CONTENT_LENGTH = 2000;
    private static final int MAX_SOURCE_KIND_LENGTH = 32;
    private static final int MAX_SOURCE_REF_LENGTH = 255;
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]");
    private static final Pattern SUGGEST_GOAL = Pattern.compile("(?:我(?:目标|正在准备|想投递|打算面|准备冲刺))([^，。！？;；]{2,48})");
    private static final Pattern SUGGEST_PREF = Pattern.compile("(?:我(?:偏好|喜欢|希望回答|习惯用))([^，。！？;；]{2,48})");
    private static final Pattern SUGGEST_WEAK = Pattern.compile("(?:我(?:经常在|总是忘|不太熟|薄弱点是|容易卡在))([^，。！？;；]{2,48})");
    private static final Pattern SUGGEST_BG = Pattern.compile("(?:我有|我目前是|我做过|我主要用)([^，。！？;；]{3,48})");
    private static final List<List<String>> POLARITY_OPPOSITES = List.of(
            List.of("简洁", "精简", "简短", "要点", "短答"), List.of("详细", "详尽", "展开", "深入剖析", "长篇"),
            List.of("代码实现", "源码", "手写代码"), List.of("纯原理", "只讲概念", "不看代码"),
            List.of("java后端", "java"), List.of("go后端", "golang", "rust后端", "python算法"));

    public record RecalledMemory(
            String id,
            String category,
            String factKey,
            String content,
            long version,
            String sourceKind) {}

    public record RecallManifest(
            int candidateCount,
            int filteredCount,
            int invalidVersionCount,
            int returnedCount,
            double coverageRate) {
        public Map<String, Object> asMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("candidate_count", candidateCount);
            out.put("filtered_count", filteredCount);
            out.put("invalid_version_count", invalidVersionCount);
            out.put("returned_count", returnedCount);
            out.put("coverage_rate", coverageRate);
            return out;
        }
    }

    public record RecallWithManifest(List<RecalledMemory> items, RecallManifest manifest) {}

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;

    public PersonalMemoryService(JdbcTemplate db, TransactionTemplate transaction) {
        this.db = db;
        this.transaction = transaction;
    }

    public List<Map<String, Object>> list(long ownerId, @Nullable String categoryFilter) {
        List<Map<String, Object>> rows;
        String colsFull = "id, category, fact_key, content, source_kind, source_ref, version, status, "
                + "COALESCE(priority, 'ON_DEMAND') AS priority, COALESCE(recall_count, 0) AS recall_count, "
                + "last_recalled_at, expires_at, created_at, updated_at";
        String colsLegacy = "id, category, fact_key, content, source_kind, source_ref, version, status, created_at, updated_at";
        if (categoryFilter != null && !categoryFilter.isBlank()) {
            String normalized = normalizeCategory(categoryFilter);
            try {
                rows = db.queryForList(
                        "SELECT " + colsFull + " FROM pf_memory_item WHERE owner_id=? AND status IN ('ACTIVE','PAUSED') AND category=? "
                                + "ORDER BY CASE WHEN priority='PINNED' THEN 0 ELSE 1 END, updated_at DESC, id DESC LIMIT 200",
                        ownerId, normalized);
            } catch (org.springframework.dao.DataAccessException legacySchema) {
                rows = db.queryForList(
                        "SELECT " + colsLegacy + " FROM pf_memory_item WHERE owner_id=? AND status IN ('ACTIVE','PAUSED') AND category=? "
                                + "ORDER BY updated_at DESC, id DESC LIMIT 200",
                        ownerId, normalized);
            }
        } else {
            try {
                rows = db.queryForList(
                        "SELECT " + colsFull + " FROM pf_memory_item WHERE owner_id=? AND status IN ('ACTIVE','PAUSED') "
                                + "ORDER BY CASE WHEN priority='PINNED' THEN 0 ELSE 1 END, updated_at DESC, id DESC LIMIT 200",
                        ownerId);
            } catch (org.springframework.dao.DataAccessException legacySchema) {
                rows = db.queryForList(
                        "SELECT " + colsLegacy + " FROM pf_memory_item WHERE owner_id=? AND status IN ('ACTIVE','PAUSED') "
                                + "ORDER BY updated_at DESC, id DESC LIMIT 200",
                        ownerId);
            }
        }
        return rows.stream().map(PersonalMemoryService::toItemView).toList();
    }

    /** Strict owner-scoped keyset page ordered by the immutable memory id. */
    public Map<String, Object> listPaged(
            long ownerId,
            @Nullable String status,
            @Nullable String category,
            @Nullable String cursorId,
            int limit) {
        if (ownerId <= 0) throw ApiError.unauthorized();
        int pageSize = Math.max(1, Math.min(200, limit));
        String normalizedStatus = status == null || status.isBlank() ? null : status.trim().toUpperCase(Locale.ROOT);
        if (normalizedStatus != null && !Set.of(STATUS_ACTIVE, STATUS_PAUSED, STATUS_REVOKED).contains(normalizedStatus)) {
            throw ApiError.bad("unsupported memory status");
        }
        String normalizedCategory = category == null || category.isBlank() ? null : normalizeCategory(category);
        StringBuilder sql = new StringBuilder(
                "SELECT id, category, fact_key, content, source_kind, source_ref, version, status, "
                        + "COALESCE(priority, 'ON_DEMAND') AS priority, COALESCE(recall_count, 0) AS recall_count, "
                        + "last_recalled_at, expires_at, created_at, updated_at FROM pf_memory_item WHERE owner_id=?");
        List<Object> args = new ArrayList<>();
        args.add(ownerId);
        if (normalizedStatus != null) {
            sql.append(" AND status=?");
            args.add(normalizedStatus);
        } else {
            sql.append(" AND status IN ('ACTIVE','PAUSED')");
        }
        if (normalizedCategory != null) {
            sql.append(" AND category=?");
            args.add(normalizedCategory);
        }
        if (cursorId != null && !cursorId.isBlank()) {
            String cursor = cursorId.trim();
            if (cursor.length() > 36) throw ApiError.bad("cursor_id is invalid");
            sql.append(" AND id < ?");
            args.add(cursor);
        }
        sql.append(" ORDER BY id DESC LIMIT ?");
        args.add(pageSize + 1);
        List<Map<String, Object>> rows;
        try {
            rows = db.queryForList(sql.toString(), args.toArray());
        } catch (org.springframework.dao.DataAccessException legacySchema) {
            String legacySql = sql.toString()
                    .replace(", COALESCE(priority, 'ON_DEMAND') AS priority, COALESCE(recall_count, 0) AS recall_count, "
                            + "last_recalled_at, expires_at", "");
            rows = db.queryForList(legacySql, args.toArray());
        }
        boolean hasMore = rows.size() > pageSize;
        List<Map<String, Object>> page = rows.stream().limit(pageSize).map(PersonalMemoryService::toItemView).toList();
        String nextCursor = hasMore && !page.isEmpty() ? String.valueOf(page.getLast().get("id")) : null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", page);
        out.put("next_cursor", nextCursor);
        out.put("has_more", hasMore);
        out.put("total_scanned", rows.size());
        return out;
    }

    /** S14: User-level global switch controlling whether active memories may be recalled by assistant/coach flows. */
    public boolean isMemoryEnabled(long ownerId) {
        if (ownerId <= 0) return false;
        try {
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT memory_enabled FROM pf_user WHERE id=? LIMIT 1", ownerId);
            if (rows.isEmpty()) return true;
            Object val = rows.getFirst().get("memory_enabled");
            if (val == null) return true;
            if (val instanceof Boolean b) return b;
            if (val instanceof Number n) return n.intValue() != 0;
            return !"0".equals(String.valueOf(val));
        } catch (Exception error) {
            log.warn("personal_memory_switch_read_failed type={}", error.getClass().getSimpleName());
            return false;
        }
    }

    public Map<String, Object> getMemorySettings(long ownerId) {
        if (ownerId <= 0) throw ApiError.unauthorized();
        return Map.of("owner_id", ownerId, "memory_enabled", isMemoryEnabled(ownerId));
    }

    public Map<String, Object> updateMemorySettings(long ownerId, boolean enabled) {
        if (ownerId <= 0) throw ApiError.unauthorized();
        db.update("UPDATE pf_user SET memory_enabled=? WHERE id=?", enabled ? 1 : 0, ownerId);
        return Map.of("owner_id", ownerId, "memory_enabled", enabled, "updated", true);
    }

    public Map<String, Object> upsert(
            long ownerId,
            String rawCategory,
            String rawFactKey,
            String rawContent,
            @Nullable String rawSourceKind,
            @Nullable String rawSourceRef) {
        return upsert(ownerId, rawCategory, rawFactKey, rawContent, rawSourceKind, rawSourceRef, null, null);
    }

    public Map<String, Object> upsert(
            long ownerId,
            String rawCategory,
            String rawFactKey,
            String rawContent,
            @Nullable String rawSourceKind,
            @Nullable String rawSourceRef,
            @Nullable String rawPriority,
            @Nullable String rawExpiresAt) {
        String category = normalizeCategory(rawCategory);
        String factKey = validateFactKey(rawFactKey);
        String content = validateContent(rawContent);
        String sourceKind = validateSourceKind(rawSourceKind);
        String sourceRef = validateSourceRef(rawSourceRef);
        String priority = normalizePriority(rawPriority);
        java.sql.Timestamp expiresAt = parseOptionalExpiry(rawExpiresAt);

        Map<String, Object> saved = transaction.execute(status -> {
            List<Map<String, Object>> existing = db.queryForList(
                    "SELECT id, category, fact_key, content, source_kind, source_ref, version, status "
                            + "FROM pf_memory_item WHERE owner_id=? AND fact_key=? FOR UPDATE",
                    ownerId, factKey);
            if (existing.isEmpty()) {
                String id = UUID.randomUUID().toString();
                if ("ON_DEMAND".equals(priority) && expiresAt == null) {
                    db.update(
                            "INSERT INTO pf_memory_item(id, owner_id, category, fact_key, content, source_kind, source_ref, version, status) "
                                    + "VALUES(?,?,?,?,?,?,?,1,'ACTIVE')",
                            id, ownerId, category, factKey, content, sourceKind, sourceRef);
                } else {
                    try {
                        db.update(
                                "INSERT INTO pf_memory_item(id, owner_id, category, fact_key, content, source_kind, source_ref, version, status, priority, expires_at) "
                                        + "VALUES(?,?,?,?,?,?,?,1,'ACTIVE',?,?)",
                                id, ownerId, category, factKey, content, sourceKind, sourceRef, priority, expiresAt);
                    } catch (org.springframework.dao.DataAccessException legacySchema) {
                        db.update(
                                "INSERT INTO pf_memory_item(id, owner_id, category, fact_key, content, source_kind, source_ref, version, status) "
                                        + "VALUES(?,?,?,?,?,?,?,1,'ACTIVE')",
                                id, ownerId, category, factKey, content, sourceKind, sourceRef);
                    }
                }
                recordAudit(id, ownerId, "CREATED", null, 1L, null, STATUS_ACTIVE);
                Map<String, Object> res = buildMutationResult(id, category, factKey, content, sourceKind, sourceRef, 1L, STATUS_ACTIVE, true);
                res.put("priority", priority);
                if (expiresAt != null) res.put("expires_at", expiresAt.toInstant().toString());
                return res;
            }

            Map<String, Object> current = existing.getFirst();
            String id = String.valueOf(current.get("id"));
            long prevVersion = ((Number) current.get("version")).longValue();
            String prevStatus = String.valueOf(current.get("status"));
            long nextVersion = prevVersion + 1;
            try {
                db.update(
                        "UPDATE pf_memory_item SET category=?, content=?, source_kind=?, source_ref=?, version=?, status='ACTIVE', "
                                + "priority=?, expires_at=?, updated_at=CURRENT_TIMESTAMP(3) WHERE id=? AND owner_id=?",
                        category, content, sourceKind, sourceRef, nextVersion, priority, expiresAt, id, ownerId);
            } catch (org.springframework.dao.DataAccessException legacySchema) {
                db.update(
                        "UPDATE pf_memory_item SET category=?, content=?, source_kind=?, source_ref=?, version=?, status='ACTIVE', "
                                + "updated_at=CURRENT_TIMESTAMP(3) WHERE id=? AND owner_id=?",
                        category, content, sourceKind, sourceRef, nextVersion, id, ownerId);
            }
            recordAudit(id, ownerId, "UPGRADED", prevVersion, nextVersion, prevStatus, STATUS_ACTIVE);
            Map<String, Object> res = buildMutationResult(id, category, factKey, content, sourceKind, sourceRef, nextVersion, STATUS_ACTIVE, false);
            res.put("priority", priority);
            if (expiresAt != null) res.put("expires_at", expiresAt.toInstant().toString());
            return res;
        });
        return Objects.requireNonNull(saved, "upsert transaction returned null");
    }

    public Map<String, Object> update(long ownerId, String id, String rawContent, @Nullable String rawCategory) {
        String cleanId = validateId(id);
        String content = validateContent(rawContent);
        String overrideCategory = (rawCategory == null || rawCategory.isBlank()) ? null : normalizeCategory(rawCategory);

        Map<String, Object> updated = transaction.execute(status -> {
            Map<String, Object> current = lockOwnedMemory(ownerId, cleanId);
            String currentStatus = String.valueOf(current.get("status"));
            if (STATUS_REVOKED.equals(currentStatus)) {
                throw ApiError.missing();
            }
            long prevVersion = ((Number) current.get("version")).longValue();
            long nextVersion = prevVersion + 1;
            String nextCategory = overrideCategory != null ? overrideCategory : String.valueOf(current.get("category"));
            db.update(
                    "UPDATE pf_memory_item SET category=?, content=?, version=?, updated_at=CURRENT_TIMESTAMP(3) "
                            + "WHERE id=? AND owner_id=?",
                    nextCategory, content, nextVersion, cleanId, ownerId);
            recordAudit(cleanId, ownerId, "UPDATED", prevVersion, nextVersion, currentStatus, currentStatus);
            return buildMutationResult(
                    cleanId,
                    nextCategory,
                    String.valueOf(current.get("fact_key")),
                    content,
                    String.valueOf(current.get("source_kind")),
                    current.get("source_ref") == null ? null : String.valueOf(current.get("source_ref")),
                    nextVersion,
                    currentStatus,
                    false);
        });
        return Objects.requireNonNull(updated, "update transaction returned null");
    }

    public Map<String, Object> pause(long ownerId, String id) {
        return transitionStatus(ownerId, id, STATUS_PAUSED, "PAUSED");
    }

    public Map<String, Object> resume(long ownerId, String id) {
        return transitionStatus(ownerId, id, STATUS_ACTIVE, "RESUMED");
    }

    public Map<String, Object> revoke(long ownerId, String id) {
        String cleanId = validateId(id);
        Map<String, Object> revoked = transaction.execute(status -> {
            Map<String, Object> current = lockOwnedMemory(ownerId, cleanId);
            long prevVersion = ((Number) current.get("version")).longValue();
            String prevStatus = String.valueOf(current.get("status"));
            if (STATUS_REVOKED.equals(prevStatus)) {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("id", cleanId);
                result.put("status", STATUS_REVOKED);
                result.put("version", prevVersion);
                return result;
            }
            long nextVersion = prevVersion + 1;
            db.update(
                    "UPDATE pf_memory_item SET status='REVOKED', version=?, updated_at=CURRENT_TIMESTAMP(3) "
                            + "WHERE id=? AND owner_id=?",
                    nextVersion, cleanId, ownerId);
            recordAudit(cleanId, ownerId, "REVOKED", prevVersion, nextVersion, prevStatus, STATUS_REVOKED);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", cleanId);
            result.put("status", STATUS_REVOKED);
            result.put("version", nextVersion);
            return result;
        });
        return Objects.requireNonNull(revoked, "revoke transaction returned null");
    }

    /**
     * S14: Host-guarded memory recall honoring user-level {@code memory_enabled} switch, expiry bounds,
     * PINNED core preference guaranteed injection, and lexical relevance threshold for ON_DEMAND memories.
     */
    public List<RecalledMemory> recallActiveByQuery(long ownerId, @Nullable String query, int maxBytes) {
        return recallActiveByQuery(ownerId, query, maxBytes, false);
    }

    public List<RecalledMemory> recallActiveByQuery(long ownerId, @Nullable String query, int maxBytes, boolean includeAllWhenExplicit) {
        return recallWithManifest(ownerId, query, maxBytes, includeAllWhenExplicit).items();
    }

    public List<RecalledMemory> recallForQuery(long ownerId, @Nullable String query, int maxBytes) {
        return recallActiveByQuery(ownerId, query, maxBytes);
    }

    public RecallWithManifest recallWithManifest(long ownerId, @Nullable String query, int maxBytes) {
        return recallWithManifest(ownerId, query, maxBytes, false);
    }

    public RecallWithManifest recallWithManifest(
            long ownerId, @Nullable String query, int maxBytes, boolean includeAllWhenExplicit) {
        if (ownerId <= 0 || maxBytes <= 0) {
            return new RecallWithManifest(List.of(), new RecallManifest(0, 0, 0, 0, 0.0));
        }
        if (!isMemoryEnabled(ownerId)) {
            return new RecallWithManifest(List.of(), new RecallManifest(0, 0, 0, 0, 0.0));
        }
        List<Map<String, Object>> rows;
        try {
            rows = db.queryForList(
                    "SELECT m.id, m.category, m.fact_key, m.content, m.version, m.source_kind, m.source_ref, "
                            + "COALESCE(m.priority, 'ON_DEMAND') AS priority "
                            + "FROM pf_memory_item m JOIN pf_user u ON u.id=m.owner_id "
                            + "WHERE m.owner_id=? AND u.memory_enabled=1 AND m.status='ACTIVE' "
                            + "AND (m.expires_at IS NULL OR m.expires_at > CURRENT_TIMESTAMP(3)) "
                            + "ORDER BY CASE WHEN m.priority='PINNED' THEN 0 ELSE 1 END, m.updated_at DESC, m.id DESC LIMIT 96",
                    ownerId);
        } catch (org.springframework.dao.DataAccessException error) {
            log.warn("personal_memory_recall_failed type={}", error.getClass().getSimpleName());
            return new RecallWithManifest(List.of(), new RecallManifest(0, 0, 0, 0, 0.0));
        }
        if (rows.isEmpty()) return new RecallWithManifest(List.of(), new RecallManifest(0, 0, 0, 0, 0.0));
        Set<String> queryGrams = lexicalGrams(query);
        boolean hasSubstantiveQuery = !includeAllWhenExplicit && queryGrams.size() >= 2;
        record CandidateRow(Map<String, Object> row, boolean pinned, int hits, int order) {}
        List<CandidateRow> scored = new ArrayList<>(rows.size());
        int invalidVersionCount = 0;
        int filteredCount = 0;
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = rows.get(i);
            if (row.get("id") == null || !(row.get("version") instanceof Number)) {
                invalidVersionCount++;
                continue;
            }
            boolean pinned = "PINNED".equalsIgnoreCase(String.valueOf(row.getOrDefault("priority", "ON_DEMAND")));
            String combined = (row.get("fact_key") == null ? "" : String.valueOf(row.get("fact_key"))) + " "
                    + (row.get("content") == null ? "" : String.valueOf(row.get("content")));
            int hits = 0;
            if (!queryGrams.isEmpty()) {
                String lower = combined.toLowerCase(Locale.ROOT);
                for (String gram : queryGrams) {
                    if (lower.contains(gram)) hits++;
                }
            }
            // Filter zero-hit ON_DEMAND noise when a concrete query is present unless nothing else matches.
            if (hasSubstantiveQuery && !pinned && hits == 0) {
                filteredCount++;
                continue;
            }
            scored.add(new CandidateRow(row, pinned, hits, i));
        }
        scored.sort((a, b) -> {
            int pCmp = Boolean.compare(b.pinned(), a.pinned());
            if (pCmp != 0) return pCmp;
            int cmp = Integer.compare(b.hits(), a.hits());
            return cmp != 0 ? cmp : Integer.compare(a.order(), b.order());
        });
        List<RecalledMemory> recalled = new ArrayList<>();
        List<String> hitIds = new ArrayList<>();
        int usedBytes = 0;
        int limit = Math.min(20, scored.size());
        for (int i = 0; i < limit; i++) {
            Map<String, Object> row = scored.get(i).row();
            String id = String.valueOf(row.get("id"));
            String category = row.get("category") == null ? "PREFERENCE" : String.valueOf(row.get("category"));
            String factKey = row.get("fact_key") == null ? "" : String.valueOf(row.get("fact_key"));
            String content = row.get("content") == null ? "" : String.valueOf(row.get("content"));
            long version = ((Number) row.get("version")).longValue();
            int entryBytes = content.getBytes(StandardCharsets.UTF_8).length
                    + factKey.getBytes(StandardCharsets.UTF_8).length + 32;
            if (!recalled.isEmpty() && usedBytes + entryBytes > maxBytes) {
                break;
            }
            recalled.add(new RecalledMemory(id, category, factKey, content, version,
                    row.get("source_kind") == null ? "USER_DECLARED" : String.valueOf(row.get("source_kind"))));
            hitIds.add(id);
            usedBytes += entryBytes;
        }
        recordRecallStatsBestEffort(ownerId, hitIds);
        double coverage = rows.isEmpty() ? 0.0 : (double) recalled.size() / rows.size();
        return new RecallWithManifest(List.copyOf(recalled),
                new RecallManifest(rows.size(), filteredCount, invalidVersionCount, recalled.size(), coverage));
    }

    private void recordRecallStatsBestEffort(long ownerId, List<String> hitIds) {
        if (hitIds.isEmpty()) {
            return;
        }
        try {
            String placeholders = String.join(",", Collections.nCopies(hitIds.size(), "?"));
            Object[] args = new Object[hitIds.size() + 1];
            args[0] = ownerId;
            for (int i = 0; i < hitIds.size(); i++) {
                args[i + 1] = hitIds.get(i);
            }
            db.update(
                    "UPDATE pf_memory_item SET recall_count = recall_count + 1, "
                            + "last_recalled_at = CURRENT_TIMESTAMP(3) "
                            + "WHERE owner_id=? AND id IN (" + placeholders + ")",
                    args);
        } catch (Exception ignored) {
            // Best-effort stat counter; partial schema unit tests may omit V47 columns.
        }
    }

    /** Owner-scoped audit trail for a single personal memory item. */
    public Map<String, Object> auditHistory(long ownerId, String memoryId) {
        String cleanId = memoryId == null ? "" : memoryId.trim();
        if (ownerId <= 0 || cleanId.isEmpty() || cleanId.length() > 36) {
            throw ApiError.missing();
        }
        List<Map<String, Object>> owned = db.queryForList(
                "SELECT id, category, fact_key, status, version FROM pf_memory_item WHERE id=? AND owner_id=?",
                cleanId, ownerId);
        if (owned.size() != 1) {
            throw ApiError.missing();
        }
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, action, previous_version, new_version, previous_status, new_status, actor, created_at "
                        + "FROM pf_memory_audit WHERE memory_id=? AND owner_id=? ORDER BY created_at DESC, id DESC LIMIT 50",
                cleanId, ownerId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("memory_id", cleanId);
        out.put("fact_key", owned.getFirst().get("fact_key"));
        out.put("status", owned.getFirst().get("status"));
        out.put("version", owned.getFirst().get("version"));
        out.put("count", rows.size());
        out.put("items", rows);
        return out;
    }

    /** Deterministic conflict detection before saving or confirming a memory candidate (never mutates DB). */
    public Map<String, Object> checkConflicts(long ownerId, @Nullable String rawCategory, @Nullable String rawFactKey, @Nullable String rawContent) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        String category = rawCategory == null || rawCategory.isBlank() ? "PREFERENCE" : rawCategory.trim().toUpperCase(Locale.ROOT);
        String factKey = rawFactKey == null ? "" : rawFactKey.trim();
        String content = rawContent == null ? "" : rawContent.trim();
        List<Map<String, Object>> existing = db.queryForList(
                "SELECT id, category, fact_key, content, status, version FROM pf_memory_item "
                        + "WHERE owner_id=? AND status='ACTIVE' ORDER BY updated_at DESC LIMIT 64",
                ownerId);
        Set<String> newGrams = lexicalGrams(content);
        List<Map<String, Object>> conflicts = new ArrayList<>();
        for (Map<String, Object> row : existing) {
            String exKey = row.get("fact_key") == null ? "" : String.valueOf(row.get("fact_key"));
            String exCat = row.get("category") == null ? "" : String.valueOf(row.get("category"));
            String exContent = row.get("content") == null ? "" : String.valueOf(row.get("content"));
            if (!factKey.isEmpty() && factKey.equalsIgnoreCase(exKey)) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("memory_id", row.get("id"));
                c.put("conflict_type", "EXACT_KEY_OVERWRITE");
                c.put("existing_fact_key", exKey);
                c.put("existing_content", exContent);
                c.put("existing_version", row.get("version"));
                conflicts.add(c);
                continue;
            }
            if (category.equalsIgnoreCase(exCat) && !newGrams.isEmpty()) {
                Set<String> exGrams = lexicalGrams(exContent);
                long overlap = newGrams.stream().filter(exGrams::contains).count();
                boolean oppositePref = hasPolarityConflict(content, exContent);
                if (oppositePref || (exGrams.size() >= 3 && overlap * 2 >= Math.min(newGrams.size(), exGrams.size()))) {
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("memory_id", row.get("id"));
                    c.put("conflict_type", oppositePref ? "POLARITY_CONFLICT" : "SIMILAR_TOPIC_OVERLAP");
                    c.put("existing_fact_key", exKey);
                    c.put("existing_content", exContent);
                    c.put("existing_version", row.get("version"));
                    conflicts.add(c);
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("has_conflicts", !conflicts.isEmpty());
        out.put("conflicts", conflicts);
        return out;
    }

    /**
     * Deterministic host-safe memory candidate extractor: inspects explicit first-person statements
     * and returns read-only confirmation suggestions (NEVER auto-writes to pf_memory_item).
     */
    public List<Map<String, Object>> extractSuggestions(long ownerId, @Nullable String userMessage, @Nullable String sourceRef) {
        if (ownerId <= 0 || userMessage == null || userMessage.isBlank()) {
            return List.of();
        }
        String text = userMessage.trim();
        if (text.length() < 6 || text.length() > 300) {
            return List.of();
        }
        List<Map<String, Object>> suggestions = new ArrayList<>();
        record Rule(String category, String keyPrefix, Pattern pattern) {}
        List<Rule> rules = List.of(
                new Rule("GOAL", "target_goal", SUGGEST_GOAL),
                new Rule("PREFERENCE", "answer_preference", SUGGEST_PREF),
                new Rule("WEAKNESS", "known_weakness", SUGGEST_WEAK),
                new Rule("BACKGROUND", "personal_background", SUGGEST_BG)
        );
        for (Rule rule : rules) {
            java.util.regex.Matcher m = rule.pattern().matcher(text);
            if (m.find()) {
                String extracted = m.group(0).trim();
                String factKey = rule.keyPrefix() + "_" + Integer.toHexString(extracted.hashCode() & 0xffff);
                Map<String, Object> conflictCheck = checkConflicts(ownerId, rule.category(), factKey, extracted);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("category", rule.category());
                item.put("fact_key", factKey);
                item.put("content", extracted);
                item.put("source_kind", "CHAT_SUGGESTED");
                item.put("source_ref", sourceRef);
                item.put("requires_user_confirmation", true);
                item.put("conflicts", conflictCheck.get("conflicts"));
                suggestions.add(item);
                if (suggestions.size() >= 2) {
                    break;
                }
            }
        }
        return suggestions;
    }

    /**
     * S14: Read-only weakness-to-memory suggestions mined from the caller's latest interview review reports.
     * Strictly requires explicit user confirmation before writing to {@code pf_memory_item}.
     */
    public Map<String, Object> suggestionsFromWeakness(long ownerId) {
        if (ownerId <= 0) throw ApiError.unauthorized();
        Map<String, Integer> gapCounts = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT r.report_json FROM pf_review_result r "
                            + "JOIN pf_job j ON j.id = r.job_id "
                            + "WHERE j.owner_id = ? ORDER BY r.created_at DESC LIMIT 10",
                    ownerId);
            com.fasterxml.jackson.databind.ObjectMapper localMapper = new com.fasterxml.jackson.databind.ObjectMapper();
            for (Map<String, Object> r : rows) {
                Object raw = r.get("report_json");
                if (raw == null) continue;
                var root = localMapper.readTree(String.valueOf(raw));
                var questions = root.path("questions");
                if (!questions.isArray()) continue;
                for (var q : questions) {
                    var gaps = q.path("gaps");
                    if (gaps.isArray()) {
                        for (var g : gaps) {
                            String txt = g.asText("").trim();
                            if (txt.length() >= 4 && txt.length() <= 160) {
                                gapCounts.merge(txt, 1, Integer::sum);
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // Best-effort read-only mining.
        }
        List<Map<String, Object>> suggestions = new ArrayList<>();
        List<Map.Entry<String, Integer>> top = gapCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(5)
                .toList();
        for (Map.Entry<String, Integer> entry : top) {
            String gap = entry.getKey();
            String factKey = "review_weakness_" + Integer.toHexString(gap.hashCode() & 0xffff);
            Map<String, Object> conflict = checkConflicts(ownerId, "WEAKNESS", factKey, gap);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("category", "WEAKNESS");
            item.put("fact_key", factKey);
            item.put("content", gap);
            item.put("occurrences", entry.getValue());
            item.put("source_kind", "REVIEW_MINED");
            item.put("requires_user_confirmation", true);
            item.put("conflicts", conflict.get("conflicts"));
            suggestions.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", suggestions.size());
        out.put("items", suggestions);
        return out;
    }

    private static boolean hasPolarityConflict(String a, String b) {
        String la = a.toLowerCase(Locale.ROOT);
        String lb = b.toLowerCase(Locale.ROOT);
        for (int i = 0; i + 1 < POLARITY_OPPOSITES.size(); i += 2) {
            List<String> left = POLARITY_OPPOSITES.get(i);
            List<String> right = POLARITY_OPPOSITES.get(i + 1);
            boolean aLeft = left.stream().anyMatch(la::contains);
            boolean aRight = right.stream().anyMatch(la::contains);
            boolean bLeft = left.stream().anyMatch(lb::contains);
            boolean bRight = right.stream().anyMatch(lb::contains);
            if ((aLeft && bRight) || (aRight && bLeft)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizePriority(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return "ON_DEMAND";
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        if (!PRIORITIES.contains(norm)) {
            throw ApiError.bad("priority must be PINNED or ON_DEMAND");
        }
        return norm;
    }

    @Nullable
    private static java.sql.Timestamp parseOptionalExpiry(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return java.sql.Timestamp.from(java.time.Instant.parse(raw.trim()));
        } catch (Exception bad) {
            throw ApiError.bad("expires_at must be an ISO-8601 instant");
        }
    }

    private static Set<String> lexicalGrams(@Nullable String text) {
        if (text == null || text.isBlank()) return Set.of();
        String lower = text.toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{P}\\p{Z}]+", " ").trim();
        Set<String> out = new LinkedHashSet<>();
        for (String token : lower.split("\\s+")) {
            if (token.isEmpty()) continue;
            boolean ascii = token.chars().allMatch(c -> c <= 127);
            if (ascii) {
                if (token.length() >= 2) out.add(token);
            } else {
                int[] cps = token.codePoints().toArray();
                for (int i = 0; i + 1 < cps.length; i++) {
                    out.add(new String(cps, i, 2));
                    if (out.size() >= 48) return out;
                }
            }
            if (out.size() >= 48) return out;
        }
        return out;
    }

    /**
     * Host-side version-guarded memory recall: re-verifies ownership, {@code ACTIVE} status, and
     * exact version against {@code pf_memory_item} before returning entries within {@code maxBytes}.
     */
    public List<RecalledMemory> recallGuarded(
            long ownerId,
            List<String> candidateIds,
            Map<String, Long> candidateVersions,
            int maxBytes) {
        if (ownerId <= 0 || candidateIds == null || candidateIds.isEmpty()
                || candidateVersions == null || candidateVersions.isEmpty() || maxBytes <= 0) {
            return List.of();
        }

        LinkedHashSet<String> orderedIds = new LinkedHashSet<>();
        for (String rawId : candidateIds) {
            if (rawId == null || rawId.isBlank()) continue;
            String trimmed = rawId.trim();
            Long expectedVersion = candidateVersions.get(trimmed);
            if (expectedVersion != null && expectedVersion >= 1L) {
                orderedIds.add(trimmed);
            }
        }
        if (orderedIds.isEmpty()) {
            return List.of();
        }

        List<String> idList = new ArrayList<>(orderedIds);
        String placeholders = String.join(",", Collections.nCopies(idList.size(), "?"));
        Object[] args = new Object[1 + idList.size()];
        args[0] = ownerId;
        for (int i = 0; i < idList.size(); i++) {
            args[1 + i] = idList.get(i);
        }

        List<Map<String, Object>> rows;
        try {
            rows = db.queryForList(
                    "SELECT m.id, m.owner_id, m.category, m.fact_key, m.content, m.source_kind, m.version, m.status "
                            + "FROM pf_memory_item m JOIN pf_user u ON u.id=m.owner_id "
                            + "WHERE m.owner_id=? AND u.memory_enabled=1 AND m.status='ACTIVE' "
                            + "AND (m.expires_at IS NULL OR m.expires_at > CURRENT_TIMESTAMP(3)) AND m.id IN (" + placeholders + ")",
                    args);
        } catch (org.springframework.dao.DataAccessException error) {
            log.warn("personal_memory_guard_failed type={}", error.getClass().getSimpleName());
            return List.of();
        }

        Map<String, Map<String, Object>> verifiedById = new HashMap<>();
        for (Map<String, Object> row : rows) {
            String rowId = row.get("id") == null ? null : String.valueOf(row.get("id"));
            if (rowId == null) continue;
            Object ownerObj = row.get("owner_id");
            if (!(ownerObj instanceof Number ownerNum) || ownerNum.longValue() != ownerId) continue;
            if (!STATUS_ACTIVE.equals(String.valueOf(row.get("status")))) continue;
            Object versionObj = row.get("version");
            if (!(versionObj instanceof Number versionNum)) continue;
            Long expected = candidateVersions.get(rowId);
            if (expected == null || versionNum.longValue() != expected.longValue()) continue;
            verifiedById.put(rowId, row);
        }

        List<RecalledMemory> recalled = new ArrayList<>();
        int usedBytes = 0;
        for (String id : idList) {
            Map<String, Object> row = verifiedById.get(id);
            if (row == null) continue;
            String content = String.valueOf(row.get("content"));
            int contentBytes = content.getBytes(StandardCharsets.UTF_8).length;
            if (usedBytes + contentBytes > maxBytes) continue;
            usedBytes += contentBytes;
            recalled.add(new RecalledMemory(
                    id,
                    String.valueOf(row.get("category")),
                    String.valueOf(row.get("fact_key")),
                    content,
                    ((Number) row.get("version")).longValue(),
                    String.valueOf(row.get("source_kind"))));
        }
        recordRecallStatsBestEffort(ownerId, recalled.stream().map(RecalledMemory::id).toList());
        return List.copyOf(recalled);
    }

    private Map<String, Object> transitionStatus(long ownerId, String id, String targetStatus, String auditAction) {
        String cleanId = validateId(id);
        Map<String, Object> transitioned = transaction.execute(status -> {
            Map<String, Object> current = lockOwnedMemory(ownerId, cleanId);
            String prevStatus = String.valueOf(current.get("status"));
            if (STATUS_REVOKED.equals(prevStatus)) {
                throw ApiError.missing();
            }
            long prevVersion = ((Number) current.get("version")).longValue();
            if (targetStatus.equals(prevStatus)) {
                return buildMutationResult(
                        cleanId,
                        String.valueOf(current.get("category")),
                        String.valueOf(current.get("fact_key")),
                        String.valueOf(current.get("content")),
                        String.valueOf(current.get("source_kind")),
                        current.get("source_ref") == null ? null : String.valueOf(current.get("source_ref")),
                        prevVersion,
                        prevStatus,
                        false);
            }
            long nextVersion = prevVersion + 1;
            db.update(
                    "UPDATE pf_memory_item SET status=?, version=?, updated_at=CURRENT_TIMESTAMP(3) "
                            + "WHERE id=? AND owner_id=?",
                    targetStatus, nextVersion, cleanId, ownerId);
            recordAudit(cleanId, ownerId, auditAction, prevVersion, nextVersion, prevStatus, targetStatus);
            return buildMutationResult(
                    cleanId,
                    String.valueOf(current.get("category")),
                    String.valueOf(current.get("fact_key")),
                    String.valueOf(current.get("content")),
                    String.valueOf(current.get("source_kind")),
                    current.get("source_ref") == null ? null : String.valueOf(current.get("source_ref")),
                    nextVersion,
                    targetStatus,
                    false);
        });
        return Objects.requireNonNull(transitioned, "status transition returned null");
    }

    private Map<String, Object> lockOwnedMemory(long ownerId, String id) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, category, fact_key, content, source_kind, source_ref, version, status "
                        + "FROM pf_memory_item WHERE id=? AND owner_id=? FOR UPDATE",
                id, ownerId);
        if (rows.isEmpty()) {
            throw ApiError.missing();
        }
        return rows.getFirst();
    }

    private void recordAudit(
            String memoryId,
            long ownerId,
            String action,
            @Nullable Long previousVersion,
            long newVersion,
            @Nullable String previousStatus,
            String newStatus) {
        db.update(
                "INSERT INTO pf_memory_audit(memory_id, owner_id, action, previous_version, new_version, previous_status, new_status, actor) "
                        + "VALUES(?,?,?,?,?,?,?,'USER')",
                memoryId, ownerId, action, previousVersion, newVersion, previousStatus, newStatus);
    }

    private static Map<String, Object> toItemView(Map<String, Object> row) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.get("id"));
        view.put("category", row.get("category"));
        view.put("fact_key", row.get("fact_key"));
        view.put("content", row.get("content"));
        view.put("source_kind", row.get("source_kind"));
        if (row.get("source_ref") != null) view.put("source_ref", row.get("source_ref"));
        view.put("version", ((Number) row.get("version")).longValue());
        view.put("status", row.get("status"));
        view.put("priority", row.get("priority") == null ? "ON_DEMAND" : String.valueOf(row.get("priority")));
        view.put("recall_count", row.get("recall_count") instanceof Number n ? n.longValue() : 0L);
        if (row.get("last_recalled_at") != null) view.put("last_recalled_at", UtcTimestamps.format(row.get("last_recalled_at")));
        if (row.get("expires_at") != null) view.put("expires_at", UtcTimestamps.format(row.get("expires_at")));
        if (row.get("created_at") != null) view.put("created_at", UtcTimestamps.format(row.get("created_at")));
        if (row.get("updated_at") != null) view.put("updated_at", UtcTimestamps.format(row.get("updated_at")));
        return view;
    }

    private static Map<String, Object> buildMutationResult(
            String id,
            String category,
            String factKey,
            String content,
            String sourceKind,
            @Nullable String sourceRef,
            long version,
            String status,
            boolean created) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", id);
        view.put("category", category);
        view.put("fact_key", factKey);
        view.put("content", content);
        view.put("source_kind", sourceKind);
        if (sourceRef != null) view.put("source_ref", sourceRef);
        view.put("version", version);
        view.put("status", status);
        view.put("created", created);
        return view;
    }

    private static String normalizeCategory(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiError.bad("category is required");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!CATEGORIES.contains(normalized)) {
            throw ApiError.bad("category must be one of GOAL, PREFERENCE, WEAKNESS, BACKGROUND");
        }
        return normalized;
    }

    private static String validateId(@Nullable String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 36) {
            throw ApiError.missing();
        }
        return raw.trim();
    }

    private static String validateFactKey(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiError.bad("fact_key is required");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_FACT_KEY_LENGTH || CONTROL_CHARS.matcher(trimmed).find()) {
            throw ApiError.bad("invalid fact_key");
        }
        return trimmed;
    }

    private static String validateContent(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiError.bad("content is required");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_CONTENT_LENGTH || CONTROL_CHARS.matcher(trimmed).find()) {
            throw ApiError.bad("invalid memory content");
        }
        return trimmed;
    }

    private static String validateSourceKind(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return "USER_MANUAL";
        String trimmed = raw.trim().toUpperCase(Locale.ROOT);
        if (trimmed.length() > MAX_SOURCE_KIND_LENGTH || CONTROL_CHARS.matcher(trimmed).find()) {
            throw ApiError.bad("invalid source_kind");
        }
        return trimmed;
    }

    @Nullable
    private static String validateSourceRef(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_SOURCE_REF_LENGTH || CONTROL_CHARS.matcher(trimmed).find()) {
            throw ApiError.bad("invalid source_ref");
        }
        return trimmed;
    }
}
