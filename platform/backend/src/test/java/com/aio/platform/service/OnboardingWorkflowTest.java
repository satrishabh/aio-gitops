package com.aio.platform.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.aio.platform.config.AppProperties;
import com.aio.platform.domain.CiRun;
import com.aio.platform.domain.Operation;
import com.aio.platform.domain.OperationStep;
import com.aio.platform.domain.Project;
import com.aio.platform.repo.CiRunRepo;
import com.aio.platform.repo.OperationRepo;
import com.aio.platform.repo.OperationStepRepo;
import com.aio.platform.repo.ProjectRepo;
import java.time.Duration;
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

/** The real workflow over H2; Kubernetes, GitHub, Argo CD and Tekton are mocks. Each call is its own transaction. */
@DataJpaTest(showSql = false, properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "logging.level.org.hibernate.SQL=OFF", "spring.datasource.url=jdbc:h2:mem:onboarding;MODE=PostgreSQL;NON_KEYWORDS=TRIGGER,POSITION,VALUE"})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OnboardingWorkflowTest {
    private static final List<String> ENVS = List.of("dev", "staging", "prod");

    @Autowired OperationRepo operations;
    @Autowired OperationStepRepo steps;
    @Autowired ProjectRepo projects;
    @Autowired CiRunRepo runs;
    @Autowired PlatformTransactionManager txManager;

    ClusterService cluster;
    GitOpsService gitops;
    ArgoCdService argo;
    GitHubClient github;
    RunService runService;
    AuditService audit;
    AppProperties props;
    OnboardingWorkflow workflow;

    @BeforeEach
    void setUp() {
        steps.deleteAll();
        operations.deleteAll();
        runs.deleteAll();
        projects.deleteAll();
        cluster = mock(ClusterService.class);
        gitops = mock(GitOpsService.class);
        argo = mock(ArgoCdService.class);
        github = mock(GitHubClient.class);
        runService = mock(RunService.class);
        audit = mock(AuditService.class);
        props = mock(AppProperties.class);
        when(props.publicUrl()).thenReturn("https://aio.example.com/");
        EnvironmentRegistry environments = mock(EnvironmentRegistry.class);
        when(environments.names()).thenReturn(ENVS);
        // a real run row, as RunService saves it before submitting to Tekton
        when(runService.trigger(any(), isNull(), anyString(), anyString(), eq(true))).thenAnswer(i -> saveRun(i.getArgument(0), i.getArgument(2)));
        workflow = new OnboardingWorkflow(operations, steps, projects, runs, cluster, gitops, argo, github, runService,
                audit, props, environments, new TransactionTemplate(txManager), new ObjectMapper());
    }

    @Test
    void onboardingRunsEveryStepOnceAndStartsTheInitialBuild() throws Exception {
        when(github.createWebhook(anyString(), anyString(), anyString(), anyString())).thenReturn(4242L);
        var r = workflow.run(workflow.begin(project("shop"), "alice", "INITIAL", true));

        assertThat(r.onboarding()).containsEntry("status", Operation.SUCCEEDED);
        assertThat(r.run()).isNotNull();
        assertThat(r.project().webhookId).isEqualTo(4242L);
        assertThat(stepStatuses(r.project())).containsExactly("DONE", "DONE", "DONE", "DONE", "DONE");
        verify(cluster, times(3)).ensureEnvironment(any(), anyString());
        verify(gitops).initProject(any());
        verify(argo, times(3)).upsertApp(any(), anyString());
        verify(github).createWebhook(eq("acme"), eq("shop"), eq("https://aio.example.com/api/webhooks/github/" + r.project().id), anyString());
        verify(runService, times(1)).trigger(any(), isNull(), eq("INITIAL"), eq("alice"), eq(true));
    }

    @Test
    void aFailedStepIsRetriedLaterFromWhereItStopped() {
        when(argo.upsertApp(any(), eq("staging"))).thenThrow(new IllegalStateException("Argo CD is asleep"))
                .thenReturn(ArgoCdService.Outcome.CREATED);
        var r = workflow.run(workflow.begin(project("shop"), "alice", "INITIAL", false));

        assertThat(r.onboarding()).containsEntry("status", Operation.RETRY_SCHEDULED);
        assertThat((String) r.onboarding().get("lastError")).startsWith("ARGO_APPS: IllegalStateException: Argo CD is asleep");
        assertThat(r.run()).isNull();
        assertThat(stepStatuses(r.project())).containsExactly("DONE", "DONE", "FAILED", "PENDING", "PENDING");
        verify(audit).record(eq("alice"), eq("project.onboarding.retry"), eq("shop"), anyString());
        verifyNoInteractions(runService);

        makeDue(r.project());
        workflow.resumeDue();

        Operation op = onboardingOf(r.project());
        assertThat(op.status).isEqualTo(Operation.SUCCEEDED);
        assertThat(op.attempts).isEqualTo(2);
        assertThat(stepStatuses(r.project())).containsExactly("DONE", "DONE", "DONE", "SKIPPED", "DONE");
        // settled steps are not repeated on resume
        verify(cluster, times(3)).ensureEnvironment(any(), anyString());
        verify(gitops, times(1)).initProject(any());
        verify(runService, times(1)).trigger(any(), isNull(), eq("INITIAL"), eq("alice"), eq(true));
        verify(audit).record(eq("alice"), eq("project.onboarding.done"), eq("shop"), eq("after 2 attempts"));
    }

    @Test
    void aLostRunSubmissionResponseNeverStartsASecondInitialBuild() {
        // RunService saved the run, then the response was lost
        when(runService.trigger(any(), isNull(), anyString(), anyString(), eq(true)))
                .thenAnswer(i -> { saveRun(i.getArgument(0), i.getArgument(2)); throw new IllegalStateException("connection reset"); });
        var r = workflow.run(workflow.begin(project("shop"), "alice", "TEMPLATE", false));
        assertThat(r.onboarding()).containsEntry("status", Operation.RETRY_SCHEDULED);

        makeDue(r.project());
        workflow.resumeDue();

        assertThat(onboardingOf(r.project()).status).isEqualTo(Operation.SUCCEEDED);
        assertThat(stepStatuses(r.project()).get(4)).isEqualTo(OperationStep.SKIPPED);
        verify(runService, times(1)).trigger(any(), any(), anyString(), anyString(), anyBoolean());
        assertThat(runs.count()).isEqualTo(1);
    }

    @Test
    void aRefusedWebhookIsAWarningAndDoesNotBlockOnboarding() throws Exception {
        when(github.createWebhook(anyString(), anyString(), anyString(), anyString())).thenThrow(new IllegalStateException("no admin:repo_hook"));
        var r = workflow.run(workflow.begin(project("shop"), "alice", "INITIAL", true));

        assertThat(r.onboarding()).containsEntry("status", Operation.SUCCEEDED);
        assertThat(stepStatuses(r.project()).get(3)).isEqualTo(OperationStep.WARNING);
        assertThat(r.run()).isNotNull();
        verify(audit).record("alice", "project.webhook.failed", "shop", "no admin:repo_hook");
    }

    @Test
    void afterTheLastAutomaticAttemptTheOwnerCanRetry() {
        workflow.maxAttempts = 2;
        doThrow(new IllegalStateException("GitHub is down")).when(gitops).initProject(any());
        var r = workflow.run(workflow.begin(project("shop"), "alice", "INITIAL", false));
        makeDue(r.project());
        workflow.resumeDue();

        Operation stuck = onboardingOf(r.project());
        assertThat(stuck.status).isEqualTo(Operation.MANUAL_INTERVENTION);
        assertThat(stuck.nextAttemptAt).isNull();
        verify(audit).record(eq("alice"), eq("project.onboarding.stuck"), eq("shop"), contains("GitHub is down"));
        workflow.resumeDue(); // a stuck operation is not picked up automatically
        verify(gitops, times(2)).initProject(any());

        doNothing().when(gitops).initProject(any());
        Map<String, Object> after = workflow.retryNow(r.project().id, "alice");
        assertThat(after).containsEntry("status", Operation.SUCCEEDED).containsEntry("attempts", 1);
        verify(audit).record("alice", "project.onboarding.retry-now", "shop", "attempt 1");
        assertThatThrownBy(() -> workflow.retryNow(r.project().id, "alice")).hasMessageContaining("already finished");
    }

    @Test
    void anAttemptAbandonedByAStoppedPodIsResumedAfterItsLease() {
        Operation op = workflow.begin(project("shop"), "alice", "INITIAL", false); // the pod stopped right here
        workflow.resumeDue();
        verifyNoInteractions(cluster); // the lease still holds

        op = operations.findById(op.id).orElseThrow();
        op.leaseUntil = Instant.now().minusSeconds(1);
        operations.saveAndFlush(op);
        workflow.resumeDue();

        Operation done = operations.findById(op.id).orElseThrow();
        assertThat(done.status).isEqualTo(Operation.SUCCEEDED);
        assertThat(done.attempts).isEqualTo(2);
    }

    @Test
    void onlyOneClaimWinsForTheSameVersion() {
        Operation op = workflow.begin(project("shop"), "alice", "INITIAL", false);
        op = operations.findById(op.id).orElseThrow();
        op.leaseUntil = Instant.now().minusSeconds(1);
        op = operations.saveAndFlush(op);
        Instant now = Instant.now();
        assertThat(operations.claim(op.id, op.version, now, now.plusSeconds(300))).isEqualTo(1);
        assertThat(operations.claim(op.id, op.version, now, now.plusSeconds(300))).isZero();
    }

    @Test
    void retryNowRefusesWhileAnAttemptHoldsTheLease() {
        Operation op = workflow.begin(project("shop"), "alice", "INITIAL", false);
        assertThatThrownBy(() -> workflow.retryNow(op.projectId, "alice")).hasMessageContaining("running right now");
    }

    @Test
    void onlyLegalTransitionsAreAllowed() {
        Operation op = new Operation();
        op.moveTo(Operation.RETRY_SCHEDULED);
        op.moveTo(Operation.RUNNING);
        op.moveTo(Operation.SUCCEEDED);
        assertThat(op.finishedAt).isNotNull();
        assertThatThrownBy(() -> op.moveTo(Operation.RUNNING)).isInstanceOf(IllegalStateException.class);
        assertThat(Operation.canMove(Operation.MANUAL_INTERVENTION, Operation.RETRY_SCHEDULED)).isTrue();
        assertThat(Operation.canMove(Operation.RETRY_SCHEDULED, Operation.SUCCEEDED)).isFalse();
    }

    @Test
    void backoffDoublesUpToTheCap() {
        assertThat(List.of(1, 2, 3, 4, 7, 8, 30).stream().map(workflow::backoff).toList()).containsExactly(
                Duration.ofSeconds(30), Duration.ofMinutes(1), Duration.ofMinutes(2), Duration.ofMinutes(4),
                Duration.ofMinutes(32), Duration.ofHours(1), Duration.ofHours(1));
    }

    @Test
    void errorsAreShortAndCarryNoResponseBody() {
        var e = org.springframework.web.client.HttpClientErrorException.create(org.springframework.http.HttpStatus.FORBIDDEN,
                "Forbidden", null, "{\"message\":\"token ghp_secret is not allowed\"}".getBytes(), null);
        assertThat(OnboardingWorkflow.describe(e)).isEqualTo("HTTP 403 Forbidden").doesNotContain("ghp_");
        assertThat(OnboardingWorkflow.describe(new IllegalStateException("line one\nline two"))).isEqualTo("IllegalStateException: line one");
    }

    // ------------------------------------------------------------------ helpers

    @Test
    void aPermanentProviderAnswerStopsWithoutRetrying() {
        doThrow(org.springframework.web.client.HttpClientErrorException.create(org.springframework.http.HttpStatus.NOT_FOUND,
                "Not Found", org.springframework.http.HttpHeaders.EMPTY, new byte[0], java.nio.charset.StandardCharsets.UTF_8))
                .when(gitops).initProject(any());
        var r = workflow.run(workflow.begin(project("shop"), "alice", "INITIAL", false));
        assertThat(r.onboarding()).containsEntry("status", Operation.MANUAL_INTERVENTION);
        assertThat((String) r.onboarding().get("lastError"))
                .isEqualTo("GITOPS_VALUES: HTTP 404 Not Found (not retried: retrying cannot fix this)");
        verify(audit).record(eq("alice"), eq("project.onboarding.stuck"), eq("shop"), anyString());
    }

    @Test
    void aResumedOnboardingStopsWhenTheOwnerMayNoLongerAct() {
        when(argo.upsertApp(any(), eq("dev"))).thenThrow(new IllegalStateException("Argo CD is asleep"));
        var r = workflow.run(workflow.begin(project("shop"), "alice", "INITIAL", false));
        workflow.entitlements = mock(com.aio.platform.security.Entitlements.class);
        when(workflow.entitlements.refusal("issuer|alice")).thenReturn("alice is suspended");
        makeDue(r.project());
        workflow.resumeDue();

        Operation op = onboardingOf(r.project());
        assertThat(op.status).isEqualTo(Operation.MANUAL_INTERVENTION);
        assertThat(op.lastError).isEqualTo("stopped: alice is suspended");
        verify(argo, times(1)).upsertApp(any(), eq("dev")); // the refused attempt did not run any step
        verify(audit).record(eq("alice"), eq("project.onboarding.refused"), eq("shop"), eq("alice is suspended"));
    }

    @Test
    void unfinishedListsOnlySetupsThatHaveNotSucceeded() {
        workflow.run(workflow.begin(project("done"), "alice", "INITIAL", false));
        when(argo.upsertApp(any(), eq("dev"))).thenThrow(new IllegalStateException("Argo CD is asleep"));
        var stuck = workflow.run(workflow.begin(project("stuck"), "bob", "INITIAL", false));

        List<Map<String, Object>> rows = workflow.unfinished();
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0))
                .containsEntry("projectId", stuck.project().id)
                .containsEntry("project", "stuck")
                .containsEntry("startedBy", "bob")
                .containsEntry("status", Operation.RETRY_SCHEDULED);
        assertThat((List<?>) rows.get(0).get("steps")).hasSize(5);
    }

    private Project project(String name) {
        Project p = new Project();
        p.name = name;
        p.repoOwner = "acme";
        p.repoName = name;
        p.repoUrl = "https://github.com/acme/" + name + ".git";
        p.defaultBranch = "main";
        p.webhookSecret = "s3cret";
        p.ownerSubject = "issuer|alice";
        return p;
    }

    private CiRun saveRun(Project p, String trigger) {
        CiRun run = new CiRun();
        run.projectId = p.id;
        run.trigger = trigger;
        run.triggeredBy = "alice";
        return runs.save(run);
    }

    private Operation onboardingOf(Project p) {
        return operations.findFirstByProjectIdAndTypeOrderByIdDesc(p.id, OnboardingWorkflow.TYPE).orElseThrow();
    }

    private List<String> stepStatuses(Project p) {
        return steps.findByOperationIdOrderByPositionAsc(onboardingOf(p).id).stream().map(s -> s.status).toList();
    }

    private void makeDue(Project p) {
        Operation op = onboardingOf(p);
        op.nextAttemptAt = Instant.now().minusSeconds(1);
        operations.saveAndFlush(op);
    }
}
