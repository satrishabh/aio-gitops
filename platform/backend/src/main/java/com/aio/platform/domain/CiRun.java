package com.aio.platform.domain;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.Set;

@Entity
@Table(name = "ci_runs")
public class CiRun {
    public static final String PENDING = "PENDING", RUNNING = "RUNNING", SUCCEEDED = "SUCCEEDED",
            FAILED = "FAILED", CANCELLED = "CANCELLED";
    public static final Set<String> ACTIVE = Set.of(PENDING, RUNNING);

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    public Long projectId;
    public String pipelineRunName;
    public String trigger;      // INITIAL | TEMPLATE | MANUAL | PUSH | PR | RERUN
    public String triggeredBy;
    public String gitRef;
    public String commitSha;
    public boolean deploy;
    public String status = PENDING;
    public String message;
    public String imageUrl;
    public String imageDigest;
    public String deliveryMode = "LEGACY";
    public String deliveryConfigHash;
    public boolean externalRegistry;
    public boolean registrySecretsCleaned;
    public String releaseStatus;
    public String releaseMessage;
    public int releaseAttempts;
    public Instant releaseNextAttempt;
    public String releaseImageRepo;
    /** GitOps commit of the independent release (COMMITTED), and when it was written; rollout is watched from there. */
    @Column(length = 40)
    public String releaseCommit;
    public Instant releaseCommittedAt;
    @com.fasterxml.jackson.annotation.JsonIgnore public String releaseOwnerSubject;
    public Integer vulnCritical;
    public Integer vulnHigh;
    public Integer vulnMedium;
    public Integer vulnLow;
    public Long rerunOf;
    public boolean gateOverridden;
    public String overrideReason;
    public String scanSeverity;     // gate used for this run (NONE when overridden)
    public boolean logsArchived;
    public Instant createdAt = Instant.now();
    public Instant startedAt;
    public Instant finishedAt;

    public boolean isActive() {
        return ACTIVE.contains(status);
    }
}
