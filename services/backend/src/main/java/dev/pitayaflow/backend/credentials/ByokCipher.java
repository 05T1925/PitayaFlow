package dev.pitayaflow.backend.credentials;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Authenticated AES-256-GCM cipher for user-scoped BYOK provider secrets.
 *
 * <p>Only v2 ciphertexts are accepted. Authenticate the exact canonical values written to the row,
 * including the destination, model and rotation number, before returning a secret to a consumer.
 */
public final class ByokCipher {
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int MIN_MASTER_KEY_LENGTH = 16;

    private final SecretKey key;
    private final SecureRandom random = new SecureRandom();

    public record Sealed(String ciphertextB64, String ivB64) {}
    public record Binding(long ownerId, String slotScope, String providerId, String baseUrl, String modelName, int keyVersion) {}

    public ByokCipher(String masterSecret) {
        if (masterSecret == null || masterSecret.strip().length() < MIN_MASTER_KEY_LENGTH) {
            this.key = null;
        } else {
            this.key = deriveKey(masterSecret.strip());
        }
    }

    public boolean isConfigured() {
        return key != null;
    }

    public Sealed encrypt(String plaintext, Binding binding) {
        if (key == null) {
            throw new IllegalStateException("BYOK_ENCRYPTION_UNCONFIGURED");
        }
        if (plaintext == null || plaintext.isEmpty()) {
            throw new IllegalArgumentException("plaintext api key must not be empty");
        }
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            authenticate(cipher, binding);
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return new Sealed(
                    Base64.getEncoder().encodeToString(encrypted),
                    Base64.getEncoder().encodeToString(iv));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("failed to encrypt user credential", ex);
        }
    }

    public String decrypt(String ciphertextB64, String ivB64, Binding binding) {
        if (key == null) {
            throw new IllegalStateException("BYOK_ENCRYPTION_UNCONFIGURED");
        }
        try {
            byte[] ciphertext = Base64.getDecoder().decode(ciphertextB64);
            byte[] iv = Base64.getDecoder().decode(ivB64);
            if (iv.length != IV_BYTES) {
                throw new IllegalStateException("credential iv length invalid");
            }
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            authenticate(cipher, binding);
            byte[] plain = cipher.doFinal(ciphertext);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new IllegalStateException("credential decryption authentication failed", ex);
        }
    }

    /**
     * Produce a non-reversible masked fingerprint safe to show in UI and logs. Never exposes the
     * full secret or enough characters to reconstruct short keys.
     */
    public static String maskFingerprint(String rawKey) {
        if (rawKey == null) {
            return "••••";
        }
        String trimmed = rawKey.strip();
        int len = trimmed.length();
        if (len <= 8) {
            return "••••";
        }
        String prefix = trimmed.startsWith("sk-") && len >= 12
                ? "sk-"
                : trimmed.substring(0, Math.min(2, len - 6));
        String suffix = trimmed.substring(len - 4);
        return prefix + "••••" + suffix;
    }

    private static void authenticate(Cipher cipher, Binding binding) {
        String[] fields = {"pf-byok-v2", Long.toString(binding.ownerId()), binding.slotScope(), binding.providerId(),
                binding.baseUrl(), binding.modelName(), Integer.toString(binding.keyVersion())};
        for (String field : fields) {
            byte[] bytes = field == null ? null : field.getBytes(StandardCharsets.UTF_8);
            cipher.updateAAD(ByteBuffer.allocate(Integer.BYTES).putInt(bytes == null ? -1 : bytes.length).array());
            if (bytes != null) cipher.updateAAD(bytes);
        }
    }

    private static SecretKey deriveKey(String secret) {
        try {
            // RFC 5869: Extract, then Expand with a single 32-byte block T(1) for AES-256.
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec("pf-byok-v2-salt".getBytes(StandardCharsets.UTF_8), mac.getAlgorithm()));
            byte[] prk = mac.doFinal(secret.getBytes(StandardCharsets.UTF_8));
            try {
                mac.init(new SecretKeySpec(prk, mac.getAlgorithm()));
                mac.update("pf-byok-v2/aes-256-gcm".getBytes(StandardCharsets.UTF_8));
                mac.update((byte) 1);
                return new SecretKeySpec(mac.doFinal(), "AES");
            } finally {
                Arrays.fill(prk, (byte) 0);
            }
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HKDF-SHA256 unavailable", ex);
        }
    }
}
