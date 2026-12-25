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
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** M4 消费 C3 GET /runs/{runId} 的契约测试：请求头透传、响应反序列化与错误码映射。 */
class C3RunReaderTest {

    private static final String BASE = "http://c3-test.local/api";
    private static final String PID = "project-1";
    private static final String TOKEN = "jwt-token";
    private static final UUID RUN_ID = UUID.fromString("b3737a0f-4a13-410d-a84c-57bcd09cddd6");
    private static final UUID TASK_ID = UUID.fromString("11de4850-3bda-47d3-9504-1b677666c52b");

    private MockRestServiceServer server;
    private C3RunReader reader;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        reader = new C3RunReader(builder, BASE);
    }

    @Test
    void readsRunWithForwardedProjectAndAuthorization() {
        server.expect(requestTo(BASE + "/runs/" + RUN_ID))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Project-Id", PID))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andRespond(withSuccess("{\"runId\":\"" + RUN_ID + "\","
                        + "\"taskId\":\"" + TASK_ID + "\",\"status\":\"SUCCEEDED\","
                        + "\"sessionId\":\"session-1\",\"sessionStatus\":\"STOPPED\","
                        + "\"controlVersion\":0,\"stepsUsed\":3,\"maxSteps\":10,"
                        + "\"failureSeq\":null,\"evidenceScreenshots\":[],"
                        + "\"startedAt\":1797751889557,\"finishedAt\":1797751970076,"
                        + "\"evidenceRetentionUntil\":1800343970076,\"createdAt\":1797751889379}",
                        MediaType.APPLICATION_JSON));

        RunDetail run = reader.get(PID, "Bearer " + TOKEN, RUN_ID);

        assertThat(run.getRunId()).isEqualTo(RUN_ID);
        assertThat(run.getTaskId()).isEqualTo(TASK_ID);
        assertThat(run.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(run.getSessionId()).isEqualTo("session-1");
        assertThat(run.getFailureSeq()).isNull();
        assertThat(run.getEvidenceRetentionUntil()).isEqualTo(1800343970076L);
        server.verify();
    }

    @Test
    void blankAuthorizationIsNotForwarded() {
        server.expect(requestTo(BASE + "/runs/" + RUN_ID))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Project-Id", PID))
                .andExpect(headerDoesNotExist("Authorization"))
                .andRespond(withSuccess("{\"runId\":\"" + RUN_ID + "\","
                        + "\"taskId\":\"" + TASK_ID + "\",\"status\":\"QUEUED\","
                        + "\"controlVersion\":0,\"createdAt\":1797751889379}",
                        MediaType.APPLICATION_JSON));

        RunDetail run = reader.get(PID, "  ", RUN_ID);

        assertThat(run.getStatus()).isEqualTo(RunStatus.QUEUED);
        server.verify();
    }

    @Test
    void mapsNotFoundToRunNotFoundProblem() {
        server.expect(requestTo(BASE + "/runs/" + RUN_ID))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(404, "run-not-found", "run 不存在")));

        assertProblem(() -> reader.get(PID, "Bearer " + TOKEN, RUN_ID), 404, "run-not-found");
        server.verify();
    }

    @Test
    void mapsForbiddenToProjectMismatchProblem() {
        server.expect(requestTo(BASE + "/runs/" + RUN_ID))
                .andRespond(withStatus(HttpStatus.FORBIDDEN)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(403, "project-mismatch", "无权访问")));

        assertProblem(() -> reader.get(PID, "Bearer " + TOKEN, RUN_ID), 403, "project-mismatch");
        server.verify();
    }

    @Test
    void mapsUnauthorizedToUnauthenticatedProblem() {
        server.expect(requestTo(BASE + "/runs/" + RUN_ID))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(401, "unauthenticated", "token 无效")));

        assertProblem(() -> reader.get(PID, "Bearer " + TOKEN, RUN_ID), 401, "unauthenticated");
        server.verify();
    }

    @Test
    void mapsUpstreamServerErrorToInternalProblem() {
        server.expect(requestTo(BASE + "/runs/" + RUN_ID))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(500, "internal", "boom")));

        assertProblem(() -> reader.get(PID, "Bearer " + TOKEN, RUN_ID), 500, "internal");
        server.verify();
    }

    private static void assertProblem(Runnable action, int status, String code) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(ReplayProblem.class, ex -> {
                    assertThat(ex.status()).isEqualTo(status);
                    assertThat(ex.code()).isEqualTo(code);
                });
    }

    private static String problemJson(int status, String code, String detail) {
        return "{\"type\":\"urn:minibrowser:error:" + code + "\","
                + "\"title\":\"" + code + "\",\"status\":" + status + ","
                + "\"detail\":\"" + detail + "\",\"code\":\"" + code + "\"}";
    }
}
