package com.aio.platform.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.aio.platform.domain.AttachedService;
import com.aio.platform.domain.Domain;
import com.aio.platform.domain.Project;
import com.aio.platform.repo.AttachedServiceRepo;
import com.aio.platform.repo.DomainRepo;
import com.aio.platform.repo.ProjectRepo;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

/** Dedicated tenant namespaces (docs/TENANT-ISOLATION.md §6). */
class TenancyTest {
    final EnvironmentRegistry envs = EnvironmentRegistry.fromConfig(EnvironmentsTest.liveProps(), "aks");

    @AfterEach
    void reset() {
        new Tenancy("");   // the namespace function reads the current instance
    }

    static Project project(long id, String name, String tenant) {
        Project p = EnvironmentsTest.project(id, name);
        p.tenant = tenant;
        return p;
    }

    @Test
    void configurationIsValidatedAndOnlyListedTenantsAreDedicated() {
        Tenancy t = new Tenancy(" sandbox , sarvaikam,");
        assertEquals(java.util.Set.of("sandbox", "sarvaikam"), t.dedicatedTenants());
        assertTrue(t.dedicated("sandbox"));
        assertFalse(t.dedicated("other"));
        assertFalse(t.dedicated(null));
        assertThrows(IllegalArgumentException.class, () -> new Tenancy("Sand_box"));
        assertThrows(IllegalArgumentException.class, () -> Tenancy.namespace("staging", "x".repeat(60)));
    }

    @Test
    void dedicatedTenantsGetTheirOwnNamespaceAndArgoProject() {
        Project sandbox = project(1, "sample-app", "sandbox");
        Project shared = project(2, "blog", "sarvaikam");
        Project none = project(3, "fresh", null);
        new Tenancy("sandbox");
        assertEquals("dev-sandbox", ClusterService.namespace(sandbox, "dev"));
        assertEquals("prod-sandbox", ClusterService.namespace(sandbox, "prod"));
        assertEquals("dev", ClusterService.namespace(shared, "dev"), "tenant not dedicated: shared namespace");
        assertEquals("dev", ClusterService.namespace(none, "dev"));

        var clusters = new ClusterRegistry(envs, mock(KubernetesClient.class));
        var argo = new ArgoCdService(mock(RestClient.class), EnvironmentsTest.liveProps(), clusters);
        Map<String, Object> spec = (Map<String, Object>) argo.appSpec(sandbox, "dev", clusters.clusterFor("dev"), null).get("spec");
        assertEquals("apps-sandbox", spec.get("project"));
        assertEquals("dev-sandbox", J.str(spec, "destination", "namespace"));
        Map<String, Object> other = (Map<String, Object>) argo.appSpec(shared, "dev", clusters.clusterFor("dev"), null).get("spec");
        assertEquals("apps", other.get("project"));
        assertEquals("dev", J.str(other, "destination", "namespace"));
    }

    @Test
    void theTenantValueIsReadFromTheValuesFile() {
        assertEquals("sandbox", TenantNamespaces.tenantOf("image:\n  tag: x\n# Tenant\ntenant: sandbox\n"));
        assertEquals("sarvaikam", TenantNamespaces.tenantOf("tenant: \"sarvaikam\"  # comment\n"));
        assertNull(TenantNamespaces.tenantOf("  tenant: nested\n"));
        assertNull(TenantNamespaces.tenantOf("image: {}\n"));
        assertNull(TenantNamespaces.tenantOf(null));
    }

    // ------------------------------------------------------------------ plan / apply

    record H(TenantNamespaces svc, ProjectRepo projects, ArgoCdService argo, ClusterService cluster,
             AttachedServiceRepo services, DomainRepo domains, GitOpsService gitops) {}

    H harness(String dedicated, Project... members) {
        ProjectRepo projects = mock(ProjectRepo.class);
        ArgoCdService argo = mock(ArgoCdService.class);
        ClusterService cluster = mock(ClusterService.class);
        AttachedServiceRepo services = mock(AttachedServiceRepo.class);
        DomainRepo domains = mock(DomainRepo.class);
        GitOpsService gitops = mock(GitOpsService.class);
        when(projects.findAll()).thenReturn(List.of(members));
        for (Project p : members) {
            when(projects.findById(p.id)).thenReturn(Optional.of(p));
            when(projects.findByName(p.name)).thenReturn(Optional.of(p));
            when(argo.getApp(p.name + "-dev", false)).thenReturn(Map.of("spec", Map.of("destination", Map.of("namespace", "dev"))));
            when(argo.getApp(p.name + "-staging", false)).thenReturn(null);   // not deployed there
            when(argo.getApp(p.name + "-prod", false)).thenReturn(null);
        }
        when(argo.getProject("apps-sandbox")).thenReturn(Map.of("metadata", Map.of("name", "apps-sandbox")));
        Tenancy tenancy = new Tenancy(dedicated);
        var svc = new TenantNamespaces(projects, gitops, argo, cluster, envs, services, domains, tenancy, mock(AuditService.class));
        return new H(svc, projects, argo, cluster, services, domains, gitops);
    }

    @Test
    void thePlanListsMovesAndApplyCreatesNamespacesAndMovesApps() {
        Project app = project(1, "sample-app", "sandbox");
        H h = harness("sandbox", app, project(2, "blog", "sarvaikam"));
        var plan = h.svc().plan("sandbox");
        assertEquals(List.of(), plan.blockers());
        assertEquals(List.of("dev-sandbox", "staging-sandbox", "prod-sandbox"), plan.namespaces());
        assertEquals(1, plan.moves().size());
        assertEquals(new TenantNamespaces.Move("sample-app", "dev", "dev", "dev-sandbox", "apps-sandbox"), plan.moves().get(0));

        when(h.argo().upsertApp(app, "dev", true, false)).thenReturn(ArgoCdService.Outcome.UPDATED);
        var out = h.svc().apply("sandbox", "admin");
        verify(h.cluster()).ensureTenantNamespace("dev", "sandbox");
        verify(h.cluster()).ensureTenantNamespace("prod", "sandbox");
        assertEquals(Map.of("sample-app/dev", "moved to dev-sandbox (UPDATED)"), out.get("results"));
    }

    @Test
    void servicesSharedHostsMissingProjectsAndConfigurationBlockTheMove() {
        Project app = project(1, "sample-app", "sandbox");
        Project blog = project(2, "blog", "sarvaikam");
        H h = harness("", app, blog);
        AttachedService pg = new AttachedService();
        pg.connectorId = "postgres"; pg.env = "dev";
        when(h.services().findByProjectIdOrderByConnectorIdAscEnvAsc(1L)).thenReturn(List.of(pg));
        Domain mine = new Domain(); mine.projectId = 1L; mine.host = "shared.example.com"; mine.env = "dev";
        Domain theirs = new Domain(); theirs.projectId = 2L; theirs.host = "shared.example.com"; theirs.env = "dev";
        when(h.domains().findByProjectIdOrderByHostAscPathAsc(1L)).thenReturn(List.of(mine));
        when(h.domains().findByHostOrderByIdAsc("shared.example.com")).thenReturn(List.of(mine, theirs));
        when(h.argo().getProject("apps-sandbox")).thenReturn(null);

        var blockers = h.svc().plan("sandbox").blockers();
        assertEquals(4, blockers.size(), blockers.toString());
        assertTrue(blockers.get(0).contains("not in app.tenancy.dedicated"));
        assertTrue(blockers.get(1).contains("apps-sandbox is missing"));
        assertTrue(blockers.get(2).contains("attached service postgres (dev)"));
        assertTrue(blockers.get(3).contains("shared.example.com is shared by sample-app and blog"));
        assertThrows(IllegalStateException.class, () -> h.svc().apply("sandbox", "admin"));
        verifyNoInteractions(h.cluster());
        verify(h.argo(), never()).upsertApp(any(), anyString(), anyBoolean(), anyBoolean());
    }

    @Test
    void syncMirrorsTheGitOpsTenant() {
        Project app = project(1, "sample-app", null);
        Project gone = project(2, "blog", "old");
        H h = harness("", app, gone);
        when(h.gitops().readRaw(app, "dev")).thenReturn(new GitOpsService.RawValues("p", "tenant: sandbox\n", "s"));
        when(h.gitops().readRaw(gone, "dev")).thenReturn(new GitOpsService.RawValues("p", "image: {}\n", "s"));
        assertEquals(List.of("sample-app", "blog"), h.svc().sync());
        assertEquals("sandbox", app.tenant);
        assertNull(gone.tenant);
        assertEquals(List.of(), h.svc().sync(), "nothing changes on the second pass");
    }
}
