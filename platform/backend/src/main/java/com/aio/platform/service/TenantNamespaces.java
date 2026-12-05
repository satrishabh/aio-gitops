package com.aio.platform.service;

import com.aio.platform.domain.Domain;
import com.aio.platform.domain.Project;
import com.aio.platform.repo.AttachedServiceRepo;
import com.aio.platform.repo.DomainRepo;
import com.aio.platform.repo.ProjectRepo;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Tenants in dedicated namespaces (docs/TENANT-ISOLATION.md §6).
 * <ul>
 *   <li>{@link #sync()} mirrors each project's GitOps {@code tenant:} value into {@code projects.tenant};</li>
 *   <li>{@link #plan} shows, for one tenant, where each app runs now, where it will run, and what blocks the move;</li>
 *   <li>{@link #apply} creates the tenant's namespaces and re-points its Argo CD apps (namespace and AppProject).</li>
 * </ul>
 * Nothing moves by itself: listing a tenant in {@code app.tenancy.dedicated} only changes where its projects are placed
 * once an administrator applies the plan (or a project is onboarded).
 */
@Service
public class TenantNamespaces {
    private static final Logger log = LoggerFactory.getLogger(TenantNamespaces.class);
    private static final Pattern TENANT_LINE = Pattern.compile("(?m)^tenant:\\s*[\"']?([a-z0-9][-a-z0-9]*)[\"']?\\s*(#.*)?$");

    @Value("${app.runtime.workers-enabled:true}")
    boolean workersEnabled = true;

    private final ProjectRepo projects;
    private final GitOpsService gitops;
    private final ArgoCdService argo;
    private final ClusterService cluster;
    private final EnvironmentRegistry environments;
    private final AttachedServiceRepo services;
    private final DomainRepo domains;
    private final Tenancy tenancy;
    private final AuditService audit;

    public TenantNamespaces(ProjectRepo projects, GitOpsService gitops, ArgoCdService argo, ClusterService cluster,
                            EnvironmentRegistry environments, AttachedServiceRepo services, DomainRepo domains,
                            Tenancy tenancy, AuditService audit) {
        this.projects = projects;
        this.gitops = gitops;
        this.argo = argo;
        this.cluster = cluster;
        this.environments = environments;
        this.services = services;
        this.domains = domains;
        this.tenancy = tenancy;
        this.audit = audit;
    }

    // ------------------------------------------------------------------ mirror

    /** The {@code tenant:} value of a values file, or null. */
    static String tenantOf(String valuesYaml) {
        if (valuesYaml == null) return null;
        Matcher m = TENANT_LINE.matcher(valuesYaml);
        if (!m.find()) return null;
        String t = m.group(1);
        return Tenancy.LABEL.matcher(t).matches() ? t : null;
    }

    /** Refreshes projects.tenant from the first environment's values file. Returns the projects that changed. */
    @Scheduled(fixedDelayString = "${app.tenancy.sync-ms:600000}", initialDelayString = "${app.tenancy.sync-initial-ms:45000}")
    public List<String> sync() {
        if (!workersEnabled) return List.of();
        String env = environments.names().get(0);
        List<String> changed = new ArrayList<>();
        for (Project p : projects.findAll()) {
            String tenant;
            try {
                var raw = gitops.readRaw(p, env);
                tenant = raw == null ? null : tenantOf(raw.yaml());
            } catch (RuntimeException e) {
                log.debug("tenant of {} not read: {}", p.name, e.getMessage());
                continue;
            }
            if (Objects.equals(tenant, p.tenant)) continue;
            log.info("project {}: tenant {} -> {}", p.name, p.tenant, tenant);
            p.tenant = tenant;
            projects.save(p);
            changed.add(p.name);
        }
        return changed;
    }

    // ------------------------------------------------------------------ plan / apply

    public record Move(String project, String env, String from, String to, String argoProject) {
        public boolean pending() { return !Objects.equals(from, to); }
    }

    public record Plan(String tenant, boolean dedicated, String argoProject, boolean argoProjectExists,
                       List<String> namespaces, List<Move> moves, List<String> blockers) {}

    public Plan plan(String tenant) {
        if (tenant == null || !Tenancy.LABEL.matcher(tenant).matches()) throw new IllegalArgumentException("invalid tenant");
        boolean dedicated = tenancy.dedicated(tenant);
        String appProject = Tenancy.argoProject(tenant);
        boolean projectExists = argo.getProject(appProject) != null;
        List<Project> members = projects.findAll().stream().filter(p -> tenant.equals(p.tenant))
                .sorted(java.util.Comparator.comparing(p -> p.name)).toList();
        List<String> namespaces = environments.names().stream()
                .map(env -> Tenancy.namespace(environments.namespaceOf(env), tenant)).toList();
        List<Move> moves = new ArrayList<>();
        Set<String> blockers = new LinkedHashSet<>();
        if (!dedicated) blockers.add("tenant " + tenant + " is not in app.tenancy.dedicated (AIO_DEDICATED_TENANTS)");
        if (!projectExists) blockers.add("Argo CD project " + appProject + " is missing or not readable by AIO: apply ops/oracle/tenant-projects.yaml");
        if (members.isEmpty()) blockers.add("no project has tenant: " + tenant + " in its GitOps values (run the tenant sync)");

        for (Project p : members) {
            for (String env : environments.names()) {
                var app = argo.getApp(ArgoCdService.appName(p, env), false);
                if (app == null) continue;   // env not deployed for this project
                String from = J.str(app.get("spec"), "destination", "namespace");
                String to = Tenancy.namespace(environments.namespaceOf(env), tenant);
                moves.add(new Move(p.name, env, from, to, appProject));
            }
            // Volumes and in-namespace data of attached services do not move with the app
            services.findByProjectIdOrderByConnectorIdAscEnvAsc(p.id)
                    .forEach(s -> blockers.add(p.name + ": attached service " + s.connectorId + " (" + s.env
                            + ") keeps its data in the current namespace; detach or migrate it first"));
            // Routes sharing a host reuse one certificate Secret, which only works inside one namespace
            for (Domain d : domains.findByProjectIdOrderByHostAscPathAsc(p.id)) {
                for (Domain other : domains.findByHostOrderByIdAsc(d.host)) {
                    if (other.projectId.equals(p.id)) continue;
                    Project op = projects.findById(other.projectId).orElse(null);
                    if (op != null && !tenant.equals(op.tenant))
                        blockers.add(d.host + " is shared by " + p.name + " and " + op.name + " (another tenant); one host must stay in one namespace");
                }
            }
        }
        return new Plan(tenant, dedicated, appProject, projectExists, namespaces, moves, List.copyOf(blockers));
    }

    /** Creates the tenant's namespaces and moves its apps. Refuses while the plan has blockers. */
    public Map<String, Object> apply(String tenant, String actor) {
        Plan plan = plan(tenant);
        if (!plan.blockers().isEmpty()) throw new IllegalStateException("cannot apply: " + String.join("; ", plan.blockers()));
        for (String env : environments.names()) cluster.ensureTenantNamespace(env, tenant);
        Map<String, String> results = new TreeMap<>();
        for (Move m : plan.moves()) {
            Project p = projects.findByName(m.project()).orElse(null);
            if (p == null) continue;
            try {
                // syncIfMoved: prod has no auto-sync; Argo CD prunes the old namespace's copy on that sync
                var outcome = argo.upsertApp(p, m.env(), true, false);
                results.put(m.project() + "/" + m.env(), m.pending() ? "moved to " + m.to() + " (" + outcome + ")" : "already there");
            } catch (RuntimeException e) {
                results.put(m.project() + "/" + m.env(), "failed: " + OperationSupport.describe(e));
            }
        }
        audit.record(actor, "tenant.namespaces.apply", tenant, results.toString());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenant", tenant);
        out.put("namespaces", plan.namespaces());
        out.put("results", results);
        return out;
    }
}
