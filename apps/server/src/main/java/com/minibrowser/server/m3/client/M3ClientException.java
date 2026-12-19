package com.minibrowser.server.m3.client;

/**
 * M3 调用跨模块 HTTP 契约失败时抛出的统一异常。
 *
 * <p>约定：
 * <ul>
 *   <li>{@code status} 保留上游 HTTP 状态码（4xx/5xx 原样透传，供上层按状态与 code 分支）；</li>
 *   <li>{@code status == 0} 表示没有拿到任何 HTTP 响应（连接失败、超时等网络异常），
 *       此时 {@code code} 固定为 {@link #CODE_NETWORK_ERROR}；</li>
 *   <li>{@code code} 优先取上游 problem+json 的 {@code code} 字段；上游未给出合法 code 时按状态码兜底；</li>
 *   <li>{@code detail} 为可读的错误说明（优先取上游 {@code detail} / {@code title} / {@code message}）；</li>
 *   <li>{@code rawBody} 保存上游原始响应体（可能为空字符串），便于排查与上层自行解析；</li>
 *   <li>上游返回 2xx 但响应体为空、非 JSON 或缺少必填字段时，抛出 {@code status == 502}、
 *       {@code code == "invalid-response"} 的异常。</li>
 * </ul>
 */
public class M3ClientException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 未收到 HTTP 响应（网络异常）时使用的 status。 */
    public static final int STATUS_NO_RESPONSE = 0;

    /** 网络异常（无 HTTP 响应）时的 code。 */
    public static final String CODE_NETWORK_ERROR = "network-error";

    /** 上游 2xx 响应体不符合契约时的 code。 */
    public static final String CODE_INVALID_RESPONSE = "invalid-response";

    private final int status;
    private final String code;
    private final String detail;
    private final String rawBody;

    public M3ClientException(int status, String code, String detail, String rawBody) {
        super(buildMessage(status, code, detail));
        this.status = status;
        this.code = code == null ? "" : code;
        this.detail = detail == null ? "" : detail;
        this.rawBody = rawBody == null ? "" : rawBody;
    }

    public M3ClientException(int status, String code, String detail) {
        this(status, code, detail, "");
    }

    private static String buildMessage(int status, String code, String detail) {
        return "M3 上游调用失败 [status=" + status + ", code=" + code + "]: " + detail;
    }

    /** 上游 HTTP 状态码；0 表示无 HTTP 响应（网络异常）。 */
    public int status() {
        return status;
    }

    /** 错误码：上游 problem code，网络异常为 network-error，坏响应为 invalid-response。 */
    public String code() {
        return code;
    }

    /** 可读的错误说明。 */
    public String detail() {
        return detail;
    }

    /** 上游原始响应体；没有响应时为空字符串。 */
    public String rawBody() {
        return rawBody;
    }

    public int getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }

    public String getDetail() {
        return detail;
    }

    public String getRawBody() {
        return rawBody;
    }
}
