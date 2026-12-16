package com.minibrowser.server.m2.ws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m1.domain.ProjectMemberRepository;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.api.SessionDtos;
import com.minibrowser.server.m2.api.WsTicketDtos;
import com.minibrowser.server.m2.domain.BrowserSessionEntity;
import com.minibrowser.server.m2.domain.BrowserSessionRepository;
import com.minibrowser.server.m2.service.SessionService;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

/**
 * M2 WS 层安全与并发回归测试（纯单元，不起 Spring、不连网络）：
 *
 * <ul>
 *   <li>H2：签发票据必须有有效的 Bearer JWT，主体必须是项目成员，票据绑定 sessionId/projectId/userId；</li>
 *   <li>H3：帧发送与在途记账原子，失败回滚、不留下幽灵在途帧；</li>
 *   <li>H4：同会话重连时旧连接注销不误删新连接，并发注册/注销保持一致；</li>
 *   <li>M2：降帧提示只发给触发它的连接；</li>
 *   <li>M3：控制权交给 HUMAN 即启动 30s 看门狗（有无连接都启动），到点交还并广播 timeout_auto_release；</li>
 *   <li>close reason 按 UTF-8 字节截断且不切断多字节字符。</li>
 * </ul>
 */
@DisplayName("M2 WS 安全与并发回归（H2/H3/H4/M2/M3/UTF-8 close reason）")
class WsSecurityAndConcurrencyTest {

    private static final String SESSION = "s-1";
    private static final String PROJECT = "prj-1";

    private final ObjectMapper json = new ObjectMapper();

    // ------------------------------------------------------------------ 助手

    private SessionDtos.SessionResponse view(String holder, int version) {
        return new SessionDtos.SessionResponse(
                SESSION, PROJECT, "corr-1", "READY",
                new SessionDtos.Control(holder, version, 1_700_000_000_000L),
                new SessionDtos.Viewport(1280, 720), null, null,
                1_700_000_000_000L, 1_700_000_000_000L, null, null, 1_700_000_000_000L, 600);
    }

    private BrowserSessionEntity humanReady() {
        BrowserSessionEntity e = BrowserSessionEntity.newSession();
        e.setId(SESSION);
        e.setProjectId(PROJECT);
        e.setStatus("READY");
        e.setControlHolder("HUMAN");
        e.setControlVersion(4);
        return e;
    }

    private WebSocketSession recordingWs(String id, List<WebSocketMessage<?>> sent) throws Exception {
        WebSocketSession ws = mock(WebSocketSession.class);
        when(ws.getId()).thenReturn(id);
        when(ws.isOpen()).thenReturn(true);
        doAnswer(inv -> {
            sent.add(inv.getArgument(0));
            return null;
        }).when(ws).sendMessage(any(WebSocketMessage.class));
        return ws;
    }

    /** 只用于注册/注销（不会真的写 socket）的连接：构造时只读 ws.getId() 与 ws.isOpen()。 */
    private WsConnection idleConnection(String id) {
        WebSocketSession ws = mock(WebSocketSession.class);
        when(ws.getId()).thenReturn(id);
        when(ws.isOpen()).thenReturn(true);
        return new WsConnection(ws, SESSION, PROJECT);
    }

    private static ByteBuffer payload(int size) {
        ByteBuffer buf = ByteBuffer.allocate(size);
        for (int i = 0; i < size; i++) {
            buf.put((byte) i);
        }
        buf.flip();
        return buf;
    }

    // ------------------------------------------------------------------ H2

    @Test
    @DisplayName("H2 缺失/非 Bearer/验签失败/主体非法的 Authorization → 401 unauthenticated，不签发、不查会话")
    void ticketIssueRequiresValidBearerJwt() {
        WsTicketStore store = new WsTicketStore(300);
        SessionService sessions = mock(SessionService.class);
        JwtDecoder decoder = mock(JwtDecoder.class);
        ProjectMemberRepository members = mock(ProjectMemberRepository.class);
        WsTicketService service = new WsTicketService(store, sessions, decoder, members, "ws://localhost:8080");

        for (String bad : new String[]{null, "", "   ", "Basic abc", "Bearer", "Bearer    ", "bearer "}) {
            ApiException ex = catchThrowableOfType(
                    () -> service.issue(PROJECT, SESSION, bad), ApiException.class);
            assertThat(ex).as("Authorization=[%s]", bad).isNotNull();
            assertThat(ex.getStatus()).as("Authorization=[%s]", bad).isEqualTo(401);
            assertThat(ex.getCode()).as("Authorization=[%s]", bad).isEqualTo("unauthenticated");
        }

        when(decoder.decode("expired-token")).thenThrow(new JwtException("expired"));
        ApiException expired = catchThrowableOfType(
                () -> service.issue(PROJECT, SESSION, "Bearer expired-token"), ApiException.class);
        assertThat(expired).isNotNull();
        assertThat(expired.getStatus()).isEqualTo(401);
        assertThat(expired.getCode()).isEqualTo("unauthenticated");

        Jwt noSubject = mock(Jwt.class);
        when(noSubject.getSubject()).thenReturn("  ");
        when(decoder.decode("no-subject")).thenReturn(noSubject);
        ApiException blankSubject = catchThrowableOfType(
                () -> service.issue(PROJECT, SESSION, "Bearer no-subject"), ApiException.class);
        assertThat(blankSubject.getStatus()).isEqualTo(401);

        Jwt nonNumeric = mock(Jwt.class);
        when(nonNumeric.getSubject()).thenReturn("alice");
        when(decoder.decode("non-numeric")).thenReturn(nonNumeric);
        ApiException badSubject = catchThrowableOfType(
                () -> service.issue(PROJECT, SESSION, "Bearer non-numeric"), ApiException.class);
        assertThat(badSubject.getStatus()).isEqualTo(401);
        assertThat(badSubject.getCode()).isEqualTo("unauthenticated");

        assertThat(store.liveCount()).isZero();
        verify(sessions, never()).get(anyString(), anyString());
        verify(members, never()).existsByUserIdAndProjectId(anyLong(), anyString());
    }

    @Test
    @DisplayName("H2 有效 JWT 但非项目成员 → 403 project-mismatch，不签发、不暴露会话是否存在")
    void ticketIssueRejectsNonMember() {
        WsTicketStore store = new WsTicketStore(300);
        SessionService sessions = mock(SessionService.class);
        JwtDecoder decoder = mock(JwtDecoder.class);
        ProjectMemberRepository members = mock(ProjectMemberRepository.class);
        Jwt jwt = mock(Jwt.class);
        when(jwt.getSubject()).thenReturn("77");
        when(decoder.decode("outsider-token")).thenReturn(jwt);
        when(members.existsByUserIdAndProjectId(anyLong(), eq(PROJECT))).thenReturn(false);
        WsTicketService service = new WsTicketService(store, sessions, decoder, members, "ws://localhost:8080");

        ApiException ex = catchThrowableOfType(
                () -> service.issue(PROJECT, SESSION, "Bearer outsider-token"), ApiException.class);
        assertThat(ex).isNotNull();
        assertThat(ex.getStatus()).isEqualTo(403);
        assertThat(ex.getCode()).isEqualTo("project-mismatch");
        assertThat(store.liveCount()).isZero();
        verify(sessions, never()).get(anyString(), anyString());
    }

    @Test
    @DisplayName("H2 有效 JWT + 项目成员 → 票据绑定 sessionId/projectId/userId，一次性消费，wsUrl 不带 ticket")
    void ticketIssueBindsUserAndSession() {
        WsTicketStore store = new WsTicketStore(300);
        SessionService sessions = mock(SessionService.class);
        JwtDecoder decoder = mock(JwtDecoder.class);
        ProjectMemberRepository members = mock(ProjectMemberRepository.class);
        Jwt jwt = mock(Jwt.class);
        when(jwt.getSubject()).thenReturn("42");
        when(decoder.decode("good-token")).thenReturn(jwt);
        when(members.existsByUserIdAndProjectId(42L, PROJECT)).thenReturn(true);
        when(sessions.get(PROJECT, SESSION)).thenReturn(view("AGENT", 1));
        WsTicketService service = new WsTicketService(store, sessions, decoder, members, "ws://localhost:8080");

        // Bearer 方案大小写不敏感（RFC 6750 / HTTP 认证方案），token 本身原样交给 JwtDecoder
        WsTicketDtos.WsTicket ticket = service.issue(PROJECT, SESSION, "bEaReR good-token");

        assertThat(ticket.ticket()).isNotBlank();
        assertThat(ticket.expiresInSeconds()).isEqualTo(300);
        assertThat(ticket.wsUrl()).isEqualTo("ws://localhost:8080/ws/sessions/s-1/frames");
        assertThat(ticket.wsUrl()).doesNotContain(ticket.ticket());

        Optional<WsTicketStore.Issued> issued = store.consume(ticket.ticket());
        assertThat(issued).isPresent();
        assertThat(issued.get().sessionId()).isEqualTo(SESSION);
        assertThat(issued.get().projectId()).isEqualTo(PROJECT);
        assertThat(issued.get().userId()).isEqualTo(42L);
        assertThat(store.consume(ticket.ticket())).isEmpty();
    }

    // ------------------------------------------------------------------ H3

    @Test
    @DisplayName("H3 sendFrame：成功先记账后写 socket，ack 只命中在途帧；被拒/失败帧不污染记账")
    void sendFrameAccountsAtomically() throws Exception {
        List<WebSocketMessage<?>> sent = new ArrayList<>();
        WsConnection conn = new WsConnection(recordingWs("c-ok", sent), SESSION, PROJECT);
        long now = System.nanoTime();

        assertThat(conn.sendFrame(payload(8), 7L, now)).isEqualTo(WsConnection.FrameSendResult.SENT);
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0)).isInstanceOf(BinaryMessage.class);

        // 在途期间第二帧被拒：不写 socket、不改在途帧号
        assertThat(conn.sendFrame(payload(8), 8L, now + 1_000_000L)).isEqualTo(WsConnection.FrameSendResult.BUSY);
        assertThat(sent).hasSize(1);
        assertThat(conn.readyForNextFrame(now + 100_000_000L)).isFalse();

        // ack 只认在途的 7，不认被拒的 8
        assertThat(conn.markAck(8L, now + 1_000_000L)).isFalse();
        assertThat(conn.markAck(7L, now + 2_000_000L)).isTrue();
        assertThat(conn.readyForNextFrame(now + 3_000_000L)).isTrue();
        assertThat(conn.sendFrame(payload(8), 9L, now + 4_000_000L)).isEqualTo(WsConnection.FrameSendResult.SENT);
        assertThat(sent).hasSize(2);
        assertThat(conn.markAck(9L, now + 5_000_000L)).isTrue();
        assertThat(conn.droppedFrames()).isZero();

        // 发送失败：标记关闭、回滚在途帧号、不记丢帧
        List<WebSocketMessage<?>> none = new ArrayList<>();
        WebSocketSession bad = recordingWs("c-bad", none);
        doThrow(new IOException("boom")).when(bad).sendMessage(any(WebSocketMessage.class));
        WsConnection broken = new WsConnection(bad, SESSION, PROJECT);
        assertThat(broken.sendFrame(payload(8), 11L, now)).isEqualTo(WsConnection.FrameSendResult.FAILED);
        assertThat(broken.isClosed()).isTrue();
        assertThat(none).isEmpty();
        // 失败立即回滚：在途帧 11 不在账上（ack 不会命中），也不是 500ms 超时后被当作丢帧清掉的
        assertThat(broken.markAck(11L, now + 1_000_000L)).isFalse();
        assertThat(broken.readyForNextFrame(now + 600_000_000L)).isTrue();
        assertThat(broken.droppedFrames()).isZero();
        // 已关闭的连接再发直接 FAILED，而不是 BUSY，也不会再写 socket
        assertThat(broken.sendFrame(payload(8), 12L, now + 700_000_000L)).isEqualTo(WsConnection.FrameSendResult.FAILED);
        assertThat(none).isEmpty();
    }

    @Test
    @DisplayName("H3 并发 sendFrame/markAck：每个 SENT 都能被自己的 ack 命中，socket 写入次数 == SENT 次数")
    void concurrentSendFrameKeepsAccountingConsistent() throws Exception {
        List<WebSocketMessage<?>> sent = Collections.synchronizedList(new ArrayList<>());
        WebSocketSession ws = mock(WebSocketSession.class);
        when(ws.getId()).thenReturn("c-concurrent");
        when(ws.isOpen()).thenReturn(true);
        doAnswer(inv -> {
            sent.add(inv.getArgument(0));
            return null;
        }).when(ws).sendMessage(any(WebSocketMessage.class));
        WsConnection conn = new WsConnection(ws, SESSION, PROJECT);

        int threads = 6;
        int perThread = 150;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger sentCount = new AtomicInteger();
        AtomicInteger anomalies = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            futures.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < perThread; i++) {
                    long frameId = (long) tid * 10_000L + i;
                    WsConnection.FrameSendResult r = conn.sendFrame(payload(16), frameId, System.nanoTime());
                    if (r == WsConnection.FrameSendResult.SENT) {
                        sentCount.incrementAndGet();
                        if (!conn.markAck(frameId, System.nanoTime())) {
                            // 我们的帧已被别人 ack/清掉 → 记账串了
                            anomalies.incrementAndGet();
                        }
                    } else if (r != WsConnection.FrameSendResult.BUSY) {
                        anomalies.incrementAndGet();
                    }
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get(20, TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        assertThat(anomalies.get()).isZero();
        assertThat(sentCount.get()).isPositive();
        assertThat(sent).hasSize(sentCount.get());
        assertThat(conn.droppedFrames()).isZero();
        assertThat(conn.readyForNextFrame(System.nanoTime())).isTrue();
    }

    // ------------------------------------------------------------------ UTF-8 close reason

    @Test
    @DisplayName("close reason 按 UTF-8 字节截断 ≤123 字节，且不切断多字节字符/代理对")
    void closeReasonTruncationStaysOnCharacterBoundary() {
        String ascii = "x".repeat(200);
        String cutAscii = WsConnection.truncateUtf8(ascii, WsConnection.MAX_CLOSE_REASON_BYTES);
        assertThat(cutAscii.getBytes(StandardCharsets.UTF_8)).hasSize(123);

        String shortAscii = "bye";
        assertThat(WsConnection.truncateUtf8(shortAscii, WsConnection.MAX_CLOSE_REASON_BYTES)).isEqualTo(shortAscii);

        // 汉字 3 字节：50 个 = 150 字节 → 只能留 41 个 = 123 字节
        String chinese = "交".repeat(50);
        String cutChinese = WsConnection.truncateUtf8(chinese, WsConnection.MAX_CLOSE_REASON_BYTES);
        byte[] chineseBytes = cutChinese.getBytes(StandardCharsets.UTF_8);
        assertThat(chineseBytes.length).isLessThanOrEqualTo(123).isEqualTo(123);
        assertThat(new String(chineseBytes, StandardCharsets.UTF_8)).isEqualTo(cutChinese);
        assertThat(cutChinese).isEqualTo("交".repeat(41));

        // emoji（4 字节，代理对 2 个 char）：31 个 = 124 字节 → 只能留 30 个 = 120 字节，不能留半个代理对
        String emoji = "\uD83D\uDE00".repeat(31);
        String cutEmoji = WsConnection.truncateUtf8(emoji, WsConnection.MAX_CLOSE_REASON_BYTES);
        assertThat(cutEmoji.getBytes(StandardCharsets.UTF_8)).hasSize(120);
        assertThat(cutEmoji).isEqualTo("\uD83D\uDE00".repeat(30));
        assertThat(Character.isHighSurrogate(cutEmoji.charAt(cutEmoji.length() - 1))).isFalse();

        // 混合字符：任意长度都不会超过上限且可无损往返
        String mixed = "a交\uD83D\uDE00b".repeat(20);
        for (int max : new int[]{1, 2, 3, 4, 5, 61, 122, 123}) {
            String cut = WsConnection.truncateUtf8(mixed, max);
            assertThat(cut.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(max);
            assertThat(mixed.startsWith(cut)).isTrue();
            assertThat(cut).doesNotContain("\uFFFD");
        }
        assertThat(WsConnection.truncateUtf8(null, 123)).isEmpty();
        assertThat(WsConnection.truncateUtf8("abc", 0)).isEmpty();
    }

    // ------------------------------------------------------------------ H4

    @Test
    @DisplayName("H4 同会话重连：旧连接注销不误删新连接，新连接继续收到广播；重复注销幂等")
    void unregisterDoesNotDropReconnectedViewer() throws Exception {
        WsConnectionRegistry registry = new WsConnectionRegistry(json, 8);
        List<WebSocketMessage<?>> oldSent = new ArrayList<>();
        List<WebSocketMessage<?>> newSent = new ArrayList<>();
        WsConnection oldConn = new WsConnection(recordingWs("c-old", oldSent), SESSION, PROJECT);
        WsConnection newConn = new WsConnection(recordingWs("c-new", newSent), SESSION, PROJECT);

        assertThat(registry.register(oldConn)).isEqualTo(WsConnectionRegistry.Admission.OK);
        assertThat(registry.register(newConn)).isEqualTo(WsConnectionRegistry.Admission.OK);
        assertThat(registry.count(SESSION)).isEqualTo(2);

        registry.unregister(oldConn);
        assertThat(registry.count(SESSION)).isEqualTo(1);
        assertThat(registry.connections(SESSION)).containsExactly(newConn);

        registry.broadcast(SESSION, new WsDownlinkFrames.Status("READY", null, null));
        assertThat(newSent).hasSize(1);
        assertThat(oldSent).isEmpty();
        JsonNode node = json.readTree(((TextMessage) newSent.get(0)).getPayload());
        assertThat(node.path("type").asText()).isEqualTo("status");
        assertThat(node.path("status").asText()).isEqualTo("READY");

        registry.unregister(oldConn);
        assertThat(registry.count(SESSION)).isEqualTo(1);
        registry.unregister(newConn);
        assertThat(registry.count(SESSION)).isZero();
        assertThat(registry.viewedSessions()).doesNotContain(SESSION);
    }

    @Test
    @DisplayName("H4 并发注册/注销同名会话：注册后全部在表里，注销后计数归零且不残留空集合")
    void concurrentRegisterUnregisterStaysConsistent() throws Exception {
        WsConnectionRegistry registry = new WsConnectionRegistry(json, 100_000);
        int threads = 4;
        int perThread = 150;
        int total = threads * perThread;
        List<WsConnection> conns = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            conns.add(idleConnection("c-" + i));
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> registers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            registers.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < perThread; i++) {
                    registry.register(conns.get(tid * perThread + i));
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : registers) {
            f.get(20, TimeUnit.SECONDS);
        }
        assertThat(registry.count(SESSION)).isEqualTo(total);
        assertThat(registry.connections(SESSION)).containsExactlyInAnyOrderElementsOf(conns);

        CountDownLatch start2 = new CountDownLatch(1);
        List<Future<?>> unregisters = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            unregisters.add(pool.submit(() -> {
                start2.await();
                for (int i = 0; i < perThread; i++) {
                    registry.unregister(conns.get(tid * perThread + i));
                }
                return null;
            }));
        }
        start2.countDown();
        for (Future<?> f : unregisters) {
            f.get(20, TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        assertThat(registry.count(SESSION)).isZero();
        assertThat(registry.viewedSessions()).doesNotContain(SESSION);
        assertThat(registry.connections(SESSION)).isEmpty();
    }

    @Test
    @DisplayName("H4 连接被真正移除时回调 removedListener；重复注销不重复回调")
    void removedListenerFiresExactlyOncePerRegisteredConnection() {
        WsConnectionRegistry registry = new WsConnectionRegistry(json, 8);
        List<WsConnection> removed = new ArrayList<>();
        registry.setRemovedListener(removed::add);
        WsConnection conn = idleConnection("c-1");
        registry.register(conn);
        registry.unregister(conn);
        registry.unregister(conn);
        assertThat(removed).containsExactly(conn);
    }

    // ------------------------------------------------------------------ M2

    @Test
    @DisplayName("M2 降帧 status 只发给触发它的连接，不广播给同会话其它连接；普通广播仍到达所有连接")
    void degradeStatusGoesOnlyToTriggeringConnection() throws Exception {
        WsConnectionRegistry registry = new WsConnectionRegistry(json, 8);
        List<WebSocketMessage<?>> slowSent = new ArrayList<>();
        List<WebSocketMessage<?>> fastSent = new ArrayList<>();
        WsConnection slow = new WsConnection(recordingWs("c-slow", slowSent), SESSION, PROJECT);
        WsConnection fast = new WsConnection(recordingWs("c-fast", fastSent), SESSION, PROJECT);
        registry.register(slow);
        registry.register(fast);

        assertThat(registry.sendTo(slow, new WsDownlinkFrames.Status("READY", null, 5))).isTrue();
        assertThat(slowSent).hasSize(1);
        assertThat(fastSent).isEmpty();
        JsonNode node = json.readTree(((TextMessage) slowSent.get(0)).getPayload());
        assertThat(node.path("type").asText()).isEqualTo("status");
        assertThat(node.path("fps").asInt()).isEqualTo(5);

        registry.broadcast(SESSION, new WsDownlinkFrames.Status("READY", null, null));
        assertThat(slowSent).hasSize(2);
        assertThat(fastSent).hasSize(1);
    }

    // ------------------------------------------------------------------ M3

    @Test
    @DisplayName("M3 控制权交给 HUMAN 时没有任何 WS 连接也会启动看门狗，满 30s 才交还并广播 timeout_auto_release")
    void humanHandoverStartsWatchdogEvenWithoutConnection() {
        SessionService sessions = mock(SessionService.class);
        BrowserSessionRepository repo = mock(BrowserSessionRepository.class);
        WsConnectionRegistry registry = spy(new WsConnectionRegistry(json, 8));
        HumanControlWatchdog watchdog = new HumanControlWatchdog(sessions, registry, repo, TimeUnit.SECONDS.toNanos(30));

        when(repo.findById(SESSION)).thenReturn(Optional.of(humanReady()));
        when(repo.findByStatusIn(any())).thenReturn(List.of());
        when(sessions.releaseControlIfHuman(SESSION, PROJECT, HumanControlWatchdog.AUTO_RELEASE_REASON)).thenReturn(true);
        when(sessions.get(PROJECT, SESSION)).thenReturn(view("AGENT", 5));

        long t0 = 1_000_000_000_000L;
        watchdog.onHumanControl(SESSION);
        watchdog.sweep(t0);
        assertThat(watchdog.tracking()).isEqualTo(1);
        verify(sessions, never()).releaseControlIfHuman(anyString(), anyString(), anyString());

        watchdog.sweep(t0 + TimeUnit.SECONDS.toNanos(29));
        verify(sessions, never()).releaseControlIfHuman(anyString(), anyString(), anyString());

        watchdog.sweep(t0 + TimeUnit.SECONDS.toNanos(30));
        verify(sessions, times(1)).releaseControlIfHuman(SESSION, PROJECT, "timeout_auto_release");
        ArgumentCaptor<Object> frame = ArgumentCaptor.forClass(Object.class);
        verify(registry).broadcast(eq(SESSION), frame.capture());
        assertThat(frame.getValue()).isInstanceOf(WsDownlinkFrames.Control.class);
        WsDownlinkFrames.Control control = (WsDownlinkFrames.Control) frame.getValue();
        assertThat(control.holder()).isEqualTo("AGENT");
        assertThat(control.version()).isEqualTo(5);
        assertThat(control.reason()).isEqualTo("timeout_auto_release");
        assertThat(watchdog.tracking()).isZero();

        // 再扫多少拍都不会重复释放/重复广播
        watchdog.sweep(t0 + TimeUnit.SECONDS.toNanos(120));
        verify(sessions, times(1)).releaseControlIfHuman(SESSION, PROJECT, "timeout_auto_release");
        verify(registry, times(1)).broadcast(eq(SESSION), any());
    }

    @Test
    @DisplayName("M3 30s 内重连取消交还；再次断线（连接移除）重新计时，满 30s 才交还")
    void reconnectWithinGraceCancelsAndDisconnectRestartsTimer() {
        SessionService sessions = mock(SessionService.class);
        BrowserSessionRepository repo = mock(BrowserSessionRepository.class);
        WsConnectionRegistry registry = new WsConnectionRegistry(json, 8);
        HumanControlWatchdog watchdog = new HumanControlWatchdog(sessions, registry, repo, TimeUnit.SECONDS.toNanos(30));

        when(repo.findById(SESSION)).thenReturn(Optional.of(humanReady()));
        when(repo.findByStatusIn(any())).thenReturn(List.of());
        when(sessions.releaseControlIfHuman(SESSION, PROJECT, HumanControlWatchdog.AUTO_RELEASE_REASON)).thenReturn(true);
        when(sessions.get(PROJECT, SESSION)).thenReturn(view("AGENT", 6));

        long t0 = 1_000_000_000_000L;
        watchdog.onHumanControl(SESSION);
        watchdog.sweep(t0);
        assertThat(watchdog.tracking()).isEqualTo(1);

        WsConnection conn = idleConnection("c-1");
        assertThat(registry.register(conn)).isEqualTo(WsConnectionRegistry.Admission.OK);
        watchdog.onConnectionAdded(SESSION);
        assertThat(watchdog.tracking()).isZero();
        watchdog.sweep(t0 + TimeUnit.SECONDS.toNanos(31));
        verify(sessions, never()).releaseControlIfHuman(anyString(), anyString(), anyString());

        // 观众断开：连接移除事件本身就要开始计时，不依赖之前是否有过 humanPending
        registry.unregister(conn);
        watchdog.onConnectionRemoved(conn);
        long t1 = t0 + TimeUnit.SECONDS.toNanos(40);
        watchdog.sweep(t1);
        assertThat(watchdog.tracking()).isEqualTo(1);
        watchdog.sweep(t1 + TimeUnit.SECONDS.toNanos(29));
        verify(sessions, never()).releaseControlIfHuman(anyString(), anyString(), anyString());
        watchdog.sweep(t1 + TimeUnit.SECONDS.toNanos(30));
        verify(sessions, times(1)).releaseControlIfHuman(SESSION, PROJECT, "timeout_auto_release");
        assertThat(watchdog.tracking()).isZero();
    }

    @Test
    @DisplayName("M3 兜底扫描：READY 且 holder==HUMAN 但没有观众的会话即便漏了事件也开始计时")
    void sweepBackstopFindsHumanSessionWithoutViewers() {
        SessionService sessions = mock(SessionService.class);
        BrowserSessionRepository repo = mock(BrowserSessionRepository.class);
        WsConnectionRegistry registry = new WsConnectionRegistry(json, 8);
        HumanControlWatchdog watchdog = new HumanControlWatchdog(sessions, registry, repo, TimeUnit.SECONDS.toNanos(30));

        // mock 反映真实库行为：释放成功后 holder 变为 AGENT，后续兜底查询不再返回 HUMAN/READY
        java.util.concurrent.atomic.AtomicBoolean released = new java.util.concurrent.atomic.AtomicBoolean(false);
        when(repo.findByStatusIn(any())).thenAnswer(inv -> released.get() ? List.of() : List.of(humanReady()));
        when(repo.findById(SESSION)).thenReturn(Optional.of(humanReady()));
        when(sessions.releaseControlIfHuman(SESSION, PROJECT, HumanControlWatchdog.AUTO_RELEASE_REASON)).thenAnswer(inv -> {
            released.set(true);
            return true;
        });
        when(sessions.get(PROJECT, SESSION)).thenReturn(view("AGENT", 7));

        long t0 = 1_000_000_000_000L;
        watchdog.sweep(t0);
        assertThat(watchdog.tracking()).isEqualTo(1);
        watchdog.sweep(t0 + TimeUnit.SECONDS.toNanos(30));
        verify(sessions, times(1)).releaseControlIfHuman(SESSION, PROJECT, "timeout_auto_release");
        assertThat(watchdog.tracking()).isZero();
        // 下一拍兜底扫描也不会把已释放的会话重新计时
        watchdog.sweep(t0 + TimeUnit.SECONDS.toNanos(31));
        assertThat(watchdog.tracking()).isZero();
    }

    @Test
    @DisplayName("M3 holder 不是 HUMAN 不计时；释放返回 false（控制权已变）不广播、不留计时")
    void watchdogSkipsNonHumanAndDoesNotBroadcastWhenReleaseLost() {
        SessionService sessions = mock(SessionService.class);
        BrowserSessionRepository repo = mock(BrowserSessionRepository.class);
        WsConnectionRegistry registry = spy(new WsConnectionRegistry(json, 8));
        HumanControlWatchdog watchdog = new HumanControlWatchdog(sessions, registry, repo, TimeUnit.SECONDS.toNanos(30));
        when(repo.findByStatusIn(any())).thenReturn(List.of());

        BrowserSessionEntity agentHeld = humanReady();
        agentHeld.setControlHolder("AGENT");
        when(repo.findById(SESSION)).thenReturn(Optional.of(agentHeld));
        long t0 = 1_000_000_000_000L;
        watchdog.onHumanControl(SESSION);
        watchdog.sweep(t0);
        assertThat(watchdog.tracking()).isZero();
        watchdog.sweep(t0 + TimeUnit.SECONDS.toNanos(31));
        verify(sessions, never()).releaseControlIfHuman(anyString(), anyString(), anyString());

        when(repo.findById(SESSION)).thenReturn(Optional.of(humanReady()));
        when(sessions.releaseControlIfHuman(SESSION, PROJECT, HumanControlWatchdog.AUTO_RELEASE_REASON)).thenReturn(false);
        watchdog.onHumanControl(SESSION);
        watchdog.sweep(t0);
        assertThat(watchdog.tracking()).isEqualTo(1);
        watchdog.sweep(t0 + TimeUnit.SECONDS.toNanos(30));
        verify(sessions, times(1)).releaseControlIfHuman(SESSION, PROJECT, "timeout_auto_release");
        verify(registry, never()).broadcast(anyString(), any());
        assertThat(watchdog.tracking()).isZero();
    }

    @Test
    @DisplayName("M3 广播 holder==HUMAN 的 control 帧时通知看门狗（即使当时没有连接）；AGENT/status 帧不通知")
    void broadcastNotifiesWatchdogOnHumanControlOnly() {
        WsConnectionRegistry registry = new WsConnectionRegistry(json, 8);
        List<String> humanEvents = new ArrayList<>();
        registry.setHumanControlListener(humanEvents::add);

        registry.broadcast(SESSION, new WsDownlinkFrames.Control("HUMAN", 5, 1_700_000_000_000L, null));
        assertThat(humanEvents).containsExactly(SESSION);

        registry.broadcast(SESSION, new WsDownlinkFrames.Control("AGENT", 6, 1_700_000_000_001L, null));
        registry.broadcast(SESSION, new WsDownlinkFrames.Status("READY", null, null));
        assertThat(humanEvents).containsExactly(SESSION);
    }
}
