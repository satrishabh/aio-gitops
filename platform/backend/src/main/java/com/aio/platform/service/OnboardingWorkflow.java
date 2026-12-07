package com.aio.platform.service;

import com.aio.platform.scheduling.ClusterSingleton;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Project onboarding as a durable, resumable operation (docs/architecture/README.md section 5.1).
 *
 * <p>The project and its {@link Operation} are saved in one transaction before any external call. Each step is
 * idempotent, so a failed or interrupted onboarding is resumed from the first unsettled step:
 * <ol>
 *   <li>{@code ENVIRONMENTS}: namespaces and prerequisites per environment;</li>
 *   <li>{@code GITOPS_VALUES}: {@code apps/<project>/values-<env>.yaml}, created only when missing;</li>
 *   <li>{@code ARGO_APPS}: upsert of the Argo CD application per environment;</li>
 *   <li>{@code WEBHOOK}: optional; a refusal is a WARNING and does not block onboarding (as before);</li>
 *   <li>{@code INITIAL_RUN}: skipped when the project already has its initial run, so a lost response never
 *       starts a second build. A failed build is a run outcome, not an onboarding failure.</li>
 * </ol>
 * The first attempt runs in the creating request. A failed step schedules a retry with backoff; the worker resumes
 * due operations and RUNNING ones whose lease passed (the pod stopped). After {@code max-attempts} the operation
 * waits for an owner ({@code MANUAL_INTERVENTION}). Nothing is compensated: every created resource is reused on
 * resume, and deleting the project removes them as before.
 */
@Service
public class OnboardingWorkflow {
    public static final String TYPE = "PROJECT_ONBOARDING";

    /** Field-injected to keep the constructor stable; null in unit tests that do not care. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.aio.platform.security.Entitlements entitlements;
    private static final Logger log = LoggerFactory.getLogger(OnboardingWorkflow.class);
    private static final List<String> INITIAL_TRIGGERS = List.of("INITIAL", "TEMPLATE");

    public enum Step { ENVIRONMENTS, GITOPS_VALUES, ARGO_APPS, WEBHOOK, INITIAL_RUN }

    private final OperationRepo operations;
    private final OperationStepRepo steps;
    private final ProjectRepo projects;
    private final CiRunRepo runs;
    private final ClusterService cluster;
    private final GitOpsService gitops;
    private final ArgoCdService argo;
    private final GitHubClient github;
    private final RunService runService;
    private final AuditService audit;
    private final AppProperties props;
    private final EnvironmentRegistry environments;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    @Value("${app.runtime.workers-enabled:true}") boolean workersEnabled = true;
    @Value("${app.onboarding.max-attempts:8}") int maxAttempts = 8;
    @Value("${app.onboarding.lease:PT5M}") Duration lease = Duration.ofMinutes(5);
    @Value("${app.onboarding.first-retry:PT30S}") Duration firstRetry = Duration.ofSeconds(30);
    @Value("${app.onboarding.max-retry:PT1H}") Duration maxRetry = Duration.ofHours(1);

    public OnboardingWorkflow(OperationRepo operations, OperationStepRepo steps, ProjectRepo projects, CiRunRepo runs,
                              ClusterService cluster, GitOpsService gitops, ArgoCdService argo, GitHubClient github,
                              RunService runService, AuditService audit, AppProperties props,
                              EnvironmentRegistry environments, TransactionTemplate transactions, ObjectMapper json) {
        this.operations = operations;
        this.steps = steps;
        this.projects = projects;
        this.runs = runs;
        this.cluster = cluster;
        this.gitops = gitops;
        this.argo = argo;
        this.github = github;
        this.runService = runService;
        this.audit = audit;
        this.props = props;
        this.environments = environments;
        this.transactions = transactions;
        this.json = json;
    }

    /** What the creating request gets back: the project, its initial run when started, and the onboarding state. */
    public record Result(Project project, CiRun run, Map<String, Object> onboarding) {}

    /**
     * Saves the new project and its onboarding intent in one transaction, already claimed by the caller for the
     * first attempt. Nothing external has happened yet.
     */
    public Operation begin(Project unsaved, String actor, String trigger, boolean registerWebhook) {
        return transactions.execute(tx -> {
            Project p = projects.save(unsaved);
            Operation op = new Operation();
            op.type = TYPE;
            op.projectId = p.id;
            op.actor = actor;
            op.actorSubject = p.ownerSubject;
            op.params = json.writeValueAsString(Map.of("trigger", trigger, "registerWebhook", registerWebhook));
            op.status = Operation.RUNNING;
            op.attempts = 1;
            op.leaseUntil = Instant.now().plus(lease);
            op = operations.save(op);
            int position = 0;
            for (Step s : Step.values()) {
                OperationStep row = new OperationStep();
                row.operationId = op.id;
                row.stepKey = s.name();
                row.position = position++;
                steps.save(row);
            }
            return op;
        });
    }

    /** Runs the attempt the caller holds (from {@link #begin} or a successful claim). Never throws for a step failure. */
    public Result run(Operation op) {
        Project p = projects.findById(op.projectId).orElse(null);
        if (p == null) {
            log.info("onboarding {}: project {} is gone; nothing to do", op.id, op.projectId);
            return new Result(null, null, null);
        }
        Map<String, Object> params = params(op);
        String trigger = String.valueOf(params.getOrDefault("trigger", "INITIAL"));
        boolean registerWebhook = Boolean.TRUE.equals(params.get("registerWebhook"));
        CiRun run = null;
        for (OperationStep row : steps.findByOperationIdOrderByPositionAsc(op.id)) {
            Step step = Step.valueOf(row.stepKey);
            if (row.settled()) {
                if (step == Step.INITIAL_RUN) run = initialRun(p.id).orElse(null);
                continue;
            }
            row.attempts++;
            try {
                switch (step) {
                    case ENVIRONMENTS -> {
                        for (String env : environments.names()) cluster.ensureEnvironment(p, env);
                        settle(row, OperationStep.DONE, null);
                    }
                    case GITOPS_VALUES -> {
                        gitops.initProject(p);
                        settle(row, OperationStep.DONE, null);
                    }
                    case ARGO_APPS -> {
                        for (String env : environments.names()) argo.upsertApp(p, env);
                        settle(row, OperationStep.DONE, null);
                    }
                    case WEBHOOK -> p = webhook(row, p, op.actor, registerWebhook);
                    case INITIAL_RUN -> {
                        Optional<CiRun> existing = initialRun(p.id);
                        Project current = p;
                        run = existing.orElseGet(() -> runService.trigger(current, null, trigger, op.actor, true));
                        settle(row, existing.isPresent() ? OperationStep.SKIPPED : OperationStep.DONE,
                                run == null ? null : "run #" + run.id + (existing.isPresent() ? " already started" : ""));
                    }
                }
            } catch (Exception e) {
                boolean permanent = OperationSupport.permanent(e);
                String error = step + ": " + describe(e) + (permanent ? " (not retried: retrying cannot fix this)" : "");
                settle(row, OperationStep.FAILED, describe(e));
                return new Result(p, run, view(retryLater(op, error, permanent)));
            }
        }
        Operation done = operations.findById(op.id).orElse(op);
        done.moveTo(Operation.SUCCEEDED);
        done.lastError = null;
        done = operations.save(done);
        if (done.attempts > 1) audit.record(done.actor, "project.onboarding.done", p.name, "after " + done.attempts + " attempts");
        return new Result(p, run, view(done));
    }

    private Project webhook(OperationStep row, Project p, String actor, boolean requested) {
        if (!requested || props.publicUrl() == null || props.publicUrl().isBlank()) {
            settle(row, OperationStep.SKIPPED, requested ? "no public URL configured" : "not requested");
            return p;
        }
        if (p.webhookId != null) {
            settle(row, OperationStep.DONE, "webhook " + p.webhookId);
            return p;
        }
        try {
            p.webhookId = github.createWebhook(p.repoOwner, p.repoName,
                    props.publicUrl().replaceAll("/$", "") + "/api/webhooks/github/" + p.id, p.webhookSecret);
            p = projects.save(p);
            settle(row, OperationStep.DONE, "webhook " + p.webhookId);
        } catch (Exception e) {
            // Not retried, as before: the project works without it (manual and polled runs); the owner can add it later
            log.warn("webhook registration failed for {}: {}", p.name, e.getMessage());
            audit.record(actor, "project.webhook.failed", p.name, e.getMessage());
            settle(row, OperationStep.WARNING, describe(e));
        }
        return p;
    }

    private Optional<CiRun> initialRun(Long projectId) {
        return runs.findFirstByProjectIdAndTriggerInOrderByIdAsc(projectId, INITIAL_TRIGGERS);
    }

    private void settle(OperationStep row, String status, String detail) {
        row.status = status;
        row.detail = detail == null ? null : truncate(detail, 500);
        row.updatedAt = Instant.now();
        steps.save(row);
    }

    private Operation retryLater(Operation held, String error, boolean permanent) {
        Operation op = operations.findById(held.id).orElse(held);
        op.lastError = truncate(error, 500);
        if (permanent || op.attempts >= maxAttempts) {
            op.moveTo(Operation.MANUAL_INTERVENTION);
            op.nextAttemptAt = null;
            log.warn("onboarding {} of project {} stopped after {} attempts: {}", op.id, op.projectId, op.attempts, error);
            audit.record(op.actor, "project.onboarding.stuck", projectName(op), error);
        } else {
            op.moveTo(Operation.RETRY_SCHEDULED);
            op.nextAttemptAt = Instant.now().plus(backoff(op.attempts));
            log.warn("onboarding {} of project {} attempt {} failed, retrying at {}: {}",
                    op.id, op.projectId, op.attempts, op.nextAttemptAt, error);
            if (op.attempts == 1) audit.record(op.actor, "project.onboarding.retry", projectName(op), error);
        }
        return operations.save(op);
    }

    private void stopRefused(Operation op, String refusal) {
        op.moveTo(Operation.MANUAL_INTERVENTION);
        op.nextAttemptAt = null;
        op.leaseUntil = null;
        op.lastError = truncate("stopped: " + refusal, 500);
        operations.save(op);
        log.warn("onboarding {} of project {} stopped: {}", op.id, op.projectId, refusal);
        audit.record(op.actor, "project.onboarding.refused", projectName(op), refusal);
    }

    /** 30 s, 1 min, 2 min, ... capped at {@code max-retry}. */
    Duration backoff(int attempts) {
        return OperationSupport.backoff(firstRetry, maxRetry, attempts);
    }

    // ------------------------------------------------------------------ worker

    @ClusterSingleton("onboarding-resume")
    @Scheduled(fixedDelayString = "${app.onboarding.poll-ms:30000}", initialDelayString = "${app.onboarding.initial-ms:60000}")
    public void resumeDue() {
        if (!workersEnabled) return;
        Instant now = Instant.now();
        for (Operation due : operations.findDue(TYPE, now, PageRequest.of(0, 10))) {
            if (operations.claim(due.id, due.version, now, now.plus(lease)) != 1) continue; // someone else has it
            Operation claimed = operations.findById(due.id).orElse(null);
            if (claimed == null) continue;
            // nobody is watching a resumed attempt: it must still be something the owner is allowed to do
            String refusal = entitlements == null ? null : entitlements.refusal(claimed.actorSubject);
            if (refusal != null) {
                stopRefused(claimed, refusal);
                continue;
            }
            try {
                run(claimed);
            } catch (RuntimeException e) {
                // e.g. the project was deleted mid-attempt; the lease lets a later pass look again
                log.warn("onboarding {} attempt aborted: {}", due.id, describe(e));
            }
        }
    }

    /**
     * Owner action: try again now. Gives a stopped operation a fresh budget of automatic attempts.
     * Returns the state after this attempt.
     */
    public Map<String, Object> retryNow(Long projectId, String actor) {
        Operation op = operations.findFirstByProjectIdAndTypeOrderByIdDesc(projectId, TYPE)
                .orElseThrow(() -> new IllegalArgumentException("this project has no onboarding to retry"));
        if (Operation.SUCCEEDED.equals(op.status)) throw new IllegalArgumentException("onboarding already finished");
        if (Operation.RUNNING.equals(op.status) && op.leaseUntil != null && op.leaseUntil.isAfter(Instant.now()))
            throw new IllegalStateException("onboarding is running right now");
        Instant now = Instant.now();
        if (Operation.MANUAL_INTERVENTION.equals(op.status)) {
            op.moveTo(Operation.RETRY_SCHEDULED);
            op.attempts = 0;
            op.finishedAt = null;
        }
        // due slightly in the past: the database rounds timestamps to microseconds, so "now" could be stored
        // a fraction later than the instant the claim compares against
        if (Operation.RETRY_SCHEDULED.equals(op.status)) op.nextAttemptAt = now.minusSeconds(1);
        op = operations.saveAndFlush(op);
        audit.record(actor, "project.onboarding.retry-now", projectName(op), "attempt " + (op.attempts + 1));
        Instant claimAt = Instant.now();
        if (operations.claim(op.id, op.version, claimAt, claimAt.plus(lease)) != 1)
            throw new IllegalStateException("onboarding is running right now");
        Result r = run(operations.findById(op.id).orElseThrow());
        return r.onboarding();
    }

    /** True while an onboarding attempt holds its lease: deleting now could race with it recreating resources. */
    public boolean inProgress(Long projectId) {
        return operations.findFirstByProjectIdAndTypeOrderByIdDesc(projectId, TYPE)
                .filter(op -> Operation.RUNNING.equals(op.status) && op.leaseUntil != null && op.leaseUntil.isAfter(Instant.now()))
                .isPresent();
    }

    // ------------------------------------------------------------------ read model

    /** The project's onboarding state for the UI, or null for projects created before onboarding was tracked. */
    public Map<String, Object> view(Long projectId) {
        return operations.findFirstByProjectIdAndTypeOrderByIdDesc(projectId, TYPE).map(this::view).orElse(null);
    }

    /** Admin read model: every onboarding that has not succeeded, newest first, with its project. */
    public List<Map<String, Object>> unfinished() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Operation op : operations.findByTypeAndStatusNotOrderByIdDesc(TYPE, Operation.SUCCEEDED)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", op.id);
            row.put("projectId", op.projectId);
            row.put("project", projectName(op));
            row.put("startedBy", op.actor);
            row.put("createdAt", op.createdAt);
            row.putAll(view(op));
            out.add(row);
        }
        return out;
    }

    Map<String, Object> view(Operation op) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", op.status);
        out.put("attempts", op.attempts);
        out.put("maxAttempts", maxAttempts);
        out.put("lastError", op.lastError);
        out.put("nextAttemptAt", op.nextAttemptAt);
        out.put("updatedAt", op.updatedAt);
        List<Map<String, Object>> list = new ArrayList<>();
        for (OperationStep s : steps.findByOperationIdOrderByPositionAsc(op.id)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("step", s.stepKey);
            row.put("status", s.status);
            row.put("attempts", s.attempts);
            row.put("detail", s.detail);
            list.add(row);
        }
        out.put("steps", list);
        return out;
    }

    // ------------------------------------------------------------------ helpers

    @SuppressWarnings("unchecked")
    private Map<String, Object> params(Operation op) {
        if (op.params == null || op.params.isBlank()) return Map.of();
        return json.readValue(op.params, Map.class);
    }

    private String projectName(Operation op) {
        return projects.findById(op.projectId).map(p -> p.name).orElse("project " + op.projectId);
    }

    static String describe(Exception e) {
        return OperationSupport.describe(e);
    }

    private static String truncate(String s, int max) {
        return OperationSupport.truncate(s, max);
    }
}
