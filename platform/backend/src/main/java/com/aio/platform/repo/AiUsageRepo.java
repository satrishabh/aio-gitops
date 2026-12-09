package com.aio.platform.repo;

import com.aio.platform.domain.AiUsage;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AiUsageRepo extends JpaRepository<AiUsage, Long> {
    Optional<AiUsage> findBySubjectAndDay(String subject, LocalDate day);
}
