package com.aio.platform.github;

import com.aio.platform.domain.GitHubConnection;
import com.aio.platform.github.GitHubAppClient.GitHubAuthorizationException;
import com.aio.platform.github.GitHubAppClient.Installation;
import com.aio.platform.repo.GitHubConnectionRepo;
import com.aio.platform.service.AuditService;
import jakarta.servlet.http.HttpSession;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/**
 * Per-user GitHub App connections (docs/architecture/GITHUB-AND-DELIVERY.md, stage 1).
 *
 * <ul>
 *   <li><b>Start</b>: a random state and a PKCE verifier are kept in the user's server-side session, bound to the AIO
 *       subject, single use, valid 10 minutes. The browser only ever carries the state and the authorization code.</li>
 *   <li><b>Callback</b>: same session, same subject, unexpired, unused state; the code is exchanged server-side and the
 *       GitHub account is identified by its numeric id from {@code /user}, never by email or login. A GitHub account
 *       connects to at most one AIO user.</li>
 *   <li><b>Tokens</b> are stored encrypted ({@link CredentialCipher}), refreshed when expired, never returned.</li>
 *   <li><b>Installations and repositories</b> are read live with the user's token, so only what both the user and the
 *       App can access is listed; an installation id from the browser is checked against that list.</li>
 *   <li><b>Disconnect</b> revokes the token at GitHub (best effort) and wipes it; GitHub's revocation webhook marks the
 *       connection REVOKED. Neither touches projects, builds or deployments. Connecting grants no AIO role.</li>
 * </ul>
 */
@Service
public class GitHubConnectionService {
    private static final Logger log = LoggerFactory.getLogger(GitHubConnectionService.class);
    static final String SESSION_KEY = "aio.github.oauth";
    static final Duration STATE_TTL = Duration.ofMinutes(10);
    private static final Duration REFRESH_MARGIN = Duration.ofMinutes(5);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final GitHubConnectionRepo connections;
    private final GitHubAppClient github;
    private final GitHubAppSettings settings;
    private final CredentialCipher cipher;
    private final AuditService audit;

    public GitHubConnectionService(GitHubConnectionRepo connections, GitHubAppClient github, GitHubAppSettings settings,
                                   CredentialCipher cipher, AuditService audit) {
        this.connections = connections;
        this.github = github;
        this.settings = settings;
        this.cipher = cipher;
        this.audit = audit;
    }

    /** Pending authorization, kept only in the server-side session. */
    record PendingState(String state, String verifier, String subject, Instant expiresAt) implements java.io.Serializable {}

    // ------------------------------------------------------------------ status

    public Map<String, Object> status(String subject) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configured", settings.configured());
        out.put("installUrl", settings.installUrl());
        GitHubConnection c = subject == null ? null : connections.findByOwnerSubject(subject).orElse(null);
        out.put("status", c == null ? "NOT_CONNECTED" : c.status);
        if (c != null && GitHubConnection.CONNECTED.equals(c.status)) {
            out.put("login", c.githubLogin);
            out.put("connectedAt", c.connectedAt);
        }
        return out;
    }

    // ------------------------------------------------------------------ connect

    /** Returns the GitHub authorization URL to send the browser to. */
    public String start(HttpSession session, String subject) {
        requireConfigured();
        requireSubject(subject);
        String state = random(32), verifier = random(48);
        session.setAttribute(SESSION_KEY, new PendingState(state, verifier, subject, Instant.now().plus(STATE_TTL)));
        return settings.webUrl + "/login/oauth/authorize?client_id=" + enc(settings.clientId)
                + "&redirect_uri=" + enc(settings.callbackUrl())
                + "&state=" + enc(state)
                + "&code_challenge=" + enc(challenge(verifier)) + "&code_challenge_method=S256";
    }

    /**
     * Completes the authorization. Throws {@link IllegalArgumentException} with a short reason for any state problem;
     * nothing is stored unless every check passes.
     */
    public GitHubConnection complete(HttpSession session, String subject, String actor, String code, String state) {
        requireConfigured();
        requireSubject(subject);
        Object held = session.getAttribute(SESSION_KEY);
        session.removeAttribute(SESSION_KEY); // single use, also when a check below fails
        if (!(held instanceof PendingState p)) throw new IllegalArgumentException("no_pending_authorization");
        if (state == null || !MessageDigest.isEqual(p.state().getBytes(StandardCharsets.UTF_8), state.getBytes(StandardCharsets.UTF_8)))
            throw new IllegalArgumentException("state_mismatch");
        if (!p.subject().equals(subject)) throw new IllegalArgumentException("state_mismatch");
        if (Instant.now().isAfter(p.expiresAt())) throw new IllegalArgumentException("state_expired");
        if (code == null || code.isBlank() || code.length() > 200) throw new IllegalArgumentException("missing_code");

        GitHubAppClient.Tokens tokens = github.exchangeCode(code, p.verifier());
        GitHubAppClient.GitHubUser user = github.user(tokens.accessToken());
        for (GitHubConnection other : connections.findByGithubUserIdAndStatus(user.id(), GitHubConnection.CONNECTED))
            if (!other.ownerSubject.equals(subject)) {
                tryRevoke(tokens.accessToken());
                throw new IllegalArgumentException("github_account_connected_to_another_user");
            }
        GitHubConnection c = connections.findByOwnerSubject(subject).orElseGet(GitHubConnection::new);
        c.ownerSubject = subject;
        c.githubUserId = user.id();
        c.githubLogin = user.login();
        c.status = GitHubConnection.CONNECTED;
        store(c, tokens);
        c.connectedAt = Instant.now();
        try {
            c = connections.saveAndFlush(c);
        } catch (DataIntegrityViolationException race) { // another AIO user connected this account at the same moment
            tryRevoke(tokens.accessToken());
            throw new IllegalArgumentException("github_account_connected_to_another_user");
        }
        audit.record(actor, "github.connect", "@" + user.login(), "GitHub user id " + user.id());
        return c;
    }

    // ------------------------------------------------------------------ use

    public List<Installation> installations(String subject) {
        return withToken(subject, github::installations);
    }

    /** Repositories of one installation; the installation must be one GitHub lists for this user. */
    public GitHubAppClient.RepositoryPage repositories(String subject, long installationId, int page) {
        return withToken(subject, token -> {
            boolean visible = github.installations(token).stream().anyMatch(i -> i.id() == installationId && !i.suspended());
            if (!visible) throw new NoSuchElementException("installation not available to this connection");
            return github.repositories(token, installationId, Math.max(1, page), 50);
        });
    }

    /**
     * Runs a call with the user's token. GitHub answering 401 means the authorization is gone (for example revoked
     * while AIO slept and the revocation webhook was not delivered): the connection becomes REVOKED, as the webhook
     * would have made it.
     */
    private <T> T withToken(String subject, java.util.function.Function<String, T> call) {
        String token = token(subject);
        try {
            return call.apply(token);
        } catch (org.springframework.web.client.HttpClientErrorException.Unauthorized e) {
            connections.findByOwnerSubject(subject).filter(c -> GitHubConnection.CONNECTED.equals(c.status))
                    .ifPresent(c -> expire(c, "GitHub refused the token (401)"));
            throw new NoSuchElementException("GitHub connection expired; connect again");
        }
    }

    /**
     * A valid user access token for this subject, refreshed when (nearly) expired. Throws when there is no working
     * connection: callers must not fall back to the platform token.
     */
    String token(String subject) {
        requireConfigured();
        GitHubConnection c = connections.findByOwnerSubject(requireSubject(subject))
                .filter(x -> GitHubConnection.CONNECTED.equals(x.status))
                .orElseThrow(() -> new NoSuchElementException("GitHub is not connected"));
        boolean fresh = c.accessExpiresAt == null || Instant.now().plus(REFRESH_MARGIN).isBefore(c.accessExpiresAt);
        if (fresh && !cipher.needsRotation(c.accessTokenEnc)) return cipher.decrypt(c.accessTokenEnc);
        if (fresh) { // re-encrypt under the current key
            String plain = cipher.decrypt(c.accessTokenEnc);
            c.accessTokenEnc = cipher.encrypt(plain);
            if (c.refreshTokenEnc != null) c.refreshTokenEnc = cipher.encrypt(cipher.decrypt(c.refreshTokenEnc));
            c.keyId = cipher.currentKeyId();
            connections.save(c);
            return plain;
        }
        if (c.refreshTokenEnc == null || (c.refreshExpiresAt != null && Instant.now().isAfter(c.refreshExpiresAt)))
            return expire(c, "refresh token expired");
        try {
            GitHubAppClient.Tokens t = github.refresh(cipher.decrypt(c.refreshTokenEnc));
            store(c, t);
            connections.save(c);
            return t.accessToken();
        } catch (GitHubAuthorizationException e) {
            return expire(c, "refresh refused");
        }
    }

    private String expire(GitHubConnection c, String why) {
        c.status = GitHubConnection.REVOKED;
        wipe(c);
        connections.save(c);
        audit.record("aio-platform", "github.expired", "@" + c.githubLogin, why);
        throw new NoSuchElementException("GitHub connection expired; connect again");
    }

    // ------------------------------------------------------------------ disconnect and revocation

    public void disconnect(String subject, String actor) {
        GitHubConnection c = connections.findByOwnerSubject(requireSubject(subject)).orElse(null);
        if (c == null || !GitHubConnection.CONNECTED.equals(c.status)) return;
        if (c.accessTokenEnc != null) {
            try { tryRevoke(cipher.decrypt(c.accessTokenEnc)); }
            catch (IllegalStateException e) { log.warn("could not decrypt token of @{} for revocation", c.githubLogin); }
        }
        c.status = GitHubConnection.DISCONNECTED;
        wipe(c);
        connections.save(c);
        audit.record(actor, "github.disconnect", "@" + c.githubLogin, "");
    }

    /** GitHub's {@code github_app_authorization} webhook: the user revoked the App's authorization. */
    public int revokedOnGitHub(long githubUserId) {
        int n = 0;
        for (GitHubConnection c : connections.findByGithubUserIdAndStatus(githubUserId, GitHubConnection.CONNECTED)) {
            c.status = GitHubConnection.REVOKED;
            wipe(c);
            connections.save(c);
            audit.record("github", "github.revoked", "@" + c.githubLogin, "authorization revoked on GitHub");
            n++;
        }
        return n;
    }

    // ------------------------------------------------------------------ helpers

    private void store(GitHubConnection c, GitHubAppClient.Tokens t) {
        c.accessTokenEnc = cipher.encrypt(t.accessToken());
        c.accessExpiresAt = t.accessExpiresAt();
        if (t.refreshToken() != null) {
            c.refreshTokenEnc = cipher.encrypt(t.refreshToken());
            c.refreshExpiresAt = t.refreshExpiresAt();
        }
        c.keyId = cipher.currentKeyId();
        c.updatedAt = Instant.now();
    }

    private static void wipe(GitHubConnection c) {
        c.accessTokenEnc = null;
        c.refreshTokenEnc = null;
        c.accessExpiresAt = null;
        c.refreshExpiresAt = null;
        c.updatedAt = Instant.now();
    }

    private void tryRevoke(String token) {
        try { github.revoke(token); }
        catch (RuntimeException e) { log.warn("GitHub token revocation failed ({})", e.getClass().getSimpleName()); }
    }

    private void requireConfigured() {
        if (!settings.configured()) throw new IllegalStateException("GitHub connections are not configured on this AIO");
    }

    private static String requireSubject(String subject) {
        if (subject == null || subject.isBlank()) throw new SecurityException("not signed in");
        return subject;
    }

    private static String random(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static String challenge(String verifier) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String enc(String v) { return URLEncoder.encode(v, StandardCharsets.UTF_8); }
}
