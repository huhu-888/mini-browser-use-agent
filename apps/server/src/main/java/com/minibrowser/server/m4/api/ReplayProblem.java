package com.minibrowser.server.m4.api;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * M4 回放接口的 problem+json 错误。
 *
 * <p>M4 不依赖 M2 的 ApiException：模块边界要求跨模块只走契约，不能为了方便
 * 直接把别的模块内部异常类型引进来。这里只承载 M4 对外错误，并由
 * {@link ReplayController} 在边界处转成契约要求的响应体。
 */
public final class ReplayProblem extends RuntimeException {

    private final int status;
    private final String code;

    public ReplayProblem(int status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Map<String, Object> toProblemBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "urn:minibrowser:error:" + code);
        body.put("title", titleOf(code));
        body.put("status", status);
        body.put("detail", getMessage());
        body.put("code", code);
        return body;
    }

    private static String titleOf(String code) {
        return switch (code) {
            case "invalid-argument" -> "请求参数非法";
            case "unauthenticated" -> "未登录或登录已过期";
            case "project-mismatch" -> "资源不属于该项目";
            case "run-not-found" -> "Run 不存在或已过保留期";
            case "internal" -> "服务内部错误";
            default -> code;
        };
    }
}
