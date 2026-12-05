package com.aio.platform.repo;

import com.aio.platform.domain.Operation;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface OperationRepo extends JpaRepository<Operation, Long> {
    Optional<Operation> findFirstByProjectIdAndTypeOrderByIdDesc(Long projectId, String type);

    /** Scheduled retries of this type that are due, and RUNNING ones whose lease passed (their pod stopped). */
    @Query("""
        select o from Operation o
        where o.type = :type
          and ((o.status = 'RETRY_SCHEDULED' and o.nextAttemptAt <= :now)
            or (o.status = 'RUNNING' and o.leaseUntil < :now))
        order by o.id
        """)
    List<Operation> findDue(@Param("type") String type, @Param("now") Instant now, Pageable page);

    /** Unfinished operations of a type for a resource name (e.g. a pending project deletion). */
    @Query("""
        select o from Operation o
        where o.type = :type and o.resourceName = :name and o.status <> 'SUCCEEDED'
        order by o.id
        """)
    List<Operation> findUnfinished(@Param("type") String type, @Param("name") String name);

    List<Operation> findByTypeAndStatusNotOrderByIdDesc(String type, String status);

    List<Operation> findTop20ByTypeOrderByIdDesc(String type);

    /**
     * Claims a due operation for one attempt. Conditional on the version that was read, so of two workers (or a
     * worker and a manual retry) only one gets it. Returns 1 when claimed.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("""
        update Operation o
        set o.status = 'RUNNING', o.leaseUntil = :lease, o.attempts = o.attempts + 1,
            o.version = o.version + 1, o.updatedAt = :now
        where o.id = :id and o.version = :version
          and ((o.status = 'RETRY_SCHEDULED' and o.nextAttemptAt <= :now)
            or (o.status = 'RUNNING' and o.leaseUntil < :now))
        """)
    int claim(@Param("id") Long id, @Param("version") long version, @Param("now") Instant now, @Param("lease") Instant lease);
}
