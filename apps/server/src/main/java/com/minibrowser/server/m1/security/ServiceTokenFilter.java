package com.minibrowser.server.m1.security;

import com.minibrowser.server.contract.model.ErrorCode;
import com.minibrowser.server.m1.config.ProblemResponder;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * 服务间接口的令牌校验（只挂在 {@code @Order(1)} 那条链上）。
 *
 * <p><b>为什么不用 Authorization 头</b>：服务令牌和用户 JWT 是两种凭证，
 * 塞进同一个头就要靠前缀区分，任何一个解析失误都会把服务令牌当 JWT 去验签
 * （结果是 401，看起来像"令牌错了"，实际是"看错了地方"）。契约定稿是独立头
 * {@code X-Service-Token}，见 {@code securitySchemes.serviceAuth}（契约 PR #33）。
 *
 * <p><b>为什么整串常量时间比较、不解析 {@code mbs_} 前缀</b>：前缀只用于日志里识别
 * "这是一枚服务令牌"，不参与任何分流判断。一旦按前缀分流，攻击者可以先试出前缀
 * 再慢慢磨后半段；而且前缀分支会让比较提前返回，长度差异也能从耗时里读出来。
 * 这里两边都转成字节数组交给 {@link MessageDigest#isEqual}，比较耗时与内容无关。
 *
 * <p><b>令牌未配置时拒绝一切</b>：{@code SERVICE_TOKEN} 是部署注入的，开发机可能没有。
 * 这种情况下让服务接口返回 401（而不是让整个应用启动失败），既不影响别人启动，
 * 也不会出现"没配令牌就等于全放行"这种更糟的结果。
 */
public class ServiceTokenFilter extends OncePerRequestFilter {

    /** 契约 securitySchemes.serviceAuth 定义的请求头名。 */
    public static final String HEADER = "X-Service-Token";

    private final String expectedToken;
    private final ProblemResponder problemResponder;

    public ServiceTokenFilter(String expectedToken, ProblemResponder problemResponder) {
        this.expectedToken = expectedToken;
        this.problemResponder = problemResponder;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String presented = request.getHeader(HEADER);

        // 与 M2 的 ServiceTokenVerifier 保持同一套 trim 语义：配置值和请求头都 trim 后再
        // 按 UTF-8 字节做常量时间比较。以前这里不 trim，同一个令牌带首尾空白时，
        // 在服务链被拒 401、到了 M2 的 Verifier 却通过——同一种凭证两种判定。
        String expected = expectedToken == null ? "" : expectedToken.trim();
        String actual = presented == null ? "" : presented.trim();

        if (expected.isEmpty() || actual.isEmpty()
                || !MessageDigest.isEqual(
                        actual.getBytes(StandardCharsets.UTF_8),
                        expected.getBytes(StandardCharsets.UTF_8))) {
            problemResponder.write(response, request, HttpServletResponse.SC_UNAUTHORIZED,
                    ErrorCode.UNAUTHENTICATED, "服务令牌缺失或不匹配");
            return;
        }

        // 令牌通过后放进上下文：后续业务层要靠"服务身份"取绑定的 projectId 做归属判定。
        // 这里刻意不放任何用户身份——服务调用没有"某个用户"的概念。
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "service", null, List.of(new SimpleGrantedAuthority("ROLE_SERVICE"))));
        try {
            filterChain.doFilter(request, response);
        } finally {
            // 线程复用：不清会在下一个请求里串身份
            SecurityContextHolder.clearContext();
        }
    }
}
