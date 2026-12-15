package com.minibrowser.server.m1.error;

import com.minibrowser.server.contract.model.ErrorCode;

/**
 * M1 的业务异常：携带 HTTP 状态码 + 契约错误码。
 *
 * <p><b>为什么不在 Controller 里直接 {@code return ResponseEntity.badRequest()}</b>：
 * 契约要求所有 4xx/5xx 一律 {@code application/problem+json} 且 {@code code} 必填。
 * 这个"必须"只有在唯一出口里才守得住——散在十几个方法里，漏一个就有一个接口
 * 返回的格式跟别人不一样，而调用方是按 code 分支的。
 *
 * <p>{@code code} 只取 OpenAPI {@code ErrorCode} 枚举里已有的值，不允许现编：
 * 现编的码客户端不认识，只会落到 default 分支。
 */
public class ProblemException extends RuntimeException {

    private final int status;
    private final ErrorCode code;

    public ProblemException(int status, ErrorCode code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    public int getStatus() {
        return status;
    }

    public ErrorCode getCode() {
        return code;
    }
}
