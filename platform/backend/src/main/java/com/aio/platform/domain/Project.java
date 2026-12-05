package com.aio.platform.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "projects")
public class Project {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    public String name;
    public String repoUrl;
    public String repoOwner;
    public String repoName;
    public String defaultBranch;
    public String dockerfile;
    public String contextDir;
    public String testImage;
    public String testCommand;
    public String imageRepo;
    public String deliveryConfigHash;
    public String registryPushConnection;
    public String registryPullConnection;
    /** host/repository of an approved external registry, which workloads pull from; null for the managed registry. */
    @Column(length = 300) public String workloadImageRepo;
    public String requestedArtifactTier;
    public String scanSeverity = "HIGH,CRITICAL";   // HIGH,CRITICAL | CRITICAL | NONE
    /** auto | dockerfile | buildpacks | buildah (buildah only while the podman switch is on; see BuildStrategies). */
    public String buildStrategy = "auto";
    /** JSON array of {name, value}; rendered as the chart's env: list in every environment. */
    @Column(columnDefinition = "text") public String envVars = "[]";
    public String cpuRequest = "50m";
    public String cpuLimit = "500m";
    public String memoryRequest = "128Mi";
    public String memoryLimit = "512Mi";
    @JsonIgnore public String webhookSecret;
    public Long webhookId;
    /** Credential for repository operations: PLATFORM (the configured token; every project so far) or, later, USER. */
    public String sourceCredential = "PLATFORM";
    public String createdBy;
    /** Mirror of the GitOps {@code tenant:} value (TenantSync); null when the project has no tenant. */
    @Column(length = 63) public String tenant;
    @JsonIgnore @Column(length = 500) public String ownerSubject;
    public Instant createdAt = Instant.now();

    /** The repository deployed images come from: the external registry when one is approved, else the managed one. */
    public String deployRepo() {
        return workloadImageRepo != null ? workloadImageRepo : imageRepo;
    }
}
