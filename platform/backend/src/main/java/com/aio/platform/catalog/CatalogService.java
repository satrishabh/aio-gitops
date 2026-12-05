package com.aio.platform.catalog;

import com.aio.platform.catalog.CatalogModel.Entity;
import com.aio.platform.catalog.CatalogModel.Kind;
import com.aio.platform.catalog.CatalogModel.Problem;
import com.aio.platform.catalog.CatalogModel.RelationType;
import com.aio.platform.config.AppProperties;
import com.aio.platform.domain.AttachedService;
import com.aio.platform.domain.ClusterRecord;
import com.aio.platform.domain.Domain;
import com.aio.platform.domain.Project;
import com.aio.platform.repo.AttachedServiceRepo;
import com.aio.platform.repo.ClusterRecordRepo;
import com.aio.platform.repo.DomainRepo;
import com.aio.platform.repo.ProjectRepo;
import com.aio.platform.service.EnvironmentRegistry;
import com.aio.platform.service.GitHubClient;
import com.aio.platform.service.GitOpsService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Assembles the system catalog (docs/SYSTEM-CATALOG.md) from two sources and caches it for five minutes:
 * <ul>
 *   <li><b>derived</b>: what AIO already knows. Projects become components (with their tenant and the environments
 *       that have a GitOps values file), environments, clusters, custom hostnames and attached services.</li>
 *   <li><b>declared</b>: {@code catalog/*.yaml} in the GitOps repo, reviewed like any other change. Describes what AIO
 *       cannot see (VMs, databases, backups, DNS, third-party services, owners, systems) and adds detail to derived
 *       entities (same ref).</li>
 * </ul>
 * A new AIO project appears in the catalog without any extra step; it only needs a declared entry for a richer description.
 */
@Service
public class CatalogService {
    private static final Logger log = LoggerFactory.getLogger(CatalogService.class);
    static final String DIR = "catalog";
    static final Duration TTL = Duration.ofMinutes(5);

    private final GitHubClient github;
    private final AppProperties props;
    private final ProjectRepo projects;
    private final EnvironmentRegistry environments;
    private final ClusterRecordRepo clusters;
    private final DomainRepo domains;
    private final AttachedServiceRepo attached;
    private final GitOpsService gitops;
    private volatile CatalogGraph cached;
    private volatile String fingerprint = "";

    public CatalogService(GitHubClient github, AppProperties props, ProjectRepo projects, EnvironmentRegistry environments,
                          ClusterRecordRepo clusters, DomainRepo domains, AttachedServiceRepo attached, GitOpsService gitops) {
        this.github = github;
        this.props = props;
        this.projects = projects;
        this.environments = environments;
        this.clusters = clusters;
        this.domains = domains;
        this.attached = attached;
        this.gitops = gitops;
    }

    /**
     * The cached catalog, rebuilt after {@link #TTL} or as soon as a project is onboarded, renamed or deleted, so a new
     * project shows up in the catalog (and in drift) right away instead of up to five minutes later.
     */
    public CatalogGraph graph() {
        CatalogGraph g = cached;
        return g != null && g.builtAt().isAfter(Instant.now().minus(TTL)) && projectsFingerprint().equals(fingerprint)
                ? g : refresh();
    }

    public synchronized CatalogGraph refresh() {
        CatalogGraph g = cached;
        String current = projectsFingerprint();
        if (g != null && g.builtAt().isAfter(Instant.now().minusSeconds(5)) && current.equals(fingerprint)) {
            return g;   // a concurrent caller just built it
        }
        fingerprint = current;
        List<Problem> problems = new ArrayList<>();
        List<Entity> declared = readDeclared(problems);
        List<Entity> derived = derive(problems);
        cached = CatalogGraph.build(derived, declared, problems);
        log.info("catalog: {} entities, {} relations, {} problems", cached.entities().size(), cached.relations().size(),
                cached.problems().size());
        return cached;
    }

    /** Which projects exist (ids and names): one small query, much cheaper than rebuilding the catalog. */
    private String projectsFingerprint() {
        return projects.findAll().stream().map(p -> p.id + "=" + p.name).sorted().collect(Collectors.joining(","));
    }

    /** The catalog as the current user may see it: everything for admins, own projects plus neighbours otherwise. */
    public CatalogGraph visible() {
        CatalogGraph g = graph();
        return com.aio.platform.security.UserScope.admin() ? g
                : g.view(refsOf(com.aio.platform.security.UserScope.projects(projects)));
    }

    /** Refs a non-admin sees in full: the components of their projects and what those projects own (hostnames, services). */
    public Set<String> refsOf(Collection<Project> owned) {
        Set<String> refs = new LinkedHashSet<>();
        Set<Long> ids = owned.stream().map(p -> p.id).collect(Collectors.toSet());
        Map<Long, String> names = owned.stream().collect(Collectors.toMap(p -> p.id, p -> p.name));
        owned.forEach(p -> refs.add("component:" + slug(p.name)));
        for (Domain d : domains.findAll()) if (ids.contains(d.projectId)) refs.add("hostname:" + hostnameName(d));
        for (AttachedService s : attached.findAll()) {
            if (ids.contains(s.projectId)) refs.add("resource:" + connectorName(names.get(s.projectId), s.connectorId));
        }
        return refs;
    }

    // ------------------------------------------------------------------ declared

    List<Entity> readDeclared(List<Problem> problems) {
        var g = props.gitops();
        List<Entity> out = new ArrayList<>();
        try {
            for (String name : github.listFiles(g.owner(), g.repo(), DIR, g.branch())) {
                if (!name.endsWith(".yaml") && !name.endsWith(".yml")) continue;
                String path = DIR + "/" + name;
                var file = github.getFile(g.owner(), g.repo(), path, g.branch());
                if (file == null) continue;
                var parsed = CatalogParser.parse(path, file.content());
                out.addAll(parsed.entities());
                problems.addAll(parsed.problems());
            }
        } catch (RuntimeException e) {
            log.warn("catalog: declared files unavailable: {}", e.toString());
            problems.add(Problem.warning(DIR + "/", "declared files could not be read from " + g.owner() + "/" + g.repo()
                    + "; showing derived entities only"));
        }
        return out;
    }

    // ------------------------------------------------------------------ derived

    List<Entity> derive(List<Problem> problems) {
        List<Entity> out = new ArrayList<>();
        for (ClusterRecord c : clusters.findAll()) {
            Entity e = derived(Kind.CLUSTER, c.name);
            e.type = "kubernetes";
            e.attr("cloud", c.cloud).attr("baseDomain", c.baseDomain).attr("ingressIp", c.ingressIp)
                    .attr("ingressClass", c.ingressClass).attr("ingressController", c.ingressController).attr("issuer", c.issuer)
                    .attr("dnsZone", c.dnsZone).attr("status", c.status)
                    .attr("lastCheckAt", c.lastCheckAt == null ? null : c.lastCheckAt.toString());
            out.add(e);
        }
        for (var env : environments.list()) {
            Entity e = derived(Kind.ENVIRONMENT, env.name());
            e.type = env.prodLike() ? "production" : "pre-production";
            e.attr("namespace", env.namespace()).attr("position", env.position()).attr("promoteFrom", env.promoteFrom())
                    .attr("approvalRequired", env.approvalRequired());
            if (env.cluster() != null) e.relate(RelationType.RUNS_ON, "cluster:" + slug(env.cluster()));
            out.add(e);
        }
        Map<Long, Project> byId = new LinkedHashMap<>();
        Set<String> tenants = new LinkedHashSet<>();
        for (Project p : projects.findAll()) {
            byId.put(p.id, p);
            Entity e = derived(Kind.COMPONENT, p.name);
            e.type = "service";
            e.attr("repository", p.repoOwner + "/" + p.repoName).attr("image", p.imageRepo).attr("buildStrategy", p.buildStrategy)
                    .attr("onboardedBy", p.createdBy).attr("onboardedAt", p.createdAt == null ? null : p.createdAt.toString());
            if (p.repoUrl != null && p.repoUrl.startsWith("https://")) e.links.add(Map.of("title", "Repository", "url", p.repoUrl));
            for (String env : environments.names()) {
                String yaml = values(p, env, problems);
                if (yaml == null) continue;
                e.relate(RelationType.DEPLOYED_TO, "environment:" + slug(env));
                String tenant = tenant(yaml);
                if (tenant != null && e.tenant == null) {
                    e.tenant = "tenant:" + slug(tenant);
                    tenants.add(slug(tenant));
                }
            }
            out.add(e);
        }
        for (String t : tenants) {
            Entity e = derived(Kind.TENANT, t);
            e.description = "Tenant label aio.platform/tenant=" + t + " (docs/TENANT-ISOLATION.md)";
            out.add(e);
        }
        for (Domain d : domains.findAll()) {
            Project p = byId.get(d.projectId);
            if (p == null) continue;
            Entity e = derived(Kind.HOSTNAME, hostnameName(d));
            e.title = d.host + ("/".equals(d.path) ? "" : d.path);
            e.type = "custom-domain";
            e.attr("env", d.env).attr("status", d.status).attr("issuer", d.issuer)
                    .attr("certExpiresAt", d.certExpiresAt == null ? null : d.certExpiresAt.toString());
            e.links.add(Map.of("title", "Open", "url", d.url()));
            e.relate(RelationType.ROUTES_TO, "component:" + slug(p.name));
            out.add(e);
        }
        Map<String, Entity> services = new LinkedHashMap<>();
        for (AttachedService s : attached.findAll()) {
            Project p = byId.get(s.projectId);
            if (p == null || !AttachedService.ATTACHED.equals(s.status)) continue;
            String name = connectorName(p.name, s.connectorId);
            Entity e = services.computeIfAbsent(name, n -> {
                Entity x = derived(Kind.RESOURCE, n);
                x.type = "connector";
                x.title = s.connectorId + " for " + p.name;
                x.attr("connector", s.connectorId);
                return x;
            });
            @SuppressWarnings("unchecked")
            List<String> envs = (List<String>) e.attributes.computeIfAbsent("envs", k -> new ArrayList<String>());
            if (!envs.contains(s.env)) envs.add(s.env);
            out.stream().filter(x -> x.ref().equals("component:" + slug(p.name))).findFirst()
                    .ifPresent(c -> c.relate(RelationType.DEPENDS_ON, e.ref()));
        }
        out.addAll(services.values());
        return out;
    }

    private String values(Project p, String env, List<Problem> problems) {
        try {
            return gitops.readRaw(p, env).yaml();
        } catch (IllegalStateException missing) {
            return null;   // not deployed to this environment
        } catch (RuntimeException e) {
            problems.add(Problem.warning("component:" + slug(p.name), "values for " + env + " unreadable: " + e.getClass().getSimpleName()));
            return null;
        }
    }

    static String tenant(String valuesYaml) {
        try {
            Object doc = new Yaml(new SafeConstructor(new LoaderOptions())).load(valuesYaml);
            if (doc instanceof Map<?, ?> m && m.get("tenant") instanceof String t && !t.isBlank()) return t.strip();
        } catch (RuntimeException ignored) {
            // malformed values are reported elsewhere (promotion checks, Argo)
        }
        return null;
    }

    private static Entity derived(Kind kind, String name) {
        Entity e = new Entity(kind, slug(name));
        e.sources.add("aio");
        return e;
    }

    static String hostnameName(Domain d) {
        return slug("/".equals(d.path) || d.path == null ? d.host : d.host + "--" + d.path);
    }

    static String connectorName(String project, String connector) {
        return slug(project + "-" + connector);
    }

    /** Lowercases and replaces anything outside [a-z0-9.-] so every derived name is a valid catalog name. */
    public static String slug(String s) {
        String x = String.valueOf(s).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9.-]+", "-").replaceAll("-{2,}", "--")
                .replaceAll("^[.-]+|[.-]+$", "");
        if (x.length() > 63) x = x.substring(0, 63).replaceAll("[.-]+$", "");
        return x.isEmpty() ? "unnamed" : x;
    }
}
