package com.minibrowser.server.m3.client;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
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
 * {@link HttpObservationReporter} 契约测试：仅 X-Service-Token、严格五字段请求体、
 * 200/202 视为成功、其余失败只返回 false 不抛异常且不重试。
 */
class HttpObservationReporterTest {

    private static final String BASE = "http://m6-test.local/api";
    private static final String SERVICE_TOKEN = "svc-token";
    private static final long OBSERVED_AT = 1800000005000L;

    private RestClient.Builder builder;
    private MockRestServiceServer server;
    private HttpObservationReporter reporter;

    @BeforeEach
    void setUp() {
        builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        reporter = new HttpObservationReporter(builder, BASE, SERVICE_TOKEN);
    }

    @Test
    void reportPostsExactlyFiveFieldsWithOnlyServiceTokenHeader() {
        server.expect(requestTo(BASE + "/profiles/prof_1/observations"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Service-Token", SERVICE_TOKEN))
                .andExpect(headerDoesNotExist("Authorization"))
                .andExpect(headerDoesNotExist("X-Project-Id"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.length()").value(5))
                .andExpect(jsonPath("$.profileVersion").value(3))
                .andExpect(jsonPath("$.result").value("LOGIN_REQUIRED"))
                .andExpect(jsonPath("$.runId").value("run-1"))
                .andExpect(jsonPath("$.stepIndex").value(2))
                .andExpect(jsonPath("$.observedAt").value(OBSERVED_AT))
                .andRespond(withSuccess("{\"stored\":true,\"profileStatus\":\"EXPIRED\"}",
                        MediaType.APPLICATION_JSON));

        boolean reported = reporter.report("prof_1", 3, "LOGIN_REQUIRED", "run-1", 2, OBSERVED_AT);

        assertThat(reported).isTrue();
        server.verify();
    }

    @Test
    void reportTreats202ReplayAsSuccess() {
        server.expect(requestTo(BASE + "/profiles/prof_1/observations"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Service-Token", SERVICE_TOKEN))
                .andExpect(jsonPath("$.length()").value(5))
                .andExpect(jsonPath("$.result").value("LOGGED_IN"))
                .andRespond(withStatus(HttpStatus.ACCEPTED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"stored\":false,\"profileStatus\":\"EXPIRED\"}"));

        boolean reported = reporter.report("prof_1", 3, "LOGGED_IN", "run-1", 0, OBSERVED_AT);

        assertThat(reported).isTrue();
        server.verify();
    }

    @Test
    void reportReturnsFalseOnNon2xxWithoutRetryingOrThrowing() {
        server.expect(requestTo(BASE + "/profiles/prof_1/observations"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.FORBIDDEN)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body("{\"type\":\"urn:minibrowser:error:project-mismatch\","
                                + "\"title\":\"project-mismatch\",\"status\":403,"
                                + "\"detail\":\"service token not bound to profile project\","
                                + "\"code\":\"project-mismatch\"}"));
        server.expect(requestTo(BASE + "/profiles/prof_1/observations"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body("{\"type\":\"urn:minibrowser:error:invalid-argument\","
                                + "\"title\":\"invalid-argument\",\"status\":400,"
                                + "\"detail\":\"stepIndex must be >= 0\",\"code\":\"invalid-argument\"}"));
        server.expect(requestTo(BASE + "/profiles/prof_1/observations"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR)
                        .contentType(MediaType.TEXT_PLAIN)
                        .body("boom"));

        assertThat(reporter.report("prof_1", 3, "LOGIN_REQUIRED", "run-1", 2, OBSERVED_AT)).isFalse();
        assertThat(reporter.report("prof_1", 3, "LOGIN_REQUIRED", "run-1", 2, OBSERVED_AT)).isFalse();
        assertThat(reporter.report("prof_1", 3, "LOGIN_REQUIRED", "run-1", 2, OBSERVED_AT)).isFalse();
        // 每个期望只匹配一次：若发生重试会因“无更多期望”而失败
        server.verify();
    }

    @Test
    void reportReturnsFalseOnNetworkFailureWithoutRetrying() {
        server.expect(requestTo(BASE + "/profiles/prof_1/observations"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withException(new IOException("connect timed out")));

        assertThat(reporter.report("prof_1", 3, "LOGIN_REQUIRED", "run-1", 2, OBSERVED_AT)).isFalse();

        server.verify();
    }

    @Test
    void blankServiceTokenSkipsRequestAndReturnsFalse() {
        HttpObservationReporter noToken = new HttpObservationReporter(builder, BASE, "   ");

        assertThat(noToken.report("prof_1", 3, "LOGIN_REQUIRED", "run-1", 2, OBSERVED_AT)).isFalse();

        // 未声明任何期望；若尝试发请求会因“无更多期望”而失败
        server.verify();
    }

    @Test
    void incompleteArgumentsSkipRequestAndReturnFalse() {
        assertThat(reporter.report("prof_1", null, "LOGIN_REQUIRED", "run-1", 2, OBSERVED_AT)).isFalse();
        assertThat(reporter.report(" ", 3, "LOGIN_REQUIRED", "run-1", 2, OBSERVED_AT)).isFalse();
        assertThat(reporter.report("prof_1", 3, " ", "run-1", 2, OBSERVED_AT)).isFalse();
        assertThat(reporter.report("prof_1", 3, "LOGIN_REQUIRED", "", 2, OBSERVED_AT)).isFalse();

        server.verify();
    }
}
