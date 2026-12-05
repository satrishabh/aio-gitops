package com.aio.platform.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import org.junit.jupiter.api.Test;

class CredentialCipherTest {
    static final String K1 = Base64.getEncoder().encodeToString(new byte[32]);
    static final String K2 = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes());

    @Test
    void roundTripsAndNeverStoresThePlainText() {
        var c = new CredentialCipher(K1, "v1", "", "");
        String stored = c.encrypt("ghu_secretToken");
        assertThat(stored).startsWith("v1:").doesNotContain("ghu_secretToken");
        assertThat(c.encrypt("ghu_secretToken")).isNotEqualTo(stored); // random IV
        assertThat(c.decrypt(stored)).isEqualTo("ghu_secretToken");
    }

    @Test
    void tamperingOrTheWrongKeyFails() {
        var c = new CredentialCipher(K1, "v1", "", "");
        String stored = c.encrypt("token");
        byte[] raw = Base64.getDecoder().decode(stored.substring(3));
        raw[raw.length - 1] ^= 1;
        assertThatThrownBy(() -> c.decrypt("v1:" + Base64.getEncoder().encodeToString(raw))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new CredentialCipher(K2, "v1", "", "").decrypt(stored)).isInstanceOf(IllegalStateException.class);
        // the key id is authenticated: relabelling a ciphertext under another id does not decrypt
        var both = new CredentialCipher(K1, "v2", K1, "v1");
        assertThatThrownBy(() -> both.decrypt("v2:" + stored.substring(3))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aPreviousKeyStillDecryptsDuringARotation() {
        String old = new CredentialCipher(K1, "v1", "", "").encrypt("token");
        var rotated = new CredentialCipher(K2, "v2", K1, "v1");
        assertThat(rotated.decrypt(old)).isEqualTo("token");
        assertThat(rotated.needsRotation(old)).isTrue();
        assertThat(rotated.needsRotation(rotated.encrypt("token"))).isFalse();
        assertThatThrownBy(() -> new CredentialCipher(K2, "v2", "", "").decrypt(old)).hasMessageContaining("unknown key id v1");
    }

    @Test
    void misconfigurationIsRefusedAndNoKeyMeansDisabled() {
        assertThat(new CredentialCipher("", "v1", "", "").enabled()).isFalse();
        assertThatThrownBy(() -> new CredentialCipher("", "v1", "", "").encrypt("x")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new CredentialCipher(Base64.getEncoder().encodeToString(new byte[16]), "v1", "", ""))
                .hasMessageContaining("32 bytes");
        assertThatThrownBy(() -> new CredentialCipher(K1, "v1", K2, "v1")).hasMessageContaining("own id");
        assertThatThrownBy(() -> new CredentialCipher(K1, "bad id!", "", "")).hasMessageContaining("invalid credential key id");
    }
}
