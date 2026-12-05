package com.aio.platform.domain;

import jakarta.persistence.*;
import java.time.Instant;

/** One step of an {@link Operation}, with what happened on its last attempt. */
@Entity
@Table(name = "operation_steps", uniqueConstraints = @UniqueConstraint(
        name = "operation_steps_key_uq", columnNames = {"operation_id", "step_key"}))
public class OperationStep {
    public static final String PENDING = "PENDING";
    public static final String DONE = "DONE";
    public static final String SKIPPED = "SKIPPED";
    /** Finished with a problem that does not block the operation (e.g. webhook registration refused). */
    public static final String WARNING = "WARNING";
    public static final String FAILED = "FAILED";

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    public Long operationId;
    public String stepKey;
    public int position;
    public String status = PENDING;
    public int attempts;
    public String detail;
    public Instant updatedAt = Instant.now();

    public boolean settled() {
        return DONE.equals(status) || SKIPPED.equals(status) || WARNING.equals(status);
    }
}
