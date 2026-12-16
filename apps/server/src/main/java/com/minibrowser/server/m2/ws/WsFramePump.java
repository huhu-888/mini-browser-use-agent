package com.minibrowser.server.m2.ws;

import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.api.SessionDtos;
import com.minibrowser.server.m2.service.SessionService;
import com.minibrowser.server.m2.worker.WorkerGateway;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 实时画面泵：只有"有人在看"的会话才去 worker 取图，取到一次广播给该会话的所有连接。
 *
 * <h2>为什么是"轮询 worker"而不是"worker 推帧"</h2>
 * Playwright 的 Java 版（1.48）**没有 screencast API**——那是 Node 版的 {@code Page.startScreencast}。
 * Java 绑定的 {@code Page} 只有 {@code screenshot()}，所以帧源只能是"在会话线程上跑截图循环"。
 * 既然帧源本来就是周期性的，把它放在 server 侧用 HTTP 拉，比让 worker 反连 server 少一层
 * 连接管理（worker 反连还要自己处理断线重连、鉴权、背压，而 server 拉只多一次 HTTP 往返）。
 *
 * <h2>代价：会和 act / observe 抢同一条会话线程</h2>
 * worker 里每个会话的 Playwright 操作都排在同一条单线程上（Playwright 的 Page 不是线程安全的）。
 * 一次截图几十毫秒，一次 act 可能几秒——所以**画面会因为 agent 正在动作而卡顿**，这是设计内现象。
 * 反过来（让 act 等帧）会把一次点击的延迟绑到帧率上，那才是不可接受的。
 *
 * <h2>为什么编码只做一次</h2>
 * 契约 §2.5：服务端只编码一次画面，广播给所有连接；背压按连接独立计算。
 * 所以这里取一张图 → 拼一次 13 字节头 → 同一个字节数组发给 N 条连接，
 * 每条连接是否收、收多快，由 {@link WsConnection#readyForNextFrame} 自己决定。
 */
@Component
public class WsFramePump {

    private static final Logger log = LoggerFactory.getLogger(WsFramePump.class);

    private final WsConnectionRegistry registry;
    private final WorkerGateway worker;
    private final SessionService sessions;
    private final int fps;
    private final int frameQuality;
    private final long frameIntervalNanos;

    /** 每个会话同一时刻只允许一次取图在跑，否则慢下来的 worker 会被请求堆死。 */
    private final Map<String, AtomicBoolean> capturing = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> lastCaptureAt = new ConcurrentHashMap<>();

    /**
     * 帧号。**放在 server 侧、按会话计、不随重连重置**（契约 §3.3）。
     *
     * <p>放到 worker 或放进连接里都是错的：前者会让"server 重启后帧号归零"，后者在重连时
     * 直接归零，两者都会让前端缓存的上一段帧和新帧撞号。
     */
    private final Map<String, AtomicLong> frameIds = new ConcurrentHashMap<>();

    private final ExecutorService pool = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "m2-ws-frame-pump");
        t.setDaemon(true);
        return t;
    });

    public WsFramePump(WsConnectionRegistry registry,
                       WorkerGateway worker,
                       SessionService sessions,
                       @Value("${app.m2.ws-fps:10}") int fps,
                       @Value("${app.m2.ws-frame-quality:60}") int frameQuality) {
        this.registry = registry;
        this.worker = worker;
        this.sessions = sessions;
        this.fps = Math.max(1, fps);
        this.frameQuality = frameQuality;
        this.frameIntervalNanos = 1_000_000_000L / this.fps;
    }

    public int fps() {
        return fps;
    }

    /**
     * 调度节拍。**这里只做"要不要取"，不做"取"**：取图是一次阻塞 HTTP（几十毫秒到几秒），
     * 放在调度线程里会连带把心跳和对象清理一起拖住——{@code @EnableScheduling} 默认只有一个线程。
     *
     * <p>节拍 100ms 是"能分辨 10fps"的最小粒度，不是帧率本身；真正的帧率由
     * {@code frameIntervalNanos} 控制。
     */
    @Scheduled(fixedDelayString = "${app.m2.ws-pump-tick-ms:100}")
    public void tick() {
        long now = System.nanoTime();
        for (String sessionId : registry.viewedSessions()) {
            List<WsConnection> ready = new ArrayList<>();
            for (WsConnection conn : registry.connections(sessionId)) {
                if (conn.isClosed()) {
                    registry.unregister(conn);
                    continue;
                }
                if (conn.takeDegradeNotice()) {
                    sendDegradeNotice(sessionId, conn);
                }
                if (conn.readyForNextFrame(now)) {
                    ready.add(conn);
                }
            }
            // 一条都塞不进就别去截图：图是为"现在能画的人"取的，
            // 没人能画的时候取回来只能扔掉，白占 worker 的会话线程。
            if (ready.isEmpty()) {
                continue;
            }
            AtomicLong last = lastCaptureAt.computeIfAbsent(sessionId, k -> new AtomicLong(0));
            if (now - last.get() < frameIntervalNanos) {
                continue;
            }
            AtomicBoolean busy = capturing.computeIfAbsent(sessionId, k -> new AtomicBoolean(false));
            if (!busy.compareAndSet(false, true)) {
                continue;
            }
            last.set(now);
            pool.submit(() -> {
                try {
                    captureAndBroadcast(sessionId, ready);
                } catch (RuntimeException ex) {
                    // 帧泵抛异常 = 整个定时任务被 Spring 记一条 ERROR 然后继续，但下一次节拍
                    // 又是同一个错误。所以这里自己吞掉并降级成 debug：看不到画面有很多正当理由
                    // （页面在导航、会话刚停），不该每条都当事故。
                    log.debug("M2 会话 {} 帧泵异常: {}", sessionId, ex.toString());
                } finally {
                    busy.set(false);
                }
            });
        }
    }

    private void captureAndBroadcast(String sessionId, List<WsConnection> ready) {
        byte[] jpeg;
        try {
            // 复用 /snapshots 的那条通道（worker 的 /screenshot）：帧和存证帧的唯一区别
            // 是"要不要永久保存"，取图的动作是同一个。为帧另开一个 worker 接口，
            // 只会让 worker 上多一份"截图时用哪个 quality、超时多少"的口径。
            jpeg = worker.snapshot(sessionId, frameQuality);
        } catch (WorkerGateway.WorkerUnavailableException ex) {
            // 会话在 worker 上已经没了。不要在这里关连接——那是会话状态机的活，
            // 这里关掉只会让前端看到"莫名其妙断线"，而真正的原因是会话被回收了。
            log.debug("M2 会话 {} 帧泵取图失败: {}", sessionId, ex.toString());
            return;
        }
        if (jpeg == null || jpeg.length == 0) {
            // 页面正在导航 / 渲染超时。发一张空图比不发更糟：前端会把上一帧留住，
            // 而"留住的那一帧"看起来和"卡住了"完全一样。不发，下一次节拍再来。
            return;
        }

        long frameId = frameIds.computeIfAbsent(sessionId, k -> new AtomicLong(0)).incrementAndGet();
        long ts = System.currentTimeMillis();
        ByteBuffer payload = ByteBuffer.wrap(WsProtocol.encodeFrame(frameId, ts, jpeg));

        int sent = 0;
        for (WsConnection conn : ready) {
            // duplicate 是必须的：BinaryMessage 会从同一个 ByteBuffer 读，共享一个实例时
            // 第一个连接读完 position 就到底了，后面的人收到空帧。
            //
            // 记账与发送必须在 WsConnection 的同一把锁里原子完成（见 sendFrame）：
            // SENT → 帧号和发送时刻都已记账；BUSY → 槽位已被占，不改任何状态、不关连接；
            // FAILED → 写入失败，在途帧号已回滚，这里只负责把坏连接摘掉。
            WsConnection.FrameSendResult result =
                    conn.sendFrame(payload.duplicate(), frameId, System.nanoTime());
            if (result == WsConnection.FrameSendResult.SENT) {
                sent++;
            } else if (result == WsConnection.FrameSendResult.FAILED) {
                registry.unregister(conn);
            }
        }
        if (sent > 0 && log.isTraceEnabled()) {
            log.trace("M2 会话 {} 帧 {} 广播给 {} 条连接（{} 字节）", sessionId, frameId, sent, jpeg.length);
        }
    }

    /**
     * 降帧提示（契约 §4 第 4 条）。
     *
     * <p>为什么还要查一次会话状态：{@code status} 帧里的 {@code status} 字段是会话状态，
     * 不是"我降帧了"。写死一个 {@code "READY"} 会在会话正在 STOPPING 时撒谎，
     * 而客户端恰恰可能靠这条帧判断"要不要停止重连"。降帧是罕见事件，一次数据库读不值钱。
     */
    private void sendDegradeNotice(String sessionId, WsConnection conn) {
        String status;
        try {
            SessionDtos.SessionResponse view = sessions.get(conn.projectId(), sessionId);
            status = view.status();
        } catch (ApiException ex) {
            // 会话没了：交给握手/关闭路径处理，这里不发假状态。
            return;
        }
        // 背压状态只属于触发降帧的那一条连接：只发给它本人，绝不广播给同会话的其它观众。
        registry.sendTo(conn, new WsDownlinkFrames.Status(status, null, WsConnection.DEGRADED_FPS));
        log.info("M2 会话 {} 连接 {} 5 秒没有 ack，降到 {}fps", sessionId, conn.connectionId(),
                WsConnection.DEGRADED_FPS);
    }

    @PreDestroy
    void shutdown() {
        // 不 shutdownNow：正在取的那一帧写出去比丢掉好，而且这个池子里没有会永远阻塞的任务
        // （HTTP 客户端自带超时）。等它自然结束即可。
        pool.shutdown();
    }
}
