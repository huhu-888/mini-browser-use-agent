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
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** M4 消费 C2 Recording 的契约测试：404 回退会话、时间轴字段与错误码映射。 */
class C2RecordingReaderTest {

    private static final String BASE = "http://c2-test.local/api";
    private static final String PID = "project-1";
    private static final String TOKEN = "jwt-token";
    private static final String SESSION = "session-1";

    private MockRestServiceServer server;
    private C2RecordingReader reader;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        reader = new C2RecordingReader(builder, BASE);
    }

    @Test
    void readsReadyRecordingAndForwardsAuthHeaders() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/recording"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Project-Id", PID))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andRespond(withSuccess(recordingJson("READY", 1802592000000L), MediaType.APPLICATION_JSON));

        Optional<Recording> result = reader.find(PID, "Bearer " + TOKEN, SESSION);

        assertThat(result).isPresent();
        Recording recording = result.orElseThrow();
        assertThat(recording.getStatus()).isEqualTo(Recording.StatusEnum.READY);
        assertThat(recording.getStartedAt()).isEqualTo(1800000000000L);
        assertThat(recording.getDurationMs()).isEqualTo(5223L);
        assertThat(recording.getFrameCount()).isEqualTo(9);
        assertThat(recording.getRetentionUntil()).isEqualTo(1802592000000L);
        server.verify();
    }

    @Test
    void recordingNotFoundFallsBackToSessionForRetentionAndDisabledDistinction() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/recording"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(404, "recording-not-found", "recording 不存在或已过期")));
        server.expect(requestTo(BASE + "/sessions/" + SESSION))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Project-Id", PID))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andRespond(withSuccess(sessionWithRecordingJson(), MediaType.APPLICATION_JSON));

        Optional<Recording> result = reader.find(PID, "Bearer " + TOKEN, SESSION);

        assertThat(result).isPresent();
        assertThat(result.orElseThrow().getRetentionUntil()).isEqualTo(1800000001000L);
        server.verify();
    }

    @Test
    void missingSessionAndMissingRecordingReturnsEmpty() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/recording"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(404, "recording-not-found", "recording 不存在")));
        server.expect(requestTo(BASE + "/sessions/" + SESSION))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(404, "session-not-found", "session 不存在")));

        assertThat(reader.find(PID, "Bearer " + TOKEN, SESSION)).isEmpty();
        server.verify();
    }

    @Test
    void mapsForbiddenRecordingToProjectMismatch() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/recording"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(403, "project-mismatch", "该录像不属于项目")));

        assertProblem(() -> reader.find(PID, "Bearer " + TOKEN, SESSION), 403, "project-mismatch");
        server.verify();
    }

    @Test
    void mapsUnauthorizedRecordingToUnauthenticated() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/recording"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(401, "unauthenticated", "token 无效")));

        assertProblem(() -> reader.find(PID, "Bearer " + TOKEN, SESSION), 401, "unauthenticated");
        server.verify();
    }

    @Test
    void blankAuthorizationIsNotForwarded() {
        server.expect(requestTo(BASE + "/sessions/" + SESSION + "/recording"))
                .andExpect(header("X-Project-Id", PID))
                .andExpect(headerDoesNotExist("Authorization"))
                .andRespond(withSuccess(recordingJson("READY", 1802592000000L), MediaType.APPLICATION_JSON));

        assertThat(reader.find(PID, null, SESSION)).isPresent();
        server.verify();
    }

    private static void assertProblem(Runnable action, int status, String code) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(ReplayProblem.class, ex -> {
                    assertThat(ex.status()).isEqualTo(status);
                    assertThat(ex.code()).isEqualTo(code);
                });
    }

    private static String recordingJson(String status, long retentionUntil) {
        return "{\"mode\":\"KEYFRAMES\",\"status\":\"" + status + "\","
                + "\"manifestKey\":\"rec-session-1-manifest.json\",\"frameCount\":9,"
                + "\"startedAt\":1800000000000,\"durationMs\":5223,\"readyAt\":1800000000000,"
                + "\"manifestUrl\":\"http://objects.test/manifest?exp=1\","
                + "\"retentionUntil\":" + retentionUntil + "}";
    }

    private static String sessionWithRecordingJson() {
        return "{\"sessionId\":\"" + SESSION + "\",\"projectId\":\"" + PID + "\","
                + "\"status\":\"STOPPED\",\"control\":{\"holder\":\"AGENT\",\"version\":0},"
                + "\"createdAt\":1800000000000,\"stoppedAt\":1800000006000,"
                + "\"recording\":{\"mode\":\"KEYFRAMES\",\"status\":\"READY\","
                + "\"manifestKey\":\"rec-session-1-manifest.json\",\"frameCount\":9,"
                + "\"startedAt\":1800000000000,\"durationMs\":5223,\"readyAt\":1800000000000,"
                + "\"retentionUntil\":1800000001000}}";
    }

    private static String problemJson(int status, String code, String detail) {
        return "{\"type\":\"urn:minibrowser:error:" + code + "\","
                + "\"title\":\"" + code + "\",\"status\":" + status + ","
                + "\"detail\":\"" + detail + "\",\"code\":\"" + code + "\"}";
    }
}
