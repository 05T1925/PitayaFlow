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
    public static final Set<String> CATEGORIES = Set.of("GOAL", "PREFERENCE", "WEAKNESS", "BACKGROUND");
    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_PAUSED = "PAUSED";
    public static final String STATUS_REVOKED = "REVOKED";

    private static final int MAX_FACT_KEY_LENGTH = 128;
    private static final int MAX_CONTENT_LENGTH = 2000;
    private static final int MAX_SOURCE_KIND_LENGTH = 32;
    private static final int MAX_SOURCE_REF_LENGTH = 255;
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]");

    public record RecalledMemory(
            String id,
            String category,
            String factKey,
            String content,
            long version,
            String sourceKind) {}

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;

    public PersonalMemoryService(JdbcTemplate db, TransactionTemplate transaction) {
        this.db = db;
        this.transaction = transaction;
    }

    public List<Map<String, Object>> list(long ownerId, @Nullable String categoryFilter) {
        List<Map<String, Object>> rows;
        if (categoryFilter != null && !categoryFilter.isBlank()) {
            String normalized = normalizeCategory(categoryFilter);
            rows = db.queryForList(
                    "SELECT id, category, fact_key, content, source_kind, source_ref, version, status, created_at, updated_at "
                            + "FROM pf_memory_item WHERE owner_id=? AND status IN ('ACTIVE','PAUSED') AND category=? "
                            + "ORDER BY updated_at DESC, id DESC",
                    ownerId, normalized);
        } else {
            rows = db.queryForList(
                    "SELECT id, category, fact_key, content, source_kind, source_ref, version, status, created_at, updated_at "
                            + "FROM pf_memory_item WHERE owner_id=? AND status IN ('ACTIVE','PAUSED') "
                            + "ORDER BY updated_at DESC, id DESC",
                    ownerId);
        }
        return rows.stream().map(PersonalMemoryService::toItemView).toList();
    }

    public Map<String, Object> upsert(
            long ownerId,
            String rawCategory,
            String rawFactKey,
            String rawContent,
            @Nullable String rawSourceKind,
            @Nullable String rawSourceRef) {
        String category = normalizeCategory(rawCategory);
        String factKey = validateFactKey(rawFactKey);
        String content = validateContent(rawContent);
        String sourceKind = validateSourceKind(rawSourceKind);
        String sourceRef = validateSourceRef(rawSourceRef);

        Map<String, Object> saved = transaction.execute(status -> {
            List<Map<String, Object>> existing = db.queryForList(
                    "SELECT id, category, fact_key, content, source_kind, source_ref, version, status "
                            + "FROM pf_memory_item WHERE owner_id=? AND fact_key=? FOR UPDATE",
                    ownerId, factKey);
            if (existing.isEmpty()) {
                String id = UUID.randomUUID().toString();
                db.update(
                        "INSERT INTO pf_memory_item(id, owner_id, category, fact_key, content, source_kind, source_ref, version, status) "
                                + "VALUES(?,?,?,?,?,?,?,1,'ACTIVE')",
                        id, ownerId, category, factKey, content, sourceKind, sourceRef);
                recordAudit(id, ownerId, "CREATED", null, 1L, null, STATUS_ACTIVE);
                return buildMutationResult(id, category, factKey, content, sourceKind, sourceRef, 1L, STATUS_ACTIVE, true);
            }

            Map<String, Object> current = existing.getFirst();
            String id = String.valueOf(current.get("id"));
            long prevVersion = ((Number) current.get("version")).longValue();
            String prevStatus = String.valueOf(current.get("status"));
            long nextVersion = prevVersion + 1;
            db.update(
                    "UPDATE pf_memory_item SET category=?, content=?, source_kind=?, source_ref=?, version=?, status='ACTIVE', "
                            + "updated_at=CURRENT_TIMESTAMP(3) WHERE id=? AND owner_id=?",
                    category, content, sourceKind, sourceRef, nextVersion, id, ownerId);
            recordAudit(id, ownerId, "UPGRADED", prevVersion, nextVersion, prevStatus, STATUS_ACTIVE);
            return buildMutationResult(id, category, factKey, content, sourceKind, sourceRef, nextVersion, STATUS_ACTIVE, false);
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
     * Query-ranked guarded recall: loads active items owned by {@code ownerId}, ranks them by lexical
     * relevance to {@code query} (recency tie-breaker), then re-verifies ownership/ACTIVE/version
     * through {@link #recallGuarded} within {@code maxBytes}.
     */
    public List<RecalledMemory> recallActiveByQuery(long ownerId, @Nullable String query, int maxBytes) {
        if (ownerId <= 0 || maxBytes <= 0) return List.of();
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, version, fact_key, content FROM pf_memory_item "
                        + "WHERE owner_id=? AND status='ACTIVE' ORDER BY updated_at DESC, id DESC LIMIT 64",
                ownerId);
        if (rows.isEmpty()) return List.of();
        Set<String> queryGrams = lexicalGrams(query);
        record CandidateRow(String id, long version, int hits, int order) {}
        List<CandidateRow> scored = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = rows.get(i);
            if (row.get("id") == null || !(row.get("version") instanceof Number ver)) continue;
            String combined = (row.get("fact_key") == null ? "" : String.valueOf(row.get("fact_key"))) + " "
                    + (row.get("content") == null ? "" : String.valueOf(row.get("content")));
            int hits = 0;
            if (!queryGrams.isEmpty()) {
                String lower = combined.toLowerCase(Locale.ROOT);
                for (String gram : queryGrams) {
                    if (lower.contains(gram)) hits++;
                }
            }
            scored.add(new CandidateRow(String.valueOf(row.get("id")), ver.longValue(), hits, i));
        }
        scored.sort((a, b) -> {
            int cmp = Integer.compare(b.hits(), a.hits());
            return cmp != 0 ? cmp : Integer.compare(a.order(), b.order());
        });
        int limit = Math.min(20, scored.size());
        List<String> ids = new ArrayList<>(limit);
        Map<String, Long> versions = new LinkedHashMap<>(limit);
        for (int i = 0; i < limit; i++) {
            ids.add(scored.get(i).id());
            versions.put(scored.get(i).id(), scored.get(i).version());
        }
        return recallGuarded(ownerId, ids, versions, maxBytes);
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

        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, owner_id, category, fact_key, content, source_kind, version, status "
                        + "FROM pf_memory_item WHERE owner_id=? AND status='ACTIVE' AND id IN (" + placeholders + ")",
                args);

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
