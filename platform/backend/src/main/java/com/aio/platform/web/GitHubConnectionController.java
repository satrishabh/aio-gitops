package com.aio.platform.web;

import com.aio.platform.github.GitHubAppClient;
import com.aio.platform.github.GitHubConnectionService;
import com.aio.platform.security.UserScope;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.*;

/**
 * The signed-in user's own GitHub App connection. Every call is scoped to the caller's issuer|subject; there is no way
 * to name another user's connection. Responses never contain tokens.
 */
@RestController
@RequestMapping("/api/github")
public class GitHubConnectionController {
    private static final Logger log = LoggerFactory.getLogger(GitHubConnectionController.class);
    /** Reasons the callback may put in its redirect; anything else becomes "failed". */
    private static final Set<String> REASONS = Set.of("no_pending_authorization", "state_mismatch", "state_expired",
            "missing_code", "github_account_connected_to_another_user", "access_denied");

    private final GitHubConnectionService connections;

    public GitHubConnectionController(GitHubConnectionService connections) {
        this.connections = connections;
    }

    @GetMapping("/connection")
    public Map<String, Object> status(@AuthenticationPrincipal OAuth2User user) {
        return connections.status(UserScope.subject(user));
    }

    /** Starts authorization; the browser goes to the returned URL. POST, so it carries the CSRF token. */
    @PostMapping("/connection/start")
    public Map<String, String> start(@AuthenticationPrincipal OAuth2User user, HttpServletRequest request) {
        return Map.of("url", connections.start(request.getSession(true), UserScope.subject(user)));
    }

    /** GitHub redirects here; always answers with a redirect to a fixed portal path. */
    @GetMapping("/callback")
    public ResponseEntity<Void> callback(@RequestParam(required = false) String code,
                                         @RequestParam(required = false) String state,
                                         @RequestParam(required = false) String error,
                                         @AuthenticationPrincipal OAuth2User user, HttpServletRequest request) {
        String target;
        if (error != null) {
            var session = request.getSession(false);
            if (session != null) session.removeAttribute("aio.github.oauth");
            target = "/?github=error&reason=" + (REASONS.contains(error) ? error : "failed");
        } else {
            try {
                connections.complete(request.getSession(true), UserScope.subject(user), Me.login(user), code, state);
                target = "/?github=connected";
            } catch (IllegalArgumentException e) {
                target = "/?github=error&reason=" + (REASONS.contains(e.getMessage()) ? e.getMessage() : "failed");
            } catch (RuntimeException e) {
                log.warn("GitHub connection failed: {}", e.getClass().getSimpleName());
                target = "/?github=error&reason=failed";
            }
        }
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(target)).build();
    }

    @DeleteMapping("/connection")
    public Map<String, Object> disconnect(@AuthenticationPrincipal OAuth2User user) {
        connections.disconnect(UserScope.subject(user), Me.login(user));
        return connections.status(UserScope.subject(user));
    }

    @GetMapping("/installations")
    public List<GitHubAppClient.Installation> installations(@AuthenticationPrincipal OAuth2User user) {
        return connections.installations(UserScope.subject(user));
    }

    @GetMapping("/installations/{installationId}/repositories")
    public GitHubAppClient.RepositoryPage repositories(@PathVariable long installationId,
                                                       @RequestParam(defaultValue = "1") int page,
                                                       @AuthenticationPrincipal OAuth2User user) {
        return connections.repositories(UserScope.subject(user), installationId, page);
    }

    @ExceptionHandler(NoSuchElementException.class)
    ResponseEntity<Map<String, String>> notConnected(NoSuchElementException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage() == null ? "not found" : e.getMessage()));
    }
}
