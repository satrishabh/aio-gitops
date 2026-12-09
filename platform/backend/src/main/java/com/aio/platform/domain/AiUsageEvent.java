package com.aio.platform.domain;

import jakarta.persistence.*;
import java.time.Instant;

/** One answered AI gateway request: token count only (see V25). */
@Entity
@Table(name = "ai_usage_event")
public class AiUsageEvent {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    public String subject;
    public Instant at;
    public long tokens;
}
