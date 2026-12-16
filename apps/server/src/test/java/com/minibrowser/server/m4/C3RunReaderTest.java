package com.minibrowser.server.m4;

import com.minibrowser.server.contract.model.RunDetail;
import com.minibrowser.server.contract.model.RunStatus;
import com.minibrowser.server.m4.adapter.C3RunReader;
import com.minibrowser.server.m4.api.ReplayProblem;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * C3RunReader HTTP 契约测试：Run 读取必须携带 X-Project-Id/Authorization，
 * 并保持 C3 的 401/403/404 归属语义（403 project-mismatch / 404 run-not-found）。
 */
class C3RunReaderTest {

    private static final String BASE = "http://c3.test/api";

    private MockRestServiceServer server;
    private C3RunReader reader;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        reader = new C3RunReader(builder, BASE);
    }

    @Test
    void runIsReadWithProjectScopedHeadersAndParsed() {
        UUID runId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        server.expect(requestTo(BASE + "/runs/" + runId))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Project-Id", "project-1"))
                .andExpect(header("Authorization", "Bearer token"))
                .andRespond(withSuccess(
                        "{\"runId\":\"" + runId + "\",\"taskId\":\"" + taskId + "\",\"status\":\"SUCCEEDED\","
                                + "\"controlVersion\":2,\"createdAt\":1800000000000,\"sessionId\":\"session-1\"}",
                        MediaType.APPLICATION_JSON));

        RunDetail run = reader.get("project-1", "Bearer token", runId);

        assertThat(run.getRunId()).isEqualTo(runId);
        assertThat(run.getTaskId()).isEqualTo(taskId);
        assertThat(run.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(run.getSessionId()).isEqualTo("session-1");
        server.verify();
    }

    @Test
    void crossProjectRunIsMappedTo403ProjectMismatch() {
        UUID runId = UUID.randomUUID();
        server.expect(requestTo(BASE + "/runs/" + runId))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Project-Id", "project-2"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body("{\"type\":\"urn:minibrowser:error:project-mismatch\",\"title\":\"t\","
                                + "\"status\":403,\"detail\":\"该 Run 不属于当前项目\",\"code\":\"project-mismatch\"}"));

        assertThatThrownBy(() -> reader.get("project-2", "Bearer token", runId))
                .isInstanceOfSatisfying(ReplayProblem.class, problem -> {
                    assertThat(problem.status()).isEqualTo(403);
                    assertThat(problem.code()).isEqualTo("project-mismatch");
                });
        server.verify();
    }

    @Test
    void missingRunInProjectIsMappedTo404RunNotFound() {
        UUID runId = UUID.randomUUID();
        server.expect(requestTo(BASE + "/runs/" + runId))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body("{\"type\":\"urn:minibrowser:error:run-not-found\",\"title\":\"t\","
                                + "\"status\":404,\"detail\":\"本项目内不存在该 Run\",\"code\":\"run-not-found\"}"));

        assertThatThrownBy(() -> reader.get("project-1", "Bearer token", runId))
                .isInstanceOfSatisfying(ReplayProblem.class, problem -> {
                    assertThat(problem.status()).isEqualTo(404);
                    assertThat(problem.code()).isEqualTo("run-not-found");
                });
        server.verify();
    }

    @Test
    void expiredTokenIsMappedTo401Unauthenticated() {
        UUID runId = UUID.randomUUID();
        server.expect(requestTo(BASE + "/runs/" + runId))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body("{\"type\":\"urn:minibrowser:error:unauthenticated\",\"title\":\"t\","
                                + "\"status\":401,\"detail\":\"登录已过期\",\"code\":\"unauthenticated\"}"));

        assertThatThrownBy(() -> reader.get("project-1", "Bearer expired", runId))
                .isInstanceOfSatisfying(ReplayProblem.class, problem -> {
                    assertThat(problem.status()).isEqualTo(401);
                    assertThat(problem.code()).isEqualTo("unauthenticated");
                });
        server.verify();
    }

    @Test
    void upstreamServerErrorIsMappedTo500Internal() {
        UUID runId = UUID.randomUUID();
        server.expect(requestTo(BASE + "/runs/" + runId))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        assertThatThrownBy(() -> reader.get("project-1", "Bearer token", runId))
                .isInstanceOfSatisfying(ReplayProblem.class, problem -> {
                    assertThat(problem.status()).isEqualTo(500);
                    assertThat(problem.code()).isEqualTo("internal");
                });
        server.verify();
    }
}
