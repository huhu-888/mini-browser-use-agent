package com.minibrowser.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.api.SessionDtos;
import com.minibrowser.server.m2.domain.BrowserSessionRepository;
import com.minibrowser.server.m2.service.SessionService;
import com.minibrowser.server.m2.ws.WsCloseCode;
import com.minibrowser.server.m2.ws.WsConnectionRegistry;
import com.minibrowser.server.m2.ws.WsFrameHandler;
import com.minibrowser.server.m2.ws.WsFramePump;
import com.minibrowser.server.m2.ws.WsTicketStore;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/**
 * 握手侧与上行帧的规则。**这个类守的是"错误码能不能被前端区分"这件事**：
 * 4401 和 4404 都表现成"连不上"，但一个是"换张票再来"、一个是"会话没了、重建"；
 * 混成一个码，前端会无限重连一个已经死掉的会话，而日志上只看到一串正常的重连。
 *
 * <p>不用 {@code @SpringBootTest}：这里验证的是握手判定，不是容器装配。用
 * {@code mock(WebSocketSession.class)} 比起一个真 Tomcat 快两个数量级，而且能直接断言
 * "到底发了什么、关的哪个码"——真容器里只能靠抓包。
 */
class WsHandshakeTest {

    private static final String PROJECT = "prj-1";
    private static final String SESSION = "s-1";
    private static final String PATH = "/ws/sessions/" + SESSION + "/frames";

    private SessionService sessions;
    private BrowserSessionRepository sessionRepository;
    private WsTicketStore tickets;
    private WsConnectionRegistry registry;
    private WsFrameHandler handler;
    private ObjectMapper json;

    @BeforeEach
    void setUp() {
        json = new ObjectMapper();
        sessions = mock(SessionService.class);
        sessionRepository = mock(BrowserSessionRepository.class);
        tickets = new WsTicketStore(300);
        registry = new WsConnectionRegistry(json, 8);
        WsFramePump pump = mock(WsFramePump.class);
        when(pump.fps()).thenReturn(10);
        // 看门狗（HUMAN 自动交还）只会在有 HUMAN 控制权的会话上干活；这里的 stub 都是 AGENT，
        // 不需要仓库返回任何东西。@PostConstruct 在纯单测里不会执行，没有定时线程被启动。
        handler = new WsFrameHandler(tickets, sessions, registry, pump, json, sessionRepository);
    }

    // ------------------------------------------------------------------ 握手

    @Test
    @DisplayName("没带 ticket：4401——这是唯一该自动重试的码")
    void missingTicketClosesWith4401() throws IOException {
        WebSocketSession raw = raw("c1", PATH, null);

        handler.afterConnectionEstablished(raw);

        assertThat(closedWith(raw)).isEqualTo(WsCloseCode.TICKET_INVALID);
    }

    @Test
    @DisplayName("同一张票用第二次：4401，且第二次不碰会话表")
    void reusedTicketClosesWith4401() {
        String ticket = tickets.issue(SESSION, PROJECT, 1L);
        when(sessions.get(PROJECT, SESSION)).thenReturn(ready());

        WebSocketSession first = raw("c1", PATH, "ticket=" + ticket);
        handler.afterConnectionEstablished(first);
        assertThat(closedWith(first)).as("第一张票必须能用").isNull();

        WebSocketSession second = raw("c2", PATH, "ticket=" + ticket);
        handler.afterConnectionEstablished(second);
        assertThat(closedWith(second)).isEqualTo(WsCloseCode.TICKET_INVALID);
    }

    @Test
    @DisplayName("票是真的但不是这个会话的：4401（换票重来），不是 4404（重建会话）")
    void ticketForAnotherSessionClosesWith4401() {
        String ticket = tickets.issue("other-session", PROJECT, 1L);
        WebSocketSession raw = raw("c1", PATH, "ticket=" + ticket);

        handler.afterConnectionEstablished(raw);

        assertThat(closedWith(raw)).isEqualTo(WsCloseCode.TICKET_INVALID);
        verify(sessions, never()).get(anyString(), anyString());
    }

    @Test
    @DisplayName("会话不存在 / 已被空闲回收：4404——不要重连")
    void missingSessionClosesWith4404() {
        String ticket = tickets.issue(SESSION, PROJECT, 1L);
        when(sessions.get(PROJECT, SESSION))
                .thenThrow(new ApiException(404, "session-not-found", "会话不存在"));
        WebSocketSession raw = raw("c1", PATH, "ticket=" + ticket);

        handler.afterConnectionEstablished(raw);

        assertThat(closedWith(raw)).isEqualTo(WsCloseCode.SESSION_GONE);
    }

    @Test
    @DisplayName("会话不属于本票绑定的项目：4403——越权，退避重试也没用")
    void projectMismatchClosesWith4403() {
        String ticket = tickets.issue(SESSION, "another-project", 1L);
        when(sessions.get("another-project", SESSION))
                .thenThrow(new ApiException(403, "project-mismatch", "不是你的"));
        WebSocketSession raw = raw("c1", PATH, "ticket=" + ticket);

        handler.afterConnectionEstablished(raw);

        assertThat(closedWith(raw)).isEqualTo(WsCloseCode.PROJECT_MISMATCH);
    }

    @Test
    @DisplayName("终态会话：1000 而不是 4401——4401 会让前端对着一个死会话无限换票重连")
    void terminalSessionClosesWith1000() {
        String ticket = tickets.issue(SESSION, PROJECT, 1L);
        when(sessions.get(PROJECT, SESSION)).thenReturn(session("STOPPED"));
        WebSocketSession raw = raw("c1", PATH, "ticket=" + ticket);

        handler.afterConnectionEstablished(raw);

        assertThat(closedWith(raw)).isEqualTo(WsCloseCode.NORMAL);
    }

    @Test
    @DisplayName("第 9 条连接：4429，且前 8 条不受影响")
    void ninthConnectionClosesWith4429() {
        for (int i = 0; i < 8; i++) {
            String ticket = tickets.issue(SESSION, PROJECT, 1L);
            when(sessions.get(PROJECT, SESSION)).thenReturn(ready());
            WebSocketSession raw = raw("c" + i, PATH, "ticket=" + ticket);
            handler.afterConnectionEstablished(raw);
            assertThat(closedWith(raw)).as("第 %d 条应当连上", i + 1).isNull();
        }
        assertThat(registry.count(SESSION)).isEqualTo(8);

        String ninth = tickets.issue(SESSION, PROJECT, 1L);
        WebSocketSession raw = raw("c9", PATH, "ticket=" + ninth);
        handler.afterConnectionEstablished(raw);

        assertThat(closedWith(raw)).isEqualTo(WsCloseCode.TOO_MANY_CONNECTIONS);
        assertThat(registry.count(SESSION)).as("被拒的那条不能占着位置").isEqualTo(8);
    }

    @Test
    @DisplayName("连上后的第一帧必须是 hello，带协议版本 / 视口 / fps / 控制权 / 状态")
    void firstFrameIsHello() throws Exception {
        String ticket = tickets.issue(SESSION, PROJECT, 1L);
        when(sessions.get(PROJECT, SESSION)).thenReturn(ready());
        WebSocketSession raw = raw("c1", PATH, "ticket=" + ticket);

        handler.afterConnectionEstablished(raw);

        JsonNode hello = json.readTree(firstText(raw));
        assertThat(hello.path("type").asText()).isEqualTo("hello");
        // 协议版本是帧格式的版本，不是 app 版本：它一变，老前端的解析就失效（契约 §10）。
        assertThat(hello.path("protocolVersion").asText()).isEqualTo("0.1");
        assertThat(hello.path("sessionId").asText()).isEqualTo(SESSION);
        assertThat(hello.path("fps").asInt()).isEqualTo(10);
        assertThat(hello.path("status").asText()).isEqualTo("READY");
        assertThat(hello.path("control").path("holder").asText()).isEqualTo("AGENT");
        assertThat(hello.path("control").path("version").asInt()).isEqualTo(3);
        assertThat(hello.path("viewport").path("width").asInt()).isEqualTo(1280);
        assertThat(hello.path("serverTime").asLong()).isGreaterThan(0L);
    }

    // ------------------------------------------------------------------ 上行

    @Test
    @DisplayName("input 版本不符：回 error(session-version-conflict)，并紧跟一条 control 帧")
    void staleInputSendsErrorAndControl() throws Exception {
        String ticket = tickets.issue(SESSION, PROJECT, 1L);
        when(sessions.get(PROJECT, SESSION)).thenReturn(ready());
        WebSocketSession raw = raw("c1", PATH, "ticket=" + ticket);
        handler.afterConnectionEstablished(raw);

        // 服务端判定版本不符（真实判定在 SessionService，这里只验证协议层的反应）
        org.mockito.Mockito.doThrow(new ApiException(409, "session-version-conflict", "version 不符"))
                .when(sessions).applyInput(eq(PROJECT), eq(SESSION), eq(2), any());
        when(sessions.get(PROJECT, SESSION)).thenReturn(ready());

        handler.handleTextMessage(raw, new TextMessage("""
                {"type":"input","version":2,"event":{"kind":"mouse","action":"move","x":10,"y":20}}"""));

        List<JsonNode> frames = texts(raw);
        JsonNode error = frames.stream().filter(f -> "error".equals(f.path("type").asText()))
                .findFirst().orElseThrow();
        assertThat(error.path("code").asText()).isEqualTo("session-version-conflict");

        // 只回 error 不给新版本，前端就得再去 getSession 一次，而它多半正连着错好几次。
        JsonNode control = frames.stream().filter(f -> "control".equals(f.path("type").asText()))
                .findFirst().orElseThrow();
        assertThat(control.path("holder").asText()).isEqualTo("AGENT");
        assertThat(control.path("version").asInt()).isEqualTo(3);
    }

    @Test
    @DisplayName("input 缺 event / 缺 version：invalid-argument，且**不断开连接**")
    void malformedInputIsRejectedWithoutClosing() throws Exception {
        String ticket = tickets.issue(SESSION, PROJECT, 1L);
        when(sessions.get(PROJECT, SESSION)).thenReturn(ready());
        WebSocketSession raw = raw("c1", PATH, "ticket=" + ticket);
        handler.afterConnectionEstablished(raw);

        handler.handleTextMessage(raw, new TextMessage("""
                {"type":"input"}"""));

        JsonNode error = texts(raw).stream()
                .filter(f -> "error".equals(f.path("type").asText()))
                .findFirst().orElseThrow();
        assertThat(error.path("code").asText()).isEqualTo("invalid-argument");
        verify(sessions, never()).applyInput(anyString(), anyString(), anyInt(), any());
        assertThat(closedWith(raw)).as("一条写错的帧不该被踢下线").isNull();
    }

    @Test
    @DisplayName("未知 type：静默忽略，不回 error 不断开（前向兼容的唯一保障）")
    void unknownFrameTypeIsIgnored() throws Exception {
        String ticket = tickets.issue(SESSION, PROJECT, 1L);
        when(sessions.get(PROJECT, SESSION)).thenReturn(ready());
        WebSocketSession raw = raw("c1", PATH, "ticket=" + ticket);
        handler.afterConnectionEstablished(raw);

        handler.handleTextMessage(raw, new TextMessage("""
                {"type":"something-from-the-future","foo":1}"""));

        assertThat(texts(raw)).as("除了 hello 之外不该有任何回应").hasSize(1);
        assertThat(closedWith(raw)).isNull();
    }

    // ------------------------------------------------------------------ 工具

    private WebSocketSession raw(String id, String path, String query) {
        WebSocketSession raw = mock(WebSocketSession.class);
        when(raw.getId()).thenReturn(id);
        when(raw.getUri()).thenReturn(URI.create("ws://localhost:8080" + path
                + (query == null ? "" : "?" + query)));
        when(raw.getAttributes()).thenReturn(new ConcurrentHashMap<>());
        when(raw.isOpen()).thenReturn(true);
        return raw;
    }

    /** 断言用的是"最后关成什么码"，所以按顺序取最后一次 close 调用。 */
    private Integer closedWith(WebSocketSession raw) {
        ArgumentCaptor<CloseStatus> captor = ArgumentCaptor.forClass(CloseStatus.class);
        try {
            verify(raw, org.mockito.Mockito.atLeast(0)).close(captor.capture());
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        List<CloseStatus> all = captor.getAllValues();
        return all.isEmpty() ? null : all.get(all.size() - 1).getCode();
    }

    @SuppressWarnings("unchecked")
    private List<String> sentTexts(WebSocketSession raw) {
        ArgumentCaptor<org.springframework.web.socket.WebSocketMessage<?>> captor =
                ArgumentCaptor.forClass(org.springframework.web.socket.WebSocketMessage.class);
        try {
            verify(raw, org.mockito.Mockito.atLeast(0)).sendMessage(captor.capture());
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        return captor.getAllValues().stream()
                .filter(m -> m instanceof TextMessage)
                .map(m -> ((TextMessage) m).getPayload())
                .toList();
    }

    private String firstText(WebSocketSession raw) {
        return sentTexts(raw).get(0);
    }

    private List<JsonNode> texts(WebSocketSession raw) throws Exception {
        List<JsonNode> out = new java.util.ArrayList<>();
        for (String s : sentTexts(raw)) {
            out.add(json.readTree(s));
        }
        return out;
    }

    private SessionDtos.SessionResponse ready() {
        return session("READY");
    }

    private SessionDtos.SessionResponse session(String status) {
        return new SessionDtos.SessionResponse(
                SESSION, PROJECT, null, status,
                new SessionDtos.Control("AGENT", 3, 1_700_000_000_000L),
                new SessionDtos.Viewport(1280, 720),
                null, null,
                1_700_000_000_000L, 1_700_000_001_000L, null, null, 1_700_000_002_000L, 600);
    }
}
