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
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * {@link HttpMediaClient} 契约测试：换签请求形状、url 解析与错误映射（media-not-found / project-mismatch 等）。
 */
class HttpMediaClientTest {

    private static final String BASE = "http://m2-test.local/api";
    private static final String PID = "project-1";
    private static final String TOKEN = "jwt-token";
    private static final String KEY = "snap-s-1-abc.jpg";
    private static final String NEW_URL = "http://localhost:8080/api/media/" + KEY + "?exp=1800000300&sig=abc";
    private static final String RE_SIGN_URL = BASE + "/media/" + KEY + "/re-sign";

    private MockRestServiceServer server;
    private HttpMediaClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        // 尾部斜杠应被归一化
        client = new HttpMediaClient(builder, BASE + "/");
    }

    @Test
    void reSignPostsWithoutBodyAndReturnsNewUrl() {
        server.expect(requestTo(RE_SIGN_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Project-Id", PID))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andExpect(headerDoesNotExist("X-Service-Token"))
                .andExpect(content().string(""))
                .andRespond(withSuccess(mediaUrlJson(NEW_URL, 1800000300L), MediaType.APPLICATION_JSON));

        String url = client.reSign(PID, TOKEN, KEY);

        assertThat(url).isEqualTo(NEW_URL);
        server.verify();
    }

    @Test
    void authorizationAlreadyCarryingBearerPrefixIsNotDuplicated() {
        server.expect(requestTo(RE_SIGN_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andRespond(withSuccess(mediaUrlJson(NEW_URL, 1800000300L), MediaType.APPLICATION_JSON));

        assertThat(client.reSign(PID, "Bearer " + TOKEN, KEY)).isEqualTo(NEW_URL);
        server.verify();
    }

    @Test
    void missingTokenSendsNoAuthorizationHeaderAndMaps401Unauthenticated() {
        server.expect(requestTo(RE_SIGN_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Project-Id", PID))
                .andExpect(headerDoesNotExist("Authorization"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(401, "unauthenticated", "missing bearer token")));

        assertThatThrownBy(() -> client.reSign(PID, "  ", KEY))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(401);
                    assertThat(ex.code()).isEqualTo("unauthenticated");
                    assertThat(ex.detail()).isEqualTo("missing bearer token");
                });
        server.verify();
    }

    @Test
    void missingMediaIsMappedTo404MediaNotFound() {
        server.expect(requestTo(RE_SIGN_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(404, "media-not-found", "object has been purged")));

        assertThatThrownBy(() -> client.reSign(PID, TOKEN, KEY))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(404);
                    assertThat(ex.code()).isEqualTo("media-not-found");
                    assertThat(ex.detail()).isEqualTo("object has been purged");
                    assertThat(ex.rawBody()).contains("\"code\":\"media-not-found\"");
                    assertThat(ex.getMessage()).contains("404").contains("media-not-found");
                });
        server.verify();
    }

    @Test
    void crossProjectMediaIsMappedTo403ProjectMismatch() {
        server.expect(requestTo(RE_SIGN_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Project-Id", "project-2"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(403, "project-mismatch", "object belongs to another project")));

        assertThatThrownBy(() -> client.reSign("project-2", TOKEN, KEY))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(403);
                    assertThat(ex.code()).isEqualTo("project-mismatch");
                    assertThat(ex.detail()).isEqualTo("object belongs to another project");
                });
        server.verify();
    }

    @Test
    void invalidKeyIsMappedTo400InvalidArgument() {
        server.expect(requestTo(BASE + "/media/bogus-key/re-sign"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body(problemJson(400, "invalid-argument", "key is not an issued object key")));

        assertThatThrownBy(() -> client.reSign(PID, TOKEN, "bogus-key"))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(400);
                    assertThat(ex.code()).isEqualTo("invalid-argument");
                    assertThat(ex.detail()).isEqualTo("key is not an issued object key");
                });
        server.verify();
    }

    @Test
    void networkFailureIsMappedToStatusZeroNetworkError() {
        server.expect(requestTo(RE_SIGN_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withException(new IOException("connection refused")));

        assertThatThrownBy(() -> client.reSign(PID, TOKEN, KEY))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isZero();
                    assertThat(ex.code()).isEqualTo("network-error");
                    assertThat(ex.rawBody()).isEmpty();
                    assertThat(ex.detail()).contains("connection refused");
                });
        server.verify();
    }

    @Test
    void successWithoutUrlIsMappedToInvalidResponse() {
        String body = "{\"key\":\"" + KEY + "\",\"expiresAt\":1800000300}";
        server.expect(requestTo(RE_SIGN_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.reSign(PID, TOKEN, KEY))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(502);
                    assertThat(ex.code()).isEqualTo("invalid-response");
                    assertThat(ex.detail()).contains("MediaUrl");
                    assertThat(ex.rawBody()).isEqualTo(body);
                });
        server.verify();
    }

    @Test
    void successWithoutKeyOrExpiresAtIsMappedToInvalidResponse() {
        server.expect(requestTo(RE_SIGN_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"url\":\"" + NEW_URL + "\"}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.reSign(PID, TOKEN, KEY))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(502);
                    assertThat(ex.code()).isEqualTo("invalid-response");
                });
        server.verify();
    }

    @Test
    void successWithNonJsonBodyIsMappedToInvalidResponse() {
        server.expect(requestTo(RE_SIGN_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("<html>gateway</html>", MediaType.TEXT_HTML));

        assertThatThrownBy(() -> client.reSign(PID, TOKEN, KEY))
                .isInstanceOfSatisfying(M3ClientException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(502);
                    assertThat(ex.code()).isEqualTo("invalid-response");
                    assertThat(ex.rawBody()).isEqualTo("<html>gateway</html>");
                });
        server.verify();
    }

    @Test
    void blankProjectIdOrKeyIsRejectedBeforeAnyRequest() {
        assertThatThrownBy(() -> client.reSign(" ", TOKEN, KEY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.reSign(PID, TOKEN, " "))
                .isInstanceOf(IllegalArgumentException.class);
        server.verify();
    }

    private static String mediaUrlJson(String url, long expiresAt) {
        return "{\"key\":\"" + KEY + "\",\"url\":\"" + url + "\",\"expiresAt\":" + expiresAt
                + ",\"unknownUpstreamField\":\"ignored\"}";
    }

    private static String problemJson(int status, String code, String detail) {
        return "{\"type\":\"urn:minibrowser:error:" + code + "\",\"title\":\"" + code + "\",\"status\":" + status
                + ",\"detail\":\"" + detail + "\",\"code\":\"" + code + "\"}";
    }
}
