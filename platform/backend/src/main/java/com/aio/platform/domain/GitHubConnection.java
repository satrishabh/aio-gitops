package com.aio.platform.domain;

import jakarta.persistence.*;
import java.time.Instant;

/** A user's GitHub App connection. Token columns hold CredentialCipher ciphertext; never serialize this entity. */
@Entity
@Table(name = "github_connections")
public class GitHubConnection {
    public static final String CONNECTED = "CONNECTED";
    public static final String REVOKED = "REVOKED";
    public static final String DISCONNECTED = "DISCONNECTED";

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Column(unique = true) public String ownerSubject;
    public long githubUserId;
    public String githubLogin;
    public String status;
    @Column(columnDefinition = "TEXT") public String accessTokenEnc;
    public Instant accessExpiresAt;
    @Column(columnDefinition = "TEXT") public String refreshTokenEnc;
    public Instant refreshExpiresAt;
    public String keyId;
    public Instant connectedAt = Instant.now();
    public Instant updatedAt = Instant.now();
}
