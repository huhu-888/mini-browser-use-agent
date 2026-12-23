package com.minibrowser.server.m3.repo;

import com.minibrowser.server.m3.entity.AgentRunEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface AgentRunRepository extends JpaRepository<AgentRunEntity, String> {
    Optional<AgentRunEntity> findByIdAndProjectId(String id, String projectId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from AgentRunEntity r where r.id = :id")
    Optional<AgentRunEntity> findForUpdate(@Param("id") String id);

    List<AgentRunEntity> findByTaskIdOrderByCreatedAtDesc(String taskId, Pageable pageable);

    List<AgentRunEntity> findByStatusNotInAndDeadlineAtLessThanEqual(Collection<String> terminalStatuses, Instant now);

    /**
     * 状态 CAS：只有当前状态在 fromStatuses 内才转移；返回受影响行数。
     * 必须 clearAutomatically，避免同事务内一级缓存读到旧 status/@Version。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("""
            update AgentRunEntity r set r.status = :toStatus, r.version = r.version + 1
            where r.id = :id and r.status in :fromStatuses
            """)
    int casStatus(@Param("id") String id,
                  @Param("fromStatuses") Collection<String> fromStatuses,
                  @Param("toStatus") String toStatus);

    /**
     * stop 的并发仲裁：任意非终态 → STOPPED 只有一次能成功（返回 1）。
     * 其它并发 stop / deadline 扫描 / 循环终态都会在这里输掉。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("""
            update AgentRunEntity r set r.status = 'STOPPED', r.stopReason = :reason, r.version = r.version + 1
            where r.id = :id and r.status not in ('SUCCEEDED', 'FAILED', 'STOPPED')
            """)
    int casStop(@Param("id") String id, @Param("reason") String reason);

    /**
     * 控制权变更 CAS：检查状态 + controlVersion 都匹配，一并写入新状态/新版本。
     * 返回 0 表示状态或版本已被别人推走；调用方刷新后返 409。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("""
            update AgentRunEntity r
               set r.status = :toStatus, r.controlVersion = :newVersion, r.version = r.version + 1
             where r.id = :id and r.status = :expectedStatus and r.controlVersion = :expectedVersion
            """)
    int casControl(@Param("id") String id,
                   @Param("expectedStatus") String expectedStatus,
                   @Param("toStatus") String toStatus,
                   @Param("expectedVersion") int expectedVersion,
                   @Param("newVersion") int newVersion);

    /** confirm reject：状态 WAITING_CONFIRM + controlVersion 匹配时，rejectCount+1 并进入 toStatus。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("""
            update AgentRunEntity r
               set r.status = :toStatus,
                   r.controlVersion = :newVersion,
                   r.rejectCount = r.rejectCount + 1,
                   r.version = r.version + 1
             where r.id = :id and r.status = 'WAITING_CONFIRM' and r.controlVersion = :expectedVersion
            """)
    int casConfirmReject(@Param("id") String id,
                         @Param("toStatus") String toStatus,
                         @Param("expectedVersion") int expectedVersion,
                         @Param("newVersion") int newVersion);

    /**
     * 拿到 M2 会话后起跑：写入 sessionId / controlVersion（镜像 M2 初值）/ startedAt，状态置 RUNNING。
     * 只允许从 CREATED/QUEUED/RUNNING 迁入；返回 0 说明 run 已被 stop 或终态收口，调用方需释放刚创建的会话。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("""
            update AgentRunEntity r
               set r.status = 'RUNNING',
                   r.sessionId = :sessionId,
                   r.controlVersion = :newVersion,
                   r.startedAt = coalesce(r.startedAt, :startedAt),
                   r.version = r.version + 1
             where r.id = :id and r.status in ('CREATED', 'QUEUED', 'RUNNING')
            """)
    int markRunning(@Param("id") String id,
                    @Param("sessionId") String sessionId,
                    @Param("newVersion") int newVersion,
                    @Param("startedAt") Instant startedAt);

    /**
     * 运行循环把 M2 返回的 controlVersion 镜像到 run（只负责镜像，不做状态转移）。
     * 仅在 RUNNING 期间接受更高版本，迟到的观测不得覆盖人工交权结果。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("""
            update AgentRunEntity r set r.controlVersion = :newVersion, r.version = r.version + 1
            where r.id = :id and r.status = 'RUNNING' and r.controlVersion < :newVersion
            """)
    int updateControlVersion(@Param("id") String id, @Param("newVersion") int newVersion);

    /**
     * 单步进度落库（步数 / token / 耗时）。只对非终态生效，终态后不再改动。
     * tokensUsed = inputTokens + outputTokens。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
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
    int updateProgress(@Param("id") String id,
                       @Param("stepsUsed") int stepsUsed,
                       @Param("tokensUsed") long tokensUsed,
                       @Param("inputTokens") long inputTokens,
                       @Param("cachedTokens") long cachedTokens,
                       @Param("outputTokens") long outputTokens,
                       @Param("durationMs") long durationMs);
}
