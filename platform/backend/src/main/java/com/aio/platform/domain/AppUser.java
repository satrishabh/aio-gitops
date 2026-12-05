package com.aio.platform.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "app_users")
public class AppUser {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @JsonIgnore public String subject;
    public String login;
    public String name;
    public String avatarUrl;
    public Instant createdAt = Instant.now();
    public Instant lastLoginAt;
    /** admin | business | community, from the identity provider's roles at the last login (null before V20). */
    public String accessTier;
    /** Set by an administrator: no sign-in, no API access, no background work on this user's behalf. */
    public Instant suspendedAt;
    public String suspendedBy;
}
