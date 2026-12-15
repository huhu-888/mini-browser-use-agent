package com.minibrowser.server.m6.eval;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;

public interface EvalRunRepository extends JpaRepository<EvalRunEntity, String> {

    List<EvalRunEntity> findByProjectIdOrderByCreatedAtDesc(String projectId);

    /** worker / cancel 互斥更新同一条批次行，避免取消与结果落库互相覆盖。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from EvalRunEntity r where r.id = :id")
    Optional<EvalRunEntity> findByIdForUpdate(@Param("id") String id);
}
