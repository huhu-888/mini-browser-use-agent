package com.minibrowser.worker.storage;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真起一个本地 HTTP 桩来测 {@link StorageRefClient}，不用 mock。
 *
 * <p><b>为什么不 mock RestClient</b>：这个类最要紧的行为全在"线上"——
 * header 名到底是 {@code X-Service-Token} 还是 {@code Authorization}、有没有多带
 * {@code Bearer} 前缀、body 是不是 {@code {"storageRef": ...}}、401 和 410 会不会被
 * 混成一类。mock 掉 HTTP 层，这些一个都验不到，而它们恰恰是最容易写错、错了最难查的部分。
 *
 * <p>桩用 JDK 自带的 {@link HttpServer}，不引第三方向依赖：worker 的 pom 里只有
 * {@code spring-boot-starter-test}，为了一条断言加一个 WireMock 不划算。
 */
class StorageRefClientTest {

    private static final String TOKEN = "mbs_abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG";
    private static final String REF = "srf_0123456789abcdef0123456789abcdef";

    private HttpServer server;
    private String baseUrl;

    /** 桩的返回：状态码 + 响应体，每个测试自己设。 */
    private final AtomicInteger stubStatus = new AtomicInteger(200);
    private final AtomicReference<String> stubBody = new AtomicReference<>("");
    private final AtomicReference<String> stubContentType = new AtomicReference<>("application/json");
    /** 桩里人为拖慢响应，用来测"读超时"。 */
    private final AtomicInteger stubDelayMs = new AtomicInteger(0);

    /** 桩收到的东西，供断言。 */
    private final AtomicReference<String> seenServiceToken = new AtomicReference<>();
    private final AtomicReference<String> seenAuthorization = new AtomicReference<>();
    private final AtomicReference<String> seenBody = new AtomicReference<>();
    private final AtomicInteger hits = new AtomicInteger();

    @BeforeEach
    void startStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/storage-refs/redeem", exchange -> {
            hits.incrementAndGet();
            seenServiceToken.set(exchange.getRequestHeaders().getFirst("X-Service-Token"));
            seenAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            seenBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));

            if (stubDelayMs.get() > 0) {
                try {
                    Thread.sleep(stubDelayMs.get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] out = stubBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", stubContentType.get());
            exchange.sendResponseHeaders(stubStatus.get(), out.length == 0 ? -1 : out.length);
            if (out.length > 0) {
                exchange.getResponseBody().write(out);
            }
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopStub() {
        server.stop(0);
    }

    private StorageRefClient client(String token, long timeoutMs) {
        return new StorageRefClient(baseUrl, token, timeoutMs);
    }

    private void respondWith(int status, String body, String contentType) {
        stubStatus.set(status);
        stubBody.set(body);
        stubContentType.set(contentType);
    }

    private void respondOk(byte[] cipher) {
        respondWith(200, """
                {"profileId":"prof_01HX","profileVersion":3,"storageStateCipher":"%s",
                 "keyVersion":2,"sha256":"%s","redeemedAt":1765770000000}
                """.formatted(
                Base64.getEncoder().encodeToString(cipher),
                sha256Hex(cipher)),
                "application/json");
    }

    @Test
    @DisplayName("鉴权走 X-Service-Token 且不带 Bearer 前缀，body 只放 storageRef")
    void sendsServiceTokenHeaderNotAuthorization() {
        respondOk("{\"cookies\":[]}".getBytes(StandardCharsets.UTF_8));

        client(TOKEN, 5000).redeem(REF);

        // 契约 securitySchemes.serviceAuth：独立 header、不加前缀
        assertThat(seenServiceToken.get()).as("必须用契约规定的独立 header").isEqualTo(TOKEN);
        assertThat(seenAuthorization.get()).as("用户 JWT 的 header 在这里必须为空").isNull();
        assertThat(seenServiceToken.get()).as("不应有 Bearer 前缀").doesNotStartWith("Bearer ");
        // 契约：ref 只放 body
        assertThat(seenBody.get()).isEqualTo("{\"storageRef\":\"" + REF + "\"}");
        assertThat(stubDelayMs.get()).isZero();
    }

    @Test
    @DisplayName("成功兑换：Base64 解码密文并保留完整性与身份字段")
    void decodesCipherAndKeepsIntegrityFields() {
        byte[] cipher = "{\"cookies\":[{\"name\":\"sid\"}],\"origins\":[]}".getBytes(StandardCharsets.UTF_8);
        respondOk(cipher);

        RedeemedProfile profile = client(TOKEN, 5000).redeem("  " + REF + "  ");

        assertThat(profile.profileId()).isEqualTo("prof_01HX");
        assertThat(profile.profileVersion()).isEqualTo(3);
        assertThat(profile.keyVersion()).isEqualTo(2);
        assertThat(profile.redeemedAt()).isEqualTo(1765770000000L);
        // 密文是解码后的原始字节，不是 Base64 串
        assertThat(profile.cipher()).isEqualTo(cipher);
        assertThat(profile.sha256Hex()).isEqualTo(sha256Hex(cipher));
        // 首尾空白被 trim 掉，且不会把空白发出去
        assertThat(seenBody.get()).contains("\"" + REF + "\"");
    }

    @Test
    @DisplayName("410 storage-ref-consumed 判为不可重试，且明确标记 ref 可能已被消费")
    void consumedRefIsNeverRetried() {
        respondWith(410, """
                {"status":410,"code":"storage-ref-consumed","title":"gone","detail":"already used"}
                """, "application/problem+json");

        assertThatThrownBy(() -> client(TOKEN, 5000).redeem(REF))
                .isInstanceOf(StorageRefException.class)
                .satisfies(e -> {
                    StorageRefException ex = (StorageRefException) e;
                    assertThat(ex.reason()).isEqualTo(StorageRefException.Reason.REF_CONSUMED);
                    // 这一条是关键：consumed 与 unknown 都必须拒绝重试
                    assertThat(ex.refMayBeConsumed()).isTrue();
                    // 但不是部署问题，别把它报成环境配错
                    assertThat(ex.isDeploymentProblem()).isFalse();
                });
        assertThat(hits.get()).as("一次性凭据不允许在失败后自动重发").isEqualTo(1);
    }

    @Test
    @DisplayName("410 storage-ref-expired 是可恢复的，不该和 consumed 混为一类")
    void expiredRefIsDistinctFromConsumed() {
        respondWith(410, """
                {"status":410,"code":"storage-ref-expired","title":"gone","detail":"ttl"}
                """, "application/problem+json");

        assertThatThrownBy(() -> client(TOKEN, 5000).redeem(REF))
                .isInstanceOf(StorageRefException.class)
                .satisfies(e -> {
                    StorageRefException ex = (StorageRefException) e;
                    assertThat(ex.reason()).isEqualTo(StorageRefException.Reason.REF_EXPIRED);
                    // 过期只是"这张太久没用"，换一张就能继续，不是已消费
                    assertThat(ex.refMayBeConsumed()).isFalse();
                });
    }

    @Test
    @DisplayName("401 判为部署问题，不是某张 ref 坏了")
    void rejectedTokenIsDeploymentProblem() {
        respondWith(401, """
                {"status":401,"code":"unauthenticated","title":"no","detail":"token"}
                """, "application/problem+json");

        assertThatThrownBy(() -> client(TOKEN, 5000).redeem(REF))
                .isInstanceOf(StorageRefException.class)
                .satisfies(e -> {
                    StorageRefException ex = (StorageRefException) e;
                    assertThat(ex.reason()).isEqualTo(StorageRefException.Reason.TOKEN_REJECTED);
                    assertThat(ex.isDeploymentProblem()).isTrue();
                    // 请求确实发出去了，ref 没被消费
                    assertThat(ex.refMayBeConsumed()).isFalse();
                });
    }

    @Test
    @DisplayName("没配 SERVICE_TOKEN 时直接失败，一个请求都不发")
    void missingTokenFailsWithoutHittingNetwork() {
        respondOk("x".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> client("", 5000).redeem(REF))
                .isInstanceOf(StorageRefException.class)
                .satisfies(e -> {
                    StorageRefException ex = (StorageRefException) e;
                    assertThat(ex.reason()).isEqualTo(StorageRefException.Reason.TOKEN_NOT_CONFIGURED);
                    assertThat(ex.isDeploymentProblem()).isTrue();
                });
        assertThat(hits.get()).as("没令牌的请求必然 401，不该白跑一趟").isZero();
    }

    @Test
    @DisplayName("sha256 对不上时拒绝使用密文")
    void rejectsCipherWhenDigestMismatches() {
        byte[] cipher = "{\"cookies\":[]}".getBytes(StandardCharsets.UTF_8);
        // 故意给一个与密文不匹配的摘要
        respondWith(200, """
                {"profileId":"prof_01HX","profileVersion":3,"storageStateCipher":"%s",
                 "keyVersion":2,"sha256":"%s","redeemedAt":1765770000000}
                """.formatted(
                Base64.getEncoder().encodeToString(cipher),
                "0".repeat(64)),
                "application/json");

        assertThatThrownBy(() -> client(TOKEN, 5000).redeem(REF))
                .isInstanceOf(StorageRefException.class)
                .satisfies(e -> assertThat(((StorageRefException) e).reason())
                        .isEqualTo(StorageRefException.Reason.INTEGRITY_MISMATCH));
    }

    @Test
    @DisplayName("响应缺必填字段时判 BAD_RESPONSE，而不是拿 0 当默认值往下走")
    void rejectsResponseMissingRequiredFields() {
        // 少了 keyVersion：若用基本类型会变成 0，将来解密会选错密钥
        respondWith(200, """
                {"profileId":"prof_01HX","profileVersion":3,"storageStateCipher":"e30=",
                 "sha256":"%s","redeemedAt":1765770000000}
                """.formatted("a".repeat(64)),
                "application/json");

        assertThatThrownBy(() -> client(TOKEN, 5000).redeem(REF))
                .isInstanceOf(StorageRefException.class)
                .satisfies(e -> assertThat(((StorageRefException) e).reason())
                        .isEqualTo(StorageRefException.Reason.BAD_RESPONSE));
    }

    @Test
    @DisplayName("连接不上判 UNREACHABLE，并说明 ref 一定没被消费")
    void connectionRefusedIsSafeToRetry() {
        // 指向一个没人监听的端口
        StorageRefClient dead = new StorageRefClient("http://127.0.0.1:1", TOKEN, 2000);

        assertThatThrownBy(() -> dead.redeem(REF))
                .isInstanceOf(StorageRefException.class)
                .satisfies(e -> {
                    StorageRefException ex = (StorageRefException) e;
                    assertThat(ex.reason()).isEqualTo(StorageRefException.Reason.UNREACHABLE);
                    // 请求没出去，ref 一定还在
                    assertThat(ex.refMayBeConsumed()).isFalse();
                });
    }

    @Test
    @DisplayName("读响应超时判 OUTCOME_UNKNOWN：ref 可能已被消费，不能当作没发生")
    void readTimeoutIsOutcomeUnknown() {
        respondOk("{\"cookies\":[]}".getBytes(StandardCharsets.UTF_8));
        stubDelayMs.set(800);

        assertThatThrownBy(() -> client(TOKEN, 200).redeem(REF))
                .isInstanceOf(StorageRefException.class)
                .satisfies(e -> {
                    StorageRefException ex = (StorageRefException) e;
                    // 超时和服务端不可达必须是两个结论
                    assertThat(ex.reason()).isEqualTo(StorageRefException.Reason.OUTCOME_UNKNOWN);
                    assertThat(ex.refMayBeConsumed()).isTrue();
                });
    }

    @Test
    @DisplayName("空 ref 在本地就被挡下，不发请求")
    void blankRefIsRejectedLocally() {
        assertThatThrownBy(() -> client(TOKEN, 5000).redeem("   "))
                .isInstanceOf(StorageRefException.class)
                .satisfies(e -> assertThat(((StorageRefException) e).reason())
                        .isEqualTo(StorageRefException.Reason.REF_INVALID));
        assertThat(hits.get()).isZero();
    }

    @Test
    @DisplayName("响应体超过上限：流式读到上限即拒绝，判 BAD_RESPONSE（启动失败→503），不回显内容")
    void oversizedResponseBodyIsRejected() {
        respondWith(200, "{\"pad\":\"" + "A".repeat(StorageRefClient.MAX_RESPONSE_BYTES + 16) + "\"}",
                "application/json");

        assertThatThrownBy(() -> client(TOKEN, 5000).redeem(REF))
                .isInstanceOf(StorageRefException.class)
                .satisfies(e -> {
                    StorageRefException ex = (StorageRefException) e;
                    assertThat(ex.reason()).isEqualTo(StorageRefException.Reason.BAD_RESPONSE);
                    assertThat(ex.getMessage()).contains("超过上限");
                    assertThat(ex.refMayBeConsumed()).isFalse();
                });
        assertThat(hits.get()).as("一次性 ref 不自动重试").isEqualTo(1);
    }

    @Test
    @DisplayName("storageStateCipher 的 Base64 长度超限：解码前就拒绝，不分配巨型数组")
    void oversizedCipherBase64LengthIsRejected() {
        String oversized = "A".repeat(StorageRefClient.MAX_CIPHER_BASE64_LENGTH + 4);
        respondWith(200, """
                {"profileId":"prof_01HX","profileVersion":3,"storageStateCipher":"%s",
                 "keyVersion":2,"sha256":"%s","redeemedAt":1765770000000}
                """.formatted(oversized, "0".repeat(64)),
                "application/json");

        assertThatThrownBy(() -> client(TOKEN, 5000).redeem(REF))
                .isInstanceOf(StorageRefException.class)
                .satisfies(e -> {
                    StorageRefException ex = (StorageRefException) e;
                    assertThat(ex.reason()).isEqualTo(StorageRefException.Reason.BAD_RESPONSE);
                    assertThat(ex.getMessage()).contains("Base64 长度");
                    assertThat(ex.getMessage()).contains("超过上限");
                });
        assertThat(hits.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("Base64 解码后的密文字节数超限：拒绝，不交给完整性校验/解密")
    void oversizedDecodedCipherIsRejected() {
        byte[] cipher = new byte[StorageRefClient.MAX_CIPHER_BYTES + 1];
        respondOk(cipher);

        assertThatThrownBy(() -> client(TOKEN, 5000).redeem(REF))
                .isInstanceOf(StorageRefException.class)
                .satisfies(e -> {
                    StorageRefException ex = (StorageRefException) e;
                    assertThat(ex.reason()).isEqualTo(StorageRefException.Reason.BAD_RESPONSE);
                    assertThat(ex.getMessage()).contains("解码后");
                    assertThat(ex.getMessage()).contains("超过上限");
                });
    }

    @Test
    @DisplayName("缺必填字段的异常信息只列字段名，绝不拼接 RedeemResponse/密文")
    void missingFieldErrorDoesNotLeakCiphertext() {
        String secretCipher = "U0VDUkVUX0lQSEVSX1RFWFRfQkFTRTY0X1NFTlRJTkVM";
        respondWith(200, """
                {"profileId":"prof_01HX","profileVersion":3,"storageStateCipher":"%s",
                 "sha256":"%s","redeemedAt":1765770000000}
                """.formatted(secretCipher, "a".repeat(64)),
                "application/json");

        assertThatThrownBy(() -> client(TOKEN, 5000).redeem(REF))
                .isInstanceOf(StorageRefException.class)
                .satisfies(e -> {
                    StorageRefException ex = (StorageRefException) e;
                    assertThat(ex.reason()).isEqualTo(StorageRefException.Reason.BAD_RESPONSE);
                    assertThat(ex.getMessage()).contains("keyVersion");
                    assertThat(ex.getMessage()).doesNotContain(secretCipher);
                    assertThat(ex.getMessage()).doesNotContain("storageStateCipher=");
                    assertThat(ex.toString()).doesNotContain(secretCipher);
                });
    }

    @Test
    @DisplayName("非法 JSON 的异常信息不携带 Jackson 的响应体片段（避免密文进日志）")
    void malformedJsonErrorDoesNotLeakCiphertext() {
        String secretCipher = "U0VDUkVUX0lQSEVSX1RFWFRfQkFTRTY0X1NFTlRJTkVM";
        respondWith(200, "{\"storageStateCipher\":\"" + secretCipher + "\", BROKEN",
                "application/json");

        assertThatThrownBy(() -> client(TOKEN, 5000).redeem(REF))
                .isInstanceOf(StorageRefException.class)
                .satisfies(e -> {
                    StorageRefException ex = (StorageRefException) e;
                    assertThat(ex.reason()).isEqualTo(StorageRefException.Reason.BAD_RESPONSE);
                    assertThat(ex.getMessage()).doesNotContain(secretCipher);
                    assertThat(ex.toString()).doesNotContain(secretCipher);
                });
    }

    @Test
    @DisplayName("非法 Base64 的错误信息不回显 storageStateCipher 内容")
    void malformedBase64ErrorDoesNotLeakCiphertext() {
        String secretCipher = "!!!NOT_BASE64_SENTINEL!!!";
        respondWith(200, """
                {"profileId":"prof_01HX","profileVersion":3,"storageStateCipher":"%s",
                 "keyVersion":2,"sha256":"%s","redeemedAt":1765770000000}
                """.formatted(secretCipher, "a".repeat(64)),
                "application/json");

        assertThatThrownBy(() -> client(TOKEN, 5000).redeem(REF))
                .isInstanceOf(StorageRefException.class)
                .satisfies(e -> {
                    StorageRefException ex = (StorageRefException) e;
                    assertThat(ex.reason()).isEqualTo(StorageRefException.Reason.BAD_RESPONSE);
                    assertThat(ex.getMessage()).doesNotContain(secretCipher);
                });
    }

    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
