package com.minibrowser.server.m1.config;

import com.minibrowser.server.m1.domain.ProjectMemberRepository;
import com.minibrowser.server.m1.security.ProjectMembershipFilter;
import com.minibrowser.server.m1.security.ServiceTokenFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * 鉴权：两条独立的过滤器链。
 *
 * <p><b>为什么要拆两条而不是一条里写条件</b>：服务间接口和用户接口的凭证类型不同
 * （{@code X-Service-Token} vs {@code Authorization: Bearer}）。放在同一条链里，
 * 就必须在链内判断"这个请求该用哪种凭证"，判断一错就会拿服务令牌去当 JWT 验签、
 * 或者反过来。拆成两条后，每条链只认一种凭证，认错即拒绝，不存在"猜对就放行"。
 *
 * <p>顺序由 {@code @Order} 决定，小的先匹配：
 * <ol>
 *   <li>{@code @Order(1)} 服务链：{@code securityMatcher} 只匹配契约里挂了
 *       {@code serviceAuth} 的两个 operation，即
 *       {@code POST /api/profiles/{profileId}/observations} 与 {@code POST /api/storage-refs/redeem}。
 *       这两个的调用方（M3、browser-worker）没有用户 JWT，只认 {@code X-Service-Token}。</li>
 *   <li>{@code @Order(2)} 用户链：其余全部，走 {@code oauth2ResourceServer(jwt())}。
 *       白名单之外一律 {@code authenticated()}；已认证的 JWT 请求还要经过
 *       {@link ProjectMembershipFilter} 校验 {@code X-Project-Id} 与当前用户的项目成员关系。</li>
 * </ol>
 *
 * <p><b>路径写法注意</b>：{@code securityMatcher} 匹配的是 servlet path，必须带 {@code /api} 前缀；
 * 且路径变量要写 {@code *} 而不是 {@code {profileId}}——后者是 MVC 的语法，
 * Spring Security 的 matcher 不认，写成 {@code {profileId}} 会匹配不上，
 * 服务链等于不存在，两个服务接口会落进用户链并被要求带 JWT。
 *
 * <p><b>401/403 统一 problem+json</b>：用户链把 {@code oauth2ResourceServer} 的
 * {@code authenticationEntryPoint} 与 {@code exceptionHandling} 的
 * {@code authenticationEntryPoint}/{@code accessDeniedHandler} 都指向
 * {@link ProblemResponder}。只在 {@code exceptionHandling} 里配不够：持无效 Bearer
 * 令牌的请求在 {@code BearerTokenAuthenticationFilter} 里就失败了，走的是
 * resource server 自己的 entry point（默认是 {@code BearerTokenAuthenticationEntryPoint}，
 * 返回空体 + {@code WWW-Authenticate} 头，不是契约要求的 problem+json）。
 */
@Configuration
public class SecurityConfig {

    private final ProblemResponder problemResponder;
    private final ProjectMemberRepository projectMemberRepository;
    private final String serviceToken;

    public SecurityConfig(ProblemResponder problemResponder,
                          ProjectMemberRepository projectMemberRepository,
                          @Value("${app.security.service-token:}") String serviceToken) {
        this.problemResponder = problemResponder;
        this.projectMemberRepository = projectMemberRepository;
        this.serviceToken = serviceToken;
    }

    /**
     * 密码哈希。
     *
     * <p>strength=10 是工程取舍不是契约要求：BCrypt 默认就是 10，一次哈希约 100ms，
     * 对登录接口是"够慢到拖住爆破"与"够快到不影响体验"的分界。测试里也用它，
     * 密码哈希才能稳定复现。
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(10);
    }

    /**
     * 服务链：只认 {@code X-Service-Token}，不配 {@code oauth2ResourceServer}。
     *
     * <p>这里不读 {@code Authorization}，所以用户 JWT 天然进不来；
     * 令牌缺失或不匹配一律 401（由 {@link ServiceTokenFilter} 直接产出 problem+json）。
     */
    @Bean
    @Order(1)
    public SecurityFilterChain serviceFilterChain(HttpSecurity http) throws Exception {
        http
                .securityMatcher("/api/profiles/*/observations", "/api/storage-refs/redeem")
                // 纯 API，无 Cookie 会话；不关 CSRF 会让这两个 POST 直接 403
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // 不关的话，未带令牌的请求会被抢答成 401 并跳默认登录页
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
                .addFilterBefore(new ServiceTokenFilter(serviceToken, problemResponder),
                        UsernamePasswordAuthenticationFilter.class)
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(problemResponder)
                        .accessDeniedHandler(problemResponder));
        return http.build();
    }

    /**
     * 用户链：其余全部路径。
     *
     * <p>匿名白名单只有三类，多一条都要说清理由：
     * <ol>
     *   <li>{@code /api/health}、{@code /api/auth/register}、{@code /api/auth/login}——
     *       健康检查与免登录入口。</li>
     *   <li>{@code GET /api/media/**}——**只放行 GET**。{@code GET /media/{key}} 契约是
     *       {@code security: []}，地址自带 {@code exp + sig}，浏览器 {@code <img src>} 能直接加载。
     *       {@code POST /media/{key}/re-sign} 继承顶层 {@code bearerAuth}，服务端要先知道调用者是谁
     *       才能反查 key 的归属，放匿名等于任何拿到 key 的人都能换签。</li>
     *   <li>{@code /ws/sessions/**}——原生 WebSocket 握手，浏览器 {@code WebSocket} API 不支持
     *       自定义请求头，鉴权走 {@code ?ticket=} 一次性票（{@code ws/v0.1.md} §2.1）。
     *       本前缀只用于 WS 升级，鉴权由 ticket 完成，不是漏鉴权。</li>
     * </ol>
     * 其余一切请求（含 {@code /api/auth/me}、{@code /api/projects}、所有业务接口）都要求
     * 有效 JWT：{@code anyRequest().authenticated()}。没有"过渡放行"了。
     *
     * <p>两条服务接口**不在这份白名单里**：它们由 {@code @Order(1)} 单独匹配并校验服务令牌，
     * 不会到达用户链，也就不会被 {@link ProjectMembershipFilter} 误伤。
     */
    @Bean
    @Order(2)
    public SecurityFilterChain userFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/health", "/api/auth/register", "/api/auth/login").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/media/**").permitAll()
                        .requestMatchers("/ws/sessions/**").permitAll()
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth2 -> oauth2
                        // 无效/过期 Bearer 令牌由 BearerTokenAuthenticationFilter 直接拒绝，
                        // 走的是这里的 entry point，必须是 problem+json 而不是默认空体 401。
                        .authenticationEntryPoint(problemResponder)
                        .jwt(Customizer.withDefaults()))
                // 成员校验放在认证之后：此时 principal 才是已验签的 Jwt（而不是匿名或字符串）。
                // 过滤器不是 @Component，不注册成 Servlet 容器级 Filter，只在用户链里生效。
                .addFilterAfter(new ProjectMembershipFilter(projectMemberRepository, problemResponder),
                        BearerTokenAuthenticationFilter.class)
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(problemResponder)
                        .accessDeniedHandler(problemResponder));
        return http.build();
    }
}
