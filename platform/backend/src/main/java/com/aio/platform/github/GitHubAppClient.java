package com.aio.platform.github;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;

/**
 * GitHub calls made on behalf of a connected user (user access tokens of the AIO GitHub App), plus the App's OAuth
 * endpoints. Tokens are passed in per call and never logged; responses are reduced to the fields AIO uses.
 */
@Component
public class GitHubAppClient {
    private final RestClient web;
    private final RestClient api;
    private final GitHubAppSettings settings;

    @org.springframework.beans.factory.annotation.Autowired
    public GitHubAppClient(GitHubAppSettings settings) {
        this(settings, RestClient.builder().requestFactory(boundedFactory()));
    }

    /** Tests bind a mock server to {@code builder}; production passes one with bounded timeouts. */
    GitHubAppClient(GitHubAppSettings settings, RestClient.Builder builder) {
        this.settings = settings;
        this.web = builder.clone().baseUrl(settings.webUrl)
                .defaultHeader("Accept", "application/json").build();
        this.api = builder.clone().baseUrl(settings.apiUrl)
                .defaultHeader("Accept", "application/vnd.github+json")
                .defaultHeader("X-GitHub-Api-Version", "2022-11-28").build();
    }

    private static JdkClientHttpRequestFactory boundedFactory() {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(Duration.ofSeconds(20));
        return factory;
    }

    /** User access token, its expiry, and the refresh token (expiries are null when GitHub does not expire them). */
    public record Tokens(String accessToken, Instant accessExpiresAt, String refreshToken, Instant refreshExpiresAt) {}

    public record GitHubUser(long id, String login) {}

    public record Installation(long id, String accountLogin, String accountType, String repositorySelection, boolean suspended) {}

    public record Repository(long id, String fullName, String htmlUrl, boolean privateRepo, String defaultBranch, boolean archived) {}

    public record RepositoryPage(List<Repository> repositories, int totalCount) {}

    /** Exchanges an authorization code (with its PKCE verifier) for user tokens. */
    public Tokens exchangeCode(String code, String verifier) {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("client_id", settings.clientId);
        form.add("client_secret", settings.clientSecret);
        form.add("code", code);
        form.add("redirect_uri", settings.callbackUrl());
        form.add("code_verifier", verifier);
        return tokens(post(form));
    }

    public Tokens refresh(String refreshToken) {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("client_id", settings.clientId);
        form.add("client_secret", settings.clientSecret);
        form.add("grant_type", "refresh_token");
        form.add("refresh_token", refreshToken);
        return tokens(post(form));
    }

    public GitHubUser user(String token) {
        Map<?, ?> u = api.get().uri("/user").headers(h -> h.setBearerAuth(token)).retrieve().body(Map.class);
        if (u == null || !(u.get("id") instanceof Number id)) throw new IllegalStateException("GitHub returned no user id");
        return new GitHubUser(id.longValue(), String.valueOf(u.get("login")));
    }

    /** Installations of the App that this user can access (GitHub decides; the browser's word is not used). */
    public List<Installation> installations(String token) {
        List<Installation> out = new ArrayList<>();
        for (int page = 1; page <= 10; page++) {
            int p = page;
            Map<?, ?> body = api.get().uri(u -> u.path("/user/installations").queryParam("per_page", 100).queryParam("page", p).build())
                    .headers(h -> h.setBearerAuth(token)).retrieve().body(Map.class);
            List<?> items = body == null ? List.of() : (List<?>) body.get("installations");
            if (items == null || items.isEmpty()) break;
            for (Object o : items) {
                Map<?, ?> i = (Map<?, ?>) o;
                Map<?, ?> account = i.get("account") instanceof Map<?, ?> a ? a : Map.of();
                out.add(new Installation(((Number) i.get("id")).longValue(), String.valueOf(account.get("login")),
                        String.valueOf(account.get("type")), String.valueOf(i.get("repository_selection")),
                        i.get("suspended_at") != null));
            }
            if (items.size() < 100) break;
        }
        return out;
    }

    /** Repositories of an installation that this user can also access, one page. */
    public RepositoryPage repositories(String token, long installationId, int page, int perPage) {
        Map<?, ?> body = api.get().uri(u -> u.path("/user/installations/{id}/repositories")
                        .queryParam("per_page", perPage).queryParam("page", page).build(installationId))
                .headers(h -> h.setBearerAuth(token)).retrieve().body(Map.class);
        List<Repository> repos = new ArrayList<>();
        List<?> items = body == null ? List.of() : (List<?>) body.get("repositories");
        if (items != null) for (Object o : items) {
            Map<?, ?> r = (Map<?, ?>) o;
            repos.add(new Repository(((Number) r.get("id")).longValue(), String.valueOf(r.get("full_name")),
                    String.valueOf(r.get("html_url")), Boolean.TRUE.equals(r.get("private")),
                    String.valueOf(r.get("default_branch")), Boolean.TRUE.equals(r.get("archived"))));
        }
        int total = body != null && body.get("total_count") instanceof Number n ? n.intValue() : repos.size();
        return new RepositoryPage(repos, total);
    }

    /** Revokes a user token at GitHub (best effort on disconnect). */
    public void revoke(String token) {
        api.method(org.springframework.http.HttpMethod.DELETE).uri("/applications/{id}/token", settings.clientId)
                .headers(h -> h.setBasicAuth(settings.clientId, settings.clientSecret))
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("access_token", token))
                .retrieve().toBodilessEntity();
    }

    private Map<?, ?> post(LinkedMultiValueMap<String, String> form) {
        Map<?, ?> body = web.post().uri("/login/oauth/access_token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form).retrieve().body(Map.class);
        if (body == null) throw new IllegalStateException("GitHub returned no token response");
        // GitHub answers 200 with an "error" field for a bad, expired or reused code
        if (body.get("error") != null) throw new GitHubAuthorizationException(String.valueOf(body.get("error")));
        return body;
    }

    private static Tokens tokens(Map<?, ?> body) {
        Object access = body.get("access_token");
        if (access == null) throw new GitHubAuthorizationException("no_access_token");
        Instant now = Instant.now();
        return new Tokens(String.valueOf(access), expiry(now, body.get("expires_in")),
                body.get("refresh_token") == null ? null : String.valueOf(body.get("refresh_token")),
                expiry(now, body.get("refresh_token_expires_in")));
    }

    private static Instant expiry(Instant now, Object seconds) {
        if (seconds instanceof Number n) return now.plusSeconds(n.longValue());
        if (seconds instanceof String s && s.matches("\\d+")) return now.plusSeconds(Long.parseLong(s));
        return null;
    }

    /** GitHub refused an authorization step (bad or reused code, revoked refresh token). The code is GitHub's. */
    public static class GitHubAuthorizationException extends RuntimeException {
        public GitHubAuthorizationException(String code) { super("GitHub authorization failed: " + code); }
    }
}
