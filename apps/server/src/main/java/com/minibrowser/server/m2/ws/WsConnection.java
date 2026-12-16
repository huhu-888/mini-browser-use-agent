package com.minibrowser.server.m2.ws;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 一条已建立的画面订阅连接。
 *
 * <p>这个类存在的唯一理由是：**{@code WebSocketSession} 的 {@code sendMessage} 不是线程安全的**，
 * 而本服务会从三个地方同时往同一条连接写——心跳线程（{@code ping}）、帧泵线程（二进制帧）、
 * 状态变更（{@code control} / {@code status} 帧，可能来自任意 HTTP 请求线程）。
 * 不加锁的后果不是"帧乱序"，而是 Tomcat 的 {@code WsRemoteEndpoint} 在并发写时抛
 * {@code IllegalStateException: The remote endpoint was in state [TEXT_PARTIAL_WRITING]}，
 * 然后这条连接就废了，而且日志上看不出来是谁写坏的。
 *
 * <p>锁放在**连接**上而不是全局：一条卡住的连接只该拖住它自己（契约 §2.5
 * "一条慢连接不许拖累其他连接"）。
 *
 * <p><b>帧发送与背压记账的原子性</b>：{@code inflightFrameId} / {@code inflightSinceNanos}
 * 以前分两步写（先记录再发送，失败不回滚），会出现"发送失败但账上仍挂着一帧在途"，
 * 500ms 后被当作丢帧并计入降帧。现在帧的"占位（记录在途）→ 写 socket"在 {@link #sendFrame}
 * 中一次完成：写入失败回滚在途帧号、不计入已发送；槽位已被占用时返回 {@link FrameSendResult#BUSY}
 * 且不改任何状态。
 */
public final class WsConnection {

    private static final Logger log = LoggerFactory.getLogger(WsConnection.class);

    /** 契约 §4 第 2 条：{@code ack} 500ms 未到就算这帧作废，直接发最新一帧。 */
    static final long ACK_TIMEOUT_NANOS = 500_000_000L;

    /** 契约 §4 第 4 条：5 秒一帧都没 ack 就降帧，不主动断开。 */
    static final long DEGRADE_AFTER_NANOS = 5_000_000_000L;

    /**
     * 降帧后的 fps（契约 §4 第 4 条写死的 5，不是可调值）。
     *
     * <p><b>降了就降了，不会自己升回去</b>——恢复要重连。契约没给"什么条件算恢复"，
     * 凭空造一个（比如"连续 10 帧 ack 就升回"）会让降帧在网络抖动时来回抖：
     * 升回去 → 又丢 5 秒 → 再降，客户端看到的画质在 5 和 10 之间反复横跳，
     * 比稳定地慢着更难受。要改这条得先改契约。
     */
    static final int DEGRADED_FPS = 5;

    /** RFC 6455 §5.5 / §7.4.1：控制帧 payload ≤ 125 字节，close code 占 2 字节 → reason ≤ 123 字节。 */
    static final int MAX_CLOSE_REASON_BYTES = 123;

    /** 一帧二进制画面的投递结果。 */
    public enum FrameSendResult {
        /** 已成功写入 socket，并在途帧号已记账。 */
        SENT,
        /** 该连接当前已有一帧在途（或正在发送），本帧不应计入。 */
        BUSY,
        /** 写入失败：连接被标记关闭，在途帧号已回滚，不计已发送。 */
        FAILED
    }

    private final WebSocketSession ws;
    private final String sessionId;
    private final String projectId;
    private final String connectionId;
    private final Object sendLock = new Object();

    private volatile boolean closed;

    /** 心跳：上次发 ping 的时刻、连续未回 pong 的次数。都不续期空闲计时（契约 §5.3 / §6）。 */
    private volatile long lastPingAtNanos;
    private volatile int missedPongs;
    /** 是否已有一个 ping 正在/等待发送（异步心跳路径防止慢连接上任务堆积）。 */
    private final AtomicBoolean pingScheduled = new AtomicBoolean(false);
    /** 是否已经安排了"心跳超时关闭"，避免每个节拍重复提交关闭任务。 */
    private final AtomicBoolean timeoutCloseScheduled = new AtomicBoolean(false);

    /** 背压：正在途中的帧号（-1 = 没有在途帧）与它发出去的时刻。 */
    private final AtomicLong inflightFrameId = new AtomicLong(-1L);
    private volatile long inflightSinceNanos;
    private volatile long lastAckAtNanos;
    private final AtomicBoolean degraded = new AtomicBoolean(false);
    private final AtomicBoolean degradeNotified = new AtomicBoolean(false);
    private final AtomicLong droppedFrames = new AtomicLong();

    WsConnection(WebSocketSession ws, String sessionId, String projectId) {
        this.ws = ws;
        this.sessionId = sessionId;
        this.projectId = projectId;
        this.connectionId = ws.getId();
        long now = System.nanoTime();
        this.lastPingAtNanos = now;
        this.lastAckAtNanos = now;
    }

    public String sessionId() {
        return sessionId;
    }

    public String projectId() {
        return projectId;
    }

    public String connectionId() {
        return connectionId;
    }

    public boolean isClosed() {
        return closed || !ws.isOpen();
    }

    /** 发一条文本帧。失败只标记本连接关闭，不往上抛——一条连接坏了不该影响广播给其他人。 */
    public boolean sendText(String json) {
        return deliver(new TextMessage(json));
    }

    private boolean deliver(WebSocketMessage<?> msg) {
        if (isClosed()) {
            return false;
        }
        synchronized (sendLock) {
            if (closed) {
                return false;
            }
            try {
                ws.sendMessage(msg);
                return true;
            } catch (IOException | RuntimeException ex) {
                // 到这一步连接实际上已经不可用了（对端走了、容器回收了）。不 rethrow：
                // 广播的调用方是帧泵和 HTTP 请求线程，它们没有能力处理"某一条连接写失败"，
                // 抛出去只会把一次广播变成一次 500。
                log.debug("M2 WS {} 写入失败，标记关闭: {}", connectionId, ex.toString());
                closed = true;
                return false;
            }
        }
    }

    /**
     * 原子地"占住在途槽位 → 写一帧二进制"。整段在 {@link #sendLock} 内完成，
     * 与文本帧写入、关闭互斥；与 {@link #markAck} 的交互靠 {@code inflightFrameId} 的 CAS 保证：
     *
     * <ul>
     *   <li>先记录在途帧号再写 socket：客户端收到帧后立刻 ack 时，在途帧号已经可见，ack 不会落空；</li>
     *   <li>写入失败：CAS 回滚在途帧号（只有仍是我们这一帧时才清），不留下"幽灵在途帧"
     *       让 500ms 后误记一次丢帧/误触发降帧；</li>
     *   <li>槽位已被占用（在途帧号 != -1）：不改任何状态直接返回 {@link FrameSendResult#BUSY}。</li>
     * </ul>
     *
     * @param payload   已经包含 13 字节头的完整帧；调用方保证是本连接独占的 buffer
     * @param frameId   本帧号
     * @param nowNanos  发送时刻
     */
    public FrameSendResult sendFrame(ByteBuffer payload, long frameId, long nowNanos) {
        synchronized (sendLock) {
            if (closed) {
                return FrameSendResult.FAILED;
            }
            if (inflightFrameId.get() >= 0L) {
                return FrameSendResult.BUSY;
            }
            inflightSinceNanos = nowNanos;
            inflightFrameId.set(frameId);
            try {
                ws.sendMessage(new BinaryMessage(payload));
                return FrameSendResult.SENT;
            } catch (IOException | RuntimeException ex) {
                log.debug("M2 WS {} 帧 {} 写入失败，标记关闭并回滚在途记账: {}",
                        connectionId, frameId, ex.toString());
                closed = true;
                inflightFrameId.compareAndSet(frameId, -1L);
                return FrameSendResult.FAILED;
            }
        }
    }

    /** 主动关闭。{@code code} 必须取自 {@link WsCloseCode}。 */
    public void close(int code, String reason) {
        synchronized (sendLock) {
            if (closed) {
                return;
            }
            closed = true;
            try {
                // reason 会被浏览器拿到（CloseEvent.reason），所以写人话、不写堆栈。
                // 长度上限 123 字节（RFC 6455），超了整个 close 帧会被对端判为协议错误。
                // 按 UTF-8 字节截断且不切断多字节字符，否则 CloseStatus 构造或对端解码会出错。
                ws.close(new CloseStatus(code, truncateUtf8(reason, MAX_CLOSE_REASON_BYTES)));
            } catch (IOException | RuntimeException ex) {
                log.debug("M2 WS {} 关闭失败: {}", connectionId, ex.toString());
            }
        }
    }

    /**
     * 关掉一条**还没登记进表**的连接。握手被拒时用。
     *
     * <p>为什么单独一个静态方法：握手阶段还没通过校验，连 {@code sessionId} 都不可信，
     * 造一个 {@code WsConnection} 只为了调一次 {@code close}，会让"每条 WsConnection 都对应
     * 一个已授权的会话"这条不变量变成谎话。
     */
    static void closeRaw(WebSocketSession ws, int code, String reason) {
        try {
            ws.close(new CloseStatus(code, truncateUtf8(reason, MAX_CLOSE_REASON_BYTES)));
        } catch (IOException | RuntimeException ex) {
            log.debug("M2 WS 拒绝握手时关闭失败（对端可能已经走了）: {}", ex.toString());
        }
    }

    // ---- 心跳 ----

    long lastPingAtNanos() {
        return lastPingAtNanos;
    }

    void markPingSent(long nowNanos) {
        synchronized (sendLock) {
            this.lastPingAtNanos = nowNanos;
            this.missedPongs++;
        }
    }

    int missedPongs() {
        return missedPongs;
    }

    /** 该连接是否在超时判定上可以安排一次关闭（同一个超时只安排一次）。 */
    boolean tryScheduleTimeoutClose() {
        return timeoutCloseScheduled.compareAndSet(false, true);
    }

    /** 抢占"正在安排一次 ping"的标记；慢连接上任务未完时，后续节拍不会重复提交 ping。 */
    boolean trySchedulePing() {
        return pingScheduled.compareAndSet(false, true);
    }

    /** 撤销"正在发 ping"标记（发送任务结束时调用，无论成功失败）。 */
    void clearPingScheduled() {
        pingScheduled.set(false);
    }

    /** 撤销"已安排心跳超时关闭"标记（任务执行前发现 pong 已回来时调用）。 */
    void clearTimeoutCloseScheduled() {
        timeoutCloseScheduled.set(false);
    }

    /** 收到 {@code pong}：清零未回计数。**注意它不续期会话空闲计时**（契约 §5.3 最后一句）。 */
    void markPongReceived() {
        synchronized (sendLock) {
            this.missedPongs = 0;
            this.timeoutCloseScheduled.set(false);
        }
    }

    // ---- 背压 ----

    /** 这条连接现在能不能接一帧。见契约 §4 第 1、2、4 条。 */
    boolean readyForNextFrame(long nowNanos) {
        long inflight = inflightFrameId.get();
        if (inflight >= 0) {
            if (nowNanos - inflightSinceNanos < ACK_TIMEOUT_NANOS) {
                // 在途且还没超时：这条连接此刻塞不进新帧（契约 §4 第 1 条）。
                // 注意这里是**按连接**算的，所以一条慢连接不会让整个会话停帧。
                return false;
            }
            // 500ms 没 ack：这一帧作废。画面要的是"现在"，不是"补播"——
            // 攒着等它 ack 只会让画面越来越滞后，最后彻底追不上（契约 §4 第 2 条）。
            // 用 CAS 清槽位：若 ack 在超时判定的同时恰好到达并已清槽，这里不能再重复记一次丢帧。
            if (inflightFrameId.compareAndSet(inflight, -1L)) {
                droppedFrames.incrementAndGet();
                maybeDegrade(nowNanos);
            }
        }
        if (degraded.get()) {
            // 降帧之后按 5fps 限速：只靠"丢弃 + 不缓存"是不够的，那会让一条慢连接仍然
            // 每 500ms 收到一整张 80KB 的图并持续丢——带宽白花，画面也没变好。
            return nowNanos - inflightSinceNanos >= 1_000_000_000L / DEGRADED_FPS;
        }
        return true;
    }

    /**
     * 收到 {@code ack}。**只认在途的那一帧**：ack 一个早就被丢弃的 frameId 不能把在途帧清掉，
     * 否则一条网络乱序的连接会把自己的背压彻底解除，回到"服务端狂发、客户端积压"。
     *
     * @return true 表示 ack 命中在途帧
     */
    boolean markAck(long frameId, long nowNanos) {
        if (inflightFrameId.compareAndSet(frameId, -1L)) {
            lastAckAtNanos = nowNanos;
            return true;
        }
        return false;
    }

    /**
     * 5 秒没有任何 ack 成功过 → 降帧。
     *
     * @return true 表示**本次刚刚**降到 5fps，调用方应当推一条 {@code status} 提示。
     *         返回 false 表示早就降过了（或一直很健康），不重复提示。
     */
    boolean maybeDegrade(long nowNanos) {
        if (degraded.get()) {
            return false;
        }
        if (nowNanos - lastAckAtNanos < DEGRADE_AFTER_NANOS) {
            return false;
        }
        return degraded.compareAndSet(false, true);
    }

    boolean isDegraded() {
        return degraded.get();
    }

    /**
     * 取一次"降帧提示"的发送权：**同一条连接只提示一次**。
     *
     * <p>不加这个一次性开关，{@code maybeDegrade} 之后的每一帧都会再推一条 {@code status}，
     * 一条慢连接会把自己的收件箱灌满 status 帧，而这些帧走的还是同一条慢链路——
     * 越提示越慢。
     */
    boolean takeDegradeNotice() {
        return degraded.get() && degradeNotified.compareAndSet(false, true);
    }

    long droppedFrames() {
        return droppedFrames.get();
    }

    /** 空闲计时用：这条连接上最后一次成功 ack 的时刻。仅供日志/排查。 */
    long lastAckAtNanos() {
        return lastAckAtNanos;
    }

    /**
     * 把关闭原因截断到不超过 {@code maxBytes} 个 UTF-8 字节，且只在完整字符边界处截断
     * （RFC 6455：控制帧 payload ≤ 125 字节，close code 占 2 字节，reason ≤ 123 字节）。
     *
     * <p>不能按 Java {@code char} 截断：一个汉字 3 字节、一个 emoji 4 字节（代理对 2 个 char），
     * 按 char 截会既超字节上限、又可能把多字节字符/代理对劈成两半。
     */
    static String truncateUtf8(String s, int maxBytes) {
        if (s == null || s.isEmpty() || maxBytes <= 0) {
            return "";
        }
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return s;
        }
        int end = maxBytes;
        // 回退到某个码点的起始字节：UTF-8 续字节形如 10xxxxxx。
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
            end--;
        }
        return new String(bytes, 0, end, StandardCharsets.UTF_8);
    }
}
