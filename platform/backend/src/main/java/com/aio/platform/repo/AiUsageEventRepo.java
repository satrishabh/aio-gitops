package com.aio.platform.repo;

import com.aio.platform.domain.AiUsageEvent;
import java.time.Instant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

public interface AiUsageEventRepo extends JpaRepository<AiUsageEvent, Long> {
    @Query("select coalesce(sum(e.tokens), 0) from AiUsageEvent e where e.subject = ?1 and e.at > ?2")
    long sumSince(String subject, Instant since);

    @Query("select min(e.at) from AiUsageEvent e where e.subject = ?1 and e.at > ?2")
    Instant firstSince(String subject, Instant since);

    @Modifying @Transactional
    @Query("delete from AiUsageEvent e where e.at < ?1")
    int deleteBefore(Instant before);

    @Modifying @Transactional
    @Query("delete from AiUsageEvent e where e.subject = ?1")
    int deleteBySubject(String subject);
}
