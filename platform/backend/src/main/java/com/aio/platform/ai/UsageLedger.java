package com.aio.platform.ai;

import java.time.Instant;

/** Token counts per answered request, for rolling allowances. Counts only, never content. */
public interface UsageLedger {
    void add(String subject, Instant at, long tokens);
    long sumSince(String subject, Instant since);
    /** The earliest request after `since`, or null. */
    Instant firstSince(String subject, Instant since);
    int pruneBefore(Instant before);
}
