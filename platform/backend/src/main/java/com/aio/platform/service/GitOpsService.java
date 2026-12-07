package com.aio.platform.service;

import com.aio.platform.config.AppProperties;
import com.aio.platform.domain.Project;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Owns the per-project Helm values files in the GitOps repo:
 * {@code <apps-path>/<project>/values-<env>.yaml}. Argo CD watches these files;
 * changing {@code image.tag} is how every deploy, promotion and rollback happens.
 *
 * <p>New environments start at {@code replicaCount: 0} with the placeholder tag, so nothing is
 * pulled (and nothing shows Degraded) until a real image is deployed; {@link #setTag} scales 0 -> 1.
 */
@Service
public class GitOpsService {
    public static final String PLACEHOLDER_TAG = "0.0.0";
    public static final String PULL_SECRET = "ghcr-pull";

    private static final Pattern TAG_LINE = Pattern.compile("(?m)^(\\s+tag:\\s*).*$");
    private static final Pattern TAG_VALUE = Pattern.compile("(?m)^\\s+tag:\\s*[\"']?([^\"'\\s#]+)[\"']?");
    private static final Pattern REPLICAS_LINE = Pattern.compile("(?m)^replicaCount:\\s*(\\d+)\\s*$");
    private static final Duration CACHE_TTL = Duration.ofSeconds(60);

    private final GitHubClient github;
    private final AppProperties props;
    private final RolloutService rollouts;
    private final ClusterRegistry clusters;
    private final SpotDefaults spot;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    /** The environments (was the ENVS constant); field-injected to keep the constructor stable. */
    @org.springframework.beans.factory.annotation.Autowired
    EnvironmentRegistry environments;

    public GitOpsService(GitHubClient github, AppProperties props, RolloutService rollouts, ClusterRegistry clusters,
                         SpotDefaults spot) {
        this.github = github;
        this.props = props;
        this.rollouts = rollouts;
        this.clusters = clusters;
        this.spot = spot;
    }

    /** Parsed view of a values file. */
    public record EnvValues(String tag, Integer replicas, String appUrl) {}

    private record Cached(EnvValues values, Instant at) {}

    public static String valuesPath(AppProperties.GitOps g, String project, String env) {
        return g.appsPath() + "/" + project + "/values-" + env + ".yaml";
    }

    /** Creates values-<env>.yaml for each environment if missing. */
    public void initProject(Project p) {
        var g = props.gitops();
        for (String env : environments.names()) {
            String path = valuesPath(g, p.name, env);
            if (github.getFile(g.owner(), g.repo(), path, g.branch()) == null) {
                github.putFile(g.owner(), g.repo(), path, g.branch(), initialValues(p, env), null,
                        "platform: init " + p.name + " " + env);
            }
        }
    }

    /**
     * Brings existing values files up to the current conventions (pull secret, 0 replicas while
     * on the placeholder tag). Safe to call repeatedly; only commits when something changes.
     *
     * @param retarget envs whose app is (or is about to be) on its configured cluster - only those get their
     *                 ingress hosts moved to that cluster's domain, so a not-yet-moved prod keeps working
     */
    public void reconcile(Project p, java.util.Set<String> retarget) {
        var g = props.gitops();
        for (String env : environments.names()) {
            String path = valuesPath(g, p.name, env);
            var file = github.getFile(g.owner(), g.repo(), path, g.branch());
            if (file == null) continue;
            String updated = normalize(file.content());
            if (retarget.contains(env)) updated = withDefaultTls(retargetHosts(updated, p, env), p, env);
            // the env's cluster decides which ingress controller serves the app (only for envs on their configured cluster)
            if (retarget.contains(env)) updated = withIngressClass(updated, env);
            // installed() describes prod's configured cluster, so only enable blue-green once prod lives there
            if (RolloutService.ENV.equals(env) && retarget.contains(env) && rollouts.installed()) updated = withBlueGreen(updated, previewHost(p));
            if (!updated.equals(file.content())) {
                github.putFile(g.owner(), g.repo(), path, g.branch(), updated, file.sha(),
                        "platform: reconcile " + p.name + " " + env + " values");
                cache.remove(p.name + "/" + env);
            }
        }
    }

    public String readTag(Project p, String env) {
        var g = props.gitops();
        var file = github.getFile(g.owner(), g.repo(), valuesPath(g, p.name, env), g.branch());
        if (file == null) throw new IllegalStateException("values file missing for " + p.name + "/" + env);
        return extractTag(file.content());
    }

    /** Cached (60s) read used by the status poller to stay well within GitHub API limits. */
    public EnvValues readValuesCached(Project p, String env) {
        String key = p.name + "/" + env;
        Cached c = cache.get(key);
        if (c != null && c.at().plus(CACHE_TTL).isAfter(Instant.now())) return c.values();
        var g = props.gitops();
        var file = github.getFile(g.owner(), g.repo(), valuesPath(g, p.name, env), g.branch());
        EnvValues v = file == null ? new EnvValues(null, null, null) : parse(file.content());
        cache.put(key, new Cached(v, Instant.now()));
        return v;
    }

    /**
     * Sets the env's image tag. Returns the GitOps commit that holds the desired state: the new commit, or, when the
     * file already had this content (e.g. a retry after a lost response), the last commit that touched it. Null if
     * GitHub did not say.
     */
    public String setTag(Project p, String env, String tag, String message) {
        var g = props.gitops();
        String path = valuesPath(g, p.name, env);
        var file = github.getFile(g.owner(), g.repo(), path, g.branch());
        if (file == null) throw new IllegalStateException("values file missing: " + path);
        String updated = ensureRunning(normalize(replaceTag(withWorkloadImage(file.content(), p), tag)));
        cache.remove(p.name + "/" + env);
        if (updated.equals(file.content())) return lastCommitOf(path);
        return github.putFile(g.owner(), g.repo(), path, g.branch(), updated, file.sha(), message);
    }

    private String lastCommitOf(String path) {
        var g = props.gitops();
        try {
            return github.latestCommit(g.owner(), g.repo(), path, g.branch());
        } catch (RuntimeException e) {
            return null; // callers fall back to the image check alone
        }
    }

    /** Bounded memo of ancestry answers; a pair of commit SHAs always has the same answer. */
    private final Map<String, Boolean> ancestry = java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) { return size() > 512; }
    });

    /** True when the GitOps revision Argo CD synced ({@code deployed}) includes {@code commit}. */
    public boolean revisionIncludes(String deployed, String commit) {
        if (commit == null || deployed == null) return false;
        if (commit.equals(deployed)) return true;
        String key = commit + ".." + deployed;
        Boolean known = ancestry.get(key);
        if (known != null) return known;
        var g = props.gitops();
        boolean answer = github.containsCommit(g.owner(), g.repo(), commit, deployed);
        ancestry.put(key, answer);
        return answer;
    }

    /**
     * Like {@link #setTag}, but first applies {@code settings} to the target file's current content (promotion with
     * "Copy settings"), so the copied settings and the new tag land in one commit. The result is validated like a
     * hand edit on the CD page.
     */
    public String setTagWithSettings(Project p, String env, String tag, java.util.function.UnaryOperator<String> settings,
                                     String message) {
        var g = props.gitops();
        String path = valuesPath(g, p.name, env);
        var file = github.getFile(g.owner(), g.repo(), path, g.branch());
        if (file == null) throw new IllegalStateException("values file missing: " + path);
        String updated = ensureRunning(normalize(replaceTag(withWorkloadImage(settings.apply(file.content()), p), tag)));
        validateValues(updated, p.deployRepo(), env);
        cache.remove(p.name + "/" + env);
        if (updated.equals(file.content())) return lastCommitOf(path);
        return github.putFile(g.owner(), g.repo(), path, g.branch(), updated, file.sha(), message);
    }

    /** Rewrites env: and resources: in every environment's values file; returns the envs that changed. */
    public List<String> applyRuntime(Project p, String message) {
        var g = props.gitops();
        List<String> changed = new java.util.ArrayList<>();
        for (String env : environments.names()) {
            String path = valuesPath(g, p.name, env);
            var file = github.getFile(g.owner(), g.repo(), path, g.branch());
            if (file == null) continue;
            String updated = RuntimeConfig.apply(file.content(), p);
            if (updated.equals(file.content())) continue;
            github.putFile(g.owner(), g.repo(), path, g.branch(), updated, file.sha(), message + " (" + env + ")");
            cache.remove(p.name + "/" + env);
            changed.add(env);
        }
        return changed;
    }

    /** Writes the routes: block (custom domains / path routes) of one env; returns false when nothing changed. */
    public boolean applyRoutes(Project p, String env, String routesBlock, String message) {
        var g = props.gitops();
        String path = valuesPath(g, p.name, env);
        var file = github.getFile(g.owner(), g.repo(), path, g.branch());
        if (file == null) throw new IllegalStateException("values file missing: " + path);
        String updated = RuntimeConfig.setBlock(file.content(), "routes", routesBlock);
        cache.remove(p.name + "/" + env);
        if (updated.equals(file.content())) return false;
        github.putFile(g.owner(), g.repo(), path, g.branch(), updated, file.sha(), message);
        return true;
    }

    /**
     * HTTPS on the generated default host when the env's cluster has cert-manager ({@code tls: true}): sets
     * ingress.tls / issuer / forceHttps / externalDns inside the ingress block. Off leaves the file untouched,
     * so clusters without cert-manager keep plain http.
     */
    String withDefaultTls(String yaml, Project p, String env) {
        if (!clusters.tlsFor(env)) return yaml;
        String domain = clusters.baseDomainFor(env);
        if (domain == null) return yaml;
        String host = hostOn(p, env, domain);
        String out = setIngressKey(yaml, "tls", "true");
        out = setIngressKey(out, "issuer", clusters.issuerFor(env, host));
        out = setIngressKey(out, "forceHttps", "true");
        return setIngressKey(out, "externalDns", String.valueOf(clusters.managedDns(env, host)));
    }

    /** Writes the env cluster's ingress className / controller into the ingress block (no-op when not configured). */
    String withIngressClass(String yaml, String env) {
        return applyIngressClass(yaml, clusters.ingressClassFor(env), clusters.ingressControllerFor(env));
    }

    static String applyIngressClass(String yaml, String ingressClass, String controller) {
        String out = yaml;
        if (ingressClass != null && !ingressClass.isBlank()) out = setIngressKey(out, "className", ingressClass.trim());
        if (controller != null && !controller.isBlank()) out = setIngressKey(out, "controller", controller.trim());
        return out;
    }

    /** Sets {@code key: value} inside the top-level ingress: block (replacing or appending the line). */
    static String setIngressKey(String yaml, String key, String value) {
        Matcher block = Pattern.compile("(?m)^ingress:.*\\R((?:[ \\t]+.*(?:\\R|$))*)").matcher(yaml);
        if (!block.find()) return yaml;
        String body = block.group(1);
        Matcher line = Pattern.compile("(?m)^([ \\t]+)" + Pattern.quote(key) + ":.*$").matcher(body);
        String newBody;
        if (line.find()) {
            newBody = body.substring(0, line.start()) + line.group(1) + key + ": " + value + body.substring(line.end());
        } else {
            String sep = body.isEmpty() || body.endsWith("\n") ? "" : "\n";
            newBody = body + sep + "  " + key + ": " + value + "\n";
        }
        return yaml.substring(0, block.start(1)) + newBody + yaml.substring(block.end(1));
    }

    /** Raw values file (as edited on the CD page) with its blob sha for optimistic locking. */
    public record RawValues(String path, String yaml, String sha) {}

    public RawValues readRaw(Project p, String env) {
        var g = props.gitops();
        String path = valuesPath(g, p.name, env);
        var file = github.getFile(g.owner(), g.repo(), path, g.branch());
        if (file == null) throw new IllegalStateException("values file missing: " + path);
        return new RawValues(path, file.content(), file.sha());
    }

    /**
     * Commits a hand-edited values file. {@code sha} is the version the user started from; if someone
     * committed since, the save is refused instead of overwriting their change.
     */
    public void writeRaw(Project p, String env, String yaml, String sha, String message) {
        // before the first external release the file may still name the managed repository: both are accepted
        String current = J.str(new org.yaml.snakeyaml.Yaml(new org.yaml.snakeyaml.constructor.SafeConstructor(
                new org.yaml.snakeyaml.LoaderOptions())).load(yaml == null ? "" : yaml), "image", "repository");
        String allowed = p.workloadImageRepo != null && p.imageRepo != null && p.imageRepo.equals(current) ? p.imageRepo : p.deployRepo();
        validateValues(yaml, allowed, environments.isProdLike(env) ? "prod" : env);
        var g = props.gitops();
        String path = valuesPath(g, p.name, env);
        var file = github.getFile(g.owner(), g.repo(), path, g.branch());
        if (file == null) throw new IllegalStateException("values file missing: " + path);
        if (sha == null || !sha.equals(file.sha()))
            throw new IllegalStateException("values-" + env + ".yaml changed since you opened it - reload and re-apply your edit");
        cache.remove(p.name + "/" + env);
        if (yaml.equals(file.content())) return;
        github.putFile(g.owner(), g.repo(), path, g.branch(), yaml, file.sha(), message);
    }

    /** Must be a YAML mapping with a valid image.tag, keep the project's image repository, and sane replicas. */
    static void validateValues(String yaml, String imageRepo) {
        validateValues(yaml, imageRepo, null);
    }

    /** As above; {@code env} prod also refuses spot (the app chart would fail the sync the same way). */
    static void validateValues(String yaml, String imageRepo, String env) {
        if (yaml == null || yaml.isBlank()) throw new IllegalArgumentException("values file is empty");
        if (yaml.length() > 64_000) throw new IllegalArgumentException("values file is too large");
        Object doc;
        try {
            doc = new org.yaml.snakeyaml.Yaml(new org.yaml.snakeyaml.constructor.SafeConstructor(
                    new org.yaml.snakeyaml.LoaderOptions())).load(yaml);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("invalid YAML: " + String.valueOf(e.getMessage()).lines().findFirst().orElse(""));
        }
        if (!(doc instanceof Map<?, ?>)) throw new IllegalArgumentException("values file must be a YAML mapping");
        String tag = J.str(doc, "image", "tag");
        if (!validImageVersion(tag)) throw new IllegalArgumentException("image.tag is missing or invalid");
        String repo = J.str(doc, "image", "repository");
        if (repo != null && imageRepo != null && !repo.equals(imageRepo))
            throw new IllegalArgumentException("image.repository must stay " + imageRepo);
        Object replicas = J.get(doc, "replicaCount");
        if (replicas != null && !(replicas instanceof Integer n && n >= 0 && n <= 10))
            throw new IllegalArgumentException("replicaCount must be a whole number from 0 to 10");
        Object spotBlock = J.get(doc, "spot");
        if (spotBlock != null) {
            if (!(spotBlock instanceof Map<?, ?> m)) throw new IllegalArgumentException("spot must be a mapping");
            Object provider = m.get("provider");
            if (provider != null && !SpotDefaults.PROVIDERS.contains(String.valueOf(provider)))
                throw new IllegalArgumentException("spot.provider must be aks or gke");
            if (Boolean.TRUE.equals(m.get("enabled")) && "prod".equals(env))
                throw new IllegalArgumentException("spot is for non-production environments only, not prod or a prod-like one");
        }
    }

    public void deleteProjectFiles(Project p) {
        var g = props.gitops();
        for (String env : environments.names()) {
            String path = valuesPath(g, p.name, env);
            var file = github.getFile(g.owner(), g.repo(), path, g.branch());
            if (file != null) {
                github.deleteFile(g.owner(), g.repo(), path, g.branch(), file.sha(), "platform: delete " + p.name + " " + env);
            }
            cache.remove(p.name + "/" + env);
        }
    }

    /** Deletes one environment's values file (environment removed). */
    public void deleteEnvFile(Project p, String env) {
        var g = props.gitops();
        String path = valuesPath(g, p.name, env);
        var file = github.getFile(g.owner(), g.repo(), path, g.branch());
        if (file != null) github.deleteFile(g.owner(), g.repo(), path, g.branch(), file.sha(), "platform: remove " + p.name + " " + env);
        cache.remove(p.name + "/" + env);
    }

    // ------------------------------------------------------------------ pure helpers (unit tested)

    static String extractTag(String yaml) {
        Matcher m = TAG_VALUE.matcher(yaml);
        return m.find() ? m.group(1) : null;
    }

    static Integer extractReplicas(String yaml) {
        Matcher m = REPLICAS_LINE.matcher(yaml);
        return m.find() ? Integer.valueOf(m.group(1)) : null;
    }

    static EnvValues parse(String yaml) {
        // Walk the top-level "ingress:" block: url only when enabled: true and a real host is set
        boolean inIngress = false, enabled = false, tls = false;
        String host = null;
        for (String line : yaml.split("\\R")) {
            if (!line.isEmpty() && !Character.isWhitespace(line.charAt(0)) && !line.startsWith("#")) {
                inIngress = line.startsWith("ingress:");
                continue;
            }
            if (!inIngress) continue;
            String t = line.trim();
            if (t.startsWith("enabled:")) enabled = t.substring(8).trim().startsWith("true");
            if (t.startsWith("tls:")) tls = t.substring(4).trim().startsWith("true");
            if (t.startsWith("host:")) host = t.substring(5).trim().replaceAll("[\"']", "");
        }
        String url = enabled && host != null && !host.isEmpty() && !"example.local".equals(host) ? (tls ? "https://" : "http://") + host : null;
        return new EnvValues(extractTag(yaml), extractReplicas(yaml), url);
    }

    static String replaceTag(String yaml, String tag) {
        if (!validImageVersion(tag)) throw new IllegalArgumentException("invalid image tag or digest");
        Matcher m = TAG_LINE.matcher(yaml);
        if (!m.find()) throw new IllegalStateException("no image.tag line in values file");
        return yaml.substring(0, m.start()) + m.group(1) + "\"" + tag + "\"" + yaml.substring(m.end());
    }

    static boolean validImageVersion(String value) {
        return value != null && (value.matches("[A-Za-z0-9_.-]{1,128}") || value.matches("sha256:[a-f0-9]{64}"));
    }

    static String setReplicas(String yaml, int n) {
        Matcher m = REPLICAS_LINE.matcher(yaml);
        if (m.find()) return yaml.substring(0, m.start()) + "replicaCount: " + n + yaml.substring(m.end());
        return yaml.endsWith("\n") ? yaml + "replicaCount: " + n + "\n" : yaml + "\nreplicaCount: " + n + "\n";
    }

    /** A real image is being deployed: scale from 0 to 1 unless someone scaled the env down on purpose. */
    static String ensureRunning(String yaml) {
        if (isScaledDown(yaml)) return yaml;
        Integer r = extractReplicas(yaml);
        return r == null || r == 0 ? setReplicas(yaml, 1) : yaml;
    }

    private static final Pattern SCALED_DOWN_LINE = Pattern.compile("(?m)^scaledDown:\\s*\\S*\\s*\\R?");

    static boolean isScaledDown(String yaml) {
        return Pattern.compile("(?m)^scaledDown:\\s*true\\s*$").matcher(yaml).find();
    }

    /**
     * Sets replicaCount; n=0 also writes {@code scaledDown: true} (ignored by the chart) so later deploys
     * update the image without waking the app up. Any n>0 clears the marker.
     */
    static String scale(String yaml, int n) {
        String out = SCALED_DOWN_LINE.matcher(setReplicas(yaml, n)).replaceAll("");
        if (n == 0) out = (out.endsWith("\n") ? out : out + "\n") + "scaledDown: true\n";
        return out;
    }

    /** Commits a replica change for one environment; returns false when nothing changed. */
    public boolean setReplicas(Project p, String env, int n, String message) {
        var g = props.gitops();
        String path = valuesPath(g, p.name, env);
        var file = github.getFile(g.owner(), g.repo(), path, g.branch());
        if (file == null) throw new IllegalStateException("values file missing: " + path);
        if (n > 0 && PLACEHOLDER_TAG.equals(extractTag(file.content())))
            throw new IllegalArgumentException(env + " has no deployed image yet - deploy before starting it");
        String updated = scale(file.content(), n);
        cache.remove(p.name + "/" + env);
        if (updated.equals(file.content())) return false;
        github.putFile(g.owner(), g.repo(), path, g.branch(), updated, file.sha(), message);
        return true;
    }

    /**
     * For a project with an approved external registry: {@code image.repository} becomes that registry, and the
     * project's workload pull Secret is listed in {@code imagePullSecrets}. Unchanged for the managed registry.
     */
    static String withWorkloadImage(String yaml, Project p) {
        if (p.workloadImageRepo == null) return yaml;
        return withPullSecret(withImageRepository(yaml, p.workloadImageRepo), WorkloadPullSecrets.secretName(p));
    }

    static String withImageRepository(String yaml, String repo) {
        Matcher image = Pattern.compile("(?m)^image:[ \\t]*\\R").matcher(yaml);
        if (!image.find()) throw new IllegalStateException("no image: block in values file");
        int start = image.end();
        Matcher next = Pattern.compile("(?m)^\\S").matcher(yaml);
        int stop = next.find(start) ? next.start() : yaml.length();
        String block = yaml.substring(start, stop);
        Matcher line = Pattern.compile("(?m)^([ \\t]+repository:[ \\t]*).*$").matcher(block);
        String updated = line.find()
                ? block.substring(0, line.start()) + line.group(1) + repo + block.substring(line.end())
                : "  repository: " + repo + "\n" + block;
        return yaml.substring(0, start) + updated + yaml.substring(stop);
    }

    static String withPullSecret(String yaml, String secret) {
        Matcher header = Pattern.compile("(?m)^imagePullSecrets:[ \\t]*\\R").matcher(yaml);
        if (!header.find()) return (yaml.endsWith("\n") ? yaml : yaml + "\n") + "imagePullSecrets:\n  - name: " + secret + "\n";
        Matcher next = Pattern.compile("(?m)^\\S").matcher(yaml);
        int stop = next.find(header.end()) ? next.start() : yaml.length();
        if (Pattern.compile("(?m)^\\s*-\\s*name:\\s*[\"']?" + Pattern.quote(secret) + "[\"']?\\s*$")
                .matcher(yaml.substring(header.end(), stop)).find()) return yaml;
        return yaml.substring(0, header.end()) + "  - name: " + secret + "\n" + yaml.substring(header.end());
    }

    /** Adds the pull secret if missing; parks placeholder envs at 0 replicas. */
    static String normalize(String yaml) {
        String out = yaml;
        if (!out.contains("imagePullSecrets:")) {
            out = out.endsWith("\n") ? out : out + "\n";
            out = out + "imagePullSecrets:\n  - name: " + PULL_SECRET + "\n";
        }
        if (PLACEHOLDER_TAG.equals(extractTag(out))) out = setReplicas(out, 0);
        return out;
    }

    /** Turns on blue-green (Argo Rollouts) in a values file; keeps an existing block (e.g. hand-tuned) untouched. */
    static String withBlueGreen(String yaml, String previewHost) {
        if (Pattern.compile("(?m)^blueGreen:").matcher(yaml).find()) return yaml;
        return RuntimeConfig.setBlock(yaml, "blueGreen", "blueGreen:\n  enabled: true\n"
                + (previewHost == null ? "" : "  previewHost: " + previewHost + "\n"));
    }

    private String previewHost(Project p) {
        String domain = clusters.baseDomainFor(RolloutService.ENV);
        return domain == null ? null : p.name + "-preview." + domain;
    }

    /** Platform-generated ingress host of an env on a given domain: prod is {@code <project>.<domain>}. */
    static String hostOn(Project p, String env, String domain) {
        return "prod".equals(env) ? p.name + "." + domain : p.name + "-" + env + "." + domain;
    }

    /**
     * When an env moves to another cluster its hosts must move to that cluster's ingress domain. Only hosts the
     * platform generated (for a known old domain) are rewritten; a custom host set on the CD page is left alone.
     */
    String retargetHosts(String yaml, Project p, String env) {
        String to = clusters.baseDomainFor(env);
        if (to == null) return yaml;
        java.util.Set<String> known = new java.util.LinkedHashSet<>();
        if (props.baseDomain() != null && !props.baseDomain().isBlank()) known.add(props.baseDomain().trim());
        clusters.clusters().forEach(c -> { if (c.baseDomain() != null && !c.baseDomain().isBlank()) known.add(c.baseDomain().trim()); });
        String out = yaml;
        for (String from : known) {
            if (from.equals(to)) continue;
            out = replaceHost(out, "host", hostOn(p, env, from), hostOn(p, env, to));
            if (RolloutService.ENV.equals(env)) out = replaceHost(out, "previewHost", p.name + "-preview." + from, p.name + "-preview." + to);
        }
        return retargetNipIo(out, p, env, to);
    }

    private static final Pattern NIP_IO = Pattern.compile("(\\d{1,3}(?:\\.\\d{1,3}){3}\\.nip\\.io)");

    /**
     * Generated hosts left on a nip.io domain of another IP (e.g. a cluster that no longer exists) move to the env
     * cluster's domain. Only the top-level ingress host (and prod's blue-green preview host) is considered, and only
     * when it is exactly the generated name ({@code <app>-<env>.<ip>.nip.io}); custom hosts and routes are left alone.
     */
    static String retargetNipIo(String yaml, Project p, String env, String to) {
        if (to == null) return yaml;
        String out = replaceNipHostInBlock(yaml, "ingress", "host", hostOn(p, env, "@").replace("@", ""), to);
        if (RolloutService.ENV.equals(env)) out = replaceNipHostInBlock(out, "blueGreen", "previewHost", p.name + "-preview.", to);
        return out;
    }

    /** In the top-level {@code block:}, rewrites {@code key: <prefix><ip>.nip.io} to {@code <prefix><to>} (direct children only). */
    static String replaceNipHostInBlock(String yaml, String block, String key, String prefix, String to) {
        Matcher b = Pattern.compile("(?m)^" + Pattern.quote(block) + ":.*\\R((?:[ \\t]+.*(?:\\R|$))*)").matcher(yaml);
        if (!b.find()) return yaml;
        String body = b.group(1);
        Matcher first = Pattern.compile("(?m)^([ \\t]+)\\S").matcher(body);
        if (!first.find()) return yaml;
        String indent = first.group(1);
        Matcher line = Pattern.compile("(?m)^(" + Pattern.quote(indent) + Pattern.quote(key) + ":\\s*[\"']?)"
                + Pattern.quote(prefix) + NIP_IO.pattern() + "([\"']?\\s*)$").matcher(body);
        if (!line.find() || line.group(2).equals(to)) return yaml;
        String newBody = body.substring(0, line.start()) + line.group(1) + prefix + to + line.group(3) + body.substring(line.end());
        return yaml.substring(0, b.start(1)) + newBody + yaml.substring(b.end(1));
    }

    /** One values file before / after re-applying its cluster's ingress settings. */
    public record ClusterSettingsChange(String project, String env, String path, boolean changed, List<String> diff) {}

    /**
     * Re-applies the env cluster's ingress settings to one project's values: {@code ingress.className},
     * {@code ingress.controller} and the generated default host on the cluster's base domain (hosts on an old
     * nip.io IP or an old cluster domain). Custom hosts and routes are never touched. {@code dryRun} only
     * returns the diff.
     */
    public ClusterSettingsChange reapplyClusterSettings(Project p, String env, boolean dryRun, String message) {
        var g = props.gitops();
        String path = valuesPath(g, p.name, env);
        var file = github.getFile(g.owner(), g.repo(), path, g.branch());
        if (file == null) return new ClusterSettingsChange(p.name, env, path, false, List.of("(values file missing)"));
        String updated = clusterSettings(file.content(), p, env);
        boolean changed = !updated.equals(file.content());
        if (changed && !dryRun) {
            github.putFile(g.owner(), g.repo(), path, g.branch(), updated, file.sha(), message);
            cache.remove(p.name + "/" + env);
        }
        return new ClusterSettingsChange(p.name, env, path, changed, changed ? lineDiff(file.content(), updated) : List.of());
    }

    /** The cluster-owned ingress keys of a values file (see {@link #reapplyClusterSettings}). */
    String clusterSettings(String yaml, Project p, String env) {
        return withIngressClass(retargetHosts(yaml, p, env), env);
    }

    /** Minimal line diff ("- old" / "+ new") for previews; values files are small. */
    static List<String> lineDiff(String a, String b) {
        String[] x = a.split("\\R", -1), y = b.split("\\R", -1);
        int[][] l = new int[x.length + 1][y.length + 1];
        for (int i = x.length - 1; i >= 0; i--)
            for (int j = y.length - 1; j >= 0; j--)
                l[i][j] = x[i].equals(y[j]) ? l[i + 1][j + 1] + 1 : Math.max(l[i + 1][j], l[i][j + 1]);
        List<String> out = new java.util.ArrayList<>();
        int i = 0, j = 0;
        while (i < x.length || j < y.length) {
            if (i < x.length && j < y.length && x[i].equals(y[j])) { i++; j++; }
            else if (j < y.length && (i == x.length || l[i][j + 1] > l[i + 1][j])) out.add("+ " + y[j++]);
            else out.add("- " + x[i++]);
        }
        return out;
    }

    static String replaceHost(String yaml, String key, String from, String to) {
        return Pattern.compile("(?m)^(\\s+" + key + ":\\s*[\"']?)" + Pattern.quote(from) + "([\"']?\\s*)$")
                .matcher(yaml).replaceAll(m -> Matcher.quoteReplacement(m.group(1) + to + m.group(2)));
    }

    private String initialValues(Project p, String env) {
        String domain = clusters.baseDomainFor(env);
        boolean ingress = domain != null;
        String host = ingress ? hostOn(p, env, domain) : null;
        String base = RuntimeConfig.apply("""
                # Managed by AIO platform - image.tag is updated by CI / promotions
                image:
                  repository: %s
                  tag: "%s"
                # 0 until a real image is deployed (avoids pulling the placeholder tag)
                replicaCount: 0
                imagePullSecrets:
                  - name: %s
                pdb:
                  enabled: false
                ingress:
                  enabled: %s
                  host: %s
                """.formatted(p.imageRepo, PLACEHOLDER_TAG, PULL_SECRET, ingress, ingress ? host : "example.local"), p);
        base = withIngressClass(withDefaultTls(base, p, env), env);
        String spotProvider = spot.providerFor(env);
        if (spotProvider != null) base = RuntimeConfig.setBlock(base, "spot", SpotDefaults.block(spotProvider));
        return RolloutService.ENV.equals(env) && rollouts.installed() ? withBlueGreen(base, previewHost(p)) : base;
    }
}
