package com.minibrowser.server.m1.error;

import com.minibrowser.server.contract.model.ErrorBody;
import com.minibrowser.server.contract.model.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.stream.Collectors;

/**
 * M1 的异常出口：把业务异常与参数校验失败转成契约规定的 problem+json。
 *
 * <p><b>为什么要限定 {@code basePackages}</b>：M2 已经有一个全局的
 * {@code ApiExceptionHandler}（无包限制），它也会处理
 * {@link MethodArgumentNotValidException}，但文案写的是「M2 请求参数校验失败」。
 * 限定到 {@code com.minibrowser.server.m1} 后，本 advice 只接管 M1 自己的 Controller，
 * M2 的接口行为一字不变。
 *
 * <p><b>为什么要 {@code @Order(HIGHEST_PRECEDENCE)}</b>：Spring 解析异常时按顺序
 * 找第一个能处理的 advice，M2 那个是全局的、也会命中，不抢在最前面就会拿到 M2 的文案。
 *
 * <p>{@code title} 用错误码本身而不是中文：契约 {@code ErrorBody.required} 是
 * {@code [type, title, status, code]}，title 必填但不规定内容；展示文案由前端按
 * {@code code} 映射（契约 README：调用方按 code 分支，不按文案猜）。
 */
@RestControllerAdvice(basePackages = "com.minibrowser.server.m1")
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ProblemAdvice {

    private static final Logger log = LoggerFactory.getLogger(ProblemAdvice.class);

    @ExceptionHandler(ProblemException.class)
    public ResponseEntity<ErrorBody> handleProblem(ProblemException ex, HttpServletRequest request) {
        // 4xx 是调用方的错，不记堆栈，否则日志里全是别人写错的参数，真正的 500 会被淹掉
        if (ex.getStatus() >= 500) {
            log.error("M1 {} {}: {}", ex.getStatus(), ex.getCode().getValue(), ex.getMessage(), ex);
        } else {
            log.debug("M1 {} {}: {}", ex.getStatus(), ex.getCode().getValue(), ex.getMessage());
        }
        return build(request, ex.getStatus(), ex.getCode(), ex.getMessage());
    }

    /**
     * Bean Validation 失败 → 400 {@code invalid-argument}。
     *
     * <p>逐个字段列出「字段名 + 约束」，而不是笼统一句"参数错误"：
     * 前端要把提示落到具体输入框下方，收不到字段名就只能整页报错。
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorBody> handleValidation(MethodArgumentNotValidException ex,
                                                      HttpServletRequest request) {
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField() + " " + error.getDefaultMessage())
                .collect(Collectors.joining("; "));
        log.debug("M1 请求体校验失败: {}", detail);
        return build(request, 400, ErrorCode.INVALID_ARGUMENT,
                detail.isBlank() ? "请求参数校验失败，请按契约补齐必填字段并修正取值范围" : detail);
    }

    /** 请求体不是合法 JSON、字段类型不对 → 400，不落 500。 */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorBody> handleUnreadable(HttpMessageNotReadableException ex,
                                                      HttpServletRequest request) {
        log.debug("M1 请求体不可读: {}", ex.getMessage());
        return build(request, 400, ErrorCode.INVALID_ARGUMENT, "请求体必须是合法的 JSON，且字段类型符合契约");
    }

    private ResponseEntity<ErrorBody> build(HttpServletRequest request, int status, ErrorCode code, String detail) {
        ErrorBody body = new ErrorBody(
                "urn:minibrowser:error:" + code.getValue(),
                code.getValue(),
                status,
                code)
                .detail(detail)
                // 契约 ProblemDetail 的 instance 指"这次出错的请求路径"，
                // 报错截图只贴一行 body 时，靠它才能定位是哪个接口
                .instance(request.getRequestURI());
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(body);
    }
}
