package com.aio.platform.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.Base64;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class GitHubAppClientTest {
    MockRestServiceServer server;
    GitHubAppClient client;

    static GitHubAppSettings settings() {
        return new GitHubAppSettings("Iv1.client", "client-secret", "hook-secret", "aio-test", "https://github.example",
                "https://api.github.example", "https://aio.example.com",
                new CredentialCipher(Base64.getEncoder().encodeToString(new byte[32]), "v1", "", ""));
    }

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new GitHubAppClient(settings(), builder);
    }

    @Test
    void exchangesTheCodeWithPkceAndTheRegisteredRedirect() {
        server.expect(requestTo("https://github.example/login/oauth/access_token")).andExpect(method(HttpMethod.POST))
                .andExpect(content().formDataContains(java.util.Map.of("client_id", "Iv1.client", "code", "abc",
                        "code_verifier", "verifier-1", "redirect_uri", "https://aio.example.com/api/github/callback")))
                .andRespond(withSuccess("{\"access_token\":\"ghu_1\",\"expires_in\":28800,\"refresh_token\":\"ghr_1\",\"refresh_token_expires_in\":15897600}",
                        MediaType.APPLICATION_JSON));
        var t = client.exchangeCode("abc", "verifier-1");
        assertThat(t.accessToken()).isEqualTo("ghu_1");
        assertThat(t.refreshToken()).isEqualTo("ghr_1");
        assertThat(t.accessExpiresAt()).isAfter(java.time.Instant.now().plusSeconds(28000));
        server.verify();
    }

    @Test
    void aGitHubErrorFieldIsAnAuthorizationFailure() {
        server.expect(requestTo("https://github.example/login/oauth/access_token"))
                .andRespond(withSuccess("{\"error\":\"bad_verification_code\"}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.exchangeCode("reused", "v")).isInstanceOf(GitHubAppClient.GitHubAuthorizationException.class)
                .hasMessageContaining("bad_verification_code");
    }

    @Test
    void readsTheNumericUserIdAndTheUsersInstallations() {
        server.expect(requestTo("https://api.github.example/user")).andExpect(header("Authorization", "Bearer ghu_1"))
                .andRespond(withSuccess("{\"id\":4242,\"login\":\"alice\",\"email\":\"a@example.com\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://api.github.example/user/installations?per_page=100&page=1"))
                .andRespond(withSuccess("{\"installations\":[{\"id\":7,\"account\":{\"login\":\"alice\",\"type\":\"User\"},\"repository_selection\":\"selected\"},"
                        + "{\"id\":8,\"account\":{\"login\":\"acme\",\"type\":\"Organization\"},\"repository_selection\":\"all\",\"suspended_at\":\"2026-11-01T00:00:00Z\"}]}",
                        MediaType.APPLICATION_JSON));
        assertThat(client.user("ghu_1")).isEqualTo(new GitHubAppClient.GitHubUser(4242, "alice"));
        assertThat(client.installations("ghu_1")).containsExactly(
                new GitHubAppClient.Installation(7, "alice", "User", "selected", false),
                new GitHubAppClient.Installation(8, "acme", "Organization", "all", true));
    }

    @Test
    void revokesWithTheAppsBasicCredentials() {
        server.expect(requestTo("https://api.github.example/applications/Iv1.client/token")).andExpect(method(HttpMethod.DELETE))
                .andExpect(header("Authorization", "Basic " + Base64.getEncoder().encodeToString("Iv1.client:client-secret".getBytes())))
                .andExpect(content().json("{\"access_token\":\"ghu_1\"}"))
                .andRespond(withSuccess());
        client.revoke("ghu_1");
        server.verify();
    }
}
