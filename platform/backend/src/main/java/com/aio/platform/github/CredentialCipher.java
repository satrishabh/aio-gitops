package com.aio.platform.github;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Encrypts stored credentials (GitHub user tokens) with AES-256-GCM. Ciphertext format: {@code <keyId>:<base64(iv|ct)>}.
 *
 * <p>Keys come from {@code AIO_CREDENTIAL_KEY} (current, id {@code v1} unless {@code AIO_CREDENTIAL_KEY_ID} is set) and
 * optionally {@code AIO_CREDENTIAL_KEY_PREVIOUS} / {@code AIO_CREDENTIAL_KEY_PREVIOUS_ID} for rotation: values
 * encrypted under the previous key still decrypt and are re-encrypted under the current key on their next write.
 * Each key is 32 random bytes, base64-encoded ({@code openssl rand -base64 32}). Without a current key the cipher is
 * disabled and features that store credentials stay off.
 */
@Component
public class CredentialCipher {
    private static final int IV_BYTES = 12, TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String currentId;
    private final Map<String, SecretKeySpec> keys = new LinkedHashMap<>();

    public CredentialCipher(@Value("${app.credentials.key:}") String key,
                            @Value("${app.credentials.key-id:v1}") String keyId,
                            @Value("${app.credentials.previous-key:}") String previousKey,
                            @Value("${app.credentials.previous-key-id:}") String previousKeyId) {
        this.currentId = key == null || key.isBlank() ? null : requireId(keyId);
        if (currentId != null) keys.put(currentId, aes(key));
        if (previousKey != null && !previousKey.isBlank()) {
            String id = requireId(previousKeyId);
            if (id.equals(currentId)) throw new IllegalStateException("previous credential key needs its own id");
            keys.put(id, aes(previousKey));
        }
    }

    public boolean enabled() { return currentId != null; }

    public String currentKeyId() { return currentId; }

    public String encrypt(String plain) {
        if (plain == null) return null;
        if (!enabled()) throw new IllegalStateException("no credential key configured (AIO_CREDENTIAL_KEY)");
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, keys.get(currentId), new GCMParameterSpec(TAG_BITS, iv));
            c.updateAAD(currentId.getBytes(StandardCharsets.UTF_8)); // binds the ciphertext to its key id
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(ct, 0, out, iv.length, ct.length);
            return currentId + ":" + Base64.getEncoder().encodeToString(out);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("encryption failed", e);
        }
    }

    public String decrypt(String stored) {
        if (stored == null) return null;
        int colon = stored.indexOf(':');
        if (colon <= 0) throw new IllegalStateException("stored credential has no key id");
        String id = stored.substring(0, colon);
        SecretKeySpec key = keys.get(id);
        if (key == null) throw new IllegalStateException("stored credential uses unknown key id " + id);
        try {
            byte[] in = Base64.getDecoder().decode(stored.substring(colon + 1));
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, in, 0, IV_BYTES));
            c.updateAAD(id.getBytes(StandardCharsets.UTF_8));
            return new String(c.doFinal(in, IV_BYTES, in.length - IV_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("stored credential could not be decrypted");
        }
    }

    /** True when the value was written under an older key and should be re-encrypted. */
    public boolean needsRotation(String stored) {
        return stored != null && enabled() && !stored.startsWith(currentId + ":");
    }

    private static String requireId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,20}")) throw new IllegalStateException("invalid credential key id: " + id);
        return id;
    }

    private static SecretKeySpec aes(String base64) {
        byte[] raw;
        try { raw = Base64.getDecoder().decode(base64.trim()); }
        catch (IllegalArgumentException e) { throw new IllegalStateException("credential key is not base64"); }
        if (raw.length != 32) throw new IllegalStateException("credential key must be 32 bytes (openssl rand -base64 32)");
        return new SecretKeySpec(raw, "AES");
    }
}
