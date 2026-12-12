package com.minibrowser.server.m2.domain;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * browser_session 的读写口。
 *
 * <p>列表查询一律带 projectId：分页列表按项目过滤是最自然的，也不会因为漏写一个
 * "记得判断"就漏数据。
 *
 * <p>但**单条查询不用 {@code findByIdAndProjectId}**，用 {@code findById} 再比对归属。
 * 原因见 {@code SessionService.load}：契约要求越权返 403 而不是 404，一条查完的 SQL
 * 分不出这两种情况，只能一起返 404。
 */
public interface BrowserSessionRepository extends JpaRepository<BrowserSessionEntity, String> {

    Optional<BrowserSessionEntity> findByIdAndProjectId(String id, String projectId);

    Page<BrowserSessionEntity> findByProjectId(String projectId, Pageable pageable);

    Page<BrowserSessionEntity> findByProjectIdAndStatus(String projectId, String status, Pageable pageable);

    /** 容量判断用：CREATING / READY / STOPPING 都占着 worker，只有终态才释放。 */
    long countByStatusIn(Collection<String> statuses);

    /**
     * 按状态捞一批。**只有一个调用方**：启动时的录像恢复扫描
     * （{@code RecordingService.recover}），它要找出"录像还挂在 RECORDING"的行。
     *
     * <p>不加 {@code Pageable}：这一批的规模天然被 {@code max-sessions} 和"30 天留存期"框住，
     * 分页只会让调用方多写一层循环，而漏掉一页的后果正是"某些录像永远停在正在录"。
     */
    List<BrowserSessionEntity> findByStatusIn(Collection<String> statuses);

    /**
     * 控制权的 CAS 转让。**必须是一条 SQL**，不能在 Java 里"读出来比一下再写回去"。
     *
     * <p>那个写法在两个请求同时到达时会双双通过检查（都读到 version=3），
     * 然后各自把版本写成本地算出来的 4——两个人同时认为拿到了控制权，而库里只有一个 4。
     * 浏览器上就会出现"agent 和人在同一个页面里抢鼠标"，且日志上两条都写着"成功"。
     *
     * <p>{@code clearAutomatically} 是必须的：这是 bulk update，绕过了持久化上下文，
     * 不清的话同一个事务里 {@code findById} 会拿回更新前那个对象，
     * 表现为"CAS 成功了，返回的 version 还是旧的"。
     *
     * @return 受影响行数。0 表示版本已被别人推走 → 调用方返 409，不重试
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update BrowserSessionEntity b
               set b.controlHolder = :holder,
                   b.controlVersion = b.controlVersion + 1,
                   b.controlChangedAt = :changedAt
             where b.id = :id and b.controlVersion = :expectedVersion
            """)
    int casControl(@Param("id") String id,
                   @Param("expectedVersion") int expectedVersion,
                   @Param("holder") String holder,
                   @Param("changedAt") Instant changedAt);

    /**
     * 空闲回收的候选扫描：**状态对、且"看起来已经不动了"**。真正到期没到期由 Java 判。
     *
     * <p><b>为什么不把 {@code idle_since < now() - idle_timeout_seconds} 写进 SQL</b>：
     * {@code idle_timeout_seconds} 是**每行可配**的（60~3600，见 {@code SessionService.validate}），
     * PostgreSQL 得写成 {@code idle_since < now() - (idle_timeout_seconds * interval '1 second')}。
     * 那是 PG 方言：单测不连 PG，换库就炸；而且它把一个纯业务判据藏进了字符串里，
     * 改阈值的人只看 Java 会漏掉这行。这里退一步——SQL 只做"READY 且 idle_since 早于现在"，
     * 逐行比 {@code idleSince.plusSeconds(timeout)} 放在 {@code SessionReaper} 里，
     * 语义一模一样，还能吃到 {@code idx_bs_reclaim (status, idle_since)} 的索引前缀。
     *
     * <p>规模天然有界：READY 的行数被 {@code app.m2.max-sessions}（默认 4）框住，
     * 不存在"扫全表再过滤"的问题。
     */
    @Query("""
            select b from BrowserSessionEntity b
             where b.status = 'READY'
               and b.idleSince is not null
               and b.idleSince < :now
            """)
    List<BrowserSessionEntity> findIdleCandidates(@Param("now") Instant now);

    /**
     * 空闲回收的抢占：READY → STOPPING。**必须是一条带 {@code status='READY'} 条件的 SQL**。
     *
     * <p>这是 reaper 与 {@code POST /stop} 之间唯一的仲裁点。写成"先查后改"，两边都会
     * 认为自己赢了：reaper 正在关浏览器，用户同时点了停止，结果两次 {@code worker.stop}、
     * 两条 {@code status} 广播、录像清单写两遍。清单覆盖是幂等的，广播不是——
     * 前端会收到两次"已结束"，而第二次到达时它已经开始重连了。
     *
     * <p>和 {@link #casControl} 一样必须 {@code clearAutomatically}：bulk update 绕过
     * 持久化上下文，不清的话紧跟着的 {@code findById} 会拿回抢占之前那个对象，
     * 表现为"抢到了，但读出来还是 READY"，然后照着 READY 的分支继续跑。
     *
     * @return 1 = 这次由我负责关；0 = 别人先抢到了（用户点了停止、或另一个实例先扫到），
     *         调用方直接跳过，不重试
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update BrowserSessionEntity b
               set b.status = 'STOPPING',
                   b.stopReason = :reason
             where b.id = :id and b.status = 'READY'
            """)
    int casClaimStop(@Param("id") String id, @Param("reason") String reason);
}
