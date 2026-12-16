package com.minibrowser.server.m4;

import com.minibrowser.server.contract.model.Recording;
import com.minibrowser.server.m4.adapter.C2RecordingReader;
import com.minibrowser.server.m4.api.ReplayProblem;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * C2RecordingReader HTTP 契约测试（MockRestServiceServer，不依赖 Spring 上下文与网络）。
 * 重点：404 不能一律当 DISABLED；410 / recording-expired / 会话快照里的 retentionUntil 要能表达 EXPIRED。
 */
class C2RecordingReaderTest {

    private static final String BASE = "http://c2.test/api";
    private static final String RECORDING_URL = BASE + "/sessions/session-1/recording";
    private static final String SESSION_URL = BASE + "/sessions/session-1";

    private MockRestServiceServer server;
    private C2RecordingReader reader;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        reader = new C2RecordingReader(builder, BASE);
    }

    // ------------------------------------------------- 正常读取

    @Test
    void readyRecordingIsReadDirectlyWithProjectAndAuthorizationHeaders() {
        server.expect(requestTo(RECORDING_URL))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Project-Id", "project-1"))
                .andExpect(header("Authorization", "Bearer token"))
                .andRespond(withSuccess(
                        "{\"mode\":\"KEYFRAMES\",\"status\":\"READY\",\"retentionUntil\":1900000000000,\"frameCount\":12}",
                        MediaType.APPLICATION_JSON));

        Optional<Recording> result = reader.find("project-1", "Bearer token", "session-1");

        assertThat(result).isPresent();
        assertThat(result.get().getStatus()).isEqualTo(Recording.StatusEnum.READY);
        assertThat(result.get().getRetentionUntil()).isEqualTo(1_900_000_000_000L);
        assertThat(result.get().getFrameCount()).isEqualTo(12);
        server.verify();
    }

    // ------------------------------------------------- 404 的结构化区分

    @Test
    void notFoundRecordingWithExpiredEmbeddedRecordingIsReturnedForExpiredClassification() {
        long expiredRetention = 1_600_000_000_000L;
        server.expect(requestTo(RECORDING_URL))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Project-Id", "project-1"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problem("recording-not-found", 404, "录像不存在，或已过留存期")));
        server.expect(requestTo(SESSION_URL))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Project-Id", "project-1"))
                .andExpect(header("Authorization", "Bearer token"))
                .andRespond(withSuccess(
                        sessionJson(true, "READY", expiredRetention, 3),
                        MediaType.APPLICATION_JSON));

        Optional<Recording> result = reader.find("project-1", "Bearer token", "session-1");

        assertThat(result).isPresent();
        assertThat(result.get().getStatus()).isEqualTo(Recording.StatusEnum.READY);
        assertThat(result.get().getRetentionUntil()).isEqualTo(expiredRetention);
        server.verify();
    }

    @Test
    void notFoundRecordingForSessionWithoutRecordingIsEmpty() {
        server.expect(requestTo(RECORDING_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problem("recording-not-found", 404, "录像不存在，或已过留存期")));
        server.expect(requestTo(SESSION_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(sessionJson(false, null, null, 0), MediaType.APPLICATION_JSON));

        Optional<Recording> result = reader.find("project-1", "Bearer token", "session-1");

        assertThat(result).isEmpty();
        server.verify();
    }

    @Test
    void gatewayNotFoundWithoutProblemCodeFallsBackToSessionSnapshot() {
        server.expect(requestTo(RECORDING_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.TEXT_PLAIN)
                        .body("Not Found"));
        server.expect(requestTo(SESSION_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(
                        sessionJson(true, "RECORDING", 1_900_000_000_000L, 4),
                        MediaType.APPLICATION_JSON));

        Optional<Recording> result = reader.find("project-1", "Bearer token", "session-1");

        assertThat(result).isPresent();
        assertThat(result.get().getStatus()).isEqualTo(Recording.StatusEnum.RECORDING);
        assertThat(result.get().getFrameCount()).isEqualTo(4);
        server.verify();
    }

    // ------------------------------------------------- 明确过期：410 / recording-expired

    @Test
    void recordingExpiredProblemCodeMapsToExpiredMarkerWithoutSessionFallback() {
        server.expect(requestTo(RECORDING_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problem("recording-expired", 404, "录像已过留存期")));

        Optional<Recording> result = reader.find("project-1", "Bearer token", "session-1");

        assertThat(result).isPresent();
        assertThat(result.get().getRetentionUntil()).isEqualTo(0L);
        assertThat(result.get().getStatus()).isEqualTo(Recording.StatusEnum.READY);
        // 没有为 session 声明任何期望：再发一次 /sessions 请求会直接失败。
        server.verify();
    }

    @Test
    void gone410OnRecordingIsTreatedAsExpiredEvenWhenSessionIsGone() {
        server.expect(requestTo(RECORDING_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.GONE)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problem("recording-expired", 410, "录像已过留存期")));
        server.expect(requestTo(SESSION_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.GONE)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problem("session-expired", 410, "会话已过留存期")));

        Optional<Recording> result = reader.find("project-1", "Bearer token", "session-1");

        assertThat(result).isPresent();
        assertThat(result.get().getRetentionUntil()).isEqualTo(0L);
        server.verify();
    }

    @Test
    void gone410OnRecordingUsesSessionSnapshotRetentionWhenAvailable() {
        long pastRetention = 1_500_000_000_000L;
        server.expect(requestTo(RECORDING_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.GONE));
        server.expect(requestTo(SESSION_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(
                        sessionJson(true, "READY", pastRetention, 7), MediaType.APPLICATION_JSON));

        Optional<Recording> result = reader.find("project-1", "Bearer token", "session-1");

        assertThat(result).isPresent();
        assertThat(result.get().getRetentionUntil()).isEqualTo(pastRetention);
        assertThat(result.get().getStatus()).isEqualTo(Recording.StatusEnum.READY);
        server.verify();
    }

    @Test
    void gone410OnSessionFallbackIsExpiredNotEmptySoResolverCanReportExpired() {
        // 旧实现把会话 404/410 都吞成 Optional.empty() → DISABLED。410 必须保留“已过期”语义。
        server.expect(requestTo(RECORDING_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problem("recording-not-found", 404, "录像不存在，或已过留存期")));
        server.expect(requestTo(SESSION_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.GONE)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problem("session-expired", 410, "会话已过留存期")));

        Optional<Recording> result = reader.find("project-1", "Bearer token", "session-1");

        assertThat(result).isPresent();
        assertThat(result.get().getRetentionUntil()).isEqualTo(0L);
        server.verify();
    }

    // ------------------------------------------------- 明确的空结果（不猜）

    @Test
    void explicitSessionNotFoundProblemCodeIsEmptyWithoutSessionRequest() {
        server.expect(requestTo(RECORDING_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problem("session-not-found", 404, "会话不存在")));

        Optional<Recording> result = reader.find("project-1", "Bearer token", "session-1");

        assertThat(result).isEmpty();
        server.verify();
    }

    @Test
    void explicitRecordingDisabledProblemCodeIsEmptyWithoutSessionRequest() {
        server.expect(requestTo(RECORDING_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problem("recording-disabled", 404, "录像未启用")));

        Optional<Recording> result = reader.find("project-1", "Bearer token", "session-1");

        assertThat(result).isEmpty();
        server.verify();
    }

    @Test
    void notFoundSessionDuringFallbackIsEmpty() {
        server.expect(requestTo(RECORDING_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problem("recording-not-found", 404, "录像不存在，或已过留存期")));
        server.expect(requestTo(SESSION_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problem("session-not-found", 404, "会话不存在")));

        Optional<Recording> result = reader.find("project-1", "Bearer token", "session-1");

        assertThat(result).isEmpty();
        server.verify();
    }

    // ------------------------------------------------- 归属 / 认证 / 上游错误

    @Test
    void projectMismatchOnRecordingIsMappedTo403AndDoesNotFallBack() {
        server.expect(requestTo(RECORDING_URL))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Project-Id", "project-2"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problem("project-mismatch", 403, "资源不属于该项目")));

        assertThatThrownBy(() -> reader.find("project-2", "Bearer token", "session-1"))
                .isInstanceOfSatisfying(ReplayProblem.class, problem -> {
                    assertThat(problem.status()).isEqualTo(403);
                    assertThat(problem.code()).isEqualTo("project-mismatch");
                });
        server.verify();
    }

    @Test
    void projectMismatchOnSessionFallbackIsMappedTo403NotDisabled() {
        server.expect(requestTo(RECORDING_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problem("recording-not-found", 404, "录像不存在，或已过留存期")));
        server.expect(requestTo(SESSION_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.FORBIDDEN)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problem("project-mismatch", 403, "资源不属于该项目")));

        assertThatThrownBy(() -> reader.find("project-2", "Bearer token", "session-1"))
                .isInstanceOfSatisfying(ReplayProblem.class, problem -> {
                    assertThat(problem.status()).isEqualTo(403);
                    assertThat(problem.code()).isEqualTo("project-mismatch");
                });
        server.verify();
    }

    @Test
    void unauthenticatedOnRecordingIsMappedTo401() {
        server.expect(requestTo(RECORDING_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problem("unauthenticated", 401, "登录已过期")));

        assertThatThrownBy(() -> reader.find("project-1", "Bearer expired", "session-1"))
                .isInstanceOfSatisfying(ReplayProblem.class, problem -> {
                    assertThat(problem.status()).isEqualTo(401);
                    assertThat(problem.code()).isEqualTo("unauthenticated");
                });
        server.verify();
    }

    @Test
    void upstreamServerErrorOnRecordingIsMappedTo500Internal() {
        server.expect(requestTo(RECORDING_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        assertThatThrownBy(() -> reader.find("project-1", "Bearer token", "session-1"))
                .isInstanceOfSatisfying(ReplayProblem.class, problem -> {
                    assertThat(problem.status()).isEqualTo(500);
                    assertThat(problem.code()).isEqualTo("internal");
                });
        server.verify();
    }

    // ------------------------------------------------- helpers

    private static String problem(String code, int status, String detail) {
        return "{\"type\":\"urn:minibrowser:error:" + code + "\",\"title\":\"t\",\"status\":" + status
                + ",\"detail\":\"" + detail + "\",\"code\":\"" + code + "\"}";
    }

    private static String sessionJson(boolean withRecording, String recordingStatus,
                                      Long retentionUntil, int frameCount) {
        StringBuilder json = new StringBuilder();
        json.append("{\"sessionId\":\"session-1\",\"projectId\":\"project-1\",\"status\":\"STOPPED\",")
                .append("\"control\":{\"holder\":\"AGENT\",\"version\":1},\"createdAt\":1");
        if (withRecording) {
            json.append(",\"recording\":{\"mode\":\"KEYFRAMES\",\"status\":\"").append(recordingStatus)
                    .append("\",\"frameCount\":").append(frameCount)
                    .append(",\"startedAt\":1,\"durationMs\":10,\"readyAt\":2")
                    .append(",\"retentionUntil\":").append(retentionUntil).append("}");
        }
        json.append("}");
        return json.toString();
    }
}
