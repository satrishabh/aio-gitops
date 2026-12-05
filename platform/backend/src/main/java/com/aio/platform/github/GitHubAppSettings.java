package com.aio.platform.github;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Settings of the AIO GitHub App (docs/GITHUB-APP-SETUP.md). Connections are available only when the App's client
 * id, client secret and webhook secret, the public URL and a credential key are all configured.
 */
@Component
public class GitHubAppSettings {
    final String clientId;
    final String clientSecret;
    final String webhookSecret;
    final String slug;
    final String webUrl;
    final String apiUrl;
    final String publicUrl;
    private final CredentialCipher cipher;

    public GitHubAppSettings(@Value("${app.github-app.client-id:}") String clientId,
                             @Value("${app.github-app.client-secret:}") String clientSecret,
                             @Value("${app.github-app.webhook-secret:}") String webhookSecret,
                             @Value("${app.github-app.slug:}") String slug,
                             @Value("${app.github-app.web-url:https://github.com}") String webUrl,
                             @Value("${app.github.api-url:https://api.github.com}") String apiUrl,
                             @Value("${app.public-url:}") String publicUrl,
                             CredentialCipher cipher) {
        this.clientId = trim(clientId);
        this.clientSecret = trim(clientSecret);
        this.webhookSecret = trim(webhookSecret);
        this.slug = trim(slug);
        this.webUrl = trim(webUrl).replaceAll("/$", "");
        this.apiUrl = trim(apiUrl).replaceAll("/$", "");
        this.publicUrl = trim(publicUrl).replaceAll("/$", "");
        this.cipher = cipher;
    }

    /** HMAC secret of the App webhook. */
    public String webhookSecret() { return webhookSecret; }

    public boolean configured() {
        return !clientId.isEmpty() && !clientSecret.isEmpty() && !webhookSecret.isEmpty() && !publicUrl.isEmpty()
                && cipher.enabled();
    }

    /** The exact callback URL registered on the App: {@code <public-url>/api/github/callback}. */
    public String callbackUrl() { return publicUrl + "/api/github/callback"; }

    /** Where a user installs the App on an account or organization (null when the slug is not configured). */
    public String installUrl() { return slug.isEmpty() ? null : webUrl + "/apps/" + slug + "/installations/new"; }

    private static String trim(String v) { return v == null ? "" : v.trim(); }
}
