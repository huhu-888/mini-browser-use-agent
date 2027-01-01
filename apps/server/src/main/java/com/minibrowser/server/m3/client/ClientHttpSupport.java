package com.minibrowser.server.m3.client;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.*;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@lombok.extern.slf4j.Slf4j
final class ClientHttpSupport {
    private static final String DEFAULT_BASE_URL = "http://localhost:8080/api";
    private static final Pattern CODE_PATTERN = Pattern.compile("^[a-z][a-z0-9-]*$");
    static final ObjectMapper MAPPER = new ObjectMapper();
    // 常规调用的连接超时（毫秒）。
    static final int DEFAULT_CONNECT_TIMEOUT_MS = 5_000;
    // 常规调用的读取超时（毫秒）：createSession 可能等待 worker ready，act 可能等待动作完成。
    static final int DEFAULT_READ_TIMEOUT_MS = 60_000;
    // / 观测上报的短超时（毫秒）。
    static final int SHORT_TIMEOUT_MS = 5_000;
    private ClientHttpSupport() {}
    record RawResponse(int status, String body, String retryAfter) {
        RawResponse(int status, String body) { this(status, body, null); }
        boolean is2xx() { return status >= 200 && status < 300; }
    }

    static String normalizeBaseUrl(String baseUrl) {
        String value = (baseUrl == null || baseUrl.isBlank()) ? DEFAULT_BASE_URL : baseUrl.trim();
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        return value;
    }
    // 构建带连接/读取超时的 RestClient.Builder（仅生产构造器使用）。
    static RestClient.Builder timeoutBuilder(int connectTimeoutMs, int readTimeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeoutMs);
        factory.setReadTimeout(readTimeoutMs);
        return RestClient.builder().requestFactory(factory);
    }
    // 使用 exchange 不会让 RestClient 对 4xx/5xx 抛异常，所有状态码统一交由调用方解析 problem+json。
    static RawResponse exchange(RestClient.RequestHeadersSpec<?> spec) {
        return spec.exchange((request, response) -> {
            int status = response.getStatusCode().value();
            try {
                InputStream in = response.getBody();
                String body = in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
                return new RawResponse(status, body, response.getHeaders().getFirst("Retry-After"));
            } catch (IOException ex) {
                if (status < 400) throw ex;
                return new RawResponse(status, "", response.getHeaders().getFirst("Retry-After"));
            }
        });
    }
    static RawResponse call(String operation, Supplier<RawResponse> invocation) {
        try { return invocation.get(); } catch (ResourceAccessException ex) {
            throw networkError(operation, ex);
        } catch (RestClientException ex) { throw networkError(operation, ex); }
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
        } catch (JsonProcessingException ex) { throw new IllegalStateException("序列化 M3 请求体失败", ex); }
    }

    static <T> T decode(String operation, RawResponse response, Class<T> type) {
        String body = response.body();
        if (body == null || body.isBlank()) {
            throw new M3ClientException(502, M3ClientException.CODE_INVALID_RESPONSE,
                    operation + " 上游返回 HTTP " + response.status() + " 但响应体为空", "");
        }
        try {
            T value = MAPPER.readValue(body, type);
            if (value == null) throw invalidResponse(operation, "上游响应体解析为 null", body);
            return value;
        } catch (JsonProcessingException ex) { throw invalidResponse(operation, "上游响应体不是预期的 JSON：" + ex.getOriginalMessage(), body); }
    }

    static M3ClientException invalidResponse(String operation, String reason, String rawBody) {
        return new M3ClientException(502, M3ClientException.CODE_INVALID_RESPONSE, operation + " 上游响应不符合契约：" + reason, rawBody);
    }
    static M3ClientException fail(String operation, int status, String rawBody) {
        M3ClientException ex = errorFrom(status, rawBody);
        if (status >= 500) {
            log.error("{} 调用失败：HTTP {}，code={}，detail={}", operation, status, ex.code(), ex.detail());
        } else {
            log.debug("{} 调用失败：HTTP {}，code={}，detail={}", operation, status, ex.code(), ex.detail());
        }
        return ex;
    }
    // 从上游错误响应构造异常：优先读取 code 与 detail（依次回退 message/title），非 JSON 或缺少 code 时按状态码兜底。
    static M3ClientException errorFrom(int status, String rawBody) {
        String body = rawBody == null ? "" : rawBody, code = null, detail = null;
        if (!body.isBlank()) {
            try {
                JsonNode root = MAPPER.readTree(body);
                if (root != null && root.isObject()) {
                    code = text(root, "code");
                    detail = text(root, "detail");
                    String title = text(root, "title");
                    if (detail == null) detail = text(root, "message");
                    if (detail == null) detail = title;
                    if (code == null && title != null && CODE_PATTERN.matcher(title).matches()) code = title;
                }
            } catch (JsonProcessingException ignored) {
                // 非 JSON 响应体，走状态码兜底
            }
        }
        if (code == null || code.isBlank()) code = fallbackCode(status);
        if (detail == null || detail.isBlank()) detail = "上游返回 HTTP " + status + (body.isBlank() ? "" : "：" + abbreviate(body, 300));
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
        if (node == null || node.isNull() || node.isContainerNode()) return null;
        String value = node.asText();
        return value == null || value.isBlank() ? null : value;
    }
    static String abbreviate(String value, int maxLength) {
        if (value == null) return "";
        String compact = value.strip();
        return compact.length() <= maxLength ? compact : compact.substring(0, maxLength) + "…";
    }
    static String authorizationHeaderValue(String bearerToken) {
        if (bearerToken == null || bearerToken.isBlank()) return null;
        String token = bearerToken.trim();
        if (token.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String rest = token.substring(7).trim();
            return rest.isEmpty() ? null : "Bearer " + rest;
        }
        return "Bearer " + token;
    }
    static void requireText(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " 不能为空");
    }

    static boolean isBlank(String value) { return value == null || value.isBlank(); }
    static String blankToNull(String value) { return isBlank(value) ? null : value.trim(); }
}
