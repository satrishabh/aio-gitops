package com.aio.platform.web;

import com.aio.platform.domain.CiRun;
import com.aio.platform.domain.Project;
import com.aio.platform.domain.RunStep;
import com.aio.platform.repo.*;
import com.aio.platform.service.ClusterService;
import com.aio.platform.service.ProjectService;
import com.aio.platform.service.PromotionService;
import com.aio.platform.service.RunService;
import com.aio.platform.security.AioAuthorization;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/projects")
public class ProjectController {
    private final ProjectRepo projects;
    private final CiRunRepo runs;
    private final RunStepRepo steps;
    private final EnvStatusRepo envs;
    private final DeploymentRepo deployments;
    private final PromotionRepo promotions;
    private final ProjectService projectService;
    private final RunService runService;
    private final PromotionService promotionService;
    private final ClusterService cluster;
    private final com.aio.platform.service.ScaleService scaleService;
    private final com.aio.platform.service.RolloutService rollouts;
    private final com.aio.platform.service.AuditService audit;
    private final com.aio.platform.service.ClusterRegistry clusters;
    private final com.aio.platform.service.OnboardingWorkflow onboarding;
    /** The environments (was GitOpsService.ENVS); field-injected to keep the constructor stable. */
    @org.springframework.beans.factory.annotation.Autowired
    com.aio.platform.service.EnvironmentRegistry environments;

    public ProjectController(ProjectRepo projects, CiRunRepo runs, RunStepRepo steps, EnvStatusRepo envs,
                             DeploymentRepo deployments, PromotionRepo promotions, ProjectService projectService,
                             RunService runService, PromotionService promotionService, ClusterService cluster,
                             com.aio.platform.service.ScaleService scaleService,
                             com.aio.platform.service.RolloutService rollouts,
                             com.aio.platform.service.AuditService audit,
                             com.aio.platform.service.ClusterRegistry clusters,
                             com.aio.platform.service.OnboardingWorkflow onboarding) {
        this.clusters = clusters;
        this.onboarding = onboarding;
        this.scaleService = scaleService;
        this.rollouts = rollouts;
        this.audit = audit;
        this.projects = projects;
        this.runs = runs;
        this.steps = steps;
        this.envs = envs;
        this.deployments = deployments;
        this.promotions = promotions;
        this.projectService = projectService;
        this.runService = runService;
        this.promotionService = promotionService;
        this.cluster = cluster;
    }

    @GetMapping
    public List<Map<String, Object>> list(@AuthenticationPrincipal OAuth2User user) {
        boolean community = "community".equals(AioAuthorization.tier(user));
        return com.aio.platform.security.UserScope.projects(projects).stream().map(p -> Map.<String, Object>of(
                "project", community ? communityProject(p) : p,
                "lastRun", runs.findFirstByProjectIdOrderByIdDesc(p.id)
                        .map(r -> community ? (Object) communityRun(r) : r).orElse(Map.of()),
                "environments", envs.findByProjectId(p.id))).toList();
    }

    private static Map<String, Object> communityProject(Project p) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", p.id);
        out.put("name", p.name);
        out.put("repoOwner", p.repoOwner);
        out.put("repoName", p.repoName);
        out.put("defaultBranch", p.defaultBranch);
        out.put("scanSeverity", p.scanSeverity);
        out.put("createdAt", p.createdAt);
        return out;
    }

    private static Map<String, Object> communityRun(CiRun run) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", run.id);
        out.put("status", run.status);
        out.put("createdAt", run.createdAt);
        out.put("finishedAt", run.finishedAt);
        return out;
    }

    @PostMapping
    public ProjectService.CreationResult create(@RequestBody ProjectService.CreateRequest req,
                                                @AuthenticationPrincipal OAuth2User user) {
        return projectService.create(req, Me.login(user));
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable Long id) {
        Project p = projects.findById(id).orElseThrow();
        List<CiRun> recent = runs.findByProjectIdOrderByIdDesc(id, PageRequest.of(0, 30));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", p);
        out.put("environments", envs.findByProjectId(id));
        Map<String, String> namespaces = new LinkedHashMap<>();
        Map<String, String> clusterOf = new LinkedHashMap<>();
        for (String env : environments.names()) {
            namespaces.put(env, ClusterService.namespace(p, env));
            clusterOf.put(env, clusters.clusterFor(env).name());
        }
        out.put("namespaces", namespaces);
        out.put("clusters", clusterOf);
        out.put("runs", recent);
        out.put("failedSteps", failedSteps(recent));
        out.put("deployments", deployments.findByProjectIdOrderByDeployedAtDesc(id, PageRequest.of(0, 60)));
        out.put("promotions", promotions.findByProjectIdOrderByIdDesc(id, PageRequest.of(0, 30)));
        out.put("rollout", rollouts.status(p));   // prod blue-green state (enabled=false when not in use)
        out.put("onboarding", onboarding.view(id)); // null for projects created before onboarding was tracked
        return out;
    }

    /** Owner action: run the project's unfinished onboarding again now (ownership is checked by OwnershipConfig). */
    @PostMapping("/{id}/onboarding/retry")
    public Map<String, Object> retryOnboarding(@PathVariable Long id, @AuthenticationPrincipal OAuth2User user) {
        projects.findById(id).orElseThrow();
        return onboarding.retryNow(id, Me.login(user));
    }

    public record RolloutAction(String action) {}

    /** Blue-green on prod: promote the preview version, abort back to the live one, or retry after an abort. */
    @PostMapping("/{id}/rollout")
    public Object rollout(@PathVariable Long id, @RequestBody RolloutAction req, @AuthenticationPrincipal OAuth2User user) {
        Project p = projects.findById(id).orElseThrow();
        String actor = Me.login(user);
        if (!promotionService.isApprover(actor)) throw new SecurityException("only approvers can switch prod traffic");
        String action = req == null || req.action() == null ? "" : req.action();
        var before = rollouts.status(p);
        if (!before.enabled()) throw new IllegalArgumentException("blue-green is not active for " + p.name + " prod");
        switch (action) {
            case "promote" -> rollouts.promote(p);
            case "abort" -> rollouts.abort(p);
            case "retry" -> rollouts.retry(p);
            default -> throw new IllegalArgumentException("action must be promote, abort or retry");
        }
        audit.record(actor, "rollout." + action, p.name + "/prod",
                "live=" + before.activeImage() + " preview=" + before.previewImage());
        return rollouts.status(p);
    }

    /** runId -> "task / step" of the first failed step, so the project page can say *where* a run broke. */
    private Map<Long, String> failedSteps(List<CiRun> recent) {
        Map<Long, String> m = new LinkedHashMap<>();
        for (CiRun r : recent) {
            if (!CiRun.FAILED.equals(r.status)) continue;
            steps.findByRunIdOrderById(r.id).stream()
                    .filter(s -> "FAILED".equals(s.status)).findFirst()
                    .map(RunStep::label).ifPresent(l -> m.put(r.id, l));
        }
        return m;
    }

    public record SettingsRequest(String scanSeverity, String testImage, String testCommand, String dockerfile,
                                  String contextDir, String defaultBranch, Boolean webhook,
                                  List<com.aio.platform.service.RuntimeConfig.Env> envVars, String cpuRequest,
                                  String cpuLimit, String memoryRequest, String memoryLimit, String buildStrategy) {}

    @PatchMapping("/{id}")
    public Project update(@PathVariable Long id, @RequestBody SettingsRequest req, @AuthenticationPrincipal OAuth2User user) {
        return projectService.updateSettings(projects.findById(id).orElseThrow(), new ProjectService.Settings(
                req.scanSeverity(), req.testImage(), req.testCommand(), req.dockerfile(), req.contextDir(),
                req.defaultBranch(), req.webhook(), req.envVars(), req.cpuRequest(), req.cpuLimit(),
                req.memoryRequest(), req.memoryLimit(), req.buildStrategy()), Me.login(user));
    }

    /** Build strategies with whether each can be chosen now (buildah only while Podman / Buildah is switched on). */
    @GetMapping("/build-strategies")
    public Map<String, Boolean> buildStrategies() {
        return projectService.buildStrategies();
    }

    public record DeleteRequest(String confirmName) {}

    /** Deletes Argo CD apps (cascade), namespaces, GitOps files, webhook and history. Requires typing the name. */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Long id, @RequestBody DeleteRequest req,
                                      @AuthenticationPrincipal OAuth2User user) {
        Project p = projects.findById(id).orElseThrow();
        if (req == null || !p.name.equals(req.confirmName())) throw new IllegalArgumentException("type the project name to confirm");
        var result = projectService.delete(p, Me.login(user));
        return Map.of("deleted", p.name, "warnings", result.warnings(), "cleanup", result.cleanup());
    }

    /**
     * Re-applies values conventions and Argo CD apps for this project, moving apps to the cluster their env is
     * mapped to. Moving prod (delete on the old cluster, then create) only happens when an approver repairs.
     */
    @PostMapping("/{id}/reconcile")
    public Map<String, Object> reconcile(@PathVariable Long id, @AuthenticationPrincipal OAuth2User user) {
        Project p = projects.findById(id).orElseThrow();
        String actor = Me.login(user);
        var outcomes = cluster.reconcile(p, promotionService.isApprover(actor));
        audit.record(actor, "project.reconcile", p.name, outcomes.toString());
        return Map.of("status", "reconciled", "environments", outcomes);
    }

    public record RunRequest(String ref, Boolean deploy) {}

    @PostMapping("/{id}/runs")
    public Object run(@PathVariable Long id, @RequestBody(required = false) RunRequest req,
                      @AuthenticationPrincipal OAuth2User user) {
        Project p = projects.findById(id).orElseThrow();
        return runService.trigger(p, req == null ? null : req.ref(), "MANUAL", Me.login(user), req == null || req.deploy() == null || req.deploy());
    }

    public record ScaleRequest(Integer replicas) {}

    /** Stop (replicas 0) or start/scale one environment via a GitOps commit. */
    @PostMapping("/{id}/environments/{env}/scale")
    public Object scale(@PathVariable Long id, @PathVariable String env, @RequestBody ScaleRequest req,
                        @AuthenticationPrincipal OAuth2User user) {
        if (req == null || req.replicas() == null) throw new IllegalArgumentException("replicas is required");
        return scaleService.scale(projects.findById(id).orElseThrow(), env, req.replicas(), Me.login(user));
    }

    /** Stop or start the whole application (every environment that has something deployed). */
    @PostMapping("/{id}/scale")
    public Object scaleAll(@PathVariable Long id, @RequestBody ScaleRequest req, @AuthenticationPrincipal OAuth2User user) {
        if (req == null || req.replicas() == null) throw new IllegalArgumentException("replicas is required");
        return scaleService.scaleAll(projects.findById(id).orElseThrow(), req.replicas(), Me.login(user));
    }

    /**
     * copySettings: also copy the source env's runtime settings (see GET promotions/check); confirm: the project
     * name, required when check findings remain ("promote anyway"); envOverrides: edited values of env vars that
     * Copy settings adds (plain values only).
     */
    public record PromoteRequest(String from, String to, Boolean copySettings, String confirm,
                                 Map<String, String> envOverrides) {}

    @PostMapping("/{id}/promote")
    public Object promote(@PathVariable Long id, @RequestBody PromoteRequest req,
                          @AuthenticationPrincipal OAuth2User user) {
        Project p = projects.findById(id).orElseThrow();
        return promotionService.promote(p, req.from(), req.to(), Me.login(user),
                Boolean.TRUE.equals(req.copySettings()), req.confirm(), req.envOverrides());
    }

    /** Pre-promotion check: settings the target env lacks and Secrets/ConfigMaps missing in its namespace (existence only). */
    @GetMapping("/{id}/promotions/check")
    public PromotionService.CheckResult checkPromotion(@PathVariable Long id, @RequestParam String from, @RequestParam String to) {
        return promotionService.check(projects.findById(id).orElseThrow(), from, to);
    }

    public record RollbackRequest(Long deploymentId) {}

    @PostMapping("/{id}/environments/{env}/rollback")
    public Object rollback(@PathVariable Long id, @PathVariable String env, @RequestBody RollbackRequest req,
                           @AuthenticationPrincipal OAuth2User user) {
        Project p = projects.findById(id).orElseThrow();
        var d = deployments.findById(req.deploymentId()).orElseThrow();
        if (!d.projectId.equals(id) || !d.environment.equals(env)) throw new IllegalArgumentException("deployment mismatch");
        return promotionService.rollback(p, env, d, Me.login(user));
    }
}
