package com.aio.platform.ai;

import com.aio.platform.domain.AiUsageEvent;
import com.aio.platform.repo.AiUsageEventRepo;
import java.time.Instant;
import org.springframework.stereotype.Component;

@Component
public class JpaUsageLedger implements UsageLedger {
    private final AiUsageEventRepo repo;
    public JpaUsageLedger(AiUsageEventRepo repo) { this.repo = repo; }

    @Override public void add(String subject, Instant at, long tokens) {
        AiUsageEvent e = new AiUsageEvent(); e.subject = subject; e.at = at; e.tokens = tokens; repo.save(e);
    }
    @Override public long sumSince(String subject, Instant since) { return repo.sumSince(subject, since); }
    @Override public Instant firstSince(String subject, Instant since) { return repo.firstSince(subject, since); }
    @Override public int pruneBefore(Instant before) { return repo.deleteBefore(before); }
}
