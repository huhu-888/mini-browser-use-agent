package com.minibrowser.server.m3.client;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * {@link HttpSessionClient} 契约测试：路径、请求头、请求体字段裁剪、响应扁平化、业务失败与 HTTP/网络错误映射。
 */
class HttpSessionClientTest {

    private static final String BASE = "http://m2-test.local/api";
    private static final String SESSION = "sess-1";
    private static final String PID = "project-1";
    private static final String TOKEN = "jwt-token";

    private MockRestServiceServer server;
    private HttpSessionClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new HttpSessionClient(builder, BASE);
    }

    // ------------------------------------------------------------------
    // createSession
    // ------------------------------------------------------------------

    @Test
    void createSessionPostsRunCommandAndFlattensControl() {
        server.expect(requestTo(BASE + "/sessions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Project-Id", PID))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andExpect(headerDoesNotExist("X-Service-Token"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.correlationId").value("run-1"))
                .andExpect(jsonPath("$.purpose").value("run"))
                .andExpect(jsonPath("$.profileRef").value("prof_ref_1"))
                .andExpect(jsonPath("$.viewport.width").value(1280))
                .andExpect(jsonPath("$.viewport.height").value(720))
                .andExpect(jsonPath("$.allowedDomains[0]").value("example.com"))
                .andExpect(jsonPath("$.idleTimeoutSeconds").doesNotExist())
                .andExpect(jsonPath("$.recording").doesNotExist())
                .andRespond(withStatus(HttpStatus.CREATED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"sessionId\":\"" + SESSION + "\",\"projectId\":\"" + PID + "\","
                                + "\"correlationId\":\"run-1\",\"status\":\"READY\","
                                + "\"control\":{\"holder\":\"AGENT\",\"version\":0,\"changedAt\":1800000000000},"
                                + "\"viewport\":{\"width\":1280,\"height\":720},"
                                + "\"createdAt\":1800000000000,\"readyAt\":1800000001500,"
                                + "\"lastFrameAt\":1800000001600,\"lastActiveAt\":1800000002000,"
                                + "\"controlUpdatedAt\":1800000000000}"));

        SessionInfo info = client.createSession(PID, TOKEN, new CreateSessionCommand("run-1", "prof_ref_1",
                null, null, List.of("example.com")));

        assertThat(info.sessionId()).isEqualTo(SESSION);
        assertThat(info.projectId()).isEqualTo(PID);
        assertThat(info.correlationId()).isEqualTo("run-1");
        assertThat(info.status()).isEqualTo("READY");
        assertThat(info.controlHolder()).isEqualTo("AGENT");
        assertThat(info.controlVersion()).isZero();
        assertThat(info.createdAt()).isEqualTo(1800000000000L);
        assertThat(info.readyAt()).isEqualTo(1800000001500L);
        assertThat(info.startedAt()).isEqualTo(1800000001500L);
        server.verify();
    }

    @Test
    void createSessionOmitsEmptyProfileRefAllowedDomainsAndIdleTimeout() {
        server.expect(requestTo(BASE + "/sessions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.correlationId").value("run-2"))
                .andExpect(jsonPath("$.purpose").value("run"))
                .andExpect(jsonPath("$.viewport.width").value(1280))
                .andExpect(jsonPath("$.viewport.height").value(720))
                .andExpect(jsonPath("$.profileRef").doesNotExist())
                .andExpect(jsonPath("$.allowedDomains").doesNotExist())
                .andExpect(jsonPath("$.idleTimeoutSeconds").doesNotExist())
                .andExpect(jsonPath("$.recording").doesNotExist())
                .andRespond(withStatus(HttpStatus.CREATED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"sessionId\":\"sess-2\",\"status\":\"READY\","
                                + "\"control\":{\"holder\":\"AGENT\",\"version\":0},\"createdAt\":1800000000000}"));

        SessionInfo info = client.createSession(PID, TOKEN, new CreateSessionCommand("run-2", "  "));

        assertThat(info.sessionId()).isEqualTo("sess-2");
        assertThat(info.controlVersion()).isZero();
        // readyAt 缺失时 startedAt 回退 createdAt
        assertThat(info.startedAt()).isEqualTo(1800000000000L);
        server.verify();
    }

    @Test
    void createSessionOmitsEmptyAllowedDomainsAndSendsCustomViewport() {
        server.expect(requestTo(BASE + "/sessions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.correlationId").value("run-3"))
                .andExpect(jsonPath("$.purpose").value("run"))
                .andExpect(jsonPath("$.viewport.width").value(800))
                .andExpect(jsonPath("$.viewport.height").value(600))
                .andExpect(jsonPath("$.allowedDomains").doesNotExist())
                .andExpect(jsonPath("$.profileRef").doesNotExist())
                .andRespond(withStatus(HttpStatus.CREATED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"sessionId\":\"sess-3\",\"status\":\"READY\","
                                + "\"control\":{\"holder\":\"AGENT\",\"version\":0},\"createdAt\":1800000000000}"));

        SessionInfo info = client.createSession(PID, TOKEN, new CreateSessionCommand("run-3", null,
                "run", new ViewportInfo(800, 600), List.of()));

        assertThat(info.sessionId()).isEqualTo("sess-3");
        server.verify();
    }

    @Test
    void createSessionMapsProblemJsonErrorToClientException() {
        server.expect(requestTo(BASE + "/sessions"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(429, "worker-capacity-exhausted", "no browser slot available")));

        assertThatThrownBy(() -> client.createSession(PID, TOKEN, new CreateSessionCommand("run-x", null)))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(429);
                    assertThat(ex.code()).isEqualTo("worker-capacity-exhausted");
                    assertThat(ex.detail()).isEqualTo("no browser slot available");
                });
        server.verify();
    }

    // ------------------------------------------------------------------
    // observe
    // ------------------------------------------------------------------

    @Test
    void observeGetsObservationAndFlattensControlNodesScreenshotAndDialog() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/observation"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Project-Id", PID))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andExpect(headerDoesNotExist("X-Service-Token"))
                .andRespond(withSuccess("{\"observationId\":\"obs-1\",\"sessionId\":\"" + SESSION + "\","
                        + "\"status\":\"RUNNING\","
                        + "\"control\":{\"holder\":\"AGENT\",\"version\":3,\"changedAt\":1800000000000},"
                        + "\"url\":\"https://example.com/login\",\"title\":\"Sign in\","
                        + "\"viewport\":{\"width\":1280,\"height\":720},"
                        + "\"screenshot\":{\"key\":\"obs/sess-1.png\","
                        + "\"url\":\"https://minio.test/obs/sess-1.png?sig=abc\","
                        + "\"expiresInSeconds\":300,\"width\":1280,\"height\":720,\"format\":\"png\","
                        + "\"capturedAt\":1800000002000},"
                        + "\"nodes\":["
                        + "{\"ref\":1,\"role\":\"textbox\",\"name\":\"Email\",\"value\":\"\",\"htmlTag\":\"input\","
                        + "\"bounds\":{\"x\":10,\"y\":20,\"width\":300,\"height\":40},"
                        + "\"enabled\":true,\"focused\":true,\"inViewport\":true},"
                        + "{\"ref\":2,\"role\":\"button\",\"name\":\"Continue\",\"htmlTag\":\"button\","
                        + "\"bounds\":{\"x\":10,\"y\":80,\"width\":120,\"height\":40},"
                        + "\"enabled\":true,\"focused\":false,\"inViewport\":true}],"
                        + "\"nodeTotal\":2,\"truncated\":false,"
                        + "\"dialog\":{\"kind\":\"confirm\",\"message\":\"Leave site?\"},"
                        + "\"capturedAt\":1800000002500,\"unknownUpstreamField\":\"ignored\"}",
                        MediaType.APPLICATION_JSON));

        ObservationInfo obs = client.observe(SESSION, PID, TOKEN);

        assertThat(obs.observationId()).isEqualTo("obs-1");
        assertThat(obs.controlHolder()).isEqualTo("AGENT");
        assertThat(obs.controlVersion()).isEqualTo(3);
        assertThat(obs.url()).isEqualTo("https://example.com/login");
        assertThat(obs.title()).isEqualTo("Sign in");
        assertThat(obs.viewport()).isEqualTo(new ViewportInfo(1280, 720));
        assertThat(obs.screenshot()).isEqualTo(new ScreenshotInfo(
                "obs/sess-1.png", "https://minio.test/obs/sess-1.png?sig=abc"));
        assertThat(obs.nodes()).hasSize(2);
        NodeInfo first = obs.nodes().get(0);
        assertThat(first.ref()).isEqualTo(1);
        assertThat(first.role()).isEqualTo("textbox");
        assertThat(first.name()).isEqualTo("Email");
        assertThat(first.value()).isEmpty();
        assertThat(first.htmlTag()).isEqualTo("input");
        assertThat(first.bounds()).isEqualTo(new BoundsInfo(10, 20, 300, 40));
        assertThat(first.enabled()).isTrue();
        assertThat(first.focused()).isTrue();
        assertThat(first.inViewport()).isTrue();
        NodeInfo second = obs.nodes().get(1);
        assertThat(second.ref()).isEqualTo(2);
        assertThat(second.role()).isEqualTo("button");
        assertThat(second.value()).isNull();
        assertThat(second.focused()).isFalse();
        assertThat(obs.nodeTotal()).isEqualTo(2);
        assertThat(obs.truncated()).isFalse();
        assertThat(obs.dialog()).isEqualTo(new DialogInfo("confirm", "Leave site?"));
        assertThat(obs.dialog().kind()).isEqualTo("confirm");
        assertThat(obs.dialog().message()).isEqualTo("Leave site?");
        assertThat(obs.capturedAt()).isEqualTo(1800000002500L);
        server.verify();
    }

    @Test
    void observeToleratesMissingDialogAndNullNodes() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/observation"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"observationId\":\"obs-2\",\"nodes\":null,"
                        + "\"control\":{\"holder\":\"AGENT\",\"version\":0},\"capturedAt\":1800000002500}",
                        MediaType.APPLICATION_JSON));

        ObservationInfo obs = client.observe(SESSION, PID, TOKEN);

        assertThat(obs.observationId()).isEqualTo("obs-2");
        assertThat(obs.nodes()).isEmpty();
        assertThat(obs.dialog()).isNull();
        assertThat(obs.screenshot()).isNull();
        assertThat(obs.controlVersion()).isZero();
        assertThat(obs.truncated()).isNull();
        server.verify();
    }

    // ------------------------------------------------------------------
    // act
    // ------------------------------------------------------------------

    @Test
    void actReturnsBusinessFailureFromHttp200WithoutThrowingAndOmitsNullFields() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/act"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Project-Id", PID))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.action").value("click"))
                .andExpect(jsonPath("$.observationId").value("obs-1"))
                .andExpect(jsonPath("$.ref").value(2))
                .andExpect(jsonPath("$.expectedVersion").value(3))
                .andExpect(jsonPath("$.target").doesNotExist())
                .andExpect(jsonPath("$.text").doesNotExist())
                .andExpect(jsonPath("$.key").doesNotExist())
                .andExpect(jsonPath("$.optionValue").doesNotExist())
                .andExpect(jsonPath("$.deltaX").doesNotExist())
                .andExpect(jsonPath("$.deltaY").doesNotExist())
                .andExpect(jsonPath("$.ms").doesNotExist())
                .andExpect(jsonPath("$.url").doesNotExist())
                .andRespond(withSuccess("{\"ok\":false,\"action\":\"click\",\"durationMs\":812,"
                        + "\"pageChanged\":false,\"staleRef\":true,\"url\":\"https://example.com/login\","
                        + "\"control\":{\"holder\":\"AGENT\",\"version\":3,\"changedAt\":1800000000000},"
                        + "\"error\":{\"code\":\"TARGET_NOT_FOUND\",\"message\":\"ref 2 no longer exists\"}}",
                        MediaType.APPLICATION_JSON));

        ActionOutcome outcome = client.act(SESSION, PID, TOKEN, new ActCommand("click", "obs-1", 2, null,
                null, null, null, null, null, null, null, 3));

        assertThat(outcome.ok()).isFalse();
        assertThat(outcome.action()).isEqualTo("click");
        assertThat(outcome.durationMs()).isEqualTo(812);
        assertThat(outcome.pageChanged()).isFalse();
        assertThat(outcome.staleRef()).isTrue();
        assertThat(outcome.url()).isEqualTo("https://example.com/login");
        assertThat(outcome.controlVersion()).isEqualTo(3);
        assertThat(outcome.controlHolder()).isEqualTo("AGENT");
        assertThat(outcome.errorCode()).isEqualTo("TARGET_NOT_FOUND");
        assertThat(outcome.errorMessage()).isEqualTo("ref 2 no longer exists");
        server.verify();
    }

    @Test
    void actSerializesNestedTargetAndTypeText() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/act"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.action").value("type"))
                .andExpect(jsonPath("$.observationId").value("obs-1"))
                .andExpect(jsonPath("$.ref").doesNotExist())
                .andExpect(jsonPath("$.target.role").value("textbox"))
                .andExpect(jsonPath("$.target.name").value("Email"))
                .andExpect(jsonPath("$.target.selector").doesNotExist())
                .andExpect(jsonPath("$.target.x").doesNotExist())
                .andExpect(jsonPath("$.text").value("alice@example.com"))
                .andExpect(jsonPath("$.expectedVersion").doesNotExist())
                .andRespond(withSuccess("{\"ok\":true,\"action\":\"type\",\"durationMs\":120,"
                        + "\"pageChanged\":false,\"staleRef\":false,\"url\":\"https://example.com/login\"}",
                        MediaType.APPLICATION_JSON));

        ActionOutcome outcome = client.act(SESSION, PID, TOKEN, new ActCommand("type", "obs-1", null,
                new ActTarget("textbox", "Email", null, null, null, null),
                "alice@example.com", null, null, null, null, null, null, null));

        assertThat(outcome.ok()).isTrue();
        assertThat(outcome.action()).isEqualTo("type");
        assertThat(outcome.durationMs()).isEqualTo(120);
        assertThat(outcome.pageChanged()).isFalse();
        assertThat(outcome.staleRef()).isFalse();
        assertThat(outcome.controlVersion()).isNull();
        assertThat(outcome.controlHolder()).isNull();
        assertThat(outcome.errorCode()).isNull();
        assertThat(outcome.errorMessage()).isNull();
        server.verify();
    }

    @Test
    void actMaps409ObservationStaleToM3ClientException() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/act"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Project-Id", PID))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andRespond(withStatus(HttpStatus.CONFLICT)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(409, "observation-stale", "observation obs-old is stale")));

        assertThatThrownBy(() -> client.act(SESSION, PID, TOKEN, new ActCommand("click", "obs-old", 1, null,
                null, null, null, null, null, null, null, null)))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo("observation-stale");
                    assertThat(ex.detail()).isEqualTo("observation obs-old is stale");
                    assertThat(ex.rawBody()).contains("observation-stale");
                });
        server.verify();
    }

    // ------------------------------------------------------------------
    // createSnapshot
    // ------------------------------------------------------------------

    @Test
    void createSnapshotPostsStepAndLabelAndParsesRef() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/snapshots"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Project-Id", PID))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.step").value(2))
                .andExpect(jsonPath("$.label").value("after-login"))
                .andRespond(withStatus(HttpStatus.CREATED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"key\":\"snapshots/sess-1/step-2.png\","
                                + "\"url\":\"https://minio.test/snapshot?sig=xyz\",\"capturedAt\":1800000003000}"));

        SnapshotRefInfo ref = client.createSnapshot(SESSION, PID, TOKEN, "after-login", 2);

        assertThat(ref.key()).isEqualTo("snapshots/sess-1/step-2.png");
        assertThat(ref.url()).isEqualTo("https://minio.test/snapshot?sig=xyz");
        assertThat(ref.capturedAt()).isEqualTo(1800000003000L);
        server.verify();
    }

    @Test
    void createSnapshotOmitsEmptyLabelAndNullStep() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/snapshots"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.step").doesNotExist())
                .andExpect(jsonPath("$.label").doesNotExist())
                .andRespond(withStatus(HttpStatus.CREATED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"key\":\"snapshots/sess-1/manual.png\","
                                + "\"url\":\"https://minio.test/snapshot?sig=abc\",\"capturedAt\":1800000003001}"));

        SnapshotRefInfo ref = client.createSnapshot(SESSION, PID, TOKEN, "  ", null);

        assertThat(ref.key()).isEqualTo("snapshots/sess-1/manual.png");
        server.verify();
    }

    // ------------------------------------------------------------------
    // transferControl
    // ------------------------------------------------------------------

    @Test
    void transferControlPostsExpectedVersionAndParsesControl() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/control"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Project-Id", PID))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.holder").value("HUMAN"))
                .andExpect(jsonPath("$.expectedVersion").value(3))
                .andExpect(jsonPath("$.reason").value("user_takeover"))
                .andRespond(withSuccess("{\"holder\":\"HUMAN\",\"version\":4,\"changedAt\":1800000004000}",
                        MediaType.APPLICATION_JSON));

        ControlInfo control = client.transferControl(SESSION, PID, TOKEN, "HUMAN", "user_takeover", 3);

        assertThat(control.holder()).isEqualTo("HUMAN");
        assertThat(control.version()).isEqualTo(4);
        assertThat(control.changedAt()).isEqualTo(1800000004000L);
        server.verify();
    }

    @Test
    void transferControlMaps409VersionConflictToM3ClientException() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/control"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.CONFLICT)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(409, "session-version-conflict", "control version changed")));

        assertThatThrownBy(() -> client.transferControl(SESSION, PID, TOKEN, "HUMAN", "user_takeover", 3))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo("session-version-conflict");
                    assertThat(ex.detail()).isEqualTo("control version changed");
                });
        server.verify();
    }

    // ------------------------------------------------------------------
    // stopSession / getSession
    // ------------------------------------------------------------------

    @Test
    void stopSessionPostsWithoutBodyAndAccepts202EmptyResponse() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/stop"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Project-Id", PID))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andExpect(content().string(""))
                .andRespond(withStatus(HttpStatus.ACCEPTED));

        client.stopSession(SESSION, PID, TOKEN);

        server.verify();
    }

    @Test
    void stopSessionMaps404SessionNotFoundToM3ClientException() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/stop"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(404, "session-not-found", "session does not exist")));

        assertThatThrownBy(() -> client.stopSession(SESSION, PID, TOKEN))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(404);
                    assertThat(ex.code()).isEqualTo("session-not-found");
                });
        server.verify();
    }

    @Test
    void stopSessionMaps409SessionStateConflictToM3ClientException() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/stop"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.CONFLICT)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(409, "session-state-conflict", "session is already stopping")));

        assertThatThrownBy(() -> client.stopSession(SESSION, PID, TOKEN))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(409);
                    assertThat(ex.code()).isEqualTo("session-state-conflict");
                });
        server.verify();
    }

    @Test
    void getSessionReturnsStatus() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Project-Id", PID))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andRespond(withSuccess("{\"sessionId\":\"" + SESSION + "\",\"projectId\":\"" + PID + "\","
                        + "\"status\":\"RUNNING\",\"control\":{\"holder\":\"AGENT\",\"version\":2,"
                        + "\"changedAt\":1800000000000},\"createdAt\":1800000000000}",
                        MediaType.APPLICATION_JSON));

        SessionStatusInfo status = client.getSession(SESSION, PID, TOKEN);

        assertThat(status.status()).isEqualTo("RUNNING");
        server.verify();
    }

    @Test
    void getSessionMaps404SessionNotFoundToM3ClientException() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(404, "session-not-found", "session does not exist")));

        assertThatThrownBy(() -> client.getSession(SESSION, PID, TOKEN))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(404);
                    assertThat(ex.code()).isEqualTo("session-not-found");
                });
        server.verify();
    }

    // ------------------------------------------------------------------
    // 网络异常与坏响应
    // ------------------------------------------------------------------

    @Test
    void networkErrorIsMappedToStatusZeroNetworkError() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/observation"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withException(new IOException("connection refused")));

        assertThatThrownBy(() -> client.observe(SESSION, PID, TOKEN))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isZero();
                    assertThat(ex.code()).isEqualTo("network-error");
                    assertThat(ex.rawBody()).isEmpty();
                    assertThat(ex.detail()).contains("connection refused");
                });
        server.verify();
    }

    @Test
    void nonJsonErrorUsesStatusFallbackCodeAndKeepsRawBody() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/observation"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE)
                        .contentType(MediaType.TEXT_HTML)
                        .body("<html>worker starting</html>"));

        assertThatThrownBy(() -> client.observe(SESSION, PID, TOKEN))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(503);
                    assertThat(ex.code()).isEqualTo("internal");
                    assertThat(ex.rawBody()).isEqualTo("<html>worker starting</html>");
                    assertThat(ex.detail()).contains("503").contains("worker starting");
                });
        server.verify();
    }

    @Test
    void malformed2xxBodyIsMappedTo502InvalidResponse() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/observation"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("not-json", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.observe(SESSION, PID, TOKEN))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(502);
                    assertThat(ex.code()).isEqualTo("invalid-response");
                    assertThat(ex.rawBody()).isEqualTo("not-json");
                });
        server.verify();
    }

    @Test
    void twoHundredMissingRequiredFieldsIsMappedTo502InvalidResponse() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/observation"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"url\":\"https://example.com\"}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.observe(SESSION, PID, TOKEN))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(502);
                    assertThat(ex.code()).isEqualTo("invalid-response");
                    assertThat(ex.detail()).contains("observationId");
                });
        server.verify();
    }

    @Test
    void blankSessionIdIsRejectedBeforeAnyRequest() {
        assertThatThrownBy(() -> client.observe(" ", PID, TOKEN))
                .isInstanceOf(IllegalArgumentException.class);
        server.verify();
    }

    @Test
    void bearerPrefixAlreadyPresentIsNotDuplicated() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andRespond(withSuccess("{\"sessionId\":\"" + SESSION + "\",\"status\":\"READY\"}",
                        MediaType.APPLICATION_JSON));

        SessionStatusInfo status = client.getSession(SESSION, PID, "Bearer " + TOKEN);

        assertThat(status.status()).isEqualTo("READY");
        server.verify();
    }

    private static String problemJson(int status, String code, String detail) {
        return "{\"type\":\"urn:minibrowser:error:" + code + "\",\"title\":\"" + code + "\",\"status\":" + status
                + ",\"detail\":\"" + detail + "\",\"code\":\"" + code + "\"}";
    }
}
