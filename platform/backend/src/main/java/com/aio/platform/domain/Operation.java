package com.aio.platform.domain;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

/**
 * A user's intent that spans the database and external systems, recorded before any external call so it can be
 * resumed. Legal transitions are in {@link #canMove}; set {@link #status} only through {@link #moveTo}.
 */
@Entity
@Table(name = "operations")
public class Operation {
    public static final String RUNNING = "RUNNING";
    public static final String RETRY_SCHEDULED = "RETRY_SCHEDULED";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String MANUAL_INTERVENTION = "MANUAL_INTERVENTION";

    private static final Map<String, Set<String>> TRANSITIONS = Map.of(
            RUNNING, Set.of(RETRY_SCHEDULED, SUCCEEDED, MANUAL_INTERVENTION),
            RETRY_SCHEDULED, Set.of(RUNNING),
            // an owner can ask for another round after the automatic attempts ran out
            MANUAL_INTERVENTION, Set.of(RETRY_SCHEDULED),
            SUCCEEDED, Set.of());

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    public String type;
    public Long projectId;
    /** Name of the resource, for operations that outlive their row (project deletion keeps projectId null). */
    public String resourceName;
    public String actor;
    public String actorSubject;
    public String params;
    public String status = RUNNING;
    public int attempts;
    public String lastError;
    public Instant nextAttemptAt;
    public Instant leaseUntil;
    @Version public long version;
    public Instant createdAt = Instant.now();
    public Instant updatedAt = Instant.now();
    public Instant finishedAt;

    public static boolean canMove(String from, String to) {
        return TRANSITIONS.getOrDefault(from, Set.of()).contains(to);
    }

    public void moveTo(String to) {
        if (!canMove(status, to)) throw new IllegalStateException("operation " + id + ": " + status + " -> " + to + " is not allowed");
        status = to;
        updatedAt = Instant.now();
        if (SUCCEEDED.equals(to) || MANUAL_INTERVENTION.equals(to)) finishedAt = updatedAt;
        if (!RUNNING.equals(to)) leaseUntil = null;
    }

    public boolean finished() {
        return SUCCEEDED.equals(status) || MANUAL_INTERVENTION.equals(status);
    }
}
