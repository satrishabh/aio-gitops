package com.aio.platform.service;

import com.aio.platform.scheduling.ClusterSingleton;
import com.aio.platform.domain.Operation;
import com.aio.platform.domain.OperationStep;
import com.aio.platform.domain.Project;
import com.aio.platform.repo.OperationRepo;
import com.aio.platform.repo.OperationStepRepo;
import com.aio.platform.repo.ProjectRepo;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Project deletion with a tombstone and tracked cleanup (docs/architecture/README.md section 5.2, "Deletion").
 *
 * <p>Before anything is removed, a {@code PROJECT_DELETION} {@link Operation} is saved with a snapshot of what cleanup
 * needs (id, name, repository, webhook id, copied service Secrets, domain hosts). Its {@code projectId} is null, so the
 * cascade from {@code projects} does not remove it: it is the tombstone, found by {@code resourceName}. Steps:
 * <ol>
 *   <li>{@code ARGO_APPS}, {@code LEGACY_NAMESPACES}, {@code GITOPS_FILES}, {@code WEBHOOK}, {@code REGISTRY_SECRETS},
 *       {@code SERVICE_SECRETS}: external cleanup, each idempotent (already gone counts as done);</li>
 *   <li>{@code DB_RECORD}: the project row (runs, deployments, domains, ... cascade);</li>
 *   <li>{@code ROUTES}: re-render shared hosts now that the project is gone (needs {@code DB_RECORD}).</li>
 * </ol>
 * As before, one failing step does not stop the others and the row is removed even when external cleanup failed, so
 * the project leaves the portal at once. What changed: failed steps are retried from the snapshot with backoff
 * instead of being reported once and forgotten. After {@code max-attempts} the tombstone waits for an admin
 * ({@code MANUAL_INTERVENTION}). While a tombstone is unfinished its name cannot be reused, because the pending cleanup
 * would delete the new project's apps and files. {@link OrphanAppSweeper} stays as the backstop for deletions made
 * before this existed. Nothing is compensated: a deleted project is not restored.
 */
@Service
public class DeletionWorkflow {
    public static final String TYPE = "PROJECT_DELETION";
    private static final Logger log = LoggerFactory.getLogger(DeletionWorkflow.class);

    public enum Step { ARGO_APPS, LEGACY_NAMESPACES, GITOPS_FILES, WEBHOOK, REGISTRY_SECRETS, SERVICE_SECRETS, DB_RECORD, ROUTES }

    /** What cleanup needs once the project row and its child rows are gone. No secrets. */
    public record Snapshot(Long id, String name, String repoOwner, String repoName, Long webhookId,
                           List<ProjectServicesService.SecretCopy> serviceCopies, List<String> hosts, String tenant) {
        Project toProject() {
            Project p = new Project();
            p.id = id;
            p.name = name;
            p.repoOwner = repoOwner;
            p.repoName = repoName;
            p.webhookId = webhookId;
            p.tenant = tenant;   // places the cleanup in a dedicated tenant's namespaces; null in older snapshots
            return p;
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    WorkloadPullSecrets pullSecrets;

    private final OperationRepo operations;
    private final OperationStepRepo steps;
    private final ProjectRepo projects;
    private final ArgoCdService argo;
    private final ClusterService cluster;
    private final GitOpsService gitops;
    private final GitHubClient github;
    private final RegistryConnections registryConnections;
    private final DomainService domains;
    private final AuditService audit;
    private final EnvironmentRegistry environments;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    /** Project -> Services; absent where that feature is not wired (some tests). */
    @Autowired(required = false) ProjectServicesService projectServices;

    @Value("${app.runtime.workers-enabled:true}") boolean workersEnabled = true;
    @Value("${app.deletion.max-attempts:8}") int maxAttempts = 8;
    @Value("${app.deletion.lease:PT5M}") Duration lease = Duration.ofMinutes(5);
    @Value("${app.deletion.first-retry:PT1M}") Duration firstRetry = Duration.ofMinutes(1);
    @Value("${app.deletion.max-retry:PT1H}") Duration maxRetry = Duration.ofHours(1);

    public DeletionWorkflow(OperationRepo operations, OperationStepRepo steps, ProjectRepo projects, ArgoCdService argo,
                            ClusterService cluster, GitOpsService gitops, GitHubClient github,
                            RegistryConnections registryConnections, DomainService domains, AuditService audit,
                            EnvironmentRegistry environments, TransactionTemplate transactions, ObjectMapper json) {
        this.operations = operations;
        this.steps = steps;
        this.projects = projects;
        this.argo = argo;
        this.cluster = cluster;
        this.gitops = gitops;
        this.github = github;
        this.registryConnections = registryConnections;
        this.domains = domains;
        this.audit = audit;
        this.environments = environments;
        this.transactions = transactions;
        this.json = json;
    }

    /** True while a deletion of this project name has not finished; the name must not be reused until then. */
    public boolean pending(String projectName) {
        return !operations.findUnfinished(TYPE, projectName).isEmpty();
    }

    /** Records the tombstone with its snapshot, already claimed by the caller for the first attempt. */
    public Operation begin(Project p, String actor) {
        List<ProjectServicesService.SecretCopy> copies = projectServices == null ? List.of() : projectServices.secretCopies(p);
        List<String> hosts = domains.list(p).stream().map(d -> d.host).distinct().toList();
        Snapshot snapshot = new Snapshot(p.id, p.name, p.repoOwner, p.repoName, p.webhookId, copies, hosts, p.tenant);
        return transactions.execute(tx -> {
            Operation op = new Operation();
            op.type = TYPE;
            op.projectId = null; // outlives the project row
            op.resourceName = p.name;
            op.actor = actor;
            op.actorSubject = p.ownerSubject;
            op.params = json.writeValueAsString(snapshot);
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

    /** Outcome of one attempt: problems to show the user, and the tombstone's state. */
    public record Result(List<String> warnings, Map<String, Object> cleanup) {}

    /** Runs the attempt the caller holds. Every unsettled step is tried; failures schedule a retry. Never throws. */
    public Result run(Operation op) {
        Snapshot s = json.readValue(op.params, Snapshot.class);
        Project ghost = s.toProject();
        List<String> warnings = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        boolean recordGone = false;
        boolean allPermanent = true;
        for (OperationStep row : steps.findByOperationIdOrderByPositionAsc(op.id)) {
            Step step = Step.valueOf(row.stepKey);
            if (row.settled()) {
                if (step == Step.DB_RECORD) recordGone = true;
                continue;
            }
            if (step == Step.ROUTES && !recordGone) continue; // re-render only once the project is gone
            row.attempts++;
            try {
                String warning = execute(step, ghost, s);
                if (step == Step.DB_RECORD) recordGone = true;
                settle(row, warning == null ? OperationStep.DONE : OperationStep.WARNING, warning);
                if (warning != null) warnings.add(warning);
            } catch (Exception e) {
                String error = step + ": " + OperationSupport.describe(e);
                settle(row, OperationStep.FAILED, OperationSupport.describe(e));
                failures.add(error);
                allPermanent &= OperationSupport.permanent(e);
            }
        }
        Operation current = operations.findById(op.id).orElse(op);
        if (failures.isEmpty()) {
            current.moveTo(Operation.SUCCEEDED);
            current.lastError = null;
            current = operations.save(current);
            if (current.attempts > 1)
                audit.record(current.actor, "project.delete.cleanup-done", s.name(), "after " + current.attempts + " attempts");
        } else {
            // stop at once only when every failure is one that retrying cannot fix
            current = retryLater(current, s.name(), String.join("; ", failures)
                    + (allPermanent ? " (not retried: retrying cannot fix this)" : ""), allPermanent);
            warnings.addAll(failures.stream().map(f -> f + " (retried automatically)").toList());
        }
        return new Result(warnings, view(current));
    }

    /** Runs one step; returns a warning for a problem that retrying cannot fix, null when done. Throws to retry. */
    private String execute(Step step, Project ghost, Snapshot s) {
        switch (step) {
            case ARGO_APPS -> { for (String env : environments.names()) argo.deleteApp(ArgoCdService.appName(ghost, env)); }
            case LEGACY_NAMESPACES -> { for (String env : environments.names()) cluster.deleteLegacyNamespace(ghost, env); }
            case GITOPS_FILES -> gitops.deleteProjectFiles(ghost);
            case WEBHOOK -> { if (s.webhookId() != null) github.deleteWebhook(s.repoOwner(), s.repoName(), s.webhookId()); }
            case REGISTRY_SECRETS -> {
                registryConnections.deleteProject(ghost);
                if (pullSecrets != null) pullSecrets.deleteProject(ghost, environments.names());
            }
            case SERVICE_SECRETS -> {
                if (projectServices == null || s.serviceCopies() == null) return null;
                List<String> foreign = new ArrayList<>();
                for (var copy : s.serviceCopies())
                    if (!projectServices.deleteSecretCopy(ghost, copy)) foreign.add(copy.secretName());
                if (!foreign.isEmpty()) return "Secrets not created by AIO left in place: " + String.join(", ", foreign);
            }
            case DB_RECORD -> projects.findById(s.id()).ifPresent(projects::delete);
            case ROUTES -> { for (String host : s.hosts()) domains.syncHost(host, "project " + s.name() + " deleted"); }
        }
        return null;
    }

    private void settle(OperationStep row, String status, String detail) {
        row.status = status;
        row.detail = OperationSupport.truncate(detail, 500);
        row.updatedAt = Instant.now();
        steps.save(row);
    }

    private Operation retryLater(Operation op, String name, String error, boolean permanent) {
        op.lastError = OperationSupport.truncate(error, 500);
        if (permanent || op.attempts >= maxAttempts) {
            op.moveTo(Operation.MANUAL_INTERVENTION);
            op.nextAttemptAt = null;
            log.warn("cleanup of deleted project {} stopped after {} attempts: {}", name, op.attempts, error);
            audit.record(op.actor, "project.delete.cleanup-stuck", name, error);
        } else {
            op.moveTo(Operation.RETRY_SCHEDULED);
            op.nextAttemptAt = Instant.now().plus(OperationSupport.backoff(firstRetry, maxRetry, op.attempts));
            log.warn("cleanup of deleted project {} attempt {} incomplete, retrying at {}: {}", name, op.attempts, op.nextAttemptAt, error);
        }
        return operations.save(op);
    }

    // ------------------------------------------------------------------ worker and admin actions

    @ClusterSingleton("deletion-workflow")
    @Scheduled(fixedDelayString = "${app.deletion.poll-ms:60000}", initialDelayString = "${app.deletion.initial-ms:90000}")
    public void resumeDue() {
        if (!workersEnabled) return;
        Instant now = Instant.now();
        for (Operation due : operations.findDue(TYPE, now, PageRequest.of(0, 10))) {
            if (operations.claim(due.id, due.version, now, now.plus(lease)) != 1) continue;
            Operation claimed = operations.findById(due.id).orElse(null);
            if (claimed == null) continue;
            try {
                run(claimed);
            } catch (RuntimeException e) {
                log.warn("cleanup {} attempt aborted: {}", due.id, OperationSupport.describe(e));
            }
        }
    }

    /** Admin action: try a tombstone's cleanup again now, with a fresh budget if it had stopped. */
    public Map<String, Object> retryNow(Long operationId, String actor) {
        Operation op = operations.findById(operationId).filter(o -> TYPE.equals(o.type))
                .orElseThrow(() -> new java.util.NoSuchElementException("no such deletion"));
        if (Operation.SUCCEEDED.equals(op.status)) throw new IllegalArgumentException("cleanup already finished");
        if (Operation.RUNNING.equals(op.status) && op.leaseUntil != null && op.leaseUntil.isAfter(Instant.now()))
            throw new IllegalStateException("cleanup is running right now");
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
        audit.record(actor, "project.delete.retry-now", op.resourceName, "attempt " + (op.attempts + 1));
        Instant claimAt = Instant.now();
        if (operations.claim(op.id, op.version, claimAt, claimAt.plus(lease)) != 1)
            throw new IllegalStateException("cleanup is running right now");
        return run(operations.findById(op.id).orElseThrow()).cleanup();
    }

    /** Unfinished deletions first, then the most recent finished ones. */
    public List<Map<String, Object>> list() {
        Map<Long, Operation> ordered = new LinkedHashMap<>();
        operations.findByTypeAndStatusNotOrderByIdDesc(TYPE, Operation.SUCCEEDED).forEach(o -> ordered.put(o.id, o));
        operations.findTop20ByTypeOrderByIdDesc(TYPE).forEach(o -> ordered.putIfAbsent(o.id, o));
        return ordered.values().stream().map(this::view).toList();
    }

    Map<String, Object> view(Operation op) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", op.id);
        out.put("project", op.resourceName);
        out.put("deletedBy", op.actor);
        out.put("status", op.status);
        out.put("attempts", op.attempts);
        out.put("maxAttempts", maxAttempts);
        out.put("lastError", op.lastError);
        out.put("nextAttemptAt", op.nextAttemptAt);
        out.put("createdAt", op.createdAt);
        out.put("finishedAt", op.finishedAt);
        List<Map<String, Object>> list = new ArrayList<>();
        for (OperationStep st : steps.findByOperationIdOrderByPositionAsc(op.id)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("step", st.stepKey);
            row.put("status", st.status);
            row.put("attempts", st.attempts);
            row.put("detail", st.detail);
            list.add(row);
        }
        out.put("steps", list);
        return out;
    }
}
