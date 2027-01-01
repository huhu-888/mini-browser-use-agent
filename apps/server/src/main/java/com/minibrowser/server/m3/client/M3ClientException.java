package com.minibrowser.server.m3.client;
public class M3ClientException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    public static final int STATUS_NO_RESPONSE = 0;
    public static final String CODE_NETWORK_ERROR = "network-error", CODE_INVALID_RESPONSE = "invalid-response";
    private final int status;
    private final String code, detail, rawBody;
    private final long retryAfterMs;
    public long retryAfterMs() { return retryAfterMs; }
    public M3ClientException(int status, String code, String detail, String rawBody) { this(status, code, detail, rawBody, 0); }
    M3ClientException(int status, String code, String detail, String rawBody, long retryAfterMs) {
        super(buildMessage(status, code, detail));
        this.status = status;
        this.code = code == null ? "" : code;
        this.detail = detail == null ? "" : detail;
        this.rawBody = rawBody == null ? "" : rawBody;
        this.retryAfterMs = retryAfterMs;
    }

    public M3ClientException(int status, String code, String detail) { this(status, code, detail, ""); }
    private static String buildMessage(int status, String code, String detail) {
        return "M3 上游调用失败 [status=" + status + ", code=" + code + "]: " + detail;
    }
    public int status() { return status; }
    public String code() { return code; }
    public String detail() { return detail; }
    public String rawBody() { return rawBody; }
    public int getStatus() { return status; }
    public String getCode() { return code; }
    public String getDetail() { return detail; }
    public String getRawBody() { return rawBody; }
}
