package com.aio.platform.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.aio.platform.domain.AppUser;
import com.aio.platform.domain.CiRun;
import com.aio.platform.domain.Project;
import com.aio.platform.repo.AppUserRepo;
import com.aio.platform.repo.CiRunRepo;
import com.aio.platform.security.Entitlements;
import io.fabric8.kubernetes.client.KubernetesClientException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

/** Permanent failures stop retries early; work queued for a user stops once the user may no longer act. */
class BackgroundSafetyTest {

    static HttpClientErrorException http(HttpStatus status, HttpHeaders headers) {
        return HttpClientErrorException.create(status, status.getReasonPhrase(), headers, new byte[0], StandardCharsets.UTF_8);
    }

    @Test
    void providerAnswersThatRetryingCannotFixArePermanent() {
        assertTrue(OperationSupport.permanent(http(HttpStatus.NOT_FOUND, HttpHeaders.EMPTY)));
        assertTrue(OperationSupport.permanent(http(HttpStatus.UNPROCESSABLE_CONTENT, HttpHeaders.EMPTY)));
        assertTrue(OperationSupport.permanent(http(HttpStatus.FORBIDDEN, HttpHeaders.EMPTY)));
        assertTrue(OperationSupport.permanent(new KubernetesClientException("forbidden", 403, null)));
        assertTrue(OperationSupport.permanent(new IllegalArgumentException("unsafe path")));
    }

    @Test
    void rateLimitsConflictsServerErrorsAndOutagesAreRetried() {
        assertFalse(OperationSupport.permanent(http(HttpStatus.TOO_MANY_REQUESTS, HttpHeaders.EMPTY)));
        assertFalse(OperationSupport.permanent(http(HttpStatus.CONFLICT, HttpHeaders.EMPTY)));
        assertFalse(OperationSupport.permanent(http(HttpStatus.REQUEST_TIMEOUT, HttpHeaders.EMPTY)));
        HttpHeaders limited = new HttpHeaders();
        limited.add("x-ratelimit-remaining", "0");
        assertFalse(OperationSupport.permanent(http(HttpStatus.FORBIDDEN, limited)), "GitHub's primary rate limit");
        HttpHeaders secondary = new HttpHeaders();
        secondary.add("Retry-After", "60");
        assertFalse(OperationSupport.permanent(http(HttpStatus.FORBIDDEN, secondary)), "GitHub's secondary rate limit");
        assertFalse(OperationSupport.permanent(HttpServerErrorException.create(HttpStatus.BAD_GATEWAY, "Bad Gateway",
                HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8)));
        assertFalse(OperationSupport.permanent(new KubernetesClientException("conflict", 409, null)));
        assertFalse(OperationSupport.permanent(new ResourceAccessException("connection reset")));
        assertFalse(OperationSupport.permanent(new IllegalStateException("Argo CD is asleep")));
    }

    // ------------------------------------------------------------------ entitlements

    static AppUser user(String login, String tier, Instant suspendedAt) {
        AppUser u = new AppUser();
        u.login = login; u.subject = "iss|" + login; u.accessTier = tier; u.suspendedAt = suspendedAt;
        return u;
    }

    @Test
    void onlyExplicitSignalsRefuseWork() {
        AppUserRepo users = mock(AppUserRepo.class);
        when(users.findBySubject("iss|alice")).thenReturn(Optional.of(user("alice", "business", null)));
        when(users.findBySubject("iss|bob")).thenReturn(Optional.of(user("bob", "business", Instant.now())));
        when(users.findBySubject("iss|carol")).thenReturn(Optional.of(user("carol", "community", null)));
        when(users.findBySubject("iss|dave")).thenReturn(Optional.of(user("dave", null, null)));
        Entitlements e = new Entitlements(users);

        assertNull(e.refusal("iss|alice"));
        assertEquals("bob is suspended", e.refusal("iss|bob"));
        assertTrue(e.suspended("iss|bob"));
        assertEquals("carol no longer has business access", e.refusal("iss|carol"));
        assertFalse(e.suspended("iss|carol"), "a tier change applies to sessions at the next sign-in");
        assertNull(e.refusal("iss|dave"), "logged in before tiers were recorded");
        assertNull(e.refusal("iss|unknown"));
        assertNull(e.refusal(null));
    }

    @Test
    void answersAreCachedUntilForgotten() {
        AppUserRepo users = mock(AppUserRepo.class);
        AppUser bob = user("bob", "business", null);
        when(users.findBySubject("iss|bob")).thenReturn(Optional.of(bob));
        Entitlements e = new Entitlements(users);
        assertNull(e.refusal("iss|bob"));
        bob.suspendedAt = Instant.now();
        assertNull(e.refusal("iss|bob"), "cached for 30 s");
        e.forget("iss|bob");
        assertEquals("bob is suspended", e.refusal("iss|bob"));
        verify(users, times(2)).findBySubject("iss|bob");
    }

    // ------------------------------------------------------------------ independent releases

    record Release(BuildReleaseWorker worker, CiRun run, GitOpsService gitops) {}

    Release release() {
        Project p = new Project(); p.id = 1L; p.name = "demo"; p.imageRepo = "ghcr.io/team/demo"; p.ownerSubject = "iss|bob";
        CiRun r = new CiRun(); r.id = 2L; r.projectId = 1L; r.deploy = true;
        r.deliveryMode = "INDEPENDENT"; r.status = CiRun.SUCCEEDED; r.releaseStatus = "READY";
        r.releaseOwnerSubject = "iss|bob"; r.releaseImageRepo = p.imageRepo;
        r.commitSha = "a".repeat(40); r.imageDigest = "sha256:" + "b".repeat(64);
        r.imageUrl = p.imageRepo + ":" + "a".repeat(12); r.scanSeverity = "HIGH,CRITICAL"; r.vulnCritical = 0; r.vulnHigh = 0;
        var entities = mock(EntityManager.class); var runs = mock(CiRunRepo.class); var gitops = mock(GitOpsService.class);
        when(entities.find(CiRun.class, 2L)).thenReturn(r);
        when(entities.find(Project.class, 1L, LockModeType.PESSIMISTIC_WRITE)).thenReturn(p);
        when(runs.findFirstByProjectIdAndDeliveryModeAndDeployTrueOrderByIdDesc(1L, "INDEPENDENT")).thenReturn(Optional.of(r));
        return new Release(new BuildReleaseWorker(runs, entities, mock(TransactionTemplate.class), gitops), r, gitops);
    }

    @Test
    void aSuspendedOwnersReleaseIsBlockedWithoutWriting() {
        Release h = release();
        h.worker().entitlements = mock(Entitlements.class);
        when(h.worker().entitlements.refusal("iss|bob")).thenReturn("bob is suspended");
        h.worker().apply(2L);
        assertEquals("BLOCKED", h.run().releaseStatus);
        assertEquals("Not released: bob is suspended", h.run().releaseMessage);
        verifyNoInteractions(h.gitops());
    }

    @Test
    void aRefusedGitOpsWriteBlocksAtOnceButAnOutageRetries() {
        Release h = release();
        doThrow(http(HttpStatus.NOT_FOUND, HttpHeaders.EMPTY)).when(h.gitops()).setTag(any(), eq("dev"), anyString(), anyString());
        h.worker().apply(2L);
        assertEquals("BLOCKED", h.run().releaseStatus);
        assertTrue(h.run().releaseMessage.startsWith("GitOps write was refused (HTTP 404"), h.run().releaseMessage);

        Release o = release();
        doThrow(new ResourceAccessException("timeout")).when(o.gitops()).setTag(any(), eq("dev"), anyString(), anyString());
        o.worker().apply(2L);
        assertEquals("RETRY_WAIT", o.run().releaseStatus);
    }
}
