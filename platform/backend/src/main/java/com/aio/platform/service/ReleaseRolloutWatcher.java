package com.aio.platform.service;

import com.aio.platform.scheduling.ClusterSingleton;
import com.aio.platform.domain.CiRun;
import com.aio.platform.domain.Project;
import com.aio.platform.repo.CiRunRepo;
import com.aio.platform.repo.ProjectRepo;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Completes independent releases. {@link BuildReleaseWorker} leaves a run COMMITTED once the dev tag is in GitOps;
 * this moves it on:
 * <ul>
 *   <li>Argo CD synced a revision containing the release commit, Healthy, running the digest -> ROLLED_OUT;</li>
 *   <li>dev's desired tag changed to something else first -> SUPERSEDED;</li>
 *   <li>not there within {@code app.release.rollout-timeout-ms} (15 minutes) -> ROLLOUT_STALLED, with the state seen.</li>
 * </ul>
 */
@Component
public class ReleaseRolloutWatcher {
    private static final Logger log = LoggerFactory.getLogger(ReleaseRolloutWatcher.class);
    static final String ENV = "dev";

    @Value("${app.runtime.workers-enabled:true}")
    boolean workersEnabled = true;
    @Value("${app.release.rollout-timeout-ms:900000}")
    long timeoutMs = 900_000;

    private final CiRunRepo runs;
    private final ProjectRepo projects;
    private final ArgoCdService argo;
    private final GitOpsService gitops;
    private final AuditService audit;

    public ReleaseRolloutWatcher(CiRunRepo runs, ProjectRepo projects, ArgoCdService argo, GitOpsService gitops,
                                 AuditService audit) {
        this.runs = runs;
        this.projects = projects;
        this.argo = argo;
        this.gitops = gitops;
        this.audit = audit;
    }

    @ClusterSingleton("release-rollout-watcher")
    @Scheduled(fixedDelayString = "${app.watch.release-ms:20000}", initialDelayString = "${app.watch.release-initial-ms:30000}")
    public void poll() {
        if (!workersEnabled) return;
        for (CiRun run : runs.findTop50ByDeliveryModeAndReleaseStatusOrderByIdAsc("INDEPENDENT", "COMMITTED")) {
            try {
                watch(run, Instant.now());
            } catch (RuntimeException e) {
                log.debug("release {} rollout check failed: {}", run.id, e.getMessage());
            }
        }
    }

    /** One look at a COMMITTED release; saves it when it changes state. */
    void watch(CiRun run, Instant now) {
        if (run.releaseCommittedAt == null) {   // committed before commits were tracked: start the clock now
            run.releaseCommittedAt = now;
            runs.save(run);
            return;
        }
        Project p = projects.findById(run.projectId).orElse(null);
        if (p == null) {
            finish(run, "ROLLOUT_STALLED", "project was deleted before the release rolled out", null);
            return;
        }
        GitOpsService.EnvValues desired = gitops.readValuesCached(p, ENV);
        if (desired != null && desired.tag() != null && !desired.tag().equals(run.imageDigest)) {
            finish(run, "SUPERSEDED", ENV + " now deploys " + desired.tag() + " (changed before this release rolled out)", p);
            return;
        }
        Map<String, Object> app = argo.getApp(ArgoCdService.appName(p, ENV), false);
        Object status = app == null ? null : app.get("status");
        String sync = J.str(status, "sync", "status");
        String health = J.str(status, "health", "status");
        boolean atRevision = PromotionWatcher.atRevision(gitops, status, run.releaseCommit);
        boolean newImage = run.imageDigest != null && PromotionWatcher.runsImage(status, p.deployRepo(), run.imageDigest);
        boolean scaledToZero = desired != null && desired.replicas() != null && desired.replicas() == 0;

        if ("Synced".equals(sync) && "Healthy".equals(health) && atRevision && (newImage || scaledToZero)) {
            finish(run, "ROLLED_OUT", newImage
                    ? ENV + " runs this build at GitOps commit " + PromotionWatcher.shortSha(J.str(status, "sync", "revision"))
                    : ENV + " is scaled to 0: this build starts when the env is started", p);
            return;
        }
        if (Duration.between(run.releaseCommittedAt, now).toMillis() >= timeoutMs) {
            String state = (app == null ? "Argo CD app not found" : "health " + (health == null ? "unknown" : health)
                    + ", sync " + (sync == null ? "unknown" : sync))
                    + (atRevision ? "" : ", GitOps commit " + PromotionWatcher.shortSha(run.releaseCommit) + " not synced yet")
                    + (newImage ? "" : ", image not running yet");
            finish(run, "ROLLOUT_STALLED", "not rolled out after " + Math.round(timeoutMs / 60000.0) + " minutes (" + state + ")", p);
        }
    }

    private void finish(CiRun run, String status, String message, Project p) {
        run.releaseStatus = status;
        run.releaseMessage = message.length() > 500 ? message.substring(0, 499) + "…" : message;
        runs.save(run);
        String target = (p == null ? String.valueOf(run.projectId) : p.name) + "/" + ENV;
        audit.record("argocd", "release." + status.toLowerCase().replace('_', '-'), target, "run #" + run.id + ": " + message);
        log.info("release run {} -> {} ({})", run.id, status, message);
    }
}
