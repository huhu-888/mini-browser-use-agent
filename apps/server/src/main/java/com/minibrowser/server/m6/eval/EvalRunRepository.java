package com.minibrowser.server.m6.eval;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface EvalRunRepository extends JpaRepository<EvalRunEntity, String> {

    List<EvalRunEntity> findByProjectIdOrderByCreatedAtDesc(String projectId);

    /** 启动恢复：上次进程退出时尚未到达终态的批次（QUEUED 待执行 / RUNNING 断点续跑）。 */
    List<EvalRunEntity> findByStatusInOrderByCreatedAtAsc(Collection<String> statuses);

    /** worker / cancel 互斥更新同一条批次行，避免取消与结果落库互相覆盖。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from EvalRunEntity r where r.id = :id")
    Optional<EvalRunEntity> findByIdForUpdate(@Param("id") String id);
}
