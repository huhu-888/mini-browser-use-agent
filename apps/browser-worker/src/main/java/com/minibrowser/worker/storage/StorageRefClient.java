package com.minibrowser.worker.storage;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * 调 {@code POST /api/storage-refs/redeem}，把一次性 {@code storageRef} 换成登录态密文。
 *
 * <p><b>为什么 worker 需要这个</b>：起浏览器时要用用户的登录态，但 worker 不能直连对象存储
 * （那等于把桶凭据发给每个容器）。所以 server 在创建会话时签一张 600 秒、只能用一次的 ref，
 * worker 拿它换一次密文。ref 泄漏的损失上限是"一次、600 秒、一份密文"，
 * 桶凭据泄漏的损失上限是"全部档案"。
 *
 * <p><b>鉴权是 {@code X-Service-Token}，不是 {@code Authorization}</b>：契约把两个 scheme
 * 分到两个 header 上，因为都占 {@code Authorization} 时生成的客户端会互相覆盖，
 * 而共用 header 就只能靠前缀猜分流。这个 header <b>不加 {@code Bearer} 前缀</b>，
 * 值就是 {@code SERVICE_TOKEN} 环境变量，server 与 worker 必须同值。
 *
 * <p><b>这个类刻意只做三件事</b>：发请求、按契约分类失败、校验密文完整性。
 * 它<b>不</b>解密、<b>不</b>碰 Playwright、<b>不</b>缓存——解密的密钥不在 worker 手里
 * （契约口径"明文永不出 C5 边界"），把这三件事混进来会让这个类在解密方案落地时被整体重写。
 *
 * <p><b>关于重试，这里一个字都没有，是有意的</b>：见 {@link #redeem(String)} 的注释。
 */
@Component
public class StorageRefClient {

    private static final Logger log = LoggerFactory.getLogger(StorageRefClient.class);

    /**
     * 契约 {@code securitySchemes.serviceAuth.name}。
     * <b>不是</b> {@code Authorization}，也不带 {@code Bearer} 前缀。
     */
    public static final String SERVICE_TOKEN_HEADER = "X-Service-Token";

    /** 契约里的完整路径，含 server 的 {@code /api} 前缀（见 {@code StorageRefController}）。 */
    private static final String REDEEM_PATH = "/api/storage-refs/redeem";

    /**
     * 契约 {@code RedeemStorageRefRequest.storageRef.maxLength}。
     *
     * <p>在本地先挡一次，不是因为不信服务端——是不想让一张明显写错的值白跑一趟网络，
     * 而且服务端那条 400 会在它的日志里留一条"有人发了畸形 ref"的记录，那条记录会误导排查。
     */
    private static final int MAX_REF_LENGTH = 64;

    /**
     * 兑换响应体的最大字节数（4 MiB）。响应里只有密文的 Base64 与少量元数据，
     * 正常远小于这个量级；超过的一律按坏响应拒绝，避免恶意/异常 server 用无限响应体拖垮 worker。
     * 注意用流式限长读取（最多读上限+1 字节），不是先整个读进内存再量长度。
     */
    static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;

    /** 非 2xx 错误响应只用于提取错误码，最多读 16 KiB，超出部分直接丢弃。 */
    static final int MAX_ERROR_BODY_BYTES = 16 * 1024;

    /** storageStateCipher Base64 解码后的最大字节数（2 MiB）。 */
    static final int MAX_CIPHER_BYTES = 2 * 1024 * 1024;

    /** Base64 字符串长度的上限，与解码后上限对应（含 padding 的最坏情况）。 */
    static final int MAX_CIPHER_BASE64_LENGTH = 4 * ((MAX_CIPHER_BYTES + 2) / 3);

    private final String serverUrl;
    private final String serviceToken;
    private final RestClient http;
    private final ObjectMapper json = new ObjectMapper();

    public StorageRefClient(
            @Value("${worker.server.url:http://localhost:8080}") String serverUrl,
            @Value("${SERVICE_TOKEN:}") String serviceToken,
            @Value("${worker.server.redeem-timeout-ms:5000}") long timeoutMs) {
        this.serverUrl = serverUrl;
        this.serviceToken = serviceToken == null ? "" : serviceToken.trim();
        // 连接超时压在 3 秒以内：redeem 是 Redis GET + 一次对象读，正常的建连在毫秒级，
        // 3 秒还连不上就是网络策略或 server 没起来，继续等没有意义。
        // 读超时单独给 5 秒：它要等一次对象存储读取，比建连慢是正常的。
        java.net.http.HttpClient jdk = java.net.http.HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.min(timeoutMs, 3000)))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(jdk);
        factory.setReadTimeout(Duration.ofMillis(timeoutMs));
        this.http = RestClient.builder().baseUrl(serverUrl).requestFactory(factory).build();

        if (this.serviceToken.isEmpty()) {
            // 启动时就喊一声，而不是等第一次兑换失败再报。这个错误一旦出现，
            // 本进程上所有带登录态的会话都会失败，越早暴露越好。
            log.warn("SERVICE_TOKEN 未配置，worker 无法兑换 storageRef：带 profileRef 的会话将无法恢复登录态。"
                    + "server 侧必须配置同一个值");
        }
    }

    /**
     * 兑换。成功返回密文与完整性凭据，失败抛 {@link StorageRefException}。
     *
     * <p><b>为什么不在这里加一次重试（哪怕一次）</b>：
     * ref 是一次性的，而"读超时"这个失败<b>不能证明服务端没收到请求</b>。
     * 如果第一次其实已经兑换成功、只是响应在路上丢了，重试必然拿到
     * {@code 410 storage-ref-consumed}，于是日志里会出现"ref 被消费了但我没拿到密文"，
     * 而真实原因是本地重试——这条日志会把人引向完全错误的方向。
     *
     * <p>所以：<b>这个方法最多发一次请求</b>。要不要再来一次，由调用方根据
     * {@link StorageRefException#reason()} 决定，而 {@code OUTCOME_UNKNOWN} 的语义是
     * "别用这张 ref 重试"。
     *
     * @param storageRef 服务端签发的 {@code srf_...}，只放 body，不进 URL
     * @throws StorageRefException 分类后的失败，见 {@link StorageRefException.Reason}
     */
    public RedeemedProfile redeem(String storageRef) {
        if (serviceToken.isEmpty()) {
            // 不发请求：必然 401，白跑一趟还会在服务端日志里留一条噪音。
            throw new StorageRefException(StorageRefException.Reason.TOKEN_NOT_CONFIGURED,
                    "worker 未配置 SERVICE_TOKEN，无法兑换 storageRef。这是部署问题，不是 ref 的问题");
        }
        String ref = storageRef == null ? "" : storageRef.trim();
        if (ref.isEmpty()) {
            throw new StorageRefException(StorageRefException.Reason.REF_INVALID,
                    "storageRef 为空。契约要求它放在请求体里，不能靠 query 或 header 传");
        }
        if (ref.length() > MAX_REF_LENGTH) {
            throw new StorageRefException(StorageRefException.Reason.REF_INVALID,
                    "storageRef 长度 " + ref.length() + " 超过契约上限 " + MAX_REF_LENGTH);
        }

        RawResponse raw;
        try {
            raw = http.post()
                    .uri(REDEEM_PATH)
                    .header(SERVICE_TOKEN_HEADER, serviceToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("storageRef", ref))
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        if (status >= 200 && status < 300) {
                            return new RawResponse(status, readSuccessBody(response.getBody()));
                        }
                        return new RawResponse(status, readErrorBody(response.getBody()));
                    });
        } catch (StorageRefException e) {
            // 响应超限/结构不对：已经按 BAD_RESPONSE 构造好，原样抛出
            throw e;
        } catch (ResourceAccessException e) {
            throw fromIo(e);
        } catch (RestClientException e) {
            throw new StorageRefException(StorageRefException.Reason.SERVER_ERROR,
                    "兑换 storageRef 时与 server 通信失败: " + e.getMessage(), e);
        }

        if (raw == null) {
            throw new StorageRefException(StorageRefException.Reason.BAD_RESPONSE,
                    "server 未返回兑换响应");
        }
        if (raw.status() < 200 || raw.status() >= 300) {
            throw fromStatus(raw.status(), codeOf(raw.body()));
        }

        String body = raw.body();
        RedeemResponse response = parse(body);
        byte[] cipher = decodeCipher(response);
        verifyIntegrity(cipher, response.sha256());

        // 只记身份与规模，不记 ref、不记密文：ref 是凭据，密文是别人的登录态
        log.debug("兑换 storageRef 成功 profile={} v{} 密文 {} 字节 keyVersion={}",
                response.profileId(), response.profileVersion(), cipher.length, response.keyVersion());

        return new RedeemedProfile(
                response.profileId(),
                response.profileVersion(),
                cipher,
                response.keyVersion(),
                response.sha256(),
                response.redeemedAt());
    }

    /**
     * 流式读取成功响应体并限长。最多读 {@code MAX_RESPONSE_BYTES + 1} 字节：
     * 多出的那 1 字节就是"已超限"的证据，不会把超大响应整个读进堆。
     */
    private static String readSuccessBody(InputStream in) throws IOException {
        byte[] bytes = readAtMost(in, MAX_RESPONSE_BYTES + 1);
        if (bytes.length > MAX_RESPONSE_BYTES) {
            throw new StorageRefException(StorageRefException.Reason.BAD_RESPONSE,
                    "server 返回的兑换响应体超过上限 " + MAX_RESPONSE_BYTES + " 字节，拒绝处理");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static String readErrorBody(InputStream in) throws IOException {
        return new String(readAtMost(in, MAX_ERROR_BODY_BYTES), StandardCharsets.UTF_8);
    }

    private static byte[] readAtMost(InputStream in, int limit) throws IOException {
        if (in == null) {
            return new byte[0];
        }
        return in.readNBytes(limit);
    }

    /**
     * 把 HTTP 状态码 + 契约错误码翻成 {@link StorageRefException.Reason}。
     *
     * <p>注意 401 是单独一支：它说的是"令牌不对"，不是"这张 ref 不对"。
     * 把 401 混进 ref 失效那一支，会让一个部署配置错误看起来像一堆坏 ref。
     */
    private StorageRefException fromStatus(int status, String code) {
        String detail = "server 返回 " + status + (code == null ? "" : " " + code);

        if (status == 401) {
            return new StorageRefException(StorageRefException.Reason.TOKEN_REJECTED,
                    detail + "：服务令牌被拒绝。检查 server 与 worker 的 SERVICE_TOKEN 是否同值");
        }
        if (status == 410) {
            // 410 三码的动作完全不同，不能合并成一个"ref 不可用"
            if ("storage-ref-expired".equals(code)) {
                return new StorageRefException(StorageRefException.Reason.REF_EXPIRED,
                        detail + "：ref 超过 600 秒有效期，重新签发一张即可");
            }
            if ("storage-ref-consumed".equals(code)) {
                return new StorageRefException(StorageRefException.Reason.REF_CONSUMED,
                        detail + "：这张 ref 已经兑换过。不要重试，先确认上一次兑换到的密文去了哪");
            }
            log.warn("兑换 storageRef 收到 410 但错误码不在契约三码内: {}", code);
            return new StorageRefException(StorageRefException.Reason.REF_INVALID, detail);
        }
        if (status == 400) {
            return new StorageRefException(StorageRefException.Reason.REF_INVALID,
                    detail + "：ref 缺失或格式非法（服务端签发的 ref 形如 srf_ 加 32 位小写十六进制）");
        }
        if (status >= 500) {
            return new StorageRefException(StorageRefException.Reason.SERVER_ERROR,
                    detail + "：server 侧错误，ref 大概率未被消费");
        }
        return new StorageRefException(StorageRefException.Reason.BAD_RESPONSE, detail);
    }

    /**
     * 区分"请求根本没发出去"和"发出去了但没等到响应"。
     *
     * <p>这个区分是整个类里唯一不可省略的判断：前者可以安全重试，后者重试就可能
     * 在服务端已经消费掉 ref 的情况下再撞一次 410。连接超时和拒绝连接属于前者，
     * 读超时和连接中断属于后者。
     */
    private StorageRefException fromIo(ResourceAccessException e) {
        if (hasCause(e, HttpConnectTimeoutException.class) || hasCause(e, ConnectException.class)) {
            return new StorageRefException(StorageRefException.Reason.UNREACHABLE,
                    "连不上 server(" + serverUrl + ")：请求未发出，ref 一定未被消费，可以安全重试", e);
        }
        boolean readTimedOut = hasCause(e, HttpTimeoutException.class);
        return new StorageRefException(StorageRefException.Reason.OUTCOME_UNKNOWN,
                (readTimedOut ? "等待响应超时" : "与 server 的连接在响应途中中断")
                        + "：请求可能已被处理，ref 可能已被消费，不要用同一张 ref 重试", e);
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /**
     * 从 {@code application/problem+json} 里只取 {@code code}。
     *
     * <p>不反序列化整个 {@code ErrorBody}：worker 不需要 title/detail/traceId 里的任何一个，
     * 而多解析一层就多一个"契约加了必填字段、worker 的 DTO 没跟上 → 解析失败 → 明明有
     * 具体错误码却被报成 BAD_RESPONSE"的故障。
     */
    private String codeOf(String problemJson) {
        if (problemJson == null || problemJson.isBlank()) {
            return null;
        }
        try {
            return json.readTree(problemJson).path("code").asText(null);
        } catch (Exception ignored) {
            return null;
        }
    }

    private RedeemResponse parse(String body) {
        if (body == null || body.isBlank()) {
            throw new StorageRefException(StorageRefException.Reason.BAD_RESPONSE,
                    "server 返回 200 但响应体为空");
        }
        RedeemResponse response;
        try {
            response = json.readValue(body, RedeemResponse.class);
        } catch (Exception e) {
            // 不拼接 e.getMessage()、也不把 Jackson 异常挂成 cause：它的消息可能带响应体片段，
            // 而响应体里有 storageStateCipher（密文 Base64）。
            throw new StorageRefException(StorageRefException.Reason.BAD_RESPONSE,
                    "响应体不是合法的 RedeemStorageRefResponse");
        }
        // 错误信息只列字段名，绝不拼 response.toString()（record 默认 toString 会带出整段密文）。
        List<String> missing = new ArrayList<>();
        if (response.profileId() == null || response.profileId().isBlank()) {
            missing.add("profileId");
        }
        if (response.profileVersion() == null) {
            missing.add("profileVersion");
        }
        if (response.storageStateCipher() == null || response.storageStateCipher().isEmpty()) {
            missing.add("storageStateCipher");
        }
        if (response.keyVersion() == null) {
            missing.add("keyVersion");
        }
        if (response.sha256() == null || response.sha256().isBlank()) {
            missing.add("sha256");
        }
        if (response.redeemedAt() == null) {
            missing.add("redeemedAt");
        }
        if (!missing.isEmpty()) {
            throw new StorageRefException(StorageRefException.Reason.BAD_RESPONSE,
                    "响应缺少契约要求的必填字段: " + String.join(", ", missing));
        }
        return response;
    }

    private byte[] decodeCipher(RedeemResponse response) {
        String encoded = response.storageStateCipher();
        // 先看 Base64 字符串长度再解码：避免超长串直接被解码器分配出巨大的字节数组。
        if (encoded.length() > MAX_CIPHER_BASE64_LENGTH) {
            throw new StorageRefException(StorageRefException.Reason.BAD_RESPONSE,
                    "storageStateCipher 的 Base64 长度 " + encoded.length()
                            + " 超过上限 " + MAX_CIPHER_BASE64_LENGTH + "，拒绝处理");
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            throw new StorageRefException(StorageRefException.Reason.BAD_RESPONSE,
                    "storageStateCipher 不是合法的 Base64，拒绝处理");
        }
        if (decoded.length > MAX_CIPHER_BYTES) {
            throw new StorageRefException(StorageRefException.Reason.BAD_RESPONSE,
                    "storageStateCipher 解码后 " + decoded.length + " 字节，超过上限 "
                            + MAX_CIPHER_BYTES + " 字节，拒绝处理");
        }
        if (decoded.length == 0) {
            throw new StorageRefException(StorageRefException.Reason.BAD_RESPONSE,
                    "storageStateCipher 解码后为空，拒绝处理");
        }
        return decoded;
    }

    /**
     * 校验密文完整性。**必须在解密之前、在把字节交给任何人之前做。**
     *
     * <p>这里的 {@code sha256} 是服务端对真正读出来的字节现算的一次（{@code StorageRefService}
     * 刻意没有把它落库，因为"写时落一份、读时算一份"会变成两个来源，而它们只在对不上时才暴露）。
     * worker 手上这份字节如果与它对不上，说明传输或存储出了问题——
     * 这时候唯一正确的动作是中止，而不是"先用着看看"。
     *
     * <p>比较用 {@link MessageDigest#isEqual}：虽然这里比较的是摘要不是密钥，
     * 侧信道风险极低，但和 server 侧 {@code ServiceTokenVerifier} 保持同一写法，
     * 免得以后有人照着这个文件写令牌比较时抄了 {@code equals}。
     */
    private void verifyIntegrity(byte[] cipher, String expectedHex) {
        String actualHex = sha256Hex(cipher);
        if (!MessageDigest.isEqual(
                actualHex.getBytes(StandardCharsets.US_ASCII),
                expectedHex.getBytes(StandardCharsets.US_ASCII))) {
            log.error("密文完整性校验失败：期望 sha256={} 实际={} 长度 {} 字节。"
                            + "这份密文不可用，可能是传输损坏或对象被替换",
                    abbreviate(expectedHex), abbreviate(actualHex), cipher.length);
            throw new StorageRefException(StorageRefException.Reason.INTEGRITY_MISMATCH,
                    "密文与响应的 sha256 不一致，已拒绝使用");
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JRE 缺少 SHA-256", e);
        }
    }

    private static String abbreviate(String hex) {
        return hex == null ? "null" : hex.substring(0, Math.min(8, hex.length()));
    }

    /**
     * 契约 {@code RedeemStorageRefResponse} 的最小映射。
     *
     * <p>字段全部用包装类型：这样"服务端少发了一个字段"能在这里被判出来，
     * 而不是被基本类型的默认值 {@code 0} 悄悄吃掉——{@code keyVersion=0} 会让解密
     * 在将来选错密钥，而 {@code redeemedAt=0} 会变成 1970 年。
     *
     * <p>{@code ignoreUnknown = true}：契约将来加字段时，旧 worker 不该因此报错。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record RedeemResponse(
            @JsonProperty("profileId") String profileId,
            @JsonProperty("profileVersion") Long profileVersion,
            @JsonProperty("storageStateCipher") String storageStateCipher,
            @JsonProperty("keyVersion") Integer keyVersion,
            @JsonProperty("sha256") String sha256,
            @JsonProperty("redeemedAt") Long redeemedAt) {
    }

    /** 一次 HTTP 交换的原始结果（成功体已限长读入；错误体只用于取 code）。 */
    private record RawResponse(int status, String body) {
    }
}
