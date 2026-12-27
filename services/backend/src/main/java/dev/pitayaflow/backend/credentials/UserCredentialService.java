package dev.pitayaflow.backend.credentials;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.UtcTimestamps;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Per-user BYOK credential vault backed by {@code pf_user_provider_key}.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>All HTTP views are strictly write-only: plaintext secrets are never returned or logged.</li>
 *   <li>Secrets are encrypted with AES-256-GCM bound to the owner, slot, provider, route, model and key version.</li>
 *   <li>Custom endpoints are checked against SSRF (HTTPS only unless explicit test loopback flag,
 *       no userinfo, no private/link-local/unspecified network ranges).</li>
 *   <li>Revocation immediately overwrites stored ciphertext and IV before marking REVOKED.</li>
 * </ul>
 */
@Service
public final class UserCredentialService {
    public static final String SCOPE_LLM_PRIMARY = "LLM_PRIMARY";
    public static final String SCOPE_LLM_AUXILIARY = "LLM_AUXILIARY";
    public static final String SCOPE_EMBEDDING = "EMBEDDING";
    public static final String SCOPE_ASR = "ASR";

    public static final List<String> ORDERED_SCOPES = List.of(
            SCOPE_LLM_PRIMARY,
            SCOPE_LLM_AUXILIARY,
            SCOPE_EMBEDDING,
            SCOPE_ASR);
    public static final String DEEPSEEK_URL = "https://api.deepseek.com";
    private static final Set<String> WIRED_SCOPES = Set.of(SCOPE_LLM_PRIMARY, SCOPE_LLM_AUXILIARY);
    private static final Set<String> VALID_SCOPES = Set.copyOf(ORDERED_SCOPES);

    private static final Logger log = LoggerFactory.getLogger(UserCredentialService.class);
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9._:/-]{2,64}");
    private static final Pattern SAFE_MODEL = Pattern.compile("[A-Za-z0-9._:/-]{2,128}");
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\u0000-\\u001F\\u007F]");
    private static final int MIN_KEY_LEN = 8;
    private static final int MAX_KEY_LEN = 512;
    private static final int MAX_BASE_URL_LEN = 512;

    public record ResolvedCredential(
            long ownerId,
            String slotScope,
            String providerId,
            @Nullable String baseUrl,
            @Nullable String modelName,
            String apiKey,
            String keyFingerprint,
            int keyVersion) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ByokCipher cipher;
    private final OutboundUrlGuard urlGuard;

    @Autowired
    public UserCredentialService(
            JdbcTemplate db,
            TransactionTemplate tx,
            @Value("${pf.byok.master-key:}") String masterKey,
            OutboundUrlGuard urlGuard) {
        this(db, tx, new ByokCipher(masterKey), urlGuard);
    }

    public UserCredentialService(
            JdbcTemplate db,
            TransactionTemplate tx,
            ByokCipher cipher,
            boolean allowLoopback) {
        this(db, tx, cipher, new OutboundUrlGuard(allowLoopback));
    }

    private UserCredentialService(JdbcTemplate db, TransactionTemplate tx, ByokCipher cipher, OutboundUrlGuard urlGuard) {
        this.db = db;
        this.tx = tx;
        this.cipher = cipher;
        this.urlGuard = urlGuard;
    }

    public boolean isEncryptionEnabled() {
        return cipher.isConfigured();
    }

    public Map<String, Object> listMasked(long ownerId) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT id, slot_scope, provider_id, base_url, model_name, key_fingerprint, "
                        + "key_version, cipher_version, status, updated_at, revoked_at "
                        + "FROM pf_user_provider_key WHERE owner_id=? ORDER BY slot_scope",
                ownerId);
        Map<String, Map<String, Object>> byScope = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String scope = String.valueOf(row.get("slot_scope"));
            byScope.put(scope, row);
        }
        List<Map<String, Object>> items = new ArrayList<>(ORDERED_SCOPES.size());
        for (String scope : ORDERED_SCOPES) {
            Map<String, Object> row = byScope.get(scope);
            if (row == null || !"ACTIVE".equals(row.get("status"))) {
                Map<String, Object> empty = new LinkedHashMap<>();
                empty.put("slot_scope", scope);
                empty.put("runtime_wired", WIRED_SCOPES.contains(scope));
                empty.put("configured", false);
                empty.put("status", row == null ? "UNCONFIGURED" : String.valueOf(row.get("status")));
                if (row != null && row.get("revoked_at") != null) {
                    empty.put("revoked_at", UtcTimestamps.format(row.get("revoked_at")));
                }
                items.add(empty);
            } else {
                items.add(maskedRow(row));
            }
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("encryption_enabled", cipher.isConfigured());
        response.put("items", items);
        return response;
    }

    public Map<String, Object> upsert(
            long ownerId,
            String slotScope,
            String providerId,
            @Nullable String baseUrl,
            @Nullable String modelName,
            String rawApiKey) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        if (!cipher.isConfigured()) {
            throw new ApiError(HttpStatus.SERVICE_UNAVAILABLE, "BYOK_ENCRYPTION_UNCONFIGURED");
        }
        String cleanScope = normalizeScope(slotScope);
        if (!WIRED_SCOPES.contains(cleanScope)) throw ApiError.bad("BYOK_INPUT_INVALID");
        String cleanProvider = validateProvider(providerId);
        if (SCOPE_LLM_PRIMARY.equals(cleanScope) && !isOfficialPrimary(cleanProvider, baseUrl)) {
            throw ApiError.bad("BYOK_INPUT_INVALID");
        }
        String cleanBaseUrl = validateBaseUrl(baseUrl);
        if (cleanBaseUrl == null && !"deepseek-official".equals(cleanProvider)) {
            throw ApiError.bad("invalid credential base_url");
        }
        String cleanModel = validateModel(modelName);
        String cleanKey = validateApiKey(rawApiKey);

        String fingerprint = ByokCipher.maskFingerprint(cleanKey);

        return tx.execute(status -> {
            List<Map<String, Object>> existing = db.queryForList(
                    "SELECT id, key_version FROM pf_user_provider_key WHERE owner_id=? AND slot_scope=? FOR UPDATE",
                    ownerId, cleanScope);
            String id;
            int nextVersion = existing.isEmpty() ? 1 : Math.incrementExact(((Number) existing.getFirst().get("key_version")).intValue());
            var binding = new ByokCipher.Binding(ownerId, cleanScope, cleanProvider, cleanBaseUrl, cleanModel, nextVersion);
            ByokCipher.Sealed sealed = cipher.encrypt(cleanKey, binding);
            if (existing.isEmpty()) {
                id = UUID.randomUUID().toString();
                db.update(
                        "INSERT INTO pf_user_provider_key("
                                + "id, owner_id, slot_scope, provider_id, base_url, model_name, "
                                + "ciphertext_b64, iv_b64, key_fingerprint, key_version, cipher_version, status, revoked_at) "
                                + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 2, 'ACTIVE', NULL)",
                        id, ownerId, cleanScope, cleanProvider, cleanBaseUrl, cleanModel,
                        sealed.ciphertextB64(), sealed.ivB64(), fingerprint, nextVersion);
            } else {
                Map<String, Object> row = existing.getFirst();
                id = String.valueOf(row.get("id"));
                db.update(
                        "UPDATE pf_user_provider_key SET provider_id=?, base_url=?, model_name=?, "
                                + "ciphertext_b64=?, iv_b64=?, key_fingerprint=?, key_version=?, "
                                + "cipher_version=2, status='ACTIVE', revoked_at=NULL, updated_at=NOW(3) "
                                + "WHERE id=? AND owner_id=?",
                        cleanProvider, cleanBaseUrl, cleanModel,
                        sealed.ciphertextB64(), sealed.ivB64(), fingerprint, nextVersion,
                        id, ownerId);
            }
            log.info("byok_credential_saved owner_id={} slot_scope={} provider={} key_version={} fingerprint={}",
                    ownerId, cleanScope, cleanProvider, nextVersion, fingerprint);

            List<Map<String, Object>> saved = db.queryForList(
                    "SELECT id, slot_scope, provider_id, base_url, model_name, key_fingerprint, "
                            + "key_version, cipher_version, status, updated_at, revoked_at "
                            + "FROM pf_user_provider_key WHERE id=? AND owner_id=?",
                    id, ownerId);
            return maskedRow(saved.getFirst());
        });
    }

    public Map<String, Object> revoke(long ownerId, String slotScope) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        String cleanScope = normalizeScope(slotScope);
        int updated = db.update(
                "UPDATE pf_user_provider_key SET ciphertext_b64='', iv_b64='', key_fingerprint='••••', "
                        + "base_url=NULL, model_name=NULL, status='REVOKED', revoked_at=NOW(3), updated_at=NOW(3) "
                        + "WHERE owner_id=? AND slot_scope=? AND status='ACTIVE'",
                ownerId, cleanScope);
        if (updated != 1) {
            throw ApiError.missing();
        }
        log.info("byok_credential_revoked owner_id={} slot_scope={}", ownerId, cleanScope);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("slot_scope", cleanScope);
        out.put("runtime_wired", WIRED_SCOPES.contains(cleanScope));
        out.put("configured", false);
        out.put("status", "REVOKED");
        return out;
    }

    /**
     * Internal backend resolution for active user credentials. Never called from a controller to
     * serialize into HTTP responses; decrypted plaintext stays ephemeral in memory.
     */
    public Optional<ResolvedCredential> resolveActive(long ownerId, String slotScope) {
        if (ownerId <= 0 || !cipher.isConfigured() || slotScope == null) {
            return Optional.empty();
        }
        String cleanScope = slotScope.trim().toUpperCase(Locale.ROOT);
        if (!WIRED_SCOPES.contains(cleanScope)) {
            return Optional.empty();
        }
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT provider_id, base_url, model_name, ciphertext_b64, iv_b64, key_fingerprint, key_version "
                        + "FROM pf_user_provider_key WHERE owner_id=? AND slot_scope=? AND status='ACTIVE' AND cipher_version=2",
                ownerId, cleanScope);
        if (rows.size() != 1) {
            return Optional.empty();
        }
        Map<String, Object> row = rows.getFirst();
        String providerId = String.valueOf(row.get("provider_id"));
        String ciphertext = row.get("ciphertext_b64") == null ? "" : String.valueOf(row.get("ciphertext_b64"));
        String iv = row.get("iv_b64") == null ? "" : String.valueOf(row.get("iv_b64"));
        if (ciphertext.isBlank() || iv.isBlank()) {
            return Optional.empty();
        }
        String baseUrl = (String) row.get("base_url");
        String model = (String) row.get("model_name");
        int version = ((Number) row.get("key_version")).intValue();
        var binding = new ByokCipher.Binding(ownerId, cleanScope, providerId, baseUrl, model, version);
        try {
            String plaintext = cipher.decrypt(ciphertext, iv, binding);
            return Optional.of(new ResolvedCredential(ownerId, cleanScope, providerId, baseUrl, model, plaintext,
                    String.valueOf(row.get("key_fingerprint")), version));
        } catch (IllegalStateException decryptFailure) {
            log.warn("byok_credential_decrypt_failed owner_id={} slot_scope={} type={}",
                    ownerId, cleanScope, decryptFailure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    public boolean hasActive(long ownerId, String slotScope) {
        if (ownerId <= 0 || !cipher.isConfigured() || slotScope == null) {
            return false;
        }
        String cleanScope = slotScope.trim().toUpperCase(Locale.ROOT);
        if (!WIRED_SCOPES.contains(cleanScope)) {
            return false;
        }
        Integer count = db.queryForObject(
                "SELECT COUNT(*) FROM pf_user_provider_key WHERE owner_id=? AND slot_scope=? AND status='ACTIVE' AND cipher_version=2",
                Integer.class, ownerId, cleanScope);
        return count != null && count > 0;
    }

    private Map<String, Object> maskedRow(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("credential_id", String.valueOf(row.get("id")));
        String scope = String.valueOf(row.get("slot_scope"));
        boolean wired = WIRED_SCOPES.contains(scope);
        boolean legacy = ((Number) row.get("cipher_version")).intValue() != 2;
        out.put("slot_scope", scope);
        out.put("runtime_wired", wired);
        out.put("configured", wired && !legacy && "ACTIVE".equals(row.get("status")));
        out.put("status", legacy ? "ROTATION_REQUIRED" : row.get("status"));
        out.put("provider_id", String.valueOf(row.get("provider_id")));
        out.put("base_url", row.get("base_url"));
        out.put("model_name", row.get("model_name"));
        out.put("key_fingerprint", String.valueOf(row.get("key_fingerprint")));
        out.put("key_version", row.get("key_version") instanceof Number n ? n.intValue() : 1);
        out.put("updated_at", UtcTimestamps.format(row.get("updated_at")));
        return out;
    }

    private static String normalizeScope(String slotScope) {
        String clean = slotScope == null ? "" : slotScope.trim().toUpperCase(Locale.ROOT);
        if (!VALID_SCOPES.contains(clean)) {
            throw ApiError.bad("unsupported credential slot scope");
        }
        return clean;
    }

    private static String validateProvider(String providerId) {
        String clean = providerId == null ? "" : providerId.trim();
        if (!SAFE_ID.matcher(clean).matches()) {
            throw ApiError.bad("invalid provider_id");
        }
        return clean;
    }

    @Nullable
    private static String validateModel(@Nullable String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return null;
        }
        String clean = modelName.trim();
        if (!SAFE_MODEL.matcher(clean).matches()) {
            throw ApiError.bad("invalid model_name");
        }
        return clean;
    }

    private static String validateApiKey(String rawApiKey) {
        if (rawApiKey == null) {
            throw ApiError.bad("invalid api_key");
        }
        String clean = rawApiKey.strip();
        if (clean.length() < MIN_KEY_LEN || clean.length() > MAX_KEY_LEN
                || CONTROL_CHARS.matcher(clean).find()
                || clean.contains(" ") || clean.contains("\t")) {
            throw ApiError.bad("invalid api_key");
        }
        return clean;
    }

    @Nullable
    private String validateBaseUrl(@Nullable String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return null;
        }
        String clean = baseUrl.trim();
        if (clean.length() > MAX_BASE_URL_LEN || CONTROL_CHARS.matcher(clean).find()) {
            throw ApiError.bad("invalid credential base_url");
        }
        try {
            return urlGuard.validate(URI.create(clean)).toString();
        } catch (IllegalArgumentException ex) {
            throw ApiError.bad("invalid credential base_url");
        }
    }

    public static boolean isOfficialPrimary(String providerId, @Nullable String baseUrl) {
        return "deepseek-official".equals(providerId)
                && (baseUrl == null || baseUrl.isBlank() || DEEPSEEK_URL.equalsIgnoreCase(baseUrl.trim()));
    }
}
