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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * {@link HttpProfileClient} 契约测试：请求头、ProfileMeta 解析与错误映射（profile-not-found / profile-deleted 等）。
 */
class HttpProfileClientTest {

    private static final String BASE = "http://m6-test.local/api";
    private static final String PID = "project-1";
    private static final String TOKEN = "jwt-token";

    private MockRestServiceServer server;
    private HttpProfileClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        // 尾部斜杠应被归一化
        client = new HttpProfileClient(builder, BASE + "/");
    }

    @Test
    void getProfileSendsProjectAndBearerHeadersAndParsesProfileMeta() {
        server.expect(requestTo(BASE + "/profiles/prof_1"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Project-Id", PID))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andExpect(headerDoesNotExist("X-Service-Token"))
                .andRespond(withSuccess("{\"profileId\":\"prof_1\",\"profileRef\":\"prof_ref_1\",\"name\":\"github-main\","
                        + "\"site\":\"github.com\",\"status\":\"VALID\",\"currentVersion\":3,\"keyVersion\":1,"
                        + "\"lastVerifiedAt\":1800000000000,\"lastUsedAt\":1800000001000,"
                        + "\"createdAt\":1790000000000,\"updatedAt\":1800000000000,\"retentionUntil\":1900000000000,"
                        + "\"unknownUpstreamField\":\"ignored\"}", MediaType.APPLICATION_JSON));

        ProfileInfo info = client.getProfile(PID, TOKEN, "prof_1");

        assertThat(info.profileId()).isEqualTo("prof_1");
        assertThat(info.profileRef()).isEqualTo("prof_ref_1");
        assertThat(info.name()).isEqualTo("github-main");
        assertThat(info.site()).isEqualTo("github.com");
        assertThat(info.status()).isEqualTo("VALID");
        assertThat(info.currentVersion()).isEqualTo(3);
        // M6 响应没有 profileVersion 字段，兼容别名回退为 currentVersion
        assertThat(info.profileVersion()).isEqualTo(3);
        assertThat(info.keyVersion()).isEqualTo(1);
        assertThat(info.lastVerifiedAt()).isEqualTo(1800000000000L);
        assertThat(info.lastUsedAt()).isEqualTo(1800000001000L);
        assertThat(info.createdAt()).isEqualTo(1790000000000L);
        assertThat(info.updatedAt()).isEqualTo(1800000000000L);
        assertThat(info.retentionUntil()).isEqualTo(1900000000000L);
        server.verify();
    }

    @Test
    void authorizationAlreadyCarryingBearerPrefixIsNotDuplicated() {
        server.expect(requestTo(BASE + "/profiles/prof_1"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andRespond(withSuccess("{\"profileId\":\"prof_1\",\"profileRef\":\"prof_ref_1\",\"name\":\"n\","
                        + "\"status\":\"EXPIRED\",\"currentVersion\":7}", MediaType.APPLICATION_JSON));

        ProfileInfo info = client.getProfile(PID, "Bearer " + TOKEN, "prof_1");

        assertThat(info.status()).isEqualTo("EXPIRED");
        assertThat(info.profileVersion()).isEqualTo(7);
        server.verify();
    }

    @Test
    void missingProfileIsMappedTo404ProfileNotFound() {
        server.expect(requestTo(BASE + "/profiles/prof_missing"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(404, "profile-not-found", "profile does not exist")));

        assertThatThrownBy(() -> client.getProfile(PID, TOKEN, "prof_missing"))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(404);
                    assertThat(ex.code()).isEqualTo("profile-not-found");
                    assertThat(ex.detail()).isEqualTo("profile does not exist");
                    assertThat(ex.rawBody()).contains("\"code\":\"profile-not-found\"");
                    assertThat(ex.getMessage()).contains("404").contains("profile-not-found");
                });
        server.verify();
    }

    @Test
    void deletedProfileIsMappedTo410ProfileDeleted() {
        server.expect(requestTo(BASE + "/profiles/prof_deleted"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.GONE)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(410, "profile-deleted", "profile has been deleted")));

        assertThatThrownBy(() -> client.getProfile(PID, TOKEN, "prof_deleted"))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(410);
                    assertThat(ex.code()).isEqualTo("profile-deleted");
                    assertThat(ex.detail()).isEqualTo("profile has been deleted");
                });
        server.verify();
    }

    @Test
    void crossProjectProfileIsMappedTo403ProjectMismatch() {
        server.expect(requestTo(BASE + "/profiles/prof_1"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Project-Id", "project-2"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(403, "project-mismatch", "profile belongs to another project")));

        assertThatThrownBy(() -> client.getProfile("project-2", TOKEN, "prof_1"))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(403);
                    assertThat(ex.code()).isEqualTo("project-mismatch");
                });
        server.verify();
    }

    @Test
    void networkFailureIsMappedToStatusZeroNetworkError() {
        server.expect(requestTo(BASE + "/profiles/prof_1"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withException(new IOException("connection refused")));

        assertThatThrownBy(() -> client.getProfile(PID, TOKEN, "prof_1"))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isZero();
                    assertThat(ex.code()).isEqualTo("network-error");
                    assertThat(ex.rawBody()).isEmpty();
                    assertThat(ex.detail()).contains("connection refused");
                });
        server.verify();
    }

    @Test
    void twoHundredWithoutRequiredFieldsIsMappedToInvalidResponse() {
        server.expect(requestTo(BASE + "/profiles/prof_1"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"profileId\":\"prof_1\"}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.getProfile(PID, TOKEN, "prof_1"))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(502);
                    assertThat(ex.code()).isEqualTo("invalid-response");
                    assertThat(ex.rawBody()).isEqualTo("{\"profileId\":\"prof_1\"}");
                });
        server.verify();
    }

    @Test
    void blankProfileIdIsRejectedBeforeAnyRequest() {
        assertThatThrownBy(() -> client.getProfile(PID, TOKEN, " "))
                .isInstanceOf(IllegalArgumentException.class);
        server.verify();
    }

    private static String problemJson(int status, String code, String detail) {
        return "{\"type\":\"urn:minibrowser:error:" + code + "\",\"title\":\"" + code + "\",\"status\":" + status
                + ",\"detail\":\"" + detail + "\",\"code\":\"" + code + "\"}";
    }
}
