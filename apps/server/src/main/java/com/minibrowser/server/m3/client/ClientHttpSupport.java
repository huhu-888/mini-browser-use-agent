package com.minibrowser.server.m3.client;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * M3 HTTP 客户端内部共享工具：统一处理原始响应读取、problem+json 错误转换、网络异常与 JSON 编解码。
 */
final class ClientHttpSupport {

    private static final Logger log = LoggerFactory.getLogger(ClientHttpSupport.class);

    private static final String DEFAULT_BASE_URL = "http://localhost:8080/api";
    private static final Pattern CODE_PATTERN = Pattern.compile("^[a-z][a-z0-9-]*$");

    static final ObjectMapper MAPPER = new ObjectMapper();

    /** 常规调用的连接超时（毫秒）。 */
    static final int DEFAULT_CONNECT_TIMEOUT_MS = 5_000;
    /** 常规调用的读取超时（毫秒）：createSession 可能等待 worker ready，act 可能等待动作完成。 */
    static final int DEFAULT_READ_TIMEOUT_MS = 60_000;
    /** stop / 观测上报的短超时（毫秒）。 */
    static final int SHORT_TIMEOUT_MS = 5_000;

    private ClientHttpSupport() {
    }

    /** 上游原始响应：状态码 + UTF-8 响应体。 */
    record RawResponse(int status, String body) {

        boolean is2xx() {
            return status >= 200 && status < 300;
        }
    }

    static String normalizeBaseUrl(String baseUrl) {
        String value = (baseUrl == null || baseUrl.isBlank()) ? DEFAULT_BASE_URL : baseUrl.trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    /** 构建带连接/读取超时的 RestClient.Builder（仅生产构造器使用）。 */
    static RestClient.Builder timeoutBuilder(int connectTimeoutMs, int readTimeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeoutMs);
        factory.setReadTimeout(readTimeoutMs);
        return RestClient.builder().requestFactory(factory);
    }

    /**
     * 执行请求并读取原始响应。使用 {@code exchange} 不会让 RestClient 对 4xx/5xx 抛异常，
     * 所有状态码统一交由调用方解析 problem+json。
     */
    static RawResponse exchange(RestClient.RequestHeadersSpec<?> spec) {
        return spec.exchange((request, response) -> {
            // HttpURLConnection 先读取状态码才会准备好错误流，直接读正文会把 4xx 误报为 I/O 异常。
            int status = response.getStatusCode().value();
            try {
                InputStream in = response.getBody();
                String body = in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
                return new RawResponse(status, body);
            } catch (IOException ex) {
                if (status < 400) throw ex;
                // 无正文的错误响应可能没有错误流，仍按已收到的状态码处理。
                return new RawResponse(status, "");
            }
        });
    }

    /**
     * 执行调用并把网络层异常（ResourceAccessException 等 RestClientException）转换为
     * {@code status=0, code=network-error} 的 {@link M3ClientException}。
     */
    static RawResponse call(String operation, Supplier<RawResponse> invocation) {
        try {
            return invocation.get();
        } catch (ResourceAccessException ex) {
            throw networkError(operation, ex);
        } catch (RestClientException ex) {
            throw networkError(operation, ex);
        }
    }

    static M3ClientException networkError(String operation, Exception ex) {
        String reason = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        log.debug("{} 网络异常：{}", operation, reason);
        return new M3ClientException(M3ClientException.STATUS_NO_RESPONSE, M3ClientException.CODE_NETWORK_ERROR,
                operation + " 网络异常：" + reason, "");
    }

    static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("序列化 M3 请求体失败", ex);
        }
    }

    static <T> T decode(String operation, RawResponse response, Class<T> type) {
        String body = response.body();
        if (body == null || body.isBlank()) {
            throw new M3ClientException(502, M3ClientException.CODE_INVALID_RESPONSE,
                    operation + " 上游返回 HTTP " + response.status() + " 但响应体为空", "");
        }
        try {
            T value = MAPPER.readValue(body, type);
            if (value == null) {
                throw invalidResponse(operation, "上游响应体解析为 null", body);
            }
            return value;
        } catch (JsonProcessingException ex) {
            throw invalidResponse(operation, "上游响应体不是预期的 JSON：" + ex.getOriginalMessage(), body);
        }
    }

    static M3ClientException invalidResponse(String operation, String reason, String rawBody) {
        return new M3ClientException(502, M3ClientException.CODE_INVALID_RESPONSE,
                operation + " 上游响应不符合契约：" + reason, rawBody);
    }

    /**
     * 将非 2xx 响应转换为 {@link M3ClientException}：解析 problem+json 的 {@code code}/{@code detail}，
     * 保留原始状态码与 rawBody；4xx 降级为 debug 日志，5xx 记 error（不带堆栈），避免日志噪音。
     */
    static M3ClientException fail(String operation, int status, String rawBody) {
        M3ClientException ex = errorFrom(status, rawBody);
        if (status >= 500) {
            log.error("{} 调用失败：HTTP {}，code={}，detail={}", operation, status, ex.code(), ex.detail());
        } else {
            log.debug("{} 调用失败：HTTP {}，code={}，detail={}", operation, status, ex.code(), ex.detail());
        }
        return ex;
    }

    /**
     * 从上游错误响应构造异常：优先读取 {@code code} 与 {@code detail}（依次回退 {@code message}/{@code title}），
     * 非 JSON 或缺少 code 时按状态码兜底。
     */
    static M3ClientException errorFrom(int status, String rawBody) {
        String body = rawBody == null ? "" : rawBody;
        String code = null;
        String detail = null;
        if (!body.isBlank()) {
            try {
                JsonNode root = MAPPER.readTree(body);
                if (root != null && root.isObject()) {
                    code = text(root, "code");
                    detail = text(root, "detail");
                    String title = text(root, "title");
                    if (detail == null) {
                        detail = text(root, "message");
                    }
                    if (detail == null) {
                        detail = title;
                    }
                    if (code == null && title != null && CODE_PATTERN.matcher(title).matches()) {
                        code = title;
                    }
                }
            } catch (JsonProcessingException ignored) {
                // 非 JSON 响应体，走状态码兜底
            }
        }
        if (code == null || code.isBlank()) {
            code = fallbackCode(status);
        }
        if (detail == null || detail.isBlank()) {
            detail = "上游返回 HTTP " + status + (body.isBlank() ? "" : "：" + abbreviate(body, 300));
        }
        return new M3ClientException(status, code, detail, body);
    }

    private static String fallbackCode(int status) {
        return switch (status) {
            case 400 -> "invalid-argument";
            case 401 -> "unauthenticated";
            case 403 -> "project-mismatch";
            case 404 -> "not-found";
            case 405 -> "method-not-allowed";
            case 409 -> "conflict";
            case 410 -> "gone";
            case 429 -> "rate-limited";
            default -> status >= 500 ? "internal" : "http-" + status;
        };
    }

    private static String text(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull() || node.isContainerNode()) {
            return null;
        }
        String value = node.asText();
        return value == null || value.isBlank() ? null : value;
    }

    static String abbreviate(String value, int maxLength) {
        if (value == null) {
            return "";
        }
        String compact = value.strip();
        return compact.length() <= maxLength ? compact : compact.substring(0, maxLength) + "…";
    }

    /**
     * 将调用方传入的 token 转为 Authorization 头值：裸 token 自动加 {@code Bearer } 前缀；
     * 已带 {@code Bearer }（大小写不敏感）则保留；null/空白返回 null（不发送该头）。
     */
    static String authorizationHeaderValue(String bearerToken) {
        if (bearerToken == null || bearerToken.isBlank()) {
            return null;
        }
        String token = bearerToken.trim();
        if (token.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String rest = token.substring(7).trim();
            return rest.isEmpty() ? null : "Bearer " + rest;
        }
        return "Bearer " + token;
    }

    static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " 不能为空");
        }
    }

    static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    static String blankToNull(String value) {
        return isBlank(value) ? null : value.trim();
    }
}
