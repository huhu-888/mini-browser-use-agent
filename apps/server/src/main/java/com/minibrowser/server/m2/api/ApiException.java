package com.minibrowser.server.m2.api;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * M2 的唯一异常出口。
 *
 * <p>为什么不让 Controller 各自 {@code return ResponseEntity.badRequest()}：
 * 契约要求所有 4xx/5xx 一律走 {@code application/problem+json} 且 {@code type} 必须等于
 * {@code urn:minibrowser:error:<code>}。这个"必须"只有在唯一的出口里才守得住——
 * 散在十几个方法里，漏一个就有一个接口返回的格式跟别人不一样，而调用方是按 code 分支的。
 *
 * <p>{@code code} 只能取 OpenAPI {@code ErrorCode} 枚举里已有的值。新码要先改真源，
 * 不允许在这里现编——现编的码客户端不认识，只会落到 default 分支。
 */
public class ApiException extends RuntimeException {

    private final int status;
    private final String code;
    private final Map<String, Object> extra;

    public ApiException(int status, String code, String detail) {
        this(status, code, detail, Map.of());
    }

    public ApiException(int status, String code, String detail, Map<String, Object> extra) {
        super(detail);
        this.status = status;
        this.code = code;
        this.extra = extra == null ? Map.of() : extra;
    }

    public int getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }

    public Map<String, Object> getExtra() {
        return extra;
    }

    /**
     * 构造契约要求的错误体。字段顺序固定，方便人直接读日志，也方便测试断言字符串。
     */
    public Map<String, Object> toProblemBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "urn:minibrowser:error:" + code);
        body.put("title", titleOf(code));
        body.put("status", status);
        body.put("detail", getMessage());
        body.putAll(extra);
        body.put("code", code);
        return body;
    }

    /** 给常见码配一句人话标题。没配的用 code 本身，不做魔法。 */
    private static String titleOf(String code) {
        return switch (code) {
            case "invalid-argument" -> "请求参数非法";
            case "unauthenticated" -> "未登录或登录已过期";
            case "project-mismatch" -> "会话不属于该项目";
            case "session-not-found" -> "会话不存在或已被回收";
            case "session-state-conflict" -> "当前状态不允许此操作";
            case "session-version-conflict" -> "控制权版本已变化";
            case "observation-stale" -> "观察帧已过期，请重新观察";
            case "worker-capacity-exhausted" -> "没有可用的浏览器容量";
            case "worker-unavailable" -> "浏览器 worker 不可用";
            case "media-url-invalid" -> "对象地址无效或已过期";
            case "media-not-found" -> "对象不存在或已被清理";
            case "run-not-found" -> "评测批次不存在";
            case "profile-version-invalid" -> "Profile 版本不存在或不可用";
            case "profile-ref-invalid" -> "Profile 引用格式非法";
            case "profile-not-found" -> "Profile 不存在";
            case "profile-deleted" -> "Profile 已删除";
            case "profile-version-conflict" -> "Profile 版本冲突";
            case "profile-not-verified" -> "Profile 登录态未验证";
            case "profile-login-required" -> "Profile 需要重新登录";
            case "profile-storage-invalid" -> "Profile 密文或校验信息非法";
            case "storage-ref-expired" -> "storageRef 已过期";
            case "storage-ref-consumed" -> "storageRef 已被兑换";
            case "storage-ref-invalid" -> "storageRef 无效";
            case "eval-run-not-finished" -> "评测批次尚未完成";
            case "eval-run-state-conflict" -> "评测批次状态不允许此操作";
            case "internal" -> "服务内部错误";
            default -> code;
        };
    }
}
