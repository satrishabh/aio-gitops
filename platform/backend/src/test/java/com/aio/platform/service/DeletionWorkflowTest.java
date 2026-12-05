package com.aio.platform.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.aio.platform.config.AppProperties;
import com.aio.platform.domain.Domain;
import com.aio.platform.domain.Operation;
import com.aio.platform.domain.Project;
import com.aio.platform.repo.OperationRepo;
import com.aio.platform.repo.OperationStepRepo;
import com.aio.platform.repo.ProjectRepo;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/** The real workflow over H2; Argo CD, Kubernetes, GitHub and the registry are mocks. Each call is its own transaction. */
@DataJpaTest(showSql = false, properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "logging.level.org.hibernate.SQL=OFF", "spring.datasource.url=jdbc:h2:mem:deletion;MODE=PostgreSQL;NON_KEYWORDS=TRIGGER,POSITION,VALUE"})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DeletionWorkflowTest {
    @Autowired OperationRepo operations;
    @Autowired OperationStepRepo steps;
    @Autowired ProjectRepo projects;
    @Autowired PlatformTransactionManager txManager;

    ArgoCdService argo;
    ClusterService cluster;
    GitOpsService gitops;
    GitHubClient github;
    RegistryConnections registry;
    DomainService domains;
    AuditService audit;
    ProjectServicesService services;
    DeletionWorkflow workflow;

    @BeforeEach
    void setUp() {
        steps.deleteAll();
        operations.deleteAll();
        projects.deleteAll();
        argo = mock(ArgoCdService.class);
        cluster = mock(ClusterService.class);
        gitops = mock(GitOpsService.class);
        github = mock(GitHubClient.class);
        registry = mock(RegistryConnections.class);
        domains = mock(DomainService.class);
        audit = mock(AuditService.class);
        services = mock(ProjectServicesService.class);
        EnvironmentRegistry environments = mock(EnvironmentRegistry.class);
        when(environments.names()).thenReturn(List.of("dev", "staging", "prod"));
        Domain d = new Domain();
        d.host = "shop.example.com";
        when(domains.list(any())).thenReturn(List.of(d, d));
        when(services.secretCopies(any())).thenReturn(List.of(new ProjectServicesService.SecretCopy("dev", "postgres", "shop-postgres")));
        when(services.deleteSecretCopy(any(), any())).thenReturn(true);
        workflow = new DeletionWorkflow(operations, steps, projects, argo, cluster, gitops, github, registry, domains,
                audit, environments, new TransactionTemplate(txManager), new ObjectMapper());
        workflow.projectServices = services;
    }

    @Test
    void aCleanDeletionRemovesEverythingOnce() {
        Project p = project("shop");
        var r = workflow.run(workflow.begin(p, "alice"));

        assertThat(r.warnings()).isEmpty();
        assertThat(r.cleanup()).containsEntry("status", Operation.SUCCEEDED).containsEntry("project", "shop");
        assertThat(projects.findById(p.id)).isEmpty();
        verify(argo).deleteApp("shop-dev");
        verify(argo).deleteApp("shop-staging");
        verify(argo).deleteApp("shop-prod");
        verify(github).deleteWebhook("acme", "shop", 77L);
        verify(gitops).deleteProjectFiles(argThat(g -> "shop".equals(g.name)));
        verify(registry).deleteProject(argThat(g -> p.id.equals(g.id)));
        verify(services).deleteSecretCopy(argThat(g -> "shop".equals(g.name)), eq(new ProjectServicesService.SecretCopy("dev", "postgres", "shop-postgres")));
        verify(domains, times(1)).syncHost("shop.example.com", "project shop deleted"); // hosts are de-duplicated
        assertThat(workflow.pending("shop")).isFalse();
    }

    @Test
    void anUnreachableSystemIsRetriedFromTheTombstoneAndTheNameStaysReserved() {
        doThrow(new IllegalStateException("Argo CD is asleep")).doNothing().when(argo).deleteApp(anyString());
        Project p = project("shop");
        var r = workflow.run(workflow.begin(p, "alice"));

        // the project leaves the portal at once, as before
        assertThat(projects.findById(p.id)).isEmpty();
        assertThat(r.cleanup()).containsEntry("status", Operation.RETRY_SCHEDULED);
        assertThat(r.warnings()).singleElement().asString().contains("ARGO_APPS").contains("retried automatically");
        assertThat(statuses(r)).containsExactly("FAILED", "DONE", "DONE", "DONE", "DONE", "DONE", "DONE", "DONE");
        assertThat(workflow.pending("shop")).isTrue();

        makeDue("shop");
        workflow.resumeDue();

        Operation op = tombstone("shop");
        assertThat(op.status).isEqualTo(Operation.SUCCEEDED);
        assertThat(op.attempts).isEqualTo(2);
        assertThat(workflow.pending("shop")).isFalse();
        // only the failed step ran again; settled ones were not repeated
        verify(gitops, times(1)).deleteProjectFiles(any());
        verify(github, times(1)).deleteWebhook(anyString(), anyString(), anyLong());
        verify(audit).record("alice", "project.delete.cleanup-done", "shop", "after 2 attempts");
    }

    @Test
    void theSnapshotStillKnowsTheServiceSecretsAfterTheRowsAreGone() {
        when(services.deleteSecretCopy(any(), any())).thenThrow(new IllegalStateException("cluster unreachable")).thenReturn(true);
        Project p = project("shop");
        workflow.run(workflow.begin(p, "alice"));
        reset(services);
        when(services.deleteSecretCopy(any(), any())).thenReturn(true);

        makeDue("shop");
        workflow.resumeDue();

        assertThat(tombstone("shop").status).isEqualTo(Operation.SUCCEEDED);
        verify(services, never()).secretCopies(any()); // read once, before the delete; the retry used the snapshot
        verify(services).deleteSecretCopy(argThat(g -> p.id.equals(g.id)), eq(new ProjectServicesService.SecretCopy("dev", "postgres", "shop-postgres")));
    }

    @Test
    void aSecretThatIsNotAiosCopyIsAWarningNotARetry() {
        when(services.deleteSecretCopy(any(), any())).thenReturn(false);
        var r = workflow.run(workflow.begin(project("shop"), "alice"));
        assertThat(r.cleanup()).containsEntry("status", Operation.SUCCEEDED);
        assertThat(r.warnings()).containsExactly("Secrets not created by AIO left in place: shop-postgres");
    }

    @Test
    void afterTheLastAttemptAnAdminCanRetry() {
        workflow.maxAttempts = 2;
        doThrow(new IllegalStateException("GitHub is down")).when(gitops).deleteProjectFiles(any());
        workflow.run(workflow.begin(project("shop"), "alice"));
        makeDue("shop");
        workflow.resumeDue();

        Operation stuck = tombstone("shop");
        assertThat(stuck.status).isEqualTo(Operation.MANUAL_INTERVENTION);
        assertThat(workflow.pending("shop")).isTrue(); // still reserved until someone resolves it
        verify(audit).record(eq("alice"), eq("project.delete.cleanup-stuck"), eq("shop"), contains("GitHub is down"));
        assertThat(workflow.list()).first().satisfies(v -> assertThat(v).containsEntry("status", Operation.MANUAL_INTERVENTION));

        doNothing().when(gitops).deleteProjectFiles(any());
        Map<String, Object> after = workflow.retryNow(stuck.id, "admin");
        assertThat(after).containsEntry("status", Operation.SUCCEEDED);
        verify(audit).record("admin", "project.delete.retry-now", "shop", "attempt 1");
        assertThatThrownBy(() -> workflow.retryNow(stuck.id, "admin")).hasMessageContaining("already finished");
    }

    @Test
    void anAttemptAbandonedByAStoppedPodIsResumedAfterItsLease() {
        Project p = project("shop");
        Operation op = workflow.begin(p, "alice"); // the pod stopped before any cleanup
        workflow.resumeDue();
        verifyNoInteractions(argo);
        assertThat(projects.findById(p.id)).isPresent();

        op = operations.findById(op.id).orElseThrow();
        op.leaseUntil = Instant.now().minusSeconds(1);
        operations.saveAndFlush(op);
        workflow.resumeDue();

        assertThat(operations.findById(op.id).orElseThrow().status).isEqualTo(Operation.SUCCEEDED);
        assertThat(projects.findById(p.id)).isEmpty();
    }

    @Test
    void projectServiceRefusesANameWhoseCleanupIsPendingAndDeletionDuringSetup() {
        ProjectRepo repo = mock(ProjectRepo.class);
        when(repo.findByName("shop")).thenReturn(java.util.Optional.empty());
        ProjectService service = new ProjectService(repo, mock(GitHubClient.class), mock(GitOpsService.class), audit,
                mock(AppProperties.class));
        service.deletion = mock(DeletionWorkflow.class);
        service.onboarding = mock(OnboardingWorkflow.class);
        when(service.deletion.pending("shop")).thenReturn(true);

        assertThatThrownBy(() -> service.create(new ProjectService.CreateRequest("https://github.com/acme/shop", null,
                null, null, null, null, false, null, null, null, null, null, null), "bob"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cleanup is still running");

        Project p = new Project();
        p.id = 5L;
        p.name = "shop";
        when(service.onboarding.inProgress(5L)).thenReturn(true);
        assertThatThrownBy(() -> service.delete(p, "bob")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("setup of shop is running");
        verify(service.deletion, never()).begin(any(), anyString());
    }

    // ------------------------------------------------------------------ helpers

    private Project project(String name) {
        Project p = new Project();
        p.name = name;
        p.repoOwner = "acme";
        p.repoName = name;
        p.repoUrl = "https://github.com/acme/" + name + ".git";
        p.defaultBranch = "main";
        p.webhookId = 77L;
        p.ownerSubject = "issuer|alice";
        return projects.save(p);
    }

    private Operation tombstone(String name) {
        return operations.findTop20ByTypeOrderByIdDesc(DeletionWorkflow.TYPE).stream()
                .filter(o -> name.equals(o.resourceName)).findFirst().orElseThrow();
    }

    private List<String> statuses(DeletionWorkflow.Result r) {
        @SuppressWarnings("unchecked") var list = (List<Map<String, Object>>) r.cleanup().get("steps");
        return list.stream().map(m -> (String) m.get("status")).toList();
    }

    private void makeDue(String name) {
        Operation op = tombstone(name);
        op.nextAttemptAt = Instant.now().minusSeconds(1);
        operations.saveAndFlush(op);
    }
}
