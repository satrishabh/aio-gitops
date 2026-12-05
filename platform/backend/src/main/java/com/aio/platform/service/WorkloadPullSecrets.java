package com.aio.platform.service;

import com.aio.platform.domain.Project;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Image pulls from an approved external registry (docs/architecture/GITHUB-AND-DELIVERY.md, external registries).
 * The project's registered pull connection (a project-scoped Secret in the CI namespace, see
 * {@link RegistryConnections}) is copied as a {@code kubernetes.io/dockerconfigjson} Secret named
 * {@code aio-pull-<project>} into the namespace the project deploys to, before a release or promotion points that
 * environment at an image from the registry. Projects on the managed registry are untouched (they use ghcr-pull).
 *
 * <p>Only the pull connection is ever copied; the push connection stays in CI. On a workload cluster the copy is
 * written with the cluster's limited deployer token when the cluster was added from the portal; clusters prepared by
 * {@code bootstrap/add-cluster.sh} must be provisioned by their operator, and provisioning fails with that message.
 */
@Service
public class WorkloadPullSecrets {
    private static final Logger log = LoggerFactory.getLogger(WorkloadPullSecrets.class);

    private final KubernetesClient k8s;
    private final RegistryConnections registries;
    private final ClusterRegistry clusters;
    private final ClusterAccess access;

    public WorkloadPullSecrets(KubernetesClient k8s, RegistryConnections registries, ClusterRegistry clusters,
                               ClusterAccess access) {
        this.k8s = k8s;
        this.registries = registries;
        this.clusters = clusters;
        this.access = access;
    }

    public static String secretName(Project p) {
        String name = "aio-pull-" + p.name;
        if (name.length() > 253) throw new IllegalArgumentException("project name too long for a pull Secret");
        return name;
    }

    /** Writes (or refreshes) the project's pull Secret in {@code env}'s namespace. No-op on the managed registry. */
    public void provision(Project p, String env) {
        if (p.workloadImageRepo == null || p.registryPullConnection == null) return;
        int slash = p.workloadImageRepo.indexOf('/');
        if (slash < 1) throw new IllegalStateException("invalid external repository " + p.workloadImageRepo);
        String host = p.workloadImageRepo.substring(0, slash), repository = p.workloadImageRepo.substring(slash + 1);
        // checks the connection still belongs to the project, its host is still approved and its scope is pull
        Secret source = registries.require(p, p.registryPullConnection, host, repository, "pull");
        String config = source.getData().get("config.json");
        String ns = ClusterService.namespace(p, env);
        Secret copy = new SecretBuilder().withNewMetadata().withName(secretName(p)).withNamespace(ns)
                .addToLabels("aio.platform/managed", "true")
                .addToLabels("aio.platform/project-id", String.valueOf(p.id))
                .addToAnnotations("aio.platform/registry-repository", p.workloadImageRepo)
                .endMetadata()
                .withType("kubernetes.io/dockerconfigjson")
                .withData(Map.of(".dockerconfigjson", config))
                .build();
        client(env).secrets().inNamespace(ns).resource(copy).forceConflicts().serverSideApply();
        log.info("pull Secret {} provisioned in {} for {}", secretName(p), ns, p.workloadImageRepo);
    }

    /** Removes the project's pull Secret from every environment it may have been written to. */
    public void deleteProject(Project p, java.util.List<String> envs) {
        for (String env : envs) {
            try {
                KubernetesClient c = client(env);
                var existing = c.secrets().inNamespace(ClusterService.namespace(p, env)).withName(secretName(p)).get();
                // only a copy the platform wrote for this project
                if (existing != null && existing.getMetadata().getLabels() != null
                        && String.valueOf(p.id).equals(existing.getMetadata().getLabels().get("aio.platform/project-id")))
                    c.secrets().inNamespace(ClusterService.namespace(p, env)).withName(secretName(p)).delete();
            } catch (IllegalStateException e) {
                log.debug("pull Secret of {} in {} not removed: {}", p.name, env, e.getMessage());
            }
        }
    }

    private KubernetesClient client(String env) {
        var cluster = clusters.clusterFor(env);
        if (clusters.inCluster(cluster)) return k8s;
        KubernetesClient remote = access.client(cluster.name());
        if (remote == null)
            throw new IllegalStateException("cluster " + cluster.name() + " was prepared by bootstrap/add-cluster.sh: create the "
                    + "image pull Secret there, or add the cluster from the portal");
        return remote;
    }
}
