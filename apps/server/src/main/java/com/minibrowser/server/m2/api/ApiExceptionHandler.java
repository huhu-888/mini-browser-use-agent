package com.minibrowser.server.m2.api;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Map;

/**
 * 把 {@link ApiException} 转成契约要求的 problem+json。
 *
 * <p>响应头 {@code Content-Type} 必须是 {@code application/problem+json}，不是
 * {@code application/json}：契约里 check.mjs 的断言就是按这个媒体类型查的，
 * 前端也按它决定走错误分支还是业务分支。
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> handleApi(ApiException ex) {
        // 4xx 是调用方的错，不记堆栈（否则日志里全是别人写错的参数，真正的 500 被淹掉）
        if (ex.getStatus() >= 500) {
            log.error("M2 {} {}: {}", ex.getStatus(), ex.getCode(), ex.getMessage(), ex);
        } else {
            log.debug("M2 {} {}: {}", ex.getStatus(), ex.getCode(), ex.getMessage());
        }
        return ResponseEntity.status(ex.getStatus())
                .contentType(MediaType.parseMediaType("application/problem+json"))
                .body(ex.toProblemBody());
    }

    /**
     * 查询参数类型不对（{@code limit=abc}、{@code page=x}）：400 {@code invalid-argument}，**不是 500**。
     *
     * <p>这条是被端到端脚本撞出来的：没有它，一个手写的 {@code ?limit=abc} 会走到下面的
     * {@code Exception} 兜底，变成"服务内部错误 + 一整段堆栈"。契约里
     * {@code listRecordingFrames} 的 400 明写着"或参数非整数"——也就是说这本来就该是 400。
     *
     * <p>消息里带上参数名和原值，但**不带 Spring 的原始异常文本**：那串东西会写出
     * 内部方法签名，对调用方毫无用处，却是"这个接口没做参数校验"的自我举报。
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        log.debug("M2 参数类型不符: {}={}", ex.getName(), ex.getValue());
        return handleApi(new ApiException(400, "invalid-argument",
                "查询参数 " + ex.getName() + " 的取值 " + ex.getValue()
                        + " 不是它该有的类型。请按契约给整数或布尔值"));
    }

    /** 请求体不是合法 JSON、字段类型不对：按契约 400 invalid-argument，不落 500。 */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadable(HttpMessageNotReadableException ex) {
        log.debug("M2 请求体不可读: {}", ex.getMessage());
        return handleApi(new ApiException(400, "invalid-argument", "请求体必须是合法的 JSON，且字段类型符合契约"));
    }

    /** Bean Validation 失败同样属于 400 invalid-argument。 */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidation(MethodArgumentNotValidException ex) {
        log.debug("M2 请求体校验失败");
        return handleApi(new ApiException(400, "invalid-argument", "请求参数校验失败，请按契约补齐必填字段并修正取值范围"));
    }

    /**
     * 数据库约束拒绝写入（典型：字符串超过 VARCHAR 长度、非空列收到 null）：按契约归为
     * 400 {@code invalid-argument}，**不落 500、不把 SQL/约束名/表名回给调用方**。
     *
     * <p>响应体用固定文案，日志也只记异常类名（最多再记最具体 cause 的类名）——Hibernate 的
     * 异常 message 里常带整条 INSERT 与列名，进日志是运维需要，进响应就是泄露内部结构。
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<Map<String, Object>> handleDataIntegrity(DataIntegrityViolationException ex) {
        Throwable cause = ex.getMostSpecificCause();
        log.warn("M2 数据库约束拒绝写入: {}（cause={}）", ex.getClass().getSimpleName(),
                cause == null ? "unknown" : cause.getClass().getSimpleName());
        return handleApi(new ApiException(400, "invalid-argument",
                "请求参数超出契约允许的长度或取值范围，已被数据约束拒绝；请核对字段长度与必填项后重试"));
    }

    /**
     * 兜底：任何没被识别的异常都不能漏成 Spring 默认的 WHITE LABEL 页面。
     * 契约里 500 的 code 只有一个值 {@code internal}，且要求带 sessionId——
     * 这里拿不到 sessionId，所以只保证格式对，具体排查靠日志里的堆栈。
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpected(Exception ex) {
        log.error("M2 未预期异常", ex);
        ApiException wrapped = new ApiException(500, "internal", "服务内部错误，请记录时间与请求路径后报给 M2");
        return ResponseEntity.status(500)
                .contentType(MediaType.parseMediaType("application/problem+json"))
                .body(wrapped.toProblemBody());
    }

    /**
     * 路径压根不存在（拼错地址、少一段 {@code /api}）：404，**不是 500**。
     *
     * <p>这条是被冒烟测试撞出来的：没有它，{@code /actuator/health}、{@code /api/session}
     * 这类手滑都会走到上面的兜底，变成一条"服务内部错误"+ 一整段 ERROR 堆栈。
     * 结果是两件坏事同时发生——调用方（和监控）以为 M2 挂了，而真正该被看见的 500
     * 被这些噪音淹掉。
     *
     * <p>为什么**不**给一个 {@code ErrorCode} 枚举值：那个枚举描述的是"已定义接口的错误"，
     * 而这里连接口都没匹配上，任何现编的码都是越权。所以直接返回一个无体的 404，
     * 与 Spring 对未知路径的默认行为一致，只是不再经过 {@code problem+json} 的包装。
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Void> handleNoResource(NoResourceFoundException ex) {
        log.debug("M2 未知路径: {}", ex.getResourcePath());
        return ResponseEntity.notFound().build();
    }
}
