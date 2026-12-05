package com.aio.platform.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.aio.platform.domain.CiRun;
import com.aio.platform.domain.Project;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.api.model.SecretList;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.mockito.ArgumentCaptor;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Deploying images from an approved external registry: pull Secret per namespace, values point at the registry. */
class ExternalRegistryDeployTest {
    static final String VALUES = """
            # Managed by AIO platform
            image:
              repository: ghcr.io/o/shop
              tag: "0.0.0"
              pullPolicy: IfNotPresent
            replicaCount: 0
            imagePullSecrets:
              - name: ghcr-pull
            ingress:
              enabled: false
            """;

    static Project external() {
        Project p = EnvironmentsTest.project(7, "shop");
        p.imageRepo = "ghcr.io/o/shop";
        p.workloadImageRepo = "registry.example.com/team/shop";
        p.registryPullConnection = "reader";
        return p;
    }

    @Test
    void valuesPointAtTheExternalRegistryAndListItsPullSecretOnce() {
        Project p = external();
        String out = GitOpsService.withWorkloadImage(VALUES, p);
        assertTrue(out.contains("  repository: registry.example.com/team/shop\n"), out);
        assertTrue(out.contains("imagePullSecrets:\n  - name: aio-pull-shop\n  - name: ghcr-pull\n"), out);
        assertTrue(out.contains("  pullPolicy: IfNotPresent\n"), "the rest of the image block stays");
        assertEquals(out, GitOpsService.withWorkloadImage(out, p), "idempotent");
        GitOpsService.validateValues(GitOpsService.replaceTag(out, "sha256:" + "a".repeat(64)), p.deployRepo());

        Project managed = EnvironmentsTest.project(8, "blog");
        assertSame(VALUES, GitOpsService.withWorkloadImage(VALUES, managed), "managed registry: unchanged");
        assertEquals(managed.imageRepo, managed.deployRepo());
    }

    @Test
    void aMissingRepositoryLineOrPullSecretBlockIsAdded() {
        String bare = "image:\n  tag: \"1\"\nreplicaCount: 1\n";
        String out = GitOpsService.withWorkloadImage(bare, external());
        assertTrue(out.startsWith("image:\n  repository: registry.example.com/team/shop\n  tag: \"1\"\n"), out);
        assertTrue(out.endsWith("imagePullSecrets:\n  - name: aio-pull-shop\n"), out);
    }

    @Test
    @SuppressWarnings("unchecked")
    void thePullConnectionIsCopiedAsADockerConfigSecretIntoTheTargetNamespace() {
        EnvironmentRegistry envs = EnvironmentRegistry.fromConfig(EnvironmentsTest.liveProps(), "aks");
        new Tenancy("");
        KubernetesClient k8s = mock(KubernetesClient.class);
        MixedOperation<Secret, SecretList, Resource<Secret>> secrets = mock(MixedOperation.class);
        NonNamespaceOperation<Secret, SecretList, Resource<Secret>> dev = mock(NonNamespaceOperation.class);
        Resource<Secret> written = mock(Resource.class), named = mock(Resource.class);
        when(k8s.secrets()).thenReturn(secrets);
        when(secrets.inNamespace("dev")).thenReturn(dev);
        when(dev.resource(any())).thenReturn(written);
        when(written.forceConflicts()).thenReturn(written);
        when(dev.withName("aio-pull-shop")).thenReturn(named);
        var real = new ClusterRegistry(envs, mock(KubernetesClient.class));
        var clusters = mock(ClusterRegistry.class);
        var cluster = real.clusterFor("dev");
        when(clusters.clusterFor("dev")).thenReturn(cluster);
        when(clusters.inCluster(cluster)).thenReturn(true);
        RegistryConnections registries = mock(RegistryConnections.class);
        Secret source = new SecretBuilder().withNewMetadata().withName("aio-p7-reader").endMetadata()
                .withData(Map.of("config.json", "eyJhdXRocyI6e319")).build();
        Project p = external();
        when(registries.require(p, "reader", "registry.example.com", "team/shop", "pull")).thenReturn(source);
        var pulls = new WorkloadPullSecrets(k8s, registries, clusters, mock(ClusterAccess.class));

        pulls.provision(p, "dev");
        ArgumentCaptor<Secret> captured = ArgumentCaptor.forClass(Secret.class);
        verify(dev).resource(captured.capture());
        verify(written).serverSideApply();
        Secret copy = captured.getValue();
        assertEquals("aio-pull-shop", copy.getMetadata().getName());
        assertEquals("kubernetes.io/dockerconfigjson", copy.getType());
        assertEquals(Map.of(".dockerconfigjson", "eyJhdXRocyI6e319"), copy.getData());
        assertEquals("7", copy.getMetadata().getLabels().get("aio.platform/project-id"));

        // only the platform's own copy for this project is deleted
        when(named.get()).thenReturn(copy);
        pulls.deleteProject(p, java.util.List.of("dev"));
        verify(named).delete();

        Project managed = EnvironmentsTest.project(8, "blog");
        pulls.provision(managed, "dev");
        verify(registries, times(1)).require(any(), any(), any(), any(), any());
    }

    @Test
    void releasesOfExternalImagesAreValidAgainstTheExternalRepository() {
        Project p = external();
        p.ownerSubject = "iss|o";
        CiRun r = new CiRun();
        r.releaseOwnerSubject = "iss|o";
        r.releaseImageRepo = "registry.example.com/team/shop";
        r.commitSha = "a".repeat(40);
        r.imageDigest = "sha256:" + "b".repeat(64);
        r.imageUrl = "registry.example.com/team/shop:" + "a".repeat(12);
        r.scanSeverity = "CRITICAL"; r.vulnCritical = 0; r.vulnHigh = 3;
        assertNull(BuildReleaseWorker.invalidResult(r, p));
        r.releaseImageRepo = "ghcr.io/o/shop";
        assertEquals("Image destination changed", BuildReleaseWorker.invalidResult(r, p));
    }
}
