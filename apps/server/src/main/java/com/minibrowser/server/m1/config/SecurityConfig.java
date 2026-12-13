package com.minibrowser.server.m1.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * 鉴权过滤器链（过渡态）。
 *
 * <p>本阶段只引入依赖与骨架，所有请求一律放行，接口状态码与响应体与接入前一致：
 * /api/sessions 等已联调接口不会被拦截，也不会触发 Basic Auth 弹框（响应不带 WWW-Authenticate）。
 * 唯一差异是新增了 Spring Security 默认安全响应头（Cache-Control: no-store、X-Frame-Options: DENY 等）。
 * 不能写成「只放行 /api/health、其余 authenticated()」，否则这些接口会立刻 401。
 *
 * <p>下一步（鉴权 PR）在 JwtDecoder（HS256）、AuthenticationEntryPoint（401 + problem+json）、
 * AccessDeniedHandler（403 + problem+json）就绪后拆成两条链，并与前端 token 注入同一天切换：
 * <ol>
 *   <li>@Order(1)：securityMatcher 单独匹配 POST /api/profiles/{profileId}/observations 与
 *       POST /api/storage-refs/redeem，从请求头 X-Service-Token 取服务令牌校验。这两个接口的
 *       调用方（M3、browser-worker）没有用户 JWT，放进用户链会在收紧当天返回 401。
 *       服务链不读 Authorization，用户链也不读 X-Service-Token。</li>
 *   <li>@Order(2)：其余路径走 oauth2ResourceServer(jwt())。匿名白名单：/api/health、
 *       /api/auth/register、/api/auth/login、GET /api/media/**、/ws/sessions/**。
 *       只放 GET 版 media：GET /media/{key} 的契约是 security: []，地址自带 exp+sig；
 *       POST /media/{key}/re-sign 继承顶层 bearerAuth，服务端要反查 key 归属，不能匿名。
 *       /ws/sessions/** 只用于 WS 升级，鉴权由一次性 ticket 完成，不是漏鉴权。</li>
 * </ol>
 * 契约依据：securitySchemes.serviceAuth 为 apiKey / header / X-Service-Token（契约 PR #33）。
 */
@Configuration
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                // 纯 API、无 Cookie 会话；不关闭会让注册、登录等 POST 返回 403
                .csrf(AbstractHttpConfigurer::disable)
                // JWT 无状态，不创建 HttpSession
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // 过渡态：全放行，保持现有接口行为不变
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
        return http.build();
    }
}
