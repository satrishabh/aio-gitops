package com.aio.platform.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.aio.platform.github.CredentialCipher;
import com.aio.platform.github.GitHubAppSettings;
import com.aio.platform.github.GitHubConnectionService;
import com.aio.platform.service.AuditService;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class GitHubAppWebhookControllerTest {
    static final CredentialCipher CIPHER = new CredentialCipher(Base64.getEncoder().encodeToString(new byte[32]), "v1", "", "");
    final GitHubConnectionService connections = mock(GitHubConnectionService.class);
    final AuditService audit = mock(AuditService.class);

    GitHubAppWebhookController controller(boolean configured) {
        var settings = configured
                ? new GitHubAppSettings("Iv1.client", "secret", "hook-secret", "aio", "https://github.com", "https://api.github.com", "https://aio.example.com", CIPHER)
                : new GitHubAppSettings("", "", "", "", "https://github.com", "https://api.github.com", "", CIPHER);
        return new GitHubAppWebhookController(settings, connections, audit, new ObjectMapper());
    }

    @Test
    void aRevocationEventRevokesThatGitHubUsersConnections() throws Exception {
        byte[] body = "{\"action\":\"revoked\",\"sender\":{\"id\":4242,\"login\":\"alice-gh\"}}".getBytes(StandardCharsets.UTF_8);
        when(connections.revokedOnGitHub(4242)).thenReturn(1);
        var r = controller(true).receive("github_app_authorization", sign("hook-secret", body), body);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        verify(connections).revokedOnGitHub(4242);
    }

    @Test
    void anUnsignedOrWronglySignedEventChangesNothing() throws Exception {
        byte[] body = "{\"action\":\"revoked\",\"sender\":{\"id\":4242}}".getBytes(StandardCharsets.UTF_8);
        assertThat(controller(true).receive("github_app_authorization", null, body).getStatusCode().value()).isEqualTo(401);
        assertThat(controller(true).receive("github_app_authorization", sign("other", body), body).getStatusCode().value()).isEqualTo(401);
        verifyNoInteractions(connections);
    }

    @Test
    void installationEventsAreAuditedOnly() throws Exception {
        byte[] body = "{\"action\":\"deleted\",\"installation\":{\"id\":7,\"account\":{\"login\":\"acme\"}},\"sender\":{\"login\":\"bob\"}}"
                .getBytes(StandardCharsets.UTF_8);
        assertThat(controller(true).receive("installation", sign("hook-secret", body), body).getStatusCode().value()).isEqualTo(200);
        verify(audit).record("github", "github.installation.deleted", "acme", "installation 7 by @bob");
        verifyNoInteractions(connections);
    }

    @Test
    void withoutTheAppTheEndpointIsOff() throws Exception {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        assertThat(controller(false).receive("github_app_authorization", sign("", body), body).getStatusCode().value()).isEqualTo(404);
    }

    static String sign(String secret, byte[] body) throws Exception {
        var mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(secret.isEmpty() ? new byte[1] : secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + java.util.HexFormat.of().formatHex(mac.doFinal(body));
    }
}
