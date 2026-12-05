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

    static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
