package com.aio.platform.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.aio.platform.domain.GitHubConnection;
import com.aio.platform.github.GitHubAppClient.Installation;
import com.aio.platform.github.GitHubAppClient.Tokens;
import com.aio.platform.repo.GitHubConnectionRepo;
import com.aio.platform.service.AuditService;
import java.net.URI;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The real service and cipher over H2; GitHub is a mock. Each repository call is its own transaction. */
@DataJpaTest(showSql = false, properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "logging.level.org.hibernate.SQL=OFF", "spring.datasource.url=jdbc:h2:mem:ghconn;MODE=PostgreSQL"})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class GitHubConnectionServiceTest {
    static final String ALICE = "https://id.example|alice-sub", BOB = "https://id.example|bob-sub";

    @Autowired GitHubConnectionRepo repo;
    GitHubAppClient github;
    AuditService audit;
    CredentialCipher cipher;
    GitHubConnectionService service;

    @BeforeEach
    void setUp() {
        repo.deleteAll();
        github = mock(GitHubAppClient.class);
        audit = mock(AuditService.class);
        cipher = new CredentialCipher(Base64.getEncoder().encodeToString(new byte[32]), "v1", "", "");
        GitHubAppSettings settings = new GitHubAppSettings("Iv1.client", "secret", "hook", "aio-test", "https://github.com",
                "https://api.github.com", "https://aio.example.com", cipher);
        service = new GitHubConnectionService(repo, github, settings, cipher, audit);
        when(github.exchangeCode(anyString(), anyString())).thenReturn(
                new Tokens("ghu_alice", Instant.now().plusSeconds(28800), "ghr_alice", Instant.now().plusSeconds(15_000_000)));
        when(github.user("ghu_alice")).thenReturn(new GitHubAppClient.GitHubUser(4242, "alice-gh"));
    }

    @Test
    void startSendsStateAndAPkceChallengeAndKeepsTheVerifierServerSide() {
        MockHttpSession session = new MockHttpSession();
        Map<String, String> q = query(service.start(session, ALICE));
        assertThat(q).containsEntry("client_id", "Iv1.client")
                .containsEntry("redirect_uri", "https://aio.example.com/api/github/callback")
                .containsEntry("code_challenge_method", "S256");
        var pending = (GitHubConnectionService.PendingState) session.getAttribute(GitHubConnectionService.SESSION_KEY);
        assertThat(pending.state()).isEqualTo(q.get("state"));
        assertThat(pending.subject()).isEqualTo(ALICE);
        assertThat(GitHubConnectionService.challenge(pending.verifier())).isEqualTo(q.get("code_challenge"));
        assertThat(q).doesNotContainValue(pending.verifier());
    }

    @Test
    void aCompletedConnectionIsLinkedByNumericIdAndStoresOnlyCiphertext() {
        MockHttpSession session = new MockHttpSession();
        String state = query(service.start(session, ALICE)).get("state");
        GitHubConnection c = service.complete(session, ALICE, "alice", "code-1", state);

        assertThat(c.status).isEqualTo(GitHubConnection.CONNECTED);
        assertThat(c.githubUserId).isEqualTo(4242);
        GitHubConnection stored = repo.findByOwnerSubject(ALICE).orElseThrow();
        assertThat(stored.accessTokenEnc).startsWith("v1:").doesNotContain("ghu_alice");
        assertThat(stored.refreshTokenEnc).doesNotContain("ghr_alice");
        assertThat(service.status(ALICE)).containsEntry("status", "CONNECTED").containsEntry("login", "alice-gh")
                .doesNotContainKeys("token", "accessToken", "accessTokenEnc");
        verify(audit).record("alice", "github.connect", "@alice-gh", "GitHub user id 4242");
        // the verifier from start() is the one sent to GitHub
        verify(github).exchangeCode(eq("code-1"), anyString());
    }

    @Test
    void aStateIsSingleUseBoundToTheSessionAndTheUserAndExpires() {
        MockHttpSession session = new MockHttpSession();
        String state = query(service.start(session, ALICE)).get("state");
        service.complete(session, ALICE, "alice", "code-1", state);
        // replay of the same callback
        assertThatThrownBy(() -> service.complete(session, ALICE, "alice", "code-1", state)).hasMessage("no_pending_authorization");

        // another session (e.g. a link sent to someone else) has no pending authorization
        MockHttpSession mine = new MockHttpSession();
        String s2 = query(service.start(mine, ALICE)).get("state");
        assertThatThrownBy(() -> service.complete(new MockHttpSession(), ALICE, "alice", "c", s2)).hasMessage("no_pending_authorization");

        // a forged state, and a different signed-in user in the same session
        String s3 = query(service.start(mine, ALICE)).get("state");
        assertThatThrownBy(() -> service.complete(mine, ALICE, "alice", "c", s3 + "x")).hasMessage("state_mismatch");
        query(service.start(mine, ALICE));
        String s4 = ((GitHubConnectionService.PendingState) mine.getAttribute(GitHubConnectionService.SESSION_KEY)).state();
        assertThatThrownBy(() -> service.complete(mine, BOB, "bob", "c", s4)).hasMessage("state_mismatch");

        // expired
        mine.setAttribute(GitHubConnectionService.SESSION_KEY,
                new GitHubConnectionService.PendingState("st", "ver", ALICE, Instant.now().minusSeconds(1)));
        assertThatThrownBy(() -> service.complete(mine, ALICE, "alice", "c", "st")).hasMessage("state_expired");
        verify(github, times(1)).exchangeCode(anyString(), anyString()); // only the first, valid callback reached GitHub
    }

    @Test
    void aGitHubAccountConnectsToAtMostOneAioUser() {
        connect(ALICE);
        when(github.exchangeCode(anyString(), anyString())).thenReturn(new Tokens("ghu_bob", null, null, null));
        when(github.user("ghu_bob")).thenReturn(new GitHubAppClient.GitHubUser(4242, "alice-gh")); // same GitHub account
        MockHttpSession session = new MockHttpSession();
        String state = query(service.start(session, BOB)).get("state");
        assertThatThrownBy(() -> service.complete(session, BOB, "bob", "c", state)).hasMessage("github_account_connected_to_another_user");
        verify(github).revoke("ghu_bob");
        assertThat(repo.findByOwnerSubject(BOB)).isEmpty();
    }

    @Test
    void repositoriesOnlyOfInstallationsGitHubListsForThisUser() {
        connect(ALICE);
        when(github.installations("ghu_alice")).thenReturn(List.of(
                new Installation(7, "alice-gh", "User", "selected", false),
                new Installation(8, "acme", "Organization", "all", true)));
        when(github.repositories("ghu_alice", 7, 1, 50)).thenReturn(new GitHubAppClient.RepositoryPage(List.of(), 0));

        assertThat(service.repositories(ALICE, 7, 1).totalCount()).isZero();
        // another user's installation id, and a suspended one, are refused before any repository call
        assertThatThrownBy(() -> service.repositories(ALICE, 99, 1)).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> service.repositories(ALICE, 8, 1)).isInstanceOf(NoSuchElementException.class);
        verify(github, never()).repositories(anyString(), eq(99L), anyInt(), anyInt());
        // without a connection there is no fallback to the platform token
        assertThatThrownBy(() -> service.installations(BOB)).isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void anExpiredAccessTokenIsRefreshedAndARefusedRefreshRevokesTheConnection() {
        connect(ALICE);
        GitHubConnection c = repo.findByOwnerSubject(ALICE).orElseThrow();
        c.accessExpiresAt = Instant.now().minusSeconds(60);
        repo.saveAndFlush(c);
        when(github.refresh("ghr_alice")).thenReturn(new Tokens("ghu_new", Instant.now().plusSeconds(28800), "ghr_new", null));
        assertThat(service.token(ALICE)).isEqualTo("ghu_new");
        assertThat(cipher.decrypt(repo.findByOwnerSubject(ALICE).orElseThrow().refreshTokenEnc)).isEqualTo("ghr_new");

        c = repo.findByOwnerSubject(ALICE).orElseThrow();
        c.accessExpiresAt = Instant.now().minusSeconds(60);
        repo.saveAndFlush(c);
        when(github.refresh("ghr_new")).thenThrow(new GitHubAppClient.GitHubAuthorizationException("bad_refresh_token"));
        assertThatThrownBy(() -> service.token(ALICE)).hasMessageContaining("expired");
        GitHubConnection revoked = repo.findByOwnerSubject(ALICE).orElseThrow();
        assertThat(revoked.status).isEqualTo(GitHubConnection.REVOKED);
        assertThat(revoked.accessTokenEnc).isNull();
        assertThat(revoked.refreshTokenEnc).isNull();
    }

    @Test
    void aTokenGitHubRefusesMarksTheConnectionRevoked() {
        connect(ALICE); // e.g. revoked on GitHub while AIO slept, so the webhook never arrived
        when(github.installations("ghu_alice")).thenThrow(org.springframework.web.client.HttpClientErrorException.create(
                org.springframework.http.HttpStatus.UNAUTHORIZED, "Unauthorized", null, null, null));
        assertThatThrownBy(() -> service.installations(ALICE)).isInstanceOf(NoSuchElementException.class).hasMessageContaining("connect again");
        GitHubConnection c = repo.findByOwnerSubject(ALICE).orElseThrow();
        assertThat(c.status).isEqualTo(GitHubConnection.REVOKED);
        assertThat(c.accessTokenEnc).isNull();
    }

    @Test
    void disconnectRevokesAtGitHubAndWipesTheTokens() {
        connect(ALICE);
        service.disconnect(ALICE, "alice");
        GitHubConnection c = repo.findByOwnerSubject(ALICE).orElseThrow();
        assertThat(c.status).isEqualTo(GitHubConnection.DISCONNECTED);
        assertThat(c.accessTokenEnc).isNull();
        verify(github).revoke("ghu_alice");
        verify(audit).record("alice", "github.disconnect", "@alice-gh", "");
        assertThat(service.status(ALICE)).containsEntry("status", "DISCONNECTED").doesNotContainKey("login");
        // a GitHub outage while revoking does not block disconnecting
        connect(ALICE);
        doThrow(new IllegalStateException("GitHub down")).when(github).revoke(anyString());
        service.disconnect(ALICE, "alice");
        assertThat(repo.findByOwnerSubject(ALICE).orElseThrow().status).isEqualTo(GitHubConnection.DISCONNECTED);
    }

    @Test
    void githubsRevocationWebhookRevokesEveryConnectionOfThatAccount() {
        connect(ALICE);
        assertThat(service.revokedOnGitHub(4242)).isEqualTo(1);
        assertThat(repo.findByOwnerSubject(ALICE).orElseThrow().status).isEqualTo(GitHubConnection.REVOKED);
        assertThat(service.revokedOnGitHub(4242)).isZero(); // redelivery is harmless
        assertThat(service.revokedOnGitHub(1)).isZero();
    }

    @Test
    void nothingWorksUntilTheAppIsConfigured() {
        var off = new GitHubConnectionService(repo, github, new GitHubAppSettings("", "", "", "", "https://github.com",
                "https://api.github.com", "https://aio.example.com", cipher), cipher, audit);
        assertThat(off.status(ALICE)).containsEntry("configured", false);
        assertThatThrownBy(() -> off.start(new MockHttpSession(), ALICE)).hasMessageContaining("not configured");
        // a configured App without a credential key is still off
        var noKey = new CredentialCipher("", "v1", "", "");
        assertThat(new GitHubAppSettings("id", "s", "h", "slug", "https://github.com", "https://api.github.com",
                "https://aio.example.com", noKey).configured()).isFalse();
    }

    private void connect(String subject) {
        MockHttpSession session = new MockHttpSession();
        String state = query(service.start(session, subject)).get("state");
        service.complete(session, subject, "alice", "code", state);
    }

    private static Map<String, String> query(String url) {
        return java.util.Arrays.stream(URI.create(url).getRawQuery().split("&")).map(kv -> kv.split("=", 2))
                .collect(Collectors.toMap(kv -> kv[0], kv -> java.net.URLDecoder.decode(kv[1], java.nio.charset.StandardCharsets.UTF_8)));
    }
}
