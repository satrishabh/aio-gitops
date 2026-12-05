package com.aio.platform.service;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/** Thin wrapper over the GitHub REST API (repo lookup, contents read/write, webhooks). */
@Service
public class GitHubClient {
    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() {};

    private final RestClient gh;
    private final String apiUrl;

    public GitHubClient(RestClient githubRestClient, com.aio.platform.config.AppProperties props) {
        this.gh = githubRestClient;
        this.apiUrl = props.github().apiUrl();
    }

    public record FileContent(String content, String sha) {}

    public Map<String, Object> getRepo(String owner, String repo) {
        return gh.get().uri("/repos/{o}/{r}", owner, repo).retrieve().body(MAP);
    }

    public String resolveCommit(String owner, String repo, String ref) {
        Map<String, Object> result = gh.get().uri("/repos/{o}/{r}/commits/{ref}", owner, repo, ref).retrieve().body(MAP);
        String sha = result == null ? null : (String) result.get("sha");
        if (sha == null || !sha.matches("[a-f0-9]{40}")) throw new IllegalArgumentException("Cannot resolve source commit");
        return sha;
    }

    public FileContent getFile(String owner, String repo, String path, String ref) {
        try {
            // path contains '/', so it is concatenated (inputs are validated) instead of passed as a URI variable
            Map<String, Object> body = gh.get()
                    .uri(contentsUri(owner, repo, path) + "?ref={ref}", ref)
                    .retrieve().body(MAP);
            String b64 = String.valueOf(body.get("content")).replaceAll("\\s", "");
            return new FileContent(new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8),
                    String.valueOf(body.get("sha")));
        } catch (HttpClientErrorException.NotFound e) {
            return null;
        }
    }

    /**
     * Creates or updates a file in a single commit. {@code sha} must be the current blob sha when updating.
     * Returns the SHA of the commit GitHub created (null if the response did not carry one).
     */
    public String putFile(String owner, String repo, String path, String branch, String content, String sha, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", message);
        body.put("content", Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8)));
        body.put("branch", branch);
        if (sha != null) body.put("sha", sha);
        Map<String, Object> res = gh.put().uri(contentsUri(owner, repo, path)).body(body).retrieve().body(MAP);
        return commitSha(res == null ? null : res.get("commit"));
    }

    /** SHA of the newest commit on {@code ref} that touched {@code path}, or null if there is none. */
    public String latestCommit(String owner, String repo, String path, String ref) {
        contentsUri(owner, repo, path); // same validation as the contents API
        List<Map<String, Object>> list = gh.get()
                .uri("/repos/{o}/{r}/commits?path={p}&sha={ref}&per_page=1", owner, repo, path, ref)
                .retrieve().body(new ParameterizedTypeReference<>() {});
        return list == null || list.isEmpty() ? null : commitSha(list.get(0));
    }

    /**
     * True when {@code head} contains {@code commit} (they are equal, or {@code commit} is an ancestor of {@code head}).
     * Unknown SHAs count as not contained.
     */
    public boolean containsCommit(String owner, String repo, String commit, String head) {
        if (!isSha(commit) || !isSha(head)) return false;
        if (commit.equals(head)) return true;
        try {
            Map<String, Object> res = gh.get().uri("/repos/{o}/{r}/compare/{base}...{head}?per_page=1", owner, repo, commit, head)
                    .retrieve().body(MAP);
            String status = res == null ? null : String.valueOf(res.get("status"));
            return "identical".equals(status) || "ahead".equals(status);
        } catch (HttpClientErrorException.NotFound e) {
            return false;
        }
    }

    static boolean isSha(String s) {
        return s != null && s.matches("[a-f0-9]{40}");
    }

    private static String commitSha(Object commit) {
        Object sha = commit instanceof Map<?, ?> m ? m.get("sha") : null;
        return sha instanceof String s && isSha(s) ? s : null;
    }

    /** Names of the files (not folders) directly in {@code path}; empty if the folder does not exist. */
    public List<String> listFiles(String owner, String repo, String path, String ref) {
        try {
            List<Map<String, Object>> entries = gh.get().uri(contentsUri(owner, repo, path) + "?ref={ref}", ref)
                    .retrieve().body(new ParameterizedTypeReference<>() {});
            return entries == null ? List.of() : entries.stream().filter(e -> "file".equals(e.get("type")))
                    .map(e -> String.valueOf(e.get("name"))).sorted().toList();
        } catch (HttpClientErrorException.NotFound e) {
            return List.of();
        }
    }

    private static String contentsUri(String owner, String repo, String path) {
        for (String s : new String[]{owner, repo, path}) {
            if (!s.matches("[A-Za-z0-9_./-]+") || s.contains("..")) throw new IllegalArgumentException("unsafe path: " + s);
        }
        return "/repos/" + owner + "/" + repo + "/contents/" + path;
    }

    public Long createWebhook(String owner, String repo, String url, String secret) {
        Map<String, Object> body = Map.of(
                "name", "web",
                "active", true,
                "events", List.of("push", "pull_request"),
                "config", Map.of("url", url, "content_type", "json", "secret", secret, "insecure_ssl", "0"));
        Map<String, Object> res = gh.post().uri("/repos/{o}/{r}/hooks", owner, repo).body(body).retrieve()
                .onStatus(HttpStatusCode::isError, (req, resp) -> {
                    throw new IllegalStateException("GitHub webhook creation failed: HTTP " + resp.getStatusCode());
                })
                .body(MAP);
        return ((Number) res.get("id")).longValue();
    }

    public void deleteWebhook(String owner, String repo, long hookId) {
        try {
            gh.delete().uri("/repos/{o}/{r}/hooks/{id}", owner, repo, hookId).retrieve().toBodilessEntity();
        } catch (HttpClientErrorException.NotFound e) {
            // already gone
        }
    }

    public void deleteFile(String owner, String repo, String path, String branch, String sha, String message) {
        Map<String, Object> body = Map.of("message", message, "sha", sha, "branch", branch);
        gh.method(org.springframework.http.HttpMethod.DELETE).uri(contentsUri(owner, repo, path))
                .body(body).retrieve().toBodilessEntity();
    }

    public boolean repoExists(String owner, String repo) {
        try {
            getRepo(owner, repo);
            return true;
        } catch (HttpClientErrorException.NotFound e) {
            return false;
        }
    }

    /** Creates {@code owner/name} from a template repository (only works when the source has is_template=true). */
    public Map<String, Object> generateFromTemplate(String templateOwner, String templateRepo, String owner, String name,
                                                    boolean privateRepo, String description) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("owner", owner);
        body.put("name", name);
        body.put("private", privateRepo);
        body.put("include_all_branches", false);
        if (description != null && !description.isBlank()) body.put("description", description);
        return gh.post().uri("/repos/{o}/{r}/generate", templateOwner, templateRepo).body(body).retrieve().body(MAP);
    }

    /** GitHub repository search, best match by stars. {@code q} is passed as a URI variable, so it is encoded. */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> searchRepos(String q, int perPage) {
        Map<String, Object> res = gh.get()
                .uri("/search/repositories?q={q}&sort=stars&order=desc&per_page={n}", q, perPage)
                .retrieve().body(MAP);
        Object items = res == null ? null : res.get("items");
        return items instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
    }

    /** Names of the files and folders at the repository root ({@code null} if the repo is empty or not ready yet). */
    public List<String> rootEntries(String owner, String repo) {
        try {
            List<Map<String, Object>> entries = gh.get().uri("/repos/{o}/{r}/contents", owner, repo).retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            return entries == null ? null : entries.stream().map(e -> String.valueOf(e.get("name"))).toList();
        } catch (HttpClientErrorException.NotFound e) {
            return null;
        }
    }

    public void setTemplate(String owner, String repo, boolean isTemplate) {
        gh.patch().uri("/repos/{o}/{r}", owner, repo).body(Map.of("is_template", isTemplate)).retrieve().toBodilessEntity();
    }

    public void replaceTopics(String owner, String repo, List<String> topics) {
        gh.put().uri("/repos/{o}/{r}/topics", owner, repo).body(Map.of("names", topics)).retrieve().toBodilessEntity();
    }

    /** Platform-token repository listing. The caller must restrict this to administrators. */
    public List<Map<String, Object>> listConfiguredRepos() {
        List<Map<String, Object>> repos = gh.get().uri("/user/repos?per_page=100&sort=updated")
                .retrieve().body(new ParameterizedTypeReference<>() {});
        return repos == null ? List.of() : repos;
    }

    /** Explicit user-token listing for integrations that actually possess a GitHub access token. */
    public List<Map<String, Object>> listUserRepos(String userToken) {
        List<Map<String, Object>> repos = RestClient.create(apiUrl).get()
                .uri("/user/repos?per_page=100&sort=updated&affiliation=owner,collaborator,organization_member")
                .header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + userToken)
                .header(org.springframework.http.HttpHeaders.ACCEPT, "application/vnd.github+json")
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});
        return repos == null ? List.of() : repos;
    }
}
