package com.aio.platform.domain;

import jakarta.persistence.*;
import java.time.LocalDate;

/** One user's Claude usage on one UTC day through the AI gateway. Counts only, never content. */
@Entity
@Table(name = "ai_usage")
public class AiUsage {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    public String subject;
    public LocalDate day;
    public long inputTokens;
    public long outputTokens;
    public int requests;

    public long total() { return inputTokens + outputTokens; }
}
