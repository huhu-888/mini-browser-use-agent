package com.minibrowser.server.m2.domain;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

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
     * 容量检查的串行化点：在"计数 + 插入新会话"之前对项目行加数据库悲观锁
     * （{@code SELECT ... FOR UPDATE}）。同一项目的并发 create 会在这一行上排队，
     * 后到者必须等前一个事务提交（或回滚）后才能读到最新计数，避免两个请求都读到
     * "还剩一个名额"然后一起插入、一起把项目推到上限之上。
     *
     * <p><b>为什么不是 JVM 里的 {@code synchronized}</b>：锁在方法返回时就放了，而事务
     * 还没提交——另一个线程照样读不到尚未提交的新行。行锁由数据库持有到事务结束，
     * 正好覆盖"计数 + 插入"的整个窗口。{@code create} 本身带 {@code @Transactional}，
     * 这里不另开事务。
     *
     * <p>表名/列名来自 {@code schema.sql} 的 {@code projects(id)}（m1 的项目维度表）。
     * 用 native SQL 是因为 {@code projects} 属于 m1 的实体，m2 不依赖它的 Entity 类。
     *
     * <p>项目行不存在时返回 null（没有可锁的行）；正常请求的项目一定由 m1 建过。
     */
    @Query(value = "SELECT id FROM projects WHERE id = :projectId FOR UPDATE", nativeQuery = true)
    String lockProjectForCapacity(@Param("projectId") String projectId);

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
     * 「这个会话还有人在用」的唯一写法：**一条带 {@code status='READY'} 条件的定向 UPDATE**。
     *
     * <p><b>为什么不能写成 {@code repo.save(entity)}</b>：{@code act} 与 {@code createSnapshot}
     * 刻意不加 {@code @Transactional}（中间要等 worker 的 HTTP，包在事务里等于拿一条数据库连接
     * 陪等网络），所以那两个方法里的实体是**游离**的，{@code save} 走的是 {@code merge}
     * → **全字段 UPDATE**。而这两个方法中间隔着一次 worker 调用（几百毫秒到十几秒），
     * 这段窗口里空闲回收完全可能已经把 {@code status} 置成 {@code STOPPING}。
     * 全字段 UPDATE 会把它冲回 {@code READY}、顺手清掉 {@code stop_reason}——
     * 浏览器已经关了，库里却多出一条永远不会更新画面的幽灵会话，调用方随后拿到的是 503
     * 或者一条不动的画面，而日志上写着"动作成功"。{@code control_version} 被并发转让推走时同理。
     *
     * <p>带上 {@code status='READY'} 还有第二个作用：**把"会话还活着"这个判定留在库里**。
     * 在 Java 里判完再写下去，那个判定在写的一刻就已经过期了。
     *
     * <p><b>为什么这里要写 {@code @Transactional} 而 {@link #casControl} 不用</b>：
     * 那两个的调用方（{@code transferControl} / {@code reapIdle}）本身带事务，这里没有——
     * {@code act} / {@code createSnapshot} 都是无事务方法，而 {@code @Modifying} 的批量
     * UPDATE 没有事务会直接抛 {@code TransactionRequiredException}。所以由这个短事务自己兜住：
     * 一条 UPDATE，提交即结束，锁窗口就是这条语句的时间。
     *
     * @return 受影响行数。0 = 会话已不是 READY（被回收 / 正在停止 / 已终态）。
     *         调用方记一条 warn 就够，**不要重试**——动作已经在页面上真执行过了，重试等于再点一次
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("""
            update BrowserSessionEntity b
               set b.lastActiveAt = :now,
                   b.idleSince = :now
             where b.id = :id and b.status = 'READY'
            """)
    int touchActivity(@Param("id") String id, @Param("now") Instant now);

    /**
     * 动作顺带改的 {@code current_url}，**单独一条定向 UPDATE**，理由同 {@link #touchActivity}。
     *
     * <p>为什么不和续期合成一条：{@code out.url()} 可能是 null（点一下没跳转就没有新地址），
     * 而续期每次都要做。合成一条要么多一个 {@code url == null} 的分支，要么在
     * {@code set b.currentUrl = :url} 时把地址冲成 null——后者会让前端地址栏在下次 act 之后
     * 自己清空，而没人会想到是"续期那条 SQL 顺手写的"。
     *
     * @return 受影响行数，语义同 {@link #touchActivity}
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("""
            update BrowserSessionEntity b
               set b.currentUrl = :url
             where b.id = :id and b.status = 'READY'
            """)
    int updateCurrentUrl(@Param("id") String id, @Param("url") String url);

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
