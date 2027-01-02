package com.minibrowser.server.m3.repo;
import com.minibrowser.server.m3.entity.AgentRunEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.*;

public interface AgentRunRepository extends JpaRepository<AgentRunEntity, String> {
    Optional<AgentRunEntity> findByIdAndProjectId(String id, String projectId);
    @Query("""
            select case when count(e) = 1 then max(e.seq) else null end from AgentRunEventEntity e
             where e.runId = :id and e.type = 'confirm.request'
               and e.seq > (select coalesce(max(t.seq), 0) from AgentRunEventEntity t
                             where t.runId = :id and t.type in
                                   ('confirm.resolved', 'human.takeover', 'human.return', 'run.finished'))
               and exists (select r.id from AgentRunEntity r where r.id = :id and r.status = 'WAITING_CONFIRM')
            """)
    Integer pendingConfirmSeq(@Param("id") String id);
    @Query("""
            select coalesce(e.payload, '{}') from AgentRunEventEntity e
             where e.runId = :id and e.seq = :seq and e.type = 'confirm.request'
            """)
    Optional<String> confirmPayload(@Param("id") String id, @Param("seq") int seq);
    @Lock(LockModeType.PESSIMISTIC_WRITE) @Query("select r from AgentRunEntity r where r.id = :id")
    Optional<AgentRunEntity> findForUpdate(@Param("id") String id);
    List<AgentRunEntity> findByTaskIdOrderByCreatedAtDesc(String taskId, Pageable pageable);
    List<AgentRunEntity> findByStatusNotInAndDeadlineAtLessThanEqual(Collection<String> terminalStatuses, Instant now);
    // 状态 CAS：只有当前状态在 fromStatuses 内才转移；返回受影响行数。
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("""
            update AgentRunEntity r set r.status = :toStatus, r.version = r.version + 1
            where r.id = :id and r.status in :fromStatuses
            """)
    int casStatus(@Param("id") String id, @Param("fromStatuses") Collection<String> fromStatuses, @Param("toStatus") String toStatus);
    // 成功只允许从运行中转入，截止条件与状态更新在同一条 SQL 中完成。
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("""
            update AgentRunEntity r set r.status = 'SUCCEEDED', r.version = r.version + 1
             where r.id = :id and r.status = 'RUNNING'
               and (r.deadlineAt is null or (r.deadlineAt > :now and r.deadlineAt > CURRENT_TIMESTAMP))
            """)
    int casSucceedBeforeDeadline(@Param("id") String id, @Param("now") Instant now);
    // 的并发仲裁：任意非终态 → STOPPED 只有一次能成功（返回 1）。
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("""
            update AgentRunEntity r set r.status = 'STOPPED', r.stopReason = :reason, r.version = r.version + 1
            where r.id = :id and r.status not in ('SUCCEEDED', 'FAILED', 'STOPPED')
            """)
    int casStop(@Param("id") String id, @Param("reason") String reason);
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("""
            update AgentRunEntity r
               set r.status = :toStatus, r.controlVersion = :newVersion, r.version = r.version + 1
             where r.id = :id and r.status = :expectedStatus and r.controlVersion = :expectedVersion
            """)
    int casControl(@Param("id") String id, @Param("expectedStatus") String expectedStatus, @Param("toStatus") String toStatus,
                   @Param("expectedVersion") int expectedVersion, @Param("newVersion") int newVersion);
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("""
            update AgentRunEntity r set r.controlVersion = :fresh, r.version = r.version + 1
             where r.id = :id and r.projectId = :projectId and r.sessionId = :sessionId
               and r.status = :status and r.status in ('WAITING_HUMAN', 'WAITING_CONFIRM')
               and r.controlVersion = :mirror and r.controlVersion < :fresh
            """)
    int alignWaitingControl(@Param("id") String id, @Param("projectId") String projectId,
                            @Param("sessionId") String sessionId, @Param("status") String status,
                            @Param("mirror") int mirror, @Param("fresh") int fresh);
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("""
            update AgentRunEntity r
               set r.status = :toStatus,
                   r.controlVersion = :newVersion,
                   r.rejectCount = r.rejectCount + 1,
                   r.version = r.version + 1
             where r.id = :id and r.status = 'WAITING_CONFIRM' and r.controlVersion = :expectedVersion
            """)
    int casConfirmReject(@Param("id") String id, @Param("toStatus") String toStatus,
                         @Param("expectedVersion") int expectedVersion, @Param("newVersion") int newVersion);
    // 只允许从 CREATED/QUEUED/RUNNING 迁入；返回 0 说明 run 已被 stop 或终态收口，调用方需释放刚创建的会话。
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("""
            update AgentRunEntity r
               set r.status = 'RUNNING',
                   r.sessionId = :sessionId,
                   r.controlVersion = :newVersion,
                   r.startedAt = coalesce(r.startedAt, :startedAt),
                   r.version = r.version + 1
             where r.id = :id and r.status in ('CREATED', 'QUEUED', 'RUNNING')
            """)
    int markRunning(@Param("id") String id, @Param("sessionId") String sessionId, @Param("newVersion") int newVersion,
                    @Param("startedAt") Instant startedAt);
    // 仅在 RUNNING 期间接受更高版本，迟到的观测不得覆盖人工交权结果。
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("""
            update AgentRunEntity r set r.controlVersion = :newVersion, r.version = r.version + 1
            where r.id = :id and r.status = 'RUNNING' and r.controlVersion < :newVersion
            """)
    int updateControlVersion(@Param("id") String id, @Param("newVersion") int newVersion);
    // 只对非终态生效，终态后不再改动。
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("""
            update AgentRunEntity r
               set r.stepsUsed = :stepsUsed,
                   r.tokensUsed = :tokensUsed,
                   r.inputTokens = :inputTokens,
                   r.cachedTokens = :cachedTokens,
                   r.outputTokens = :outputTokens,
                   r.durationMs = :durationMs,
                   r.version = r.version + 1
             where r.id = :id and r.status not in ('SUCCEEDED', 'FAILED', 'STOPPED')
            """)
    int updateProgress(@Param("id") String id, @Param("stepsUsed") int stepsUsed, @Param("tokensUsed") long tokensUsed,
                       @Param("inputTokens") long inputTokens, @Param("cachedTokens") long cachedTokens,
                       @Param("outputTokens") long outputTokens, @Param("durationMs") long durationMs);
}
