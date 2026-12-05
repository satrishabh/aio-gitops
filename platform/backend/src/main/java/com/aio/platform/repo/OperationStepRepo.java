package com.aio.platform.repo;

import com.aio.platform.domain.OperationStep;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface OperationStepRepo extends JpaRepository<OperationStep, Long> {
    List<OperationStep> findByOperationIdOrderByPositionAsc(Long operationId);
}
