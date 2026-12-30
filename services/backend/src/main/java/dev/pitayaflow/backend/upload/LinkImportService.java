package dev.pitayaflow.backend.upload;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.UtcTimestamps;
import dev.pitayaflow.backend.resilience.QueueAdmissionService;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Durable asynchronous URL import service backed by {@code pf_link_import}.
 * Imports are strictly scoped to private user study and never auto-published.
 */
@Service
public final class LinkImportService {
    public static final Set<String> DEFAULT_ALLOWED_HOSTS = Set.of(
            "ocw.aca.ntu.edu.tw", "ocw.mit.edu");

    private static final int MAX_URL_LENGTH = 1024;
    private static final int MAX_TITLE_LENGTH = 255;
    private static final int LIST_LIMIT = 30;
    private static final Pattern WHITESPACE_OR_CNTRL = Pattern.compile("[\\s\\p{Cntrl}]");
    private static final Pattern DECIMAL_OR_HEX_PART = Pattern.compile("^([0-9]+|0[xX][0-9a-fA-F]+)$");
    private static final Set<String> TRACKING_PARAMS = Set.of(
            "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content",
            "spm_id_from", "vd_source", "from_spmid", "share_source", "share_medium",
            "si", "feature", "pp");

    public record NormalizedUrl(String sourceUrl, String normalizedUrl, String urlSha256) {}

    private final JdbcTemplate db;
    @Nullable
    private final TransactionTemplate transaction;
    @Nullable
    private final QueueAdmissionService queueAdmission;
    private final Set<String> allowedHosts;

    @Autowired
    public LinkImportService(
            JdbcTemplate db,
            TransactionTemplate transaction,
            QueueAdmissionService queueAdmission,
            @Value("${pf.import.allowed-hosts:ocw.aca.ntu.edu.tw,ocw.mit.edu}")
                    String allowedHostsCsv) {
        this(db, Objects.requireNonNull(transaction, "link import transaction is required"),
                Objects.requireNonNull(queueAdmission, "link import queue admission is required"),
                parseAllowedHosts(allowedHostsCsv));
    }

    public LinkImportService(
            JdbcTemplate db,
            @Nullable TransactionTemplate transaction,
            @Nullable QueueAdmissionService queueAdmission,
            Set<String> allowedHosts) {
        this.db = db;
        this.transaction = transaction;
        this.queueAdmission = queueAdmission;
        this.allowedHosts = sanitizeAllowedHosts(allowedHosts);
    }

    public LinkImportService(
            JdbcTemplate db,
            @Nullable QueueAdmissionService queueAdmission,
            Set<String> allowedHosts) {
        this(db, null, queueAdmission, allowedHosts);
    }

    public NormalizedUrl validateAndNormalizeUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw ApiError.bad("url is required");
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() > MAX_URL_LENGTH || WHITESPACE_OR_CNTRL.matcher(trimmed).find()) {
            throw ApiError.bad("invalid url");
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw ApiError.bad("malformed url");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !"https".equalsIgnoreCase(scheme)) {
            throw ApiError.bad("only https URLs are allowed");
        }
        if (uri.getRawUserInfo() != null) {
            throw ApiError.bad("userinfo in URL is not allowed");
        }
        int port = uri.getPort();
        if (port != -1 && port != 443) {
            throw ApiError.bad("non-standard port is not allowed");
        }
        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            throw ApiError.bad("URL host is required");
        }
        String host = stripTrailingDots(rawHost.toLowerCase(Locale.ROOT));
        if (host.isEmpty() || isPrivateOrForbiddenHost(host)) {
            throw ApiError.bad("private or local network host is not allowed");
        }
        if (!allowedHosts.contains(host)) {
            throw ApiError.bad("host is not in allowed import whitelist");
        }

        String path = normalizePath(uri.getRawPath());
        String query = normalizeQuery(uri.getRawQuery());
        String normalized = "https://" + host + path + (query.isEmpty() ? "" : "?" + query);
        if (normalized.length() > MAX_URL_LENGTH) {
            throw ApiError.bad("normalized url exceeds maximum length");
        }
        return new NormalizedUrl(trimmed, normalized, sha256Hex(normalized));
    }

    public Map<String, Object> submit(long ownerId, String rawUrl, @Nullable String rawTitle,
            boolean privateStudyConfirmed) {
        if (!privateStudyConfirmed) throw ApiError.bad("IMPORT_CONFIRMATION_REQUIRED");
        NormalizedUrl target = validateAndNormalizeUrl(rawUrl);
        String title = normalizeTitle(rawTitle);
        if (transaction != null) {
            return Objects.requireNonNull(
                    transaction.execute(status -> submitBody(ownerId, target, title, true)),
                    "link import submit transaction returned null");
        }
        return submitBody(ownerId, target, title, false);
    }

    private Map<String, Object> submitBody(long ownerId, NormalizedUrl target, @Nullable String title, boolean inTx) {
        if (inTx && queueAdmission != null) queueAdmission.lockLane("LINK_IMPORT");
        List<Map<String, Object>> existing = db.queryForList(
                "SELECT id, source_url, normalized_url, url_sha256, title, status, attempts, "
                        + "media_id, failure_code, created_at, updated_at "
                        + "FROM pf_link_import "
                        + "WHERE owner_id=? AND url_sha256=? AND private_study_confirmed_at IS NOT NULL AND status IN ('QUEUED','RUNNING','COMPLETED') "
                        + "ORDER BY created_at DESC, id DESC LIMIT 1",
                ownerId, target.urlSha256());
        if (!existing.isEmpty()) {
            Map<String, Object> view = toView(existing.getFirst());
            view.put("reused", true);
            return view;
        }

        if (queueAdmission != null) {
            if (inTx) {
                queueAdmission.admitInCurrentTx(ownerId, "LINK_IMPORT");
            } else {
                queueAdmission.checkAndAdmit(ownerId, "LINK_IMPORT");
            }
        }
        String id = UUID.randomUUID().toString();
        db.update(
                "INSERT INTO pf_link_import(id, owner_id, source_url, normalized_url, url_sha256, title, status, private_study_confirmed_at) "
                        + "VALUES(?,?,?,?,?,?,'QUEUED',NOW(3))",
                id, ownerId, target.sourceUrl(), target.normalizedUrl(), target.urlSha256(), title);

        Map<String, Object> created = new LinkedHashMap<>();
        created.put("id", id);
        created.put("source_url", target.sourceUrl());
        created.put("normalized_url", target.normalizedUrl());
        created.put("url_sha256", target.urlSha256());
        created.put("title", title);
        created.put("status", "QUEUED");
        created.put("visibility", "PRIVATE");
        created.put("attempts", 0);
        created.put("reused", false);
        return created;
    }

    public List<Map<String, Object>> list(long ownerId) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, source_url, normalized_url, url_sha256, title, status, attempts, "
                        + "media_id, failure_code, created_at, updated_at "
                        + "FROM pf_link_import WHERE owner_id=? ORDER BY created_at DESC, id DESC LIMIT ?",
                ownerId, LIST_LIMIT);
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            items.add(toView(row));
        }
        return items;
    }

    public Map<String, Object> get(long ownerId, String id) {
        if (id == null || id.isBlank()) {
            throw ApiError.bad("import id is required");
        }
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, source_url, normalized_url, url_sha256, title, status, attempts, "
                        + "media_id, failure_code, created_at, updated_at "
                        + "FROM pf_link_import WHERE id=? AND owner_id=?",
                id, ownerId);
        if (rows.isEmpty()) {
            throw ApiError.missing();
        }
        return toView(rows.getFirst());
    }

    boolean complete(String id, String ownerToken, String mediaId) {
        return db.update(
                "UPDATE pf_link_import SET status='COMPLETED', media_id=?, failure_code=NULL, "
                        + "lease_until=NULL, updated_at=NOW(3) "
                        + "WHERE id=? AND owner_token=? AND status='RUNNING' AND lease_until>NOW(3) "
                        + "AND private_study_confirmed_at IS NOT NULL",
                mediaId, id, ownerToken) == 1;
    }

    void completeWithMedia(String id, String ownerToken, String mediaId, Runnable insertMedia) {
        // Take the claim lock before creating an active reference. A failed insert rolls back settlement too.
        Objects.requireNonNull(transaction, "media import transaction is required").executeWithoutResult(status -> {
            if (!complete(id, ownerToken, mediaId)) throw new CancellationException("import claim lost");
            insertMedia.run();
        });
    }

    public Map<String, Object> cancel(long ownerId, String id) {
        if (id == null || id.isBlank()) {
            throw ApiError.bad("import id is required");
        }
        int updated = db.update(
                "UPDATE pf_link_import SET status='CANCELLED', owner_token=NULL, lease_until=NULL, updated_at=NOW(3) "
                        + "WHERE id=? AND owner_id=? AND status IN ('QUEUED','RUNNING')",
                id, ownerId);
        Map<String, Object> current = get(ownerId, id);
        if (updated == 0) {
            String status = String.valueOf(current.get("status"));
            if (!"CANCELLED".equals(status)) {
                throw ApiError.conflict("cannot cancel import in status " + status);
            }
        }
        return current;
    }

    boolean hasAllowedHosts() {
        return !allowedHosts.isEmpty();
    }

    private static boolean isPrivateOrForbiddenHost(String host) {
        if ("localhost".equals(host)
                || host.endsWith(".localhost")
                || host.endsWith(".local")
                || host.endsWith(".internal")
                || host.endsWith(".arpa")) {
            return true;
        }
        if (host.startsWith("[") || host.endsWith("]") || host.contains(":")) {
            return true;
        }
        if (!host.contains(".")) {
            return true;
        }
        String[] labels = host.split("\\.");
        boolean allNumeric = true;
        for (String label : labels) {
            if (label.isEmpty() || !DECIMAL_OR_HEX_PART.matcher(label).matches()) {
                allNumeric = false;
                break;
            }
        }
        return allNumeric;
    }

    private static String stripTrailingDots(String host) {
        int end = host.length();
        while (end > 0 && host.charAt(end - 1) == '.') {
            end--;
        }
        return host.substring(0, end);
    }

    private static String normalizePath(@Nullable String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return "/";
        }
        String path = rawPath;
        while (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }

    private static String normalizeQuery(@Nullable String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        String[] parts = rawQuery.split("&");
        List<String> kept = new ArrayList<>(parts.length);
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            int eq = part.indexOf('=');
            String key = (eq >= 0 ? part.substring(0, eq) : part).toLowerCase(Locale.ROOT);
            if (TRACKING_PARAMS.contains(key)) {
                continue;
            }
            kept.add(part);
        }
        kept.sort(Comparator.naturalOrder());
        return String.join("&", kept);
    }

    @Nullable
    private static String normalizeTitle(@Nullable String rawTitle) {
        if (rawTitle == null) {
            return null;
        }
        String cleaned = rawTitle.replaceAll("[\\p{Cntrl}]", " ").trim();
        if (cleaned.isEmpty()) {
            return null;
        }
        if (cleaned.length() > MAX_TITLE_LENGTH) {
            throw ApiError.bad("title too long");
        }
        return cleaned;
    }

    private static Map<String, Object> toView(Map<String, Object> row) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.get("id"));
        view.put("source_url", row.get("source_url"));
        view.put("normalized_url", row.get("normalized_url"));
        view.put("url_sha256", row.get("url_sha256"));
        view.put("title", row.get("title"));
        view.put("status", row.get("status"));
        view.put("visibility", "PRIVATE");
        Object attempts = row.get("attempts");
        view.put("attempts", attempts instanceof Number n ? n.intValue() : 0);
        if (row.get("media_id") != null) {
            view.put("media_id", row.get("media_id"));
        }
        if (row.get("failure_code") != null) {
            view.put("failure_code", row.get("failure_code"));
        }
        if (row.get("created_at") != null) {
            view.put("created_at", UtcTimestamps.format(row.get("created_at")));
        }
        if (row.get("updated_at") != null) {
            view.put("updated_at", UtcTimestamps.format(row.get("updated_at")));
        }
        return view;
    }

    private static Set<String> parseAllowedHosts(@Nullable String csv) {
        if (csv == null || csv.isBlank()) {
            return DEFAULT_ALLOWED_HOSTS;
        }
        Set<String> hosts = new LinkedHashSet<>();
        for (String item : csv.split(",")) {
            String trimmed = stripTrailingDots(item.trim().toLowerCase(Locale.ROOT));
            if (!trimmed.isEmpty()) {
                hosts.add(trimmed);
            }
        }
        return hosts.isEmpty() ? DEFAULT_ALLOWED_HOSTS : hosts;
    }

    private static Set<String> sanitizeAllowedHosts(@Nullable Set<String> hosts) {
        if (hosts == null || hosts.isEmpty()) {
            return DEFAULT_ALLOWED_HOSTS;
        }
        Set<String> cleaned = new LinkedHashSet<>();
        for (String host : hosts) {
            if (host == null) {
                continue;
            }
            String normalized = stripTrailingDots(host.trim().toLowerCase(Locale.ROOT));
            if (!normalized.isEmpty()) {
                cleaned.add(normalized);
            }
        }
        // Deployment configuration can narrow D-6, never expand it.
        cleaned.retainAll(DEFAULT_ALLOWED_HOSTS);
        return Set.copyOf(cleaned);
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
