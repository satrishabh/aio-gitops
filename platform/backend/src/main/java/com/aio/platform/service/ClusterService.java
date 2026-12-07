package com.aio.platform.service;

import com.aio.platform.scheduling.ClusterSingleton;
import com.aio.platform.config.AppProperties;
import com.aio.platform.domain.CiRun;
import com.aio.platform.domain.Project;
import com.aio.platform.domain.RunStep;
import com.aio.platform.repo.CiRunRepo;
import com.aio.platform.repo.ProjectRepo;
import com.aio.platform.repo.RunStepRepo;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.LimitRangeBuilder;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Hub-side housekeeping the platform owns (the hub runs the platform, Tekton CI and Argo CD):
 * <ul>
 *   <li>env namespaces with a {@code ghcr-pull} secret - only when an env is hosted on the hub itself;
 *       workload clusters are prepared by {@code bootstrap/add-cluster.sh};</li>
 *   <li>startup reconcile of values and Argo CD apps for every project, including moving apps to the cluster
 *       their env is mapped to ({@link ClusterRegistry});</li>
 *   <li>pruning old PipelineRuns (step logs are archived to the DB first, so history stays viewable).</li>
 * </ul>
 */
@Service
public class ClusterService {
    @org.springframework.beans.factory.annotation.Value("${app.runtime.workers-enabled:true}")
    boolean workersEnabled = true;
    /** CI-namespace housekeeping (PipelineRun pruning); independent of delivery reconcilers. */
    @org.springframework.beans.factory.annotation.Value("${app.runtime.ci-workers-enabled:${app.runtime.workers-enabled:true}}")
    boolean ciWorkersEnabled = true;

    private static final Logger log = LoggerFactory.getLogger(ClusterService.class);
    private static final int MAX_LOG_CHARS = 256 * 1024;
    private static final ResourceDefinitionContext PIPELINE_RUN = new ResourceDefinitionContext.Builder()
            .withGroup("tekton.dev").withVersion("v1").withPlural("pipelineruns").withKind("PipelineRun")
            .withNamespaced(true).build();

    private final KubernetesClient k8s;
    private final AppProperties props;
    private final ProjectRepo projects;
    private final CiRunRepo runs;
    private final RunStepRepo steps;
    private final TektonService tekton;
    private final GitOpsService gitops;
    private final ArgoCdService argo;
    private final AuditService audit;
    private final ClusterRegistry clusters;
    private final DomainService domains;
    private final WorkloadPullCredentials pullCredentials;
    private final EnvironmentRegistry environments;
    private final ClusterAccess access;

    public ClusterService(KubernetesClient k8s, AppProperties props, ProjectRepo projects, CiRunRepo runs,
                          RunStepRepo steps, TektonService tekton, GitOpsService gitops, ArgoCdService argo,
                          AuditService audit, ClusterRegistry clusters, DomainService domains,
                          WorkloadPullCredentials pullCredentials, EnvironmentRegistry environments, ClusterAccess access) {
        this.environments = environments;
        this.access = access;
        this.pullCredentials = pullCredentials;
        this.clusters = clusters;
        this.domains = domains;
        this.k8s = k8s;
        this.props = props;
        this.projects = projects;
        this.runs = runs;
        this.steps = steps;
        this.tekton = tekton;
        this.gitops = gitops;
        this.argo = argo;
        this.audit = audit;
    }

    /**
     * Shared environment namespaces: every project deploys into its environment's namespace (by default the env
     * name: {@code dev}, {@code staging}, {@code prod}) as its own Helm release.
     */
    public static String namespace(Project p, String env) {
        EnvironmentRegistry r = EnvironmentRegistry.current();
        String base = r == null ? env : r.namespaceOf(env);
        Tenancy t = Tenancy.current();
        String tenant = t == null ? null : t.dedicatedTenantOf(p);
        return tenant == null ? base : Tenancy.namespace(base, tenant);
    }

    /** Namespace used by the earlier one-namespace-per-project-per-env layout (migrated away on reconcile). */
    static String legacyNamespace(Project p, String env) {
        return p.name + "-" + env;
    }

    // ------------------------------------------------------------------ namespaces + pull secrets

    /**
     * Ensures the shared env namespace exists with Pod Security labels and a default LimitRange
     * (containers without resources still get sane requests/limits), and upserts its ghcr-pull secret.
     *
     * <p>Only for envs hosted on the hub itself (single-cluster layout). Workload clusters are prepared once by
     * {@code bootstrap/add-cluster.sh}: the platform holds no credentials for them, only Argo CD does.
     */
    public void ensureEnvironment(Project p, String env) {
        Tenancy t = Tenancy.current();
        String tenant = t == null ? null : t.dedicatedTenantOf(p);
        if (tenant == null) ensureNamespace(env);
        else ensureTenantNamespace(env, tenant);
    }

    /**
     * A dedicated tenant's namespace for an env ({@code <env namespace>-<tenant>}): the same baseline as the shared
     * env namespace (Pod Security, LimitRange, NetworkPolicies, pull secret), plus the tenant label.
     */
    public void ensureTenantNamespace(String env, String tenant) {
        String ns = Tenancy.namespace(environments.namespaceOf(env), tenant);
        var cluster = clusters.clusterFor(env);
        KubernetesClient client = clusters.inCluster(cluster) ? k8s : access.client(cluster.name());
        if (client == null)
            throw new IllegalStateException("cluster " + cluster.name() + " was not added from the portal: create " + ns
                    + " there with bootstrap/add-cluster.sh");
        applyBaseline(client, ns, env, cluster.ingressNamespace(), !clusters.inCluster(cluster));
        client.namespaces().withName(ns).edit(n -> {
            n.getMetadata().getLabels().put(ClusterAccess.TENANT_LABEL, tenant);
            return n;
        });
    }

    /**
     * The env namespace baseline on its cluster: Pod Security labels, LimitRange, NetworkPolicies (default-deny ingress
     * plus the ingress controller and the namespace itself, when the cluster names its ingress namespace) and the
     * {@code ghcr-pull} Secret. On the hub with the platform's own service account; on a cluster added from the portal
     * with its limited {@code aio-deployer} token (read from the Argo CD cluster Secret, see {@link ClusterAccess});
     * clusters prepared by {@code bootstrap/add-cluster.sh} are skipped as before.
     */
    public void ensureNamespace(String env) {
        var cluster = clusters.clusterFor(env);
        if (clusters.inCluster(cluster)) {
            applyBaseline(k8s, environments.namespaceOf(env), env, cluster.ingressNamespace(), false);
            return;
        }
        KubernetesClient remote = access.client(cluster.name());
        if (remote == null) return;   // not added from the portal: prepared by add-cluster.sh
        applyBaseline(remote, environments.namespaceOf(env), env, cluster.ingressNamespace(), true);
    }

    /** Idempotent namespace baseline (server-side apply). {@code bindDeployer}: grant aio-deployer the app role there. */
    void applyBaseline(KubernetesClient k8s, String ns, String env, String ingressNamespace, boolean bindDeployer) {
        k8s.namespaces().resource(new NamespaceBuilder().withNewMetadata().withName(ns)
                .addToLabels("aio.platform/managed", "true")
                .addToLabels("aio.platform/env", env)
                .addToLabels("pod-security.kubernetes.io/enforce", "baseline")
                .addToLabels("pod-security.kubernetes.io/warn", "restricted")
                .endMetadata().build()).forceConflicts().serverSideApply();
        if (bindDeployer) ClusterAccess.bindDeployer(k8s, ns);
        k8s.limitRanges().inNamespace(ns).resource(new LimitRangeBuilder()
                .withNewMetadata().withName("defaults").withNamespace(ns).endMetadata()
                .withNewSpec().addNewLimit().withType("Container")
                .addToDefaultRequest("cpu", new Quantity("50m")).addToDefaultRequest("memory", new Quantity("64Mi"))
                .addToDefault("cpu", new Quantity("500m")).addToDefault("memory", new Quantity("512Mi"))
                .endLimit().endSpec().build()).forceConflicts().serverSideApply();
        if (ingressNamespace != null && !ingressNamespace.isBlank()) {
            try {
                for (var np : ClusterAccess.networkPolicies(ns, ingressNamespace.trim()))
                    k8s.network().v1().networkPolicies().inNamespace(ns).resource(np).forceConflicts().serverSideApply();
            } catch (RuntimeException e) {
                // RBAC not updated yet (networkpolicies in aio-platform-envs): the rest of the baseline still applies
                log.warn("NetworkPolicies in {} not applied: {}", ns, e.getMessage());
            }
        }
        String dockerConfig = pullCredentials.encodedConfig(registryHost());
        if (dockerConfig == null) {
            log.warn("No workload pull credential configured; skipping {} in {}", GitOpsService.PULL_SECRET, ns);
            return;
        }
        k8s.secrets().inNamespace(ns).resource(new SecretBuilder()
                .withNewMetadata().withName(GitOpsService.PULL_SECRET).withNamespace(ns)
                .addToLabels("aio.platform/managed", "true").endMetadata()
                .withType("kubernetes.io/dockerconfigjson")
                .addToData(".dockerconfigjson", dockerConfig)
                .build()).forceConflicts().serverSideApply();
    }

    /** Deletes the old per-project namespace on the hub, but only if the platform created it for this project. */
    public void deleteLegacyNamespace(Project p, String env) {
        var ns = k8s.namespaces().withName(legacyNamespace(p, env)).get();
        if (ns == null || ns.getMetadata().getLabels() == null) return;
        if (!p.name.equals(ns.getMetadata().getLabels().get("aio.platform/project"))) return;
        k8s.namespaces().withName(legacyNamespace(p, env)).delete();
        log.info("deleted legacy namespace {}", legacyNamespace(p, env));
    }

    static String dockerConfig(String host, String user, String token) {
        String auth = Base64.getEncoder().encodeToString((user + ":" + token).getBytes(StandardCharsets.UTF_8));
        return "{\"auths\":{\"" + host + "\":{\"auth\":\"" + auth + "\"}}}";
    }

    private String registryHost() {
        String r = props.registry();
        int slash = r.indexOf('/');
        return slash > 0 ? r.substring(0, slash) : r;
    }

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------ startup reconcile

    /** Runs in the background: moving apps between clusters waits on Argo CD and must not delay startup. */
    @EventListener(ApplicationReadyEvent.class)
    public void reconcileAll() {
        if (!workersEnabled) return;
        Thread t = new Thread(() -> {
            for (Project p : projects.findAll()) {
                try {
                    reconcile(p, false);   // on startup prod never changes cluster; an approver does that via Repair
                } catch (Exception e) {
                    log.warn("reconcile of {} failed: {}", p.name, e.getMessage());
                }
            }
        }, "reconcile-all");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Re-applies namespaces (hub only), values conventions and Argo CD apps. Apps whose env now maps to another
     * cluster are moved (delete on the old cluster, create on the new); prod only when {@code allowProdMove}.
     *
     * @return env -> what happened to its Argo CD app
     */
    public Map<String, ArgoCdService.Outcome> reconcile(Project p, boolean allowProdMove) {
        java.util.Set<String> onTarget = new java.util.HashSet<>();
        for (String env : environments.names()) {
            var app = argo.getApp(ArgoCdService.appName(p, env), false);
            boolean mayMove = !environments.approvalRequired(env) || allowProdMove;
            if (app == null || ArgoCdService.onCluster(app, clusters.clusterFor(env)) || mayMove) onTarget.add(env);
        }
        for (String env : environments.names()) {
            try { ensureEnvironment(p, env); }
            catch (RuntimeException e) { log.warn("namespace of {} not prepared: {}", env, e.getMessage()); }   // e.g. cluster unreachable
        }
        gitops.reconcile(p, onTarget);
        domains.reconcile(p, onTarget);
        Map<String, ArgoCdService.Outcome> outcomes = new java.util.LinkedHashMap<>();
        for (String env : environments.names()) {
            // Remove the legacy per-project namespace first: its Ingress claims the same host, and the
            // ingress-nginx admission webhook would reject the release in the shared namespace.
            deleteLegacyNamespace(p, env);
            try {
                var o = argo.upsertApp(p, env, true, onTarget.contains(env));
                outcomes.put(env, o);
                if (o == ArgoCdService.Outcome.MOVED)
                    audit.record("system", "cluster.move", p.name + "/" + env, "now on " + clusters.clusterFor(env).name());
            } catch (org.springframework.web.client.HttpClientErrorException e) {
                if (!e.getResponseBodyAsString().contains("already in progress")) throw e;
                log.info("{}-{}: sync already in progress, leaving it to Argo CD", p.name, env);
            }
        }
        log.info("reconciled {}: {}", p.name, outcomes);
        return outcomes;
    }

    // ------------------------------------------------------------------ PipelineRun pruning

    @ClusterSingleton("namespace-cleanup")
    @Scheduled(fixedDelayString = "${app.watch.cleanup-ms:600000}", initialDelayString = "${app.watch.cleanup-initial-ms:120000}")
    public void prune() {
        if (!ciWorkersEnabled) return;
        int keep = Math.max(1, props.cleanup().keepPerProject());
        Instant cutoff = Instant.now().minus(Duration.ofHours(Math.max(1, props.cleanup().maxAgeHours())));
        List<GenericKubernetesResource> all = k8s.genericKubernetesResources(PIPELINE_RUN)
                .inNamespace(props.tekton().namespace()).withLabel("aio.platform/project").list().getItems();

        Map<String, List<GenericKubernetesResource>> byProject = all.stream()
                .collect(Collectors.groupingBy(r -> r.getMetadata().getLabels().get("aio.platform/project")));
        int deleted = 0;
        for (var entry : byProject.entrySet()) {
            List<GenericKubernetesResource> sorted = entry.getValue().stream()
                    .sorted(Comparator.comparing((GenericKubernetesResource r) -> r.getMetadata().getCreationTimestamp()).reversed())
                    .toList();
            for (int i = keep; i < sorted.size(); i++) {
                GenericKubernetesResource pr = sorted.get(i);
                if (!isFinished(pr) || Instant.parse(pr.getMetadata().getCreationTimestamp()).isAfter(cutoff)) continue;
                try {
                    archiveLogs(pr.getMetadata().getName());
                    k8s.genericKubernetesResources(PIPELINE_RUN).inNamespace(props.tekton().namespace())
                            .withName(pr.getMetadata().getName()).delete();
                    deleted++;
                } catch (Exception e) {
                    log.warn("prune of {} failed: {}", pr.getMetadata().getName(), e.getMessage());
                }
            }
        }
        if (deleted > 0) {
            log.info("pruned {} PipelineRuns", deleted);
            audit.record("system", "cleanup.pipelineruns", null, "deleted " + deleted);
        }
    }

    private static boolean isFinished(GenericKubernetesResource pr) {
        return J.list(pr.getAdditionalProperties().get("status"), "conditions").stream()
                .anyMatch(c -> "Succeeded".equals(c.get("type")) && !"Unknown".equals(c.get("status")));
    }

    /** Copies step logs from the (soon to be deleted) pods into run_steps.log_text. */
    void archiveLogs(String pipelineRunName) {
        CiRun run = runs.findByPipelineRunName(pipelineRunName).orElse(null);
        if (run == null || run.logsArchived) return;
        for (RunStep s : steps.findByRunIdOrderById(run.id)) {
            if (s.logText != null || s.podName == null) continue;
            String text = tekton.logs(s.podName, s.containerName);
            s.logText = text.length() > MAX_LOG_CHARS ? text.substring(text.length() - MAX_LOG_CHARS) : text;
            steps.save(s);
        }
        run.logsArchived = true;
        runs.save(run);
    }
}
