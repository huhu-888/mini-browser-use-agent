package com.minibrowser.server.m3.client;

import com.minibrowser.server.m3.agent.ActionExecutor;
import com.minibrowser.server.m3.agent.AgentAction;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 使用生产 HTTP 传输和本机临时端口，覆盖 MockRestServiceServer 不经过的响应流处理。 */
class ActionHttpRegressionTest {

    @ParameterizedTest
    @ValueSource(strings = {"navigate", "wait"})
    void sendsCurrentObservationAndControlVersion(String action) throws IOException {
        var sent = new AtomicReference<String>();
        var server = responder(200, "{\"ok\":true}", sent);
        try {
            var observation = new ObservationInfo("obs-current", "AGENT", 7, "about:blank", "", null,
                    null, List.of(), 0, false, null, System.currentTimeMillis());
            Map<String, Object> args = action.equals("navigate") ? Map.of("url", "https://example.com/") : Map.of("ms", 500);
            var decision = new AgentAction(action, args, null, null, null, null);
            var result = new ActionExecutor(client(server)).execute("s1", "p1", "test", 7, observation, decision);
            assertThat(result.ok()).isTrue();
            var body = ClientHttpSupport.MAPPER.readTree(sent.get());
            assertThat(body.path("action").asText()).isEqualTo(action);
            assertThat(body.path("observationId").asText()).isEqualTo("obs-current");
            assertThat(body.path("expectedVersion").asInt()).isEqualTo(7);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectionPreservesProblemInsteadOfBecomingNetworkError() throws IOException {
        String body = "{\"status\":400,\"code\":\"invalid-argument\",\"detail\":\"observationId 必填\"}";
        checkError(400, body, "invalid-argument", "observationId 必填");
    }

    @Test
    void emptyErrorResponseStillHasAnHttpStatus() throws IOException {
        checkError(400, "", "invalid-argument", "HTTP 400");
    }

    @Test
    void staleObservationKeepsItsSpecificCode() throws IOException {
        checkError(409, "{\"code\":\"observation-stale\",\"detail\":\"stale ref\"}", "observation-stale", "stale ref");
    }

    private void checkError(int status, String body, String code, String detail) throws IOException {
        var server = responder(status, body, new AtomicReference<>());
        try {
            var session = client(server);
            var command = new ActCommand("wait", "obs-old", null, null, null, null, null, null, null, 500, null, 7);
            assertThatThrownBy(() -> session.act("s1", "p1", "test", command))
                    .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                        assertThat(ex.status()).isEqualTo(status);
                        assertThat(ex.code()).isEqualTo(code);
                        assertThat(ex.detail()).contains(detail);
                        assertThat(ex.rawBody()).isEqualTo(body);
                    });
        } finally {
            server.stop(0);
        }
    }

    private HttpSessionClient client(HttpServer server) {
        return new HttpSessionClient("http://127.0.0.1:" + server.getAddress().getPort() + "/api");
    }

    private HttpServer responder(int status, String body, AtomicReference<String> sent) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/sessions/s1/act", exchange -> {
            try (exchange) {
                sent.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", status == 200 ? "application/json" : "application/problem+json");
                exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
                if (bytes.length > 0) exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        return server;
    }
}
