package com.minibrowser.server.m1.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.contract.model.ErrorBody;
import com.minibrowser.server.contract.model.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 401 / 403 的统一响应体。
 *
 * <p><b>为什么两个都要覆盖</b>：只配 {@link AuthenticationEntryPoint}（401）时，
 * "已登录但无权访问"走的是 Spring 默认的 {@code AccessDeniedHandler}，
 * 返回的是 HTML 错误页而不是 {@code application/problem+json}——前端按 {@code code} 分支的逻辑
 * 会在这一条上失效，而且从响应体里看不出发生了什么。
 *
 * <p><b>为什么 body 用契约生成的 {@code ErrorBody}</b>：契约要求所有 4xx/5xx 一律
 * problem+json + {@code code} 必填，禁止 inline 字符串。这里直接用生成的类，
 * 不手写一个长得一样的 Map，避免字段名漂移。
 */
@Component
public class ProblemResponder implements AuthenticationEntryPoint, AccessDeniedHandler {

    private final ObjectMapper objectMapper;

    public ProblemResponder(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** 未认证：没带 token、token 无效或已过期。 */
    @Override
    public void commence(HttpServletRequest request,
                         HttpServletResponse response,
                         AuthenticationException authException) throws IOException {
        write(response, request, HttpServletResponse.SC_UNAUTHORIZED,
                ErrorCode.UNAUTHENTICATED, "未认证：缺少有效的访问令牌");
    }

    /**
     * 已认证但无权访问。
     *
     * <p>契约里 403 的码统一是 {@code project-mismatch}（M1 锁定：跨项目一律 403，不返 404，
     * 避免泄露"这个项目/资源存不存在"）。所以这里不做更细的区分。
     */
    @Override
    public void handle(HttpServletRequest request,
                       HttpServletResponse response,
                       AccessDeniedException accessDeniedException) throws IOException {
        write(response, request, HttpServletResponse.SC_FORBIDDEN,
                ErrorCode.PROJECT_MISMATCH, "无权访问：当前身份不属于该项目的成员");
    }

    /** 给过滤器直接调用（例如服务令牌不匹配），避免每处都重复拼 problem+json。 */
    public void write(HttpServletResponse response,
                      HttpServletRequest request,
                      int status,
                      ErrorCode code,
                      String detail) throws IOException {
        ErrorBody body = new ErrorBody(
                "urn:minibrowser:error:" + code.getValue(),
                // title 用码本身，前端不必解析中文文案；展示文案由前端按 code 映射
                code.getValue(),
                status,
                code)
                .detail(detail)
                .instance(request.getRequestURI());

        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(response.getWriter(), body);
    }
}
