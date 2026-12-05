package com.aio.platform.service;

import java.time.Duration;

/** Helpers shared by the operation workflows ({@link OnboardingWorkflow}, {@link DeletionWorkflow}). */
final class OperationSupport {
    private OperationSupport() {}

    /** first, 2 x first, 4 x first, ... capped at {@code max}; {@code attempts} counts from 1. */
    static Duration backoff(Duration first, Duration max, int attempts) {
        Duration d = first.multipliedBy(1L << Math.min(Math.max(attempts - 1, 0), 20));
        return d.compareTo(max) > 0 ? max : d;
    }

    /** Short, single-line and without response bodies, which can be long or quote request data. */
    static String describe(Exception e) {
        if (e instanceof org.springframework.web.client.RestClientResponseException r)
            return truncate(("HTTP " + r.getStatusCode().value() + " " + (r.getStatusText() == null ? "" : r.getStatusText())).trim(), 300);
        String msg = e.getMessage() == null ? "" : e.getMessage().lines().findFirst().orElse("");
        return truncate(e.getClass().getSimpleName() + (msg.isBlank() ? "" : ": " + msg), 300);
    }

    /** HTTP statuses that mean "try again later" even though they are 4xx. */
    private static final java.util.Set<Integer> RETRYABLE_4XX = java.util.Set.of(408, 409, 423, 425, 429);

    /**
     * True for failures that retrying cannot fix: a provider's 4xx answer (bad request, not found, forbidden...), or
     * our own validation. Rate limits, timeouts, conflicts, 5xx and I/O errors stay retryable. GitHub reports rate
     * limits as 403 with x-ratelimit-remaining: 0 or Retry-After, so those are retryable too.
     */
    static boolean permanent(Throwable e) {
        if (e instanceof org.springframework.web.client.RestClientResponseException r) {
            int code = r.getStatusCode().value();
            if (code < 400 || code >= 500 || RETRYABLE_4XX.contains(code)) return false;
            var h = r.getResponseHeaders();
            if (code == 403 && h != null && ("0".equals(h.getFirst("x-ratelimit-remaining")) || h.getFirst("Retry-After") != null))
                return false;
            return true;
        }
        if (e instanceof io.fabric8.kubernetes.client.KubernetesClientException k) {
            int code = k.getCode();
            return code >= 400 && code < 500 && !RETRYABLE_4XX.contains(code);
        }
        return e instanceof IllegalArgumentException;
    }

    static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
