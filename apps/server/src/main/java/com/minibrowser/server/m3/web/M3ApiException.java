package com.minibrowser.server.m3.web;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * M3 唯一异常出口。status/code 必须取契约错误码表中的组合（invalid-argument、project-mismatch、
 * run-not-found、task-not-found、artifact-not-found、session-version-conflict、session-state-conflict、
 * queue-full、internal、profile-version-invalid 等）。
 */
public class M3ApiException extends RuntimeException {
    private final int status;
    private final String code;
    private final Map<String, Object> extra;
    private final Map<String, String> headers = new LinkedHashMap<>();

    public M3ApiException(int status, String code, String detail) {
        this(status, code, detail, Map.of());
    }

    public M3ApiException(int status, String code, String detail, Map<String, Object> extra) {
        super(detail == null ? code : detail);
        this.status = status;
        this.code = code;
        this.extra = extra == null ? Map.of() : extra;
    }

    public int getStatus() { return status; }
    public String getCode() { return code; }
    public Map<String, Object> getExtra() { return extra; }
    public Map<String, String> getHeaders() { return headers; }

    public M3ApiException header(String name, String value) {
        headers.put(name, value);
        return this;
    }

    public static M3ApiException invalidArgument(String detail) {
        return new M3ApiException(400, "invalid-argument", detail);
    }

    public static M3ApiException notFound(String code, String detail) {
        return new M3ApiException(404, code, detail);
    }

    public static M3ApiException conflict(String code, String detail) {
        return new M3ApiException(409, code, detail);
    }
}
