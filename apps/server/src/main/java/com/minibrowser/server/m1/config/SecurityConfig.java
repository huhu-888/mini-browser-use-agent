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
 *       这两个的调用方（M3、browser-worker）没有用户 JWT，放进用户链会在收紧当天 401。</li>
 *   <li>{@code @Order(2)} 用户链：其余全部，走 {@code oauth2ResourceServer(jwt())}。</li>
 * </ol>
 *
 * <p><b>路径写法注意</b>：{@code securityMatcher} 匹配的是 servlet path，必须带 {@code /api} 前缀；
 * 且路径变量要写 {@code *} 而不是 {@code {profileId}}——后者是 MVC 的语法，
 * Spring Security 的 matcher 不认，写成 {@code {profileId}} 会匹配不上，
 * 服务链等于不存在，两个服务接口会落进用户链并被要求带 JWT。
 *
 * <p><b>已收紧</b>：用户链末尾是 {@code anyRequest().authenticated()}。前置条件在 main 上已具备——
 * 前端 token 自动注入（PR #49）与登录页（PR #50）都已合入，未登录请求不再有"半放行"状态。
 *
 * <p><b>401 与 403 的分流</b>：未认证 / 无效令牌走 {@code AuthenticationEntryPoint} → 401；
 * 已认证但不是项目成员走 {@link ProjectMembershipFilter} → 403。
 * 两处都必须输出 problem+json，且只配 {@code exceptionHandling} <b>不够</b>：无效 Bearer 令牌
 * 在 {@code BearerTokenAuthenticationFilter} 里就失败了，那时走的是 resource server 自己的
 * entry point（默认返回空体 401 + {@code WWW-Authenticate}），所以
 * {@code oauth2ResourceServer} 上也要挂 {@link ProblemResponder}。
 */
@Configuration
public class SecurityConfig {

    private final ProblemResponder problemResponder;
    private final String serviceToken;
    private final ProjectMemberRepository memberRepository;

    public SecurityConfig(ProblemResponder problemResponder,
                          @Value("${app.security.service-token:}") String serviceToken,
                          ProjectMemberRepository memberRepository) {
        this.problemResponder = problemResponder;
        this.serviceToken = serviceToken;
        this.memberRepository = memberRepository;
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
     * 令牌缺失或不匹配一律 401（由 {@link ServiceTokenFilter} 直接产出）。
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
     * <p>匿名白名单四类，每条都要说清理由：
     * <ol>
     *   <li>{@code /error}——容器错误转发。不放行会把真实的 500 洗成 401（上面已详述）。</li>
     *   <li>{@code /api/health}、{@code /api/auth/register}、{@code /api/auth/login}——
     *       健康检查与免登录入口，契约这三条都是 {@code security: []}。</li>
     *   <li>{@code GET /api/media/**}——**只放行 GET**。{@code GET /media/{key}} 契约是
     *       {@code security: []}，地址自带 {@code exp + sig}，浏览器 {@code <img src>} 能直接加载。
     *       {@code POST /media/{key}/re-sign} 继承顶层 {@code bearerAuth}，服务端要先知道调用者是谁
     *       才能反查 key 的归属，放匿名等于任何拿到 key 的人都能换签。</li>
     *   <li>{@code /ws/sessions/**}——原生 WebSocket 握手，浏览器 {@code WebSocket} API 不支持
     *       自定义请求头，鉴权走 {@code ?ticket=} 一次性票（{@code ws/v0.1.md} §2.1）。
     *       本前缀只用于 WS 升级，鉴权由 ticket 完成，不是漏鉴权。</li>
     * </ol>
     *
     * <p>两条服务接口既不在白名单里、也不在这条链上：{@code @Order(1)} 先匹配并校验服务令牌，
     * 用户 JWT 打不进去，服务令牌也不会被当成 JWT 验签。
     *
     * <p><b>"匿名放行"和"不要求项目头"是两件事</b>：{@code /api/auth/me} 与 {@code /api/projects}
     * 需要认证但不要求 {@code X-Project-Id}，它们能过过滤器，是因为 {@link ProjectMembershipFilter}
     * 把"没带这个头"当作合法；但请求一旦带了别人的项目 ID，仍会被 403——不需要这个头，
     * 不等于可以用这个头越权。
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
                        // 容器错误转发必须放行：AuthorizationFilter 默认也处理 ERROR 分发，
                        // 不放行的话未处理异常会被判成未认证，真实的 500 变成 401。
                        .requestMatchers("/error").permitAll()
                        .requestMatchers("/api/health", "/api/auth/register", "/api/auth/login").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/media/**").permitAll()
                        .requestMatchers("/ws/sessions/**").permitAll()
                        // 其余一律要有效 JWT。M1 自己的 /auth/me 与 /projects 也在这条里，
                        // 不再单独列——单独列会让人误以为"其余接口还可以不带 token"。
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth2 -> oauth2
                        // 无效/过期 Bearer 令牌在这里就失败，走的是这个 entry point；
                        // 不挂它就会返回 resource server 默认的空体 401，不是契约要的 problem+json。
                        .authenticationEntryPoint(problemResponder)
                        .jwt(Customizer.withDefaults()))
                // 项目隔离第一层：验签之后、授权之前查 project_members。
                // 位置不能提到 BearerTokenAuthenticationFilter 之前——那时 SecurityContext 还是空的，
                // 取不到 userId，只能退化成"判头在不在"，等于把各 Controller 的逻辑抄一遍。
                .addFilterAfter(new ProjectMembershipFilter(memberRepository, problemResponder),
                        BearerTokenAuthenticationFilter.class)
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(problemResponder)
                        .accessDeniedHandler(problemResponder));
        return http.build();
    }
}
