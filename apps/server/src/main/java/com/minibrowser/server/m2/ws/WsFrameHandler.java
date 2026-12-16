package com.minibrowser.server.m2.ws;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.api.SessionDtos;
import com.minibrowser.server.m2.domain.BrowserSessionRepository;
import com.minibrowser.server.m2.worker.WorkerGateway;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * {@code GET /ws/sessions/{sessionId}/frames?ticket=...} 的握手与文本帧处理。
 *
 * <h2>握手为什么要"先升级、再关闭"</h2>
 * 契约 §2.4 要求握手失败用 4400–4499 段的 close code 表达。如果按常规做法在 HTTP 握手阶段
 * 直接返回 401，浏览器 {@code WebSocket} 看到的是 {@code onerror} + {@code onclose(1006)}——
 * 和"网线被拔了"一模一样。于是前端那套"4401 才自动重试、4403 绝不重试"的分支永远走不到，
 * 所有握手失败都被当成网络抖动去无限重试。所以：**先把连接升上来，再按契约的码立刻关掉。**
 * 代价是任何持有字符串的人都能占一个 socket 几微秒；收益是错误码可被前端区分。
 *
 * <h2>握手后谁还记得这条连接</h2>
 * 连接对象放在 {@code WebSocketSession} 的 attributes 里，而不是 handler 自己的一个 Map：
 * 容器关闭连接时会保证 attributes 随 session 一起回收，自己维护 Map 就要负责"连接被容器
 * 强杀时那条记录谁来删"——漏了就是一条永久泄漏的、永远发不出去的僵尸连接。
 */
@Component
public class WsFrameHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(WsFrameHandler.class);

    private static final String CONN_ATTR = "m2.ws.connection";

    /** 契约 §5.3：10 秒一条 ping，连续 3 次没 pong 就关。 */
    private static final long PING_INTERVAL_NANOS = 10_000_000_000L;
    private static final int MAX_MISSED_PONGS = 3;

    /** 看门狗对账周期：秒级精度足够，250ms 一拍对被判"到点"的会话最多少交还 250ms。 */
    private static final long WATCHDOG_TICK_MILLIS = 250;

    private final WsTicketStore tickets;
    private final com.minibrowser.server.m2.service.SessionService sessions;
    private final WsConnectionRegistry registry;
    private final WsFramePump pump;
    private final ObjectMapper json;
    private final HumanControlWatchdog watchdog;

    /**
     * 交接看门狗 + 心跳异步发送共用的定时线程。
     *
     * <p>单独一个线程而不是塞进 {@code @Scheduled} 的节拍里：30 秒的窗口需要**秒级**精度，
     * 而节拍任务被一次对象清理拖住时就对不上了。这个线程只做"对账/判定"，不碰 IO：
     * 真正会阻塞的 socket 写（ping / 超时关闭）都丢给 {@link #heartbeatSender}，
     * 慢客户端再卡也不会堵住看门狗和调度线程。
     */
    private final ScheduledExecutorService handoverTimer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "m2-ws-handover");
        t.setDaemon(true);
        return t;
    });

    /**
     * 心跳发送池。**不是**直接在线程里写 socket：{@code sendMessage} 在慢客户端上会阻塞
     * （TCP 窗口满），若在 {@code @Scheduled} 的单一调度线程上同步调用，一条慢连接就会把
     * 所有连接的心跳、以及共用调度线程的对象清理等任务全部堵住（队头阻塞）。
     * 每条连接同一时刻最多一个 ping 任务、一个关闭任务在途（由连接上的 CAS 标记保证），
     * 所以队列长度天然有界（≤ 2 × 连接数）。
     */
    private final ExecutorService heartbeatSender = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "m2-ws-heartbeat");
        t.setDaemon(true);
        return t;
    });

    public WsFrameHandler(WsTicketStore tickets,
                          com.minibrowser.server.m2.service.SessionService sessions,
                          WsConnectionRegistry registry,
                          WsFramePump pump,
                          ObjectMapper json,
                          BrowserSessionRepository sessionRepository) {
        this.tickets = tickets;
        this.sessions = sessions;
        this.registry = registry;
        this.pump = pump;
        this.json = json;
        this.watchdog = new HumanControlWatchdog(sessions, registry, sessionRepository);
        // 一旦控制权交给 HUMAN 就开始计时（哪怕当时没有任何 WS 连接）；
        // 任何一条连接被真正移除（正常关闭/传输错误/心跳超时/发送失败）也通知看门狗。
        registry.setHumanControlListener(watchdog::onHumanControl);
        registry.setRemovedListener(watchdog::onConnectionRemoved);
    }

    @PostConstruct
    void startWatchdog() {
        handoverTimer.scheduleWithFixedDelay(() -> {
            try {
                watchdog.sweep();
            } catch (RuntimeException ex) {
                log.debug("M2 控制权看门狗对账异常: {}", ex.toString());
            }
        }, WATCHDOG_TICK_MILLIS, WATCHDOG_TICK_MILLIS, TimeUnit.MILLISECONDS);
    }

    // ------------------------------------------------------------------ 握手

    @Override
    public void afterConnectionEstablished(WebSocketSession raw) {
        String pathSessionId = pathSessionId(raw);
        URI uri = raw.getUri();
        String ticket = queryParam(uri, "ticket");

        // 1) 票必须先作废再看内容：一次性是"第一次判断之前"就生效的性质，
        //    不是"用完再删"。反过来两条并发握手会双双通过。
        Optional<WsTicketStore.Issued> issued = tickets.consume(ticket);
        if (issued.isEmpty()) {
            reject(raw, WsCloseCode.TICKET_INVALID,
                    "ticket 缺失、已过期或已用过。请重新调 POST /sessions/{id}/ws-ticket");
            return;
        }
        if (pathSessionId == null || !pathSessionId.equals(issued.get().sessionId())) {
            // 票是真的，但不是这个会话的。用 4401 而不是 4404：对客户端来说正确的动作是
            // "换一张给这个会话的票"，和票过期的处置完全一样；4404 会让它去重建会话。
            log.debug("M2 WS 票与会话不匹配: path={}，票属于 {}", pathSessionId, issued.get().sessionId());
            reject(raw, WsCloseCode.TICKET_INVALID, "这张 ticket 不是这个会话的，请重新换票");
            return;
        }

        // 2) 归属：契约 §2.3 要求握手侧按票里绑定的 projectId **再查一次**，
        //    不允许因为"这个串猜不到"就当已授权。
        SessionDtos.SessionResponse view;
        try {
            view = sessions.get(issued.get().projectId(), pathSessionId);
        } catch (ApiException ex) {
            int code = switch (ex.getCode()) {
                // 404 和 403 必须分开：前者是"会话没了，重建"，后者是"越权，别重试"。
                // 混成一个码，前端会拿着一张别人的票一直重连。
                case "session-not-found" -> WsCloseCode.SESSION_GONE;
                case "project-mismatch" -> WsCloseCode.PROJECT_MISMATCH;
                default -> WsCloseCode.INTERNAL;
            };
            reject(raw, code, ex.getMessage());
            return;
        }

        // 3) 终态会话：1000，且**不要重连**（契约 §2.4 第一行）。
        //    这里刻意不返 4401——那是唯一该自动重试的码，发给一个死会话等于让它死循环。
        if (!"READY".equals(view.status())) {
            reject(raw, WsCloseCode.NORMAL, "会话已结束（" + view.status() + "），不用重连");
            return;
        }

        // 4) 连接数上限。同一会话允许多条（AI 在跑、人旁看、M4 在录、M6 在评测），上限 8。
        WsConnection conn = new WsConnection(raw, pathSessionId, issued.get().projectId());
        if (registry.register(conn) == WsConnectionRegistry.Admission.AT_CAPACITY) {
            reject(raw, WsCloseCode.TOO_MANY_CONNECTIONS,
                    "本会话已有 8 条画面连接，请退避后重连或关掉多余的页面");
            return;
        }
        raw.getAttributes().put(CONN_ATTR, conn);
        // 观众回来了：取消该会话可能正在跑的"人掉线"计时（刷新页面不算掉线）
        watchdog.onConnectionAdded(pathSessionId);

        // 5) hello 必须是第一帧（契约 §7.1）。先装好连接再发，否则这一帧会发给一个
        //    自己还不认识的会话（广播按 sessionId 找连接）。
        SessionDtos.Control control = view.control();
        conn.sendText(write(new WsDownlinkFrames.Hello(
                WsProtocol.VERSION,
                pathSessionId,
                new WsDownlinkFrames.Viewport(
                        view.viewport() == null ? 1280 : view.viewport().width(),
                        view.viewport() == null ? 720 : view.viewport().height()),
                pump.fps(),
                new WsDownlinkFrames.Control(control.holder(), control.version(), control.changedAt(), null),
                view.status(),
                System.currentTimeMillis())));

        // 6) 立刻补一帧关键帧（契约 §5.2）：不补的话前端要等下一个节拍，看起来像"连上了但黑屏"。
        //    帧泵的下一次节拍最多 100ms，这里不单独触发一次取图——那会和节拍撞车，
        //    变成对 worker 的两次并发截图。

        log.info("M2 会话 {} WS 连接建立（当前 {} 条，协议 {}）",
                pathSessionId, registry.count(pathSessionId), WsProtocol.VERSION);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession raw, CloseStatus status) {
        WsConnection conn = connOf(raw);
        if (conn == null) {
            return;
        }
        registry.unregister(conn);
        log.info("M2 会话 {} WS 连接关闭 code={}（剩 {} 条）",
                conn.sessionId(), status.getCode(), registry.count(conn.sessionId()));

        // 契约 §5.4 的 30 秒交还由 HumanControlWatchdog 统一对账：
        // unregister 已经通过 removedListener 通知了它，这里不再单独起定时器。
    }

    @Override
    public void handleTransportError(WebSocketSession raw, Throwable exception) {
        WsConnection conn = connOf(raw);
        log.debug("M2 WS 传输错误（{}）: {}",
                conn == null ? raw.getId() : conn.connectionId(), exception.toString());
        if (conn != null) {
            // unregister 会通知看门狗：若观众清零且控制权仍在 HUMAN，30 秒后自动交还。
            // 传输错误不安排 close（容器随后自己会关），但掉线计时照样启动。
            registry.unregister(conn);
        }
        // 不在这里 close：容器在传输错误之后自己会关。主动再 close 一次会抛
        // "connection already closed"，只在日志里多一条吓人的堆栈。
    }

    // ------------------------------------------------------------------ 上行帧

    @Override
    public void handleTextMessage(WebSocketSession raw, TextMessage message) {
        WsConnection conn = connOf(raw);
        if (conn == null) {
            return;
        }
        JsonNode frame;
        try {
            frame = json.readTree(message.getPayload());
        } catch (Exception ex) {
            // 上行帧不是 JSON：协议级错误，用 invalid-argument（契约 §7.3 里唯一说得通的值）。
            // **不断开**——一条写错的前端不该被踢下线，它下一帧可能就对了。
            sendError(conn, "invalid-argument", "上行帧不是合法 JSON");
            return;
        }
        String type = frame.path("type").asText("");
        switch (type) {
            case "ack" -> {
                long frameId = frame.path("frameId").asLong(-1);
                if (frameId >= 0) {
                    // 没命中就静默忽略：ack 一个已被丢弃的帧是**正常现象**（500ms 超时丢弃后
                    // 客户端才 ack），为它回一条 error 只会在弱网下制造大量噪音。
                    conn.markAck(frameId, System.nanoTime());
                }
            }
            case "pong" -> conn.markPongReceived();
            case "input" -> handleInput(conn, frame);
            default -> {
                // 契约 §7.2 最后一句：未知 type 一律忽略，不要断开。这是前向兼容的唯一保障。
                log.debug("M2 WS 忽略未知上行帧 type={}", type);
            }
        }
    }

    /**
     * 人工键鼠。**字段与校验口径全部来自契约**：{@code InputEvent} 的 {@code version} 必须是
     * 当前 {@code control.version}，且 {@code holder} 必须是 {@code HUMAN}，不符回
     * {@code session-version-conflict} 并紧跟一条 {@code control} 帧纠正前端，**不排队**。
     *
     * <p>不排队是刻意的：排队会让「我以为点了这里」和「实际点了那里」错位，
     * 而错位的点击在日志上看起来完全正常（同一个坐标、同一个时刻，只是页面已经翻页了）。
     */
    private void handleInput(WsConnection conn, JsonNode frame) {
        JsonNode event = frame.get("event");
        if (event == null || !event.isObject()) {
            sendError(conn, "invalid-argument", "input 帧必须带 event 对象");
            return;
        }
        JsonNode versionNode = frame.get("version");
        if (versionNode == null || !versionNode.isIntegralNumber()) {
            sendError(conn, "invalid-argument",
                    "input 帧必须带 version（取自最近一次 control 帧或 observation 的 control.version）");
            return;
        }

        try {
            sessions.applyInput(conn.projectId(), conn.sessionId(), versionNode.asInt(), toInputCommand(event));
        } catch (ApiException ex) {
            switch (ex.getCode()) {
                case "session-version-conflict" -> {
                    // 契约 §7.3：先回 error，再推一条 control 帧让前端拿到新版本。
                    // 只回 error 不给新版本，前端只能去重新 getSession——多一次往返，
                    // 而且它多半会在同一次鼠标拖动里连着错好几次。
                    sendError(conn, ex.getCode(), ex.getMessage());
                    pushControl(conn.sessionId());
                }
                case "session-not-found" -> {
                    sendError(conn, ex.getCode(), ex.getMessage());
                    conn.close(WsCloseCode.NORMAL, "会话已结束");
                    registry.unregister(conn);
                }
                case "invalid-argument" -> sendError(conn, ex.getCode(), ex.getMessage());
                default -> {
                    log.warn("M2 会话 {} 处理 input 失败: {}", conn.sessionId(), ex.getMessage());
                    sendError(conn, "internal", "服务端处理这条输入时出错，连接仍在，可以继续");
                }
            }
        } catch (RuntimeException ex) {
            // worker 断了也算 internal：契约 §7.3 说这条码的意思是"处理这条消息时炸了"，
            // 并且明确"连接还在，可以继续"。用 1011 关连接是过度反应。
            log.warn("M2 会话 {} 处理 input 未预期异常", conn.sessionId(), ex);
            sendError(conn, "internal", "服务端处理这条输入时出错，连接仍在，可以继续");
        }
    }

    private WorkerGateway.InputCommand toInputCommand(JsonNode event) {
        return new WorkerGateway.InputCommand(
                text(event, "kind"),
                text(event, "action"),
                integer(event, "x"),
                integer(event, "y"),
                text(event, "button"),
                integer(event, "clickCount"),
                text(event, "key"),
                text(event, "text"),
                strings(event, "modifiers"),
                integer(event, "deltaX"),
                integer(event, "deltaY"));
    }

    // ------------------------------------------------------------------ 心跳

    /**
     * 心跳节拍。**放在 handler 而不是连接对象里**：连接是被动的一端，不该自己起线程；
     * 一个线程扫一遍所有连接，比每条连接一个 {@code ScheduledFuture} 省得多，
     * 而一期同时最多 4 个会话 × 8 条 = 32 条连接，扫一遍是几微秒。
     */
    @Scheduled(fixedDelayString = "${app.m2.ws-heartbeat-tick-ms:2000}")
    public void heartbeat() {
        long now = System.nanoTime();
        String ping = write(new WsDownlinkFrames.Ping(System.currentTimeMillis()));
        for (WsConnection conn : registry.all()) {
            if (conn.isClosed()) {
                registry.unregister(conn);
                continue;
            }
            if (conn.missedPongs() >= MAX_MISSED_PONGS) {
                // 契约 §5.3：连续 3 次（30 秒）收不到 pong → 主动 close(1000) 并清理。
                // 1000 而不是 1011：对客户端来说这不是错误，是"这条连接该走了"。
                // 慢客户端上 close 也可能阻塞，所以同样交给心跳发送池异步执行。
                if (conn.tryScheduleTimeoutClose()) {
                    submitHeartbeatTask(() -> {
                        if (conn.missedPongs() < MAX_MISSED_PONGS) {
                            // 排队期间 pong 又回来了：不关了
                            conn.clearTimeoutCloseScheduled();
                            return;
                        }
                        conn.close(WsCloseCode.NORMAL, "心跳超时：连续 3 次未收到 pong");
                        registry.unregister(conn);
                    });
                }
                continue;
            }
            if (now - conn.lastPingAtNanos() >= PING_INTERVAL_NANOS && conn.trySchedulePing()) {
                // ping 的 socket 写在发送池里做，不阻塞调度线程与其它连接的心跳；
                // 每条连接同一时刻最多一个 ping 在途，顺序与旧实现一致（发出后才记 ping 时间）。
                submitHeartbeatTask(() -> {
                    try {
                        if (conn.isClosed()) {
                            registry.unregister(conn);
                            return;
                        }
                        if (conn.sendText(ping)) {
                            conn.markPingSent(System.nanoTime());
                        } else {
                            registry.unregister(conn);
                        }
                    } finally {
                        conn.clearPingScheduled();
                    }
                });
            }
        }
    }

    private void submitHeartbeatTask(Runnable task) {
        try {
            heartbeatSender.execute(task);
        } catch (RejectedExecutionException ex) {
            log.debug("M2 WS 心跳发送池已关闭，忽略心跳任务");
        }
    }

    // ------------------------------------------------------------------ 控制权交接

    /** 推一条最新的 {@code control} 帧。前端靠它拿到新的 version，见 {@link WsDownlinkFrames.Control}。 */
    private void pushControl(String sessionId) {
        List<WsConnection> conns = registry.connections(sessionId);
        if (conns.isEmpty()) {
            return;
        }
        // 取任意一条连接上的 projectId 去查会话：同会话的连接必然同项目（握手时校验过）。
        try {
            SessionDtos.SessionResponse view = sessions.get(conns.get(0).projectId(), sessionId);
            SessionDtos.Control c = view.control();
            registry.broadcast(sessionId,
                    new WsDownlinkFrames.Control(c.holder(), c.version(), c.changedAt(), null));
        } catch (ApiException ex) {
            log.debug("M2 会话 {} 推 control 帧失败（会话已不在）: {}", sessionId, ex.getCode());
        }
    }

    // ------------------------------------------------------------------ 小工具

    private void sendError(WsConnection conn, String code, String message) {
        conn.sendText(write(new WsDownlinkFrames.Error(code, message)));
    }

    private String write(Object frame) {
        try {
            return json.writeValueAsString(frame);
        } catch (Exception ex) {
            // 自己的 record 序列化失败 = 代码 bug，不是数据问题。给一条最小的兜底帧，
            // 保证前端至少不会收到半条 JSON。
            log.error("M2 WS 帧序列化失败", ex);
            return "{\"type\":\"error\",\"code\":\"internal\",\"message\":\"帧序列化失败\"}";
        }
    }

    private void reject(WebSocketSession raw, int code, String reason) {
        WsConnection.closeRaw(raw, code, reason);
    }

    private WsConnection connOf(WebSocketSession raw) {
        Object v = raw.getAttributes().get(CONN_ATTR);
        return v instanceof WsConnection c ? c : null;
    }

    /** {@code /ws/sessions/{sessionId}/frames} 的第三段。 */
    private static String pathSessionId(WebSocketSession raw) {
        URI uri = raw.getUri();
        if (uri == null || uri.getPath() == null) {
            return null;
        }
        String[] parts = uri.getPath().split("/");
        // ["", "ws", "sessions", "{id}", "frames"]
        if (parts.length < 5 || !"frames".equals(parts[4])) {
            return null;
        }
        return parts[3].isEmpty() ? null : parts[3];
    }

    private static String queryParam(URI uri, String name) {
        if (uri == null || uri.getRawQuery() == null) {
            return null;
        }
        for (String pair : uri.getRawQuery().split("&")) {
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            if (!name.equals(k)) {
                continue;
            }
            String v = eq < 0 ? "" : pair.substring(eq + 1);
            return java.net.URLDecoder.decode(v, java.nio.charset.StandardCharsets.UTF_8);
        }
        return null;
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static Integer integer(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || !v.isIntegralNumber() ? null : v.asInt();
    }

    private static List<String> strings(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || !v.isArray()) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : v) {
            out.add(item.asText());
        }
        return out;
    }

    @PreDestroy
    void shutdown() {
        handoverTimer.shutdownNow();
        heartbeatSender.shutdownNow();
    }
}
