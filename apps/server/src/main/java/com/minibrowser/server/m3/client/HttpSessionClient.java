package com.minibrowser.server.m3.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;

/**
 * {@link SessionClient} 的 RestClient 实现。
 *
 * <p>base-url 取 {@code app.m3.contract-base-url}，默认 {@code http://localhost:8080/api}（已含 {@code /api}）。
 * 常规请求（createSession/observe/act/control/getSession）使用主 client（连接 5s、读取 60s）。
 * snapshot 和 stop 使用短超时 client（连接/读取各 5s），避免取证和清理长时间阻塞任务。
 * 所有 M2 请求都携带 {@code X-Project-Id} 与 {@code Authorization: Bearer <token>}（token 为空时不发后者）。
 */
@Component
public class HttpSessionClient implements SessionClient {

    private final RestClient client;
    private final RestClient shortTimeoutClient;

    /**
     * 生产构造器：base-url 取 {@code app.m3.contract-base-url}，默认 {@code http://localhost:8080/api}。
     */
    @Autowired
    public HttpSessionClient(
            @Value("${app.m3.contract-base-url:http://localhost:8080/api}") String baseUrl) {
        String normalized = ClientHttpSupport.normalizeBaseUrl(baseUrl);
        this.client = ClientHttpSupport.timeoutBuilder(ClientHttpSupport.DEFAULT_CONNECT_TIMEOUT_MS,
                ClientHttpSupport.DEFAULT_READ_TIMEOUT_MS).baseUrl(normalized).build();
        this.shortTimeoutClient = ClientHttpSupport.timeoutBuilder(ClientHttpSupport.SHORT_TIMEOUT_MS,
                ClientHttpSupport.SHORT_TIMEOUT_MS).baseUrl(normalized).build();
    }

    /**
     * 测试用构造器：使用调用方提供的 {@link RestClient.Builder}
     * （可先绑定 {@code MockRestServiceServer}）；不改动 builder 的 requestFactory，stop 复用主 client。
     */
    public HttpSessionClient(RestClient.Builder builder, String baseUrl) {
        this.client = builder.baseUrl(ClientHttpSupport.normalizeBaseUrl(baseUrl)).build();
        this.shortTimeoutClient = this.client;
    }

    @Override
    public SessionInfo createSession(String projectId, String bearerToken, CreateSessionCommand command) {
        ClientHttpSupport.requireText(projectId, "projectId");
        if (command == null) {
            throw new IllegalArgumentException("command 不能为空");
        }
        ClientHttpSupport.requireText(command.correlationId(), "correlationId");
        String operation = "POST /sessions";
        CreateSessionBody body = new CreateSessionBody(
                command.correlationId(),
                command.purpose(),
                ClientHttpSupport.blankToNull(command.profileRef()),
                command.viewport(),
                command.allowedDomains());
        ClientHttpSupport.RawResponse response = ClientHttpSupport.call(operation, () -> ClientHttpSupport.exchange(
                withProjectAuth(client.post()
                        .uri("/sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(ClientHttpSupport.toJson(body)), projectId, bearerToken)));
        if (!response.is2xx()) {
            var error = ClientHttpSupport.fail(operation, response.status(), response.body());
            if (response.status() == 429 && response.retryAfter() != null) {
                throw new M3ClientException(429, error.code(), error.detail(), response.body(),
                        RetryAfter.delayMs(response.retryAfter(), java.time.Instant.now()));
            }
            throw error;
        }
        SessionResponseWire wire = ClientHttpSupport.decode(operation, response, SessionResponseWire.class);
        if (ClientHttpSupport.isBlank(wire.sessionId())
                || ClientHttpSupport.isBlank(wire.status())
                || wire.control() == null
                || wire.control().version() == null) {
            throw ClientHttpSupport.invalidResponse(operation,
                    "上游 SessionResponse 缺少必填字段（sessionId/status/control）", response.body());
        }
        long startedAt = wire.readyAt() != null
                ? wire.readyAt()
                : (wire.createdAt() != null ? wire.createdAt() : System.currentTimeMillis());
        return new SessionInfo(
                wire.sessionId(),
                wire.projectId(),
                wire.correlationId(),
                wire.status(),
                wire.control().holder(),
                wire.control().version(),
                wire.createdAt(),
                wire.readyAt(),
                startedAt);
    }

    @Override
    public ObservationInfo observe(String sessionId, String projectId, String bearerToken) {
        ClientHttpSupport.requireText(sessionId, "sessionId");
        ClientHttpSupport.requireText(projectId, "projectId");
        String operation = "GET /sessions/" + sessionId + "/observation";
        ClientHttpSupport.RawResponse response = ClientHttpSupport.call(operation, () -> ClientHttpSupport.exchange(
                withProjectAuth(client.get().uri("/sessions/{sessionId}/observation", sessionId),
                        projectId, bearerToken)));
        if (!response.is2xx()) {
            throw ClientHttpSupport.fail(operation, response.status(), response.body());
        }
        ObservationWire wire = ClientHttpSupport.decode(operation, response, ObservationWire.class);
        if (ClientHttpSupport.isBlank(wire.observationId()) || wire.capturedAt() == null) {
            throw ClientHttpSupport.invalidResponse(operation,
                    "上游 Observation 缺少必填字段（observationId/capturedAt）", response.body());
        }
        ControlWire control = wire.control();
        return new ObservationInfo(
                wire.observationId(),
                control == null ? null : control.holder(),
                control == null || control.version() == null ? 0 : control.version(),
                wire.url(),
                wire.title(),
                wire.viewport(),
                wire.screenshot(),
                wire.nodes(),
                wire.nodeTotal(),
                wire.truncated(),
                wire.dialog(),
                wire.capturedAt(),
                wire.visibleText(),
                wire.visibleTextTruncated(),
                wire.visibleTextLength(), wire.mainHeading());
    }

    @Override
    public ActionOutcome act(String sessionId, String projectId, String bearerToken, ActCommand command) {
        ClientHttpSupport.requireText(sessionId, "sessionId");
        ClientHttpSupport.requireText(projectId, "projectId");
        if (command == null) {
            throw new IllegalArgumentException("command 不能为空");
        }
        String operation = "POST /sessions/" + sessionId + "/act";
        String authorization = ClientHttpSupport.authorizationHeaderValue(bearerToken);
        ClientHttpSupport.RawResponse response = ClientHttpSupport.call(operation, () -> ClientHttpSupport.exchange(
                client.post()
                        .uri("/sessions/{sessionId}/act", sessionId)
                        .headers(headers -> {
                            headers.set("X-Project-Id", projectId);
                            if (authorization != null) {
                                headers.set("Authorization", authorization);
                            }
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(ClientHttpSupport.toJson(command))));
        if (!response.is2xx()) {
            throw ClientHttpSupport.fail(operation, response.status(), response.body());
        }
        ActResultWire wire = ClientHttpSupport.decode(operation, response, ActResultWire.class);
        if (wire.ok() == null) {
            throw ClientHttpSupport.invalidResponse(operation,
                    "上游 ActResult 缺少必填字段（ok）", response.body());
        }
        ControlWire control = wire.control();
        ActErrorWire error = wire.error();
        return new ActionOutcome(
                wire.ok(),
                wire.action(),
                wire.durationMs(),
                wire.pageChanged(),
                wire.staleRef(),
                wire.url(),
                control == null ? null : control.version(),
                control == null ? null : control.holder(),
                error == null ? null : error.code(),
                error == null ? null : error.message());
    }

    @Override
    public SnapshotRefInfo createSnapshot(String sessionId, String projectId, String bearerToken,
                                          String label, Integer step) {
        ClientHttpSupport.requireText(sessionId, "sessionId");
        ClientHttpSupport.requireText(projectId, "projectId");
        String operation = "POST /sessions/" + sessionId + "/snapshots";
        String authorization = ClientHttpSupport.authorizationHeaderValue(bearerToken);
        SnapshotBody body = new SnapshotBody(step, ClientHttpSupport.blankToNull(label));
        RestClient target = shortTimeoutClient != null ? shortTimeoutClient : client;
        ClientHttpSupport.RawResponse response = ClientHttpSupport.call(operation, () -> ClientHttpSupport.exchange(
                target.post()
                        .uri("/sessions/{sessionId}/snapshots", sessionId)
                        .headers(headers -> {
                            headers.set("X-Project-Id", projectId);
                            if (authorization != null) {
                                headers.set("Authorization", authorization);
                            }
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(ClientHttpSupport.toJson(body))));
        if (!response.is2xx()) {
            throw ClientHttpSupport.fail(operation, response.status(), response.body());
        }
        SnapshotRefWire wire = ClientHttpSupport.decode(operation, response, SnapshotRefWire.class);
        if (ClientHttpSupport.isBlank(wire.key()) || ClientHttpSupport.isBlank(wire.url())
                || wire.capturedAt() == null) {
            throw ClientHttpSupport.invalidResponse(operation,
                    "上游 SnapshotRef 缺少必填字段（key/url/capturedAt）", response.body());
        }
        // 三个增量字段是可空的：M2 读不出尺寸时不下发，这里保持 null 透传，
        // 不许补 0 —— 补 0 会让产物列表显示「0 字节 / 0×0」而不是「未知」。
        return new SnapshotRefInfo(wire.key(), wire.url(), wire.capturedAt(),
                wire.sizeBytes(), wire.width(), wire.height());
    }

    @Override
    public ControlInfo transferControl(String sessionId, String projectId, String bearerToken,
                                       String holder, String reason, Integer expectedVersion) {
        ClientHttpSupport.requireText(sessionId, "sessionId");
        ClientHttpSupport.requireText(projectId, "projectId");
        String operation = "POST /sessions/" + sessionId + "/control";
        String authorization = ClientHttpSupport.authorizationHeaderValue(bearerToken);
        ControlBody body = new ControlBody(holder, expectedVersion, ClientHttpSupport.blankToNull(reason));
        ClientHttpSupport.RawResponse response = ClientHttpSupport.call(operation, () -> ClientHttpSupport.exchange(
                client.post()
                        .uri("/sessions/{sessionId}/control", sessionId)
                        .headers(headers -> {
                            headers.set("X-Project-Id", projectId);
                            if (authorization != null) {
                                headers.set("Authorization", authorization);
                            }
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(ClientHttpSupport.toJson(body))));
        if (!response.is2xx()) {
            throw ClientHttpSupport.fail(operation, response.status(), response.body());
        }
        ControlWire wire = ClientHttpSupport.decode(operation, response, ControlWire.class);
        if (ClientHttpSupport.isBlank(wire.holder()) || wire.version() == null) {
            throw ClientHttpSupport.invalidResponse(operation,
                    "上游 Control 缺少必填字段（holder/version）", response.body());
        }
        return new ControlInfo(wire.holder(), wire.version(), wire.changedAt());
    }

    @Override
    public void stopSession(String sessionId, String projectId, String bearerToken) {
        ClientHttpSupport.requireText(sessionId, "sessionId");
        ClientHttpSupport.requireText(projectId, "projectId");
        String operation = "POST /sessions/" + sessionId + "/stop";
        RestClient target = shortTimeoutClient != null ? shortTimeoutClient : client;
        ClientHttpSupport.RawResponse response = ClientHttpSupport.call(operation, () -> ClientHttpSupport.exchange(
                withProjectAuth(target.post().uri("/sessions/{sessionId}/stop", sessionId), projectId, bearerToken)));
        if (!response.is2xx()) {
            throw ClientHttpSupport.fail(operation, response.status(), response.body());
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record SessionPage(List<SessionResponseWire> items) {}

    @Override
    public boolean hasReadySession(String projectId, String bearerToken, String correlationId) {
        ClientHttpSupport.requireText(projectId, "projectId");
        ClientHttpSupport.requireText(correlationId, "correlationId");
        String op = "GET /sessions";
        // M2 一期同时最多 4 个运行会话。只查看最近一页 READY，未匹配也不能证明请求没有到达。
        var response = ClientHttpSupport.call(op, () -> ClientHttpSupport.exchange(withProjectAuth(
                shortTimeoutClient.get().uri("/sessions?status=READY&page=0&size=100"), projectId, bearerToken)));
        if (!response.is2xx()) throw ClientHttpSupport.fail(op, response.status(), response.body());
        var page = ClientHttpSupport.decode(op, response, SessionPage.class);
        return page.items() != null && page.items().stream().anyMatch(item -> item != null
                && "READY".equals(item.status()) && projectId.equals(item.projectId())
                && correlationId.equals(item.correlationId()));
    }

    @Override
    public SessionStatusInfo getSession(String sessionId, String projectId, String bearerToken) {
        ClientHttpSupport.requireText(sessionId, "sessionId");
        ClientHttpSupport.requireText(projectId, "projectId");
        String operation = "GET /sessions/" + sessionId;
        ClientHttpSupport.RawResponse response = ClientHttpSupport.call(operation, () -> ClientHttpSupport.exchange(
                withProjectAuth(client.get().uri("/sessions/{sessionId}", sessionId), projectId, bearerToken)));
        if (!response.is2xx()) {
            throw ClientHttpSupport.fail(operation, response.status(), response.body());
        }
        SessionResponseWire wire = ClientHttpSupport.decode(operation, response, SessionResponseWire.class);
        if (ClientHttpSupport.isBlank(wire.status())) {
            throw ClientHttpSupport.invalidResponse(operation,
                    "上游 SessionResponse 缺少必填字段（status）", response.body());
        }
        ControlInfo control = null;
        if (wire.control() != null && wire.control().holder() != null && wire.control().version() != null) {
            control = new ControlInfo(wire.control().holder(), wire.control().version(), wire.control().changedAt());
        }
        return new SessionStatusInfo(wire.status(), control);
    }

    /**
     * 给请求补充 {@code X-Project-Id} 与可选的 {@code Authorization} 头。
     */
    private static RestClient.RequestHeadersSpec<?> withProjectAuth(RestClient.RequestHeadersSpec<?> spec,
                                                                     String projectId, String bearerToken) {
        String authorization = ClientHttpSupport.authorizationHeaderValue(bearerToken);
        return spec.headers(headers -> {
            headers.set("X-Project-Id", projectId);
            if (authorization != null) {
                headers.set("Authorization", authorization);
            }
        });
    }

    // ---------------------------------------------------------------------
    // 请求体 wire record：只包含契约允许的字段，null 字段不发送
    // ---------------------------------------------------------------------

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record CreateSessionBody(
            String correlationId,
            String purpose,
            String profileRef,
            ViewportInfo viewport,
            List<String> allowedDomains
    ) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record SnapshotBody(Integer step, String label) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record ControlBody(String holder, Integer expectedVersion, String reason) {
    }

    // ---------------------------------------------------------------------
    // 响应体 wire record：容忍上游新增字段，随后映射为稳定的公开 record
    // ---------------------------------------------------------------------

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record SessionResponseWire(
            String sessionId,
            String projectId,
            String correlationId,
            String status,
            ControlWire control,
            Long createdAt,
            Long readyAt
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ControlWire(String holder, Integer version, Long changedAt) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ObservationWire(
            String observationId,
            String status,
            ControlWire control,
            String url,
            String title,
            ViewportInfo viewport,
            ScreenshotInfo screenshot,
            List<NodeInfo> nodes,
            Integer nodeTotal,
            Boolean truncated,
            DialogInfo dialog,
            Long capturedAt,
            String visibleText,
            Boolean visibleTextTruncated,
            Integer visibleTextLength,
            String mainHeading
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ActResultWire(
            Boolean ok,
            String action,
            Integer durationMs,
            Boolean pageChanged,
            Boolean staleRef,
            String url,
            ControlWire control,
            ActErrorWire error
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ActErrorWire(String code, String message) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record SnapshotRefWire(String key, String url, Long capturedAt,
                                   Long sizeBytes, Integer width, Integer height) {
    }
}
