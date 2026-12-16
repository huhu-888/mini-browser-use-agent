package com.minibrowser.server.m2.ws;

import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.api.SessionDtos;
import com.minibrowser.server.m2.domain.BrowserSessionEntity;
import com.minibrowser.server.m2.domain.BrowserSessionRepository;
import com.minibrowser.server.m2.service.SessionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 契约 §5.4 的"人掉线 30 秒自动交还控制权"看门狗。
 *
 * <p>旧实现只在 {@code afterConnectionClosed} 里、且仅当"该会话已无任何 WS 连接"时
 * 才安排一次 30 秒定时器。这漏掉了两类最常见的场景：
 * <ul>
 *   <li>控制权交给 HUMAN 时<b>根本没有 WS 连接</b>（例如 M4/外部调用直接 {@code /transfer-control}，
 *       或者人的 tab 已关闭/从未打开）——没有连接关闭事件，定时器永远不会被安排，
 *       会话会一直卡在 HUMAN，直到 600s 空闲回收；</li>
 *   <li>连接是<b>传输错误</b>断的（{@code handleTransportError} 只 unregister，不安排定时器），
 *       或 WS 心跳超时/发送失败被摘除——同样没人交还控制权。</li>
 * </ul>
 *
 * <p>现在的模型是"<b>只要控制权在 HUMAN 手上且此刻没有该会话的 WS 连接，就开始 30 秒计时</b>"，
 * 与"谁触发的、连接是怎么没的"无关：
 * <ul>
 *   <li>事件驱动：控制权帧把 holder 设为 HUMAN（{@link #onHumanControl}）、
 *       某条连接被移除（{@link #onConnectionRemoved}）只做轻量登记；</li>
 *   <li>周期性 {@link #sweep(long)}（由 {@link WsFrameHandler} 的定时线程每 250ms 驱动）：
 *       处理登记 → 到点的会话调用 {@link SessionService#releaseControlIfHuman} →
 *       成功后广播 {@code control{reason: "timeout_auto_release"}}，并兜底扫描所有 READY 会话，
 *       把"HUMAN 且无观众、却还没被计时"的也纳入计时（覆盖重启、外部改库等漏事件场景）；</li>
 *   <li>观众重新连上（{@link #onConnectionAdded}）：取消该会话的计时（刷新页面不算掉线）。</li>
 * </ul>
 *
 * <p>线程安全：登记集合与计时表都是并发容器；真正的"到点释放"只由 sweep 线程发起，
 * 通过 {@code absent.remove(sid, absence)} 保证同一段掉线只释放一次。释放本身是数据库 CAS
 * （{@link SessionService#releaseControlIfHuman}），即便与用户的重新接管并发也只有一个成功。
 */
public class HumanControlWatchdog {

    private static final Logger log = LoggerFactory.getLogger(HumanControlWatchdog.class);

    /** 契约 §5.4 写死的 30 秒，不是可调值。 */
    static final long GRACE_NANOS = TimeUnit.SECONDS.toNanos(30);

    static final String AUTO_RELEASE_REASON = "timeout_auto_release";

    /** 有控制权刚交给 HUMAN 的会话，等下一次 sweep 核对后开始计时。 */
    private final Set<String> humanPending = ConcurrentHashMap.newKeySet();
    /** 有连接被移除的会话，等下一次 sweep 核对观众数。 */
    private final Set<String> removedPending = ConcurrentHashMap.newKeySet();
    /** sessionId → 掉线计时（控制权在 HUMAN 且无观众的那一刻开始）。 */
    private final ConcurrentHashMap<String, Absence> absent = new ConcurrentHashMap<>();

    private final SessionService sessions;
    private final WsConnectionRegistry registry;
    private final BrowserSessionRepository repository;
    private final long graceNanos;

    public HumanControlWatchdog(SessionService sessions,
                                WsConnectionRegistry registry,
                                BrowserSessionRepository repository) {
        this(sessions, registry, repository, GRACE_NANOS);
    }

    HumanControlWatchdog(SessionService sessions,
                         WsConnectionRegistry registry,
                         BrowserSessionRepository repository,
                         long graceNanos) {
        this.sessions = sessions;
        this.registry = registry;
        this.repository = repository;
        this.graceNanos = graceNanos;
    }

    private record Absence(String projectId, long sinceNanos) {
    }

    // ------------------------------------------------------------------ 事件登记（任意线程，轻量）

    /** 一条控制权帧把 holder 设成了 HUMAN（不管当时有没有连接）。 */
    public void onHumanControl(String sessionId) {
        if (sessionId != null) {
            humanPending.add(sessionId);
        }
    }

    /** 一条连接被登记（或重新连上）：刷新窗口内不算掉线，取消该会话的掉线计时。 */
    public void onConnectionAdded(String sessionId) {
        if (sessionId == null) {
            return;
        }
        absent.remove(sessionId);
        humanPending.remove(sessionId);
        removedPending.remove(sessionId);
    }

    /** 一条连接被真正移除（正常关闭、传输错误、心跳超时、发送失败摘除都会走到这里）。 */
    public void onConnectionRemoved(WsConnection conn) {
        if (conn != null) {
            removedPending.add(conn.sessionId());
        }
    }

    // ------------------------------------------------------------------ 周期对账

    /** 当前在计时的会话数，给测试与排查用。 */
    int tracking() {
        return absent.size();
    }

    public void sweep() {
        sweep(System.nanoTime());
    }

    /**
     * 一次对账。只由单一定时线程（或测试）调用。
     *
     * @param nowNanos {@link System#nanoTime()} 口径
     */
    public void sweep(long nowNanos) {
        // 1) 控制权刚交给 HUMAN 的会话
        for (String sessionId : List.copyOf(humanPending)) {
            humanPending.remove(sessionId);
            if (registry.count(sessionId) > 0) {
                continue;
            }
            try {
                repository.findById(sessionId).ifPresent(e -> {
                    if ("HUMAN".equals(e.getControlHolder()) && "READY".equals(e.getStatus())) {
                        absent.putIfAbsent(sessionId, new Absence(e.getProjectId(), nowNanos));
                    }
                });
            } catch (RuntimeException ex) {
                humanPending.add(sessionId);
                log.debug("M2 会话 {} 看门狗核对控制权失败: {}", sessionId, ex.toString());
            }
        }

        // 2) 连接被移除的会话：确认观众已归零且控制权仍在 HUMAN 才开始计时
        for (String sessionId : List.copyOf(removedPending)) {
            removedPending.remove(sessionId);
            if (registry.count(sessionId) > 0) {
                continue;
            }
            try {
                repository.findById(sessionId).ifPresent(e -> {
                    if ("HUMAN".equals(e.getControlHolder()) && "READY".equals(e.getStatus())) {
                        absent.putIfAbsent(sessionId, new Absence(e.getProjectId(), nowNanos));
                    }
                });
            } catch (RuntimeException ex) {
                removedPending.add(sessionId);
                log.debug("M2 会话 {} 看门狗核对控制权失败: {}", sessionId, ex.toString());
            }
        }

        // 3) 到点释放
        java.util.Set<String> releasedThisTick = new java.util.HashSet<>();
        for (String sessionId : List.copyOf(absent.keySet())) {
            Absence a = absent.get(sessionId);
            if (a == null) {
                continue;
            }
            if (registry.count(sessionId) > 0) {
                absent.remove(sessionId, a);
                continue;
            }
            if (nowNanos - a.sinceNanos() < graceNanos) {
                continue;
            }
            // 先摘掉计时再尝试释放：同一段掉线只释放/广播一次
            if (!absent.remove(sessionId, a)) {
                continue;
            }
            try {
                boolean released = sessions.releaseControlIfHuman(sessionId, a.projectId(), AUTO_RELEASE_REASON);
                if (released) {
                    releasedThisTick.add(sessionId);
                    log.info("M2 会话 {} 人已掉线 {}s，控制权交还 AGENT", sessionId,
                            TimeUnit.NANOSECONDS.toSeconds(graceNanos));
                    broadcastControl(sessionId, a.projectId());
                }
            } catch (RuntimeException ex) {
                // 释放失败（数据库暂时不可用等）：保留原计时起点，下一拍重试
                absent.putIfAbsent(sessionId, a);
                log.debug("M2 会话 {} 控制权自动交还失败: {}", sessionId, ex.toString());
            }
        }

        // 4) 兜底对账：READY 且 holder==HUMAN 但没有观众的会话，即便漏了事件也要开始计时
        try {
            List<BrowserSessionEntity> ready = repository.findByStatusIn(List.of("READY"));
            if (ready != null) {
                for (BrowserSessionEntity e : ready) {
                    if (e == null || !"HUMAN".equals(e.getControlHolder())) {
                        continue;
                    }
                    // 本拍刚释放成功的会话不再加回计时：释放与兜底查询之间可能存在读到旧 holder 的窗口
                    if (releasedThisTick.contains(e.getId())) {
                        continue;
                    }
                    if (registry.count(e.getId()) > 0) {
                        continue;
                    }
                    absent.putIfAbsent(e.getId(), new Absence(e.getProjectId(), nowNanos));
                }
            }
        } catch (RuntimeException ex) {
            log.debug("M2 控制权看门狗兜底扫描失败: {}", ex.toString());
        }
    }

    /**
     * 释放成功后广播一条 {@code control} 帧（契约 §5.4：{@code control{reason:"timeout_auto_release"}}）。
     * 释放时通常已经没有观众，广播是空操作；但若恰好在这瞬间有连接回来，它也能立刻拿到新 holder/version。
     */
    private void broadcastControl(String sessionId, String projectId) {
        try {
            SessionDtos.SessionResponse view = sessions.get(projectId, sessionId);
            SessionDtos.Control c = view.control();
            registry.broadcast(sessionId,
                    new WsDownlinkFrames.Control(c.holder(), c.version(), c.changedAt(), AUTO_RELEASE_REASON));
        } catch (ApiException ex) {
            log.debug("M2 会话 {} 自动交还后推 control 帧失败: {}", sessionId, ex.getCode());
        } catch (RuntimeException ex) {
            log.debug("M2 会话 {} 自动交还后推 control 帧失败: {}", sessionId, ex.toString());
        }
    }
}
