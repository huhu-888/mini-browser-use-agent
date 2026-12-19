package com.minibrowser.server.m3.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * M3 专属 problem+json 出口：限定 m3 包并最高优先级，避免被 M2 全局 advice 抢走。
 * 所有字段都显式输出（包括 nullable 的 detail/instance 不省略），调用方按 code 分支。
 */
@RestControllerAdvice(basePackages = "com.minibrowser.server.m3")
@Order(Ordered.HIGHEST_PRECEDENCE)
public class M3ExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(M3ExceptionHandler.class);

    @ExceptionHandler(M3ApiException.class)
    public ResponseEntity<Map<String, Object>> handleApi(M3ApiException ex, HttpServletRequest request) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(ex.getStatus())
                .contentType(MediaType.APPLICATION_PROBLEM_JSON);
        ex.getHeaders().forEach(builder::header);
        return builder.body(problem(ex.getStatus(), ex.getCode(), ex.getMessage(), ex.getExtra(), request, null));
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HandlerMethodValidationException.class,
            ConstraintViolationException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class, HttpMessageNotReadableException.class,
            IllegalArgumentException.class})
    public ResponseEntity<Map<String, Object>> handleBadRequest(Exception ex, HttpServletRequest request) {
        return ResponseEntity.status(400).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem(400, "invalid-argument", "请求参数不合法：" + rootMessage(ex), Map.of(), request, null));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethod(HttpRequestMethodNotSupportedException ex, HttpServletRequest request) {
        ResponseEntity.BodyBuilder b = ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (ex.getSupportedHttpMethods() != null && !ex.getSupportedHttpMethods().isEmpty()) {
            b.header(HttpHeaders.ALLOW, ex.getSupportedHttpMethods().iterator().next().name());
        }
        return b.body(problem(405, "method-not-allowed", ex.getMessage(), Map.of(), request, null));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMedia(HttpMediaTypeNotSupportedException ex, HttpServletRequest request) {
        return ResponseEntity.status(415).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem(415, "unsupported-media-type", ex.getMessage(), Map.of(), request, null));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnknown(Exception ex, HttpServletRequest request) {
        String traceId = UUID.randomUUID().toString();
        log.error("M3 未预期异常 traceId={} path={}", traceId, request.getRequestURI(), ex);
        return ResponseEntity.status(500).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem(500, "internal", "服务内部错误", Map.of(), request, traceId));
    }

    private static String rootMessage(Throwable ex) {
        Throwable cur = ex;
        while (cur.getCause() != null && cur.getCause() != cur) cur = cur.getCause();
        String msg = cur.getMessage();
        if (msg == null || msg.isBlank()) msg = ex.getMessage();
        return msg == null ? ex.getClass().getSimpleName() : msg;
    }

    public static Map<String, Object> problem(int status, String code, String detail,
                                              Map<String, Object> extra, HttpServletRequest request, String traceId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "urn:minibrowser:error:" + code);
        body.put("title", code);
        body.put("status", status);
        body.put("detail", detail);
        body.put("instance", request == null ? "" : request.getRequestURI());
        body.put("code", code);
        if (extra != null) body.putAll(extra);
        if (traceId != null) body.put("traceId", traceId);
        return body;
    }
}
