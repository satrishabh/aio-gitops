package com.aio.platform.web;

import com.aio.platform.github.GitHubAppSettings;
import com.aio.platform.github.GitHubConnectionService;
import com.aio.platform.service.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The AIO GitHub App's webhook (App settings, "Webhook URL": {@code <public-url>/api/webhooks/github-app}).
 * Authenticated by the App webhook secret (HMAC of the raw body), not by session.
 *
 * <p>Handled: {@code github_app_authorization} (a user revoked the App's authorization: their connection becomes
 * REVOKED and its tokens are wiped) and {@code installation} (installed, deleted, suspended: audited; installations
 * are always read live, so nothing is cached to invalidate). Both are idempotent, so a redelivered event is harmless.
 */
@RestController
public class GitHubAppWebhookController {
    private static final Logger log = LoggerFactory.getLogger(GitHubAppWebhookController.class);

    private final GitHubAppSettings settings;
    private final GitHubConnectionService connections;
    private final AuditService audit;
    private final ObjectMapper json;

    public GitHubAppWebhookController(GitHubAppSettings settings, GitHubConnectionService connections,
                                      AuditService audit, ObjectMapper json) {
        this.settings = settings;
        this.connections = connections;
        this.audit = audit;
        this.json = json;
    }

    @PostMapping("/api/webhooks/github-app")
    public ResponseEntity<String> receive(@RequestHeader(value = "X-GitHub-Event", required = false) String event,
                                          @RequestHeader(value = "X-Hub-Signature-256", required = false) String sig,
                                          @RequestBody byte[] body) throws Exception {
        if (!settings.configured()) return ResponseEntity.status(404).body("GitHub App not configured");
        if (!WebhookController.validSignature(settings.webhookSecret(), body, sig)) return ResponseEntity.status(401).body("bad signature");
        JsonNode e = json.readTree(body);
        String action = e.path("action").asString("");
        if ("github_app_authorization".equals(event) && "revoked".equals(action)) {
            long userId = e.path("sender").path("id").asLong(0);
            if (userId <= 0) return ResponseEntity.badRequest().body("no sender id");
            int n = connections.revokedOnGitHub(userId);
            return ResponseEntity.ok("revoked " + n);
        }
        if ("installation".equals(event)) {
            JsonNode inst = e.path("installation");
            String account = inst.path("account").path("login").asString("?");
            log.info("GitHub App installation {} on {}: {}", inst.path("id").asLong(0), account, action);
            audit.record("github", "github.installation." + action, account,
                    "installation " + inst.path("id").asLong(0) + " by @" + e.path("sender").path("login").asString("?"));
            return ResponseEntity.ok("noted");
        }
        return ResponseEntity.ok("ignored event");
    }
}
