package com.minibrowser.server.m2.service;

import com.minibrowser.server.m2.domain.BrowserSessionEntity;
import com.minibrowser.server.m2.domain.BrowserSessionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/**
 * 空闲会话回收：把「没人动过、且已经超过自己的 idleTimeoutSeconds」的会话关掉。
 *
 * <p><b>为什么必须有这个类</b>：契约已经替我们承诺了两件事——
 * {@code ws/v0.1.md} §2.4 的 {@code close(4404)}「会话不存在，或已被空闲回收」，
 * 以及 §6 那整张「什么算活跃」的表。代码里没有回收任务，这两条就是空话：
 * 调用方会按「600 秒后会话该没了」来设计重连与重试，而实际浏览器永远活着。
 *
 * <p>不只是文档对不上。worker 的容量是 {@code app.m2.max-sessions}（默认 4），
 * 会话不释放的直接后果是第 5 个 {@code POST /sessions} 返回 429 ——
 * 而演示现场看到的是「系统坏了」，不是「有 4 个 tab 忘关了」。
 *
 * <p><b>为什么在 server 侧扫库，而不是让 worker 自己超时自杀</b>：worker 不知道
 * {@code idleTimeoutSeconds}（那是业务配置，每行可配），也不该知道——它只负责
 * "按指令开/关浏览器"。让它自己判超时，等于把会话状态机拆成两半，
 * 而 M2 的状态机只有一个权威副本。
 *
 * <p><b>为什么是 30 秒一轮</b>：契约允许的最小阈值是 60 秒（{@code validate} 里卡死），
 * 30 秒的粒度意味着最坏情况多活半分钟，对「演示时一个忘关的 tab」来说完全够用。
 * 再密就是拿数据库查询换几秒精度，不值。
 *
 * <p><b>为什么异常必须自己吞</b>：{@code @Scheduled} 的方法抛异常，Spring 只记日志、
 * 继续下一次调度，但堆栈会一路冒到默认处理器。收不到某个会话不是故障——
 * 下一轮再来就是；真正会盖住问题的，是每分钟一大段堆栈。
 */
@Component
public class SessionReaper {

    private static final Logger log = LoggerFactory.getLogger(SessionReaper.class);

    private final BrowserSessionRepository repo;
    private final SessionService sessions;

    public SessionReaper(BrowserSessionRepository repo, SessionService sessions) {
        this.repo = repo;
        this.sessions = sessions;
    }

    /**
     * 扫一轮。**本方法故意不加 {@code @Transactional}**：
     * 一个会话一个事务（在 {@link SessionService#reapIdle} 里），
     * 这样某一条回收失败只回滚它自己，不会把同一轮里已经收掉的那几个一起撤回去。
     *
     * <p>回收动作会调 worker（关浏览器），是慢操作（秒级）。它绝不能进一个包住整批的事务：
     * 那等于握着一条数据库连接等 N 次 HTTP，会话一多连接池先耗光。
     */
    @Scheduled(
            initialDelayString = "${app.m2.reaper.initial-delay-ms:60000}",
            fixedDelayString = "${app.m2.reaper.interval-ms:30000}")
    public void reapIdleSessions() {
        List<BrowserSessionEntity> candidates;
        try {
            candidates = repo.findIdleCandidates(Instant.now());
        } catch (RuntimeException e) {
            log.warn("M2 空闲回收扫描失败，下一轮重试: {}", e.toString());
            return;
        }
        if (!candidates.isEmpty()) {
            Instant now = Instant.now();
            int reaped = 0;
            int skipped = 0;
            for (BrowserSessionEntity e : candidates) {
                // 两个判断分工：SQL 给"READY 且 idle_since 早于现在"的候选（能走索引），
                // 这里按每行自己的阈值精判。阈值是每行可配的，所以只能逐行算。
                if (!isExpired(e, now)) {
                    continue;
                }
                try {
                    if (sessions.reapIdle(e.getId())) {
                        reaped++;
                    } else {
                        // 抢占失败：用户刚好点了停止，或另一个实例先扫到了；或者 worker 未确认关闭，
                        // 会话保持 STOPPING 等第二轮重试。正常竞争/可重试状态，不是错误。
                        skipped++;
                    }
                } catch (RuntimeException ex) {
                    // 单条失败不连累其他：这一条下轮再来，其余照常回收。
                    log.warn("M2 会话 {} 空闲回收失败，下一轮重试: {}", e.getId(), ex.toString());
                }
            }

            // 只在真的有动作时打 INFO：每 30 秒一条「什么都没做」会把有用的日志淹掉
            // （和 ObjectStoreJanitor 同一个取舍）。
            if (reaped > 0 || skipped > 0) {
                log.info("M2 空闲回收完成：回收 {} 个，抢占失败 {} 个（候选 {} 个）", reaped, skipped, candidates.size());
            }
        }

        // 第二轮：上一轮停在 STOPPING 的会话重试收尾。
        // 为什么必须有：completeStop 在 worker 未确认关闭时故意不写 STOPPED（否则就是
        // 假终态 + 幽灵浏览器），状态保持 STOPPING 提交；而 findIdleCandidates 只扫 READY，
        // 它们不会再次出现在第一轮候选里。没有这一轮，worker 一恢复这些会话也永远卡在
        // STOPPING 占着容量额度。retryStop 只在状态仍为 STOPPING 时执行，幂等。
        // 注意第一轮的 `candidates.isEmpty()` 不能提前 return，否则没空闲候选时永远不会重试。
        List<BrowserSessionEntity> stopping;
        try {
            stopping = repo.findByStatusIn(List.of("STOPPING"));
        } catch (RuntimeException e) {
            log.warn("M2 STOPPING 会话扫描失败，下一轮重试: {}", e.toString());
            return;
        }
        if (stopping == null || stopping.isEmpty()) {
            return;
        }
        int retried = 0;
        for (BrowserSessionEntity e : stopping) {
            try {
                if (sessions.retryStop(e.getId())) {
                    retried++;
                }
            } catch (RuntimeException ex) {
                // 单条失败不连累其他，下一轮再来。
                log.warn("M2 会话 {} STOPPING 重试收尾失败，下一轮重试: {}", e.getId(), ex.toString());
            }
        }
        if (retried > 0) {
            log.info("M2 STOPPING 会话重试收尾完成：{} 个（候选 {} 个）", retried, stopping.size());
        }
    }

    /**
     * 到期判据：{@code idleSince + idleTimeoutSeconds < now}。
     *
     * <p>用严格小于，边界那一刻不算过期——和契约里"600 秒后回收"的措辞对齐：
     * 第 600.000 秒还在窗口内，601 秒才收。
     *
     * <p>{@code idleSince} 为空时**一律不回收**。这个字段从建会话那一刻就写，
     * 理论上不会是 null；但如果真有存量脏数据，宁可漏收一个，也不要因为一次 null
     * 比较把整轮扫描炸掉（这行代码每 30 秒跑一次）。
     */
    static boolean isExpired(BrowserSessionEntity e, Instant now) {
        Instant since = e.getIdleSince();
        if (since == null) {
            return false;
        }
        return since.plusSeconds(e.getIdleTimeoutSeconds()).isBefore(now);
    }
}
