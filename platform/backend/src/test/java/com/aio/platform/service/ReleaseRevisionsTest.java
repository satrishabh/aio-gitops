package com.aio.platform.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.aio.platform.domain.CiRun;
import com.aio.platform.domain.Project;
import com.aio.platform.domain.Promotion;
import com.aio.platform.repo.CiRunRepo;
import com.aio.platform.repo.ProjectRepo;
import com.aio.platform.repo.PromotionRepo;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** A rollout is complete only when Argo CD synced a GitOps revision that contains the deploy's own commit. */
class ReleaseRevisionsTest {
    static final String C1 = "1".repeat(40), C2 = "2".repeat(40), C3 = "3".repeat(40);
    static final String REPO = "ghcr.io/o/shop", DIGEST = "sha256:" + "b".repeat(64);
    static final String VALUES = """
            image:
              repository: ghcr.io/o/shop
              tag: "abc123"
            replicaCount: 1
            """;

    final GitHubClient github = mock(GitHubClient.class);
    final GitOpsService realGitops;
    final Project shop = EnvironmentsTest.project(1, "shop");

    ReleaseRevisionsTest() {
        EnvironmentRegistry envs = EnvironmentRegistry.fromConfig(EnvironmentsTest.liveProps(), "aks");
        realGitops = new GitOpsService(github, EnvironmentsTest.liveProps(), mock(RolloutService.class),
                new ClusterRegistry(envs, mock(KubernetesClient.class)), mock(SpotDefaults.class));
        realGitops.environments = envs;
        shop.imageRepo = REPO;
    }

    static Map<String, Object> app(String sync, String health, String revision, String... images) {
        return Map.of("status", Map.of("sync", Map.of("status", sync, "revision", revision),
                "health", Map.of("status", health), "summary", Map.of("images", List.of(images))));
    }

    // ------------------------------------------------------------------ GitOps writes report their commit

    @Test
    void setTagReturnsTheNewCommitAndARepeatReturnsTheFilesLastCommit() {
        String path = "apps/shop/values-dev.yaml";
        when(github.getFile("o", "aio-gitops", path, "main")).thenReturn(new GitHubClient.FileContent(VALUES, "s1"));
        when(github.putFile(eq("o"), eq("aio-gitops"), eq(path), eq("main"), anyString(), eq("s1"), anyString())).thenReturn(C1);

        assertEquals(C1, realGitops.setTag(shop, "dev", "def456", "msg"));
        ArgumentCaptor<String> written = ArgumentCaptor.forClass(String.class);
        verify(github).putFile(any(), any(), any(), any(), written.capture(), any(), any());

        // a retry after a lost response finds the content already there: no second commit, the existing one is reported
        when(github.getFile("o", "aio-gitops", path, "main")).thenReturn(new GitHubClient.FileContent(written.getValue(), "s2"));
        when(github.latestCommit("o", "aio-gitops", path, "main")).thenReturn(C1);
        assertEquals(C1, realGitops.setTag(shop, "dev", "def456", "msg"));
        verify(github, times(1)).putFile(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void revisionIncludesAsksGitHubOncePerPair() {
        when(github.containsCommit("o", "aio-gitops", C1, C2)).thenReturn(true);
        assertTrue(realGitops.revisionIncludes(C1, C1));
        assertTrue(realGitops.revisionIncludes(C2, C1));
        assertTrue(realGitops.revisionIncludes(C2, C1));
        assertFalse(realGitops.revisionIncludes(null, C1));
        verify(github, times(1)).containsCommit("o", "aio-gitops", C1, C2);
    }

    // ------------------------------------------------------------------ promotions

    @Test
    void aPromotionWaitsUntilArgoSyncedItsCommit() {
        PromotionRepo promotions = mock(PromotionRepo.class);
        ProjectRepo projects = mock(ProjectRepo.class);
        ArgoCdService argo = mock(ArgoCdService.class);
        GitOpsService gitops = mock(GitOpsService.class);
        var watcher = new PromotionWatcher(promotions, projects, argo, gitops, mock(AuditService.class));
        when(projects.findById(1L)).thenReturn(Optional.of(shop));
        when(gitops.readValuesCached(shop, "staging")).thenReturn(new GitOpsService.EnvValues("def456", 1, null));
        Promotion pr = new Promotion();
        pr.id = 9L; pr.projectId = 1L; pr.toEnv = "staging"; pr.imageTag = "def456"; pr.kind = "PROMOTE";
        pr.status = Promotion.DEPLOYING; pr.deployingSince = Instant.parse("2026-12-06T10:00:00Z"); pr.gitopsCommit = C2;

        // Argo still reports the previous revision as Synced/Healthy (and the tag happens to match): not done yet
        when(argo.getApp("shop-staging", false)).thenReturn(app("Synced", "Healthy", C1, REPO + ":def456"));
        when(gitops.revisionIncludes(C1, C2)).thenReturn(false);
        watcher.watch(pr, pr.deployingSince.plusSeconds(30));
        assertEquals(Promotion.DEPLOYING, pr.status);

        when(argo.getApp("shop-staging", false)).thenReturn(app("Synced", "Healthy", C3, REPO + ":def456"));
        when(gitops.revisionIncludes(C3, C2)).thenReturn(true);
        watcher.watch(pr, pr.deployingSince.plusSeconds(60));
        assertEquals(Promotion.DONE, pr.status);
    }

    @Test
    void aPromotionTimeoutSaysTheCommitWasNotSynced() {
        PromotionRepo promotions = mock(PromotionRepo.class);
        ProjectRepo projects = mock(ProjectRepo.class);
        ArgoCdService argo = mock(ArgoCdService.class);
        GitOpsService gitops = mock(GitOpsService.class);
        var watcher = new PromotionWatcher(promotions, projects, argo, gitops, mock(AuditService.class));
        when(projects.findById(1L)).thenReturn(Optional.of(shop));
        Promotion pr = new Promotion();
        pr.id = 9L; pr.projectId = 1L; pr.toEnv = "staging"; pr.imageTag = "def456"; pr.kind = "PROMOTE";
        pr.status = Promotion.DEPLOYING; pr.deployingSince = Instant.parse("2026-12-06T10:00:00Z"); pr.gitopsCommit = C2;
        when(argo.getApp("shop-staging", false)).thenReturn(app("Synced", "Healthy", C1, REPO + ":def456"));
        when(gitops.revisionIncludes(C1, C2)).thenThrow(new IllegalStateException("GitHub is down"));
        watcher.watch(pr, pr.deployingSince.plusSeconds(601));
        assertEquals(Promotion.FAILED, pr.status);
        assertTrue(pr.message.contains("GitOps commit 2222222 not synced yet"), pr.message);
    }

    // ------------------------------------------------------------------ independent releases

    record R(ReleaseRolloutWatcher watcher, CiRunRepo runs, ArgoCdService argo, GitOpsService gitops, AuditService audit) {}

    R release() {
        CiRunRepo runs = mock(CiRunRepo.class);
        ProjectRepo projects = mock(ProjectRepo.class);
        ArgoCdService argo = mock(ArgoCdService.class);
        GitOpsService gitops = mock(GitOpsService.class);
        AuditService audit = mock(AuditService.class);
        when(projects.findById(1L)).thenReturn(Optional.of(shop));
        when(gitops.readValuesCached(shop, "dev")).thenReturn(new GitOpsService.EnvValues(DIGEST, 1, null));
        return new R(new ReleaseRolloutWatcher(runs, projects, argo, gitops, audit), runs, argo, gitops, audit);
    }

    static CiRun committed(Instant at) {
        CiRun r = new CiRun();
        r.id = 5L; r.projectId = 1L; r.deliveryMode = "INDEPENDENT"; r.releaseStatus = "COMMITTED";
        r.imageDigest = DIGEST; r.releaseCommit = C2; r.releaseCommittedAt = at;
        return r;
    }

    @Test
    void aReleaseRollsOutOnceArgoRunsItsCommitHealthy() {
        R h = release();
        Instant t = Instant.parse("2026-12-06T10:00:00Z");
        CiRun run = committed(t);
        when(h.argo().getApp("shop-dev", false)).thenReturn(app("Synced", "Healthy", C1, REPO + "@" + DIGEST));
        when(h.gitops().revisionIncludes(C1, C2)).thenReturn(false);
        h.watcher().watch(run, t.plusSeconds(30));
        assertEquals("COMMITTED", run.releaseStatus);
        verify(h.runs(), never()).save(any());

        when(h.argo().getApp("shop-dev", false)).thenReturn(app("Synced", "Healthy", C3, REPO + "@" + DIGEST));
        when(h.gitops().revisionIncludes(C3, C2)).thenReturn(true);
        h.watcher().watch(run, t.plusSeconds(60));
        assertEquals("ROLLED_OUT", run.releaseStatus);
        assertEquals("dev runs this build at GitOps commit 3333333", run.releaseMessage);
        verify(h.audit()).record(eq("argocd"), eq("release.rolled-out"), eq("shop/dev"), anyString());
    }

    @Test
    void aReleaseIsSupersededWhenDevMovesOnFirst() {
        R h = release();
        CiRun run = committed(Instant.parse("2026-12-06T10:00:00Z"));
        when(h.gitops().readValuesCached(shop, "dev")).thenReturn(new GitOpsService.EnvValues("sha256:" + "c".repeat(64), 1, null));
        h.watcher().watch(run, run.releaseCommittedAt.plusSeconds(30));
        assertEquals("SUPERSEDED", run.releaseStatus);
        verifyNoInteractions(h.argo());
    }

    @Test
    void aReleaseThatNeverArrivesStallsWithTheStateSeen() {
        R h = release();
        CiRun run = committed(Instant.parse("2026-12-06T10:00:00Z"));
        when(h.argo().getApp("shop-dev", false)).thenReturn(app("OutOfSync", "Progressing", C1, REPO + ":old"));
        when(h.gitops().revisionIncludes(C1, C2)).thenReturn(false);
        h.watcher().watch(run, run.releaseCommittedAt.plusSeconds(14 * 60));
        assertEquals("COMMITTED", run.releaseStatus);
        h.watcher().watch(run, run.releaseCommittedAt.plusSeconds(15 * 60));
        assertEquals("ROLLOUT_STALLED", run.releaseStatus);
        assertEquals("not rolled out after 15 minutes (health Progressing, sync OutOfSync, GitOps commit 2222222 not synced yet, image not running yet)",
                run.releaseMessage);
    }

    @Test
    void releasesCommittedBeforeTrackingStartTheirClockOnFirstLook() {
        R h = release();
        CiRun run = committed(null);
        Instant now = Instant.parse("2026-12-06T10:00:00Z");
        h.watcher().watch(run, now);
        assertEquals(now, run.releaseCommittedAt);
        assertEquals("COMMITTED", run.releaseStatus);
        verifyNoInteractions(h.argo());
    }
}
