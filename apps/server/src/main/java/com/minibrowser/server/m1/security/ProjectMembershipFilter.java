package com.minibrowser.server.m1.security;

import com.minibrowser.server.contract.model.ErrorCode;
import com.minibrowser.server.m1.config.ProblemResponder;
import com.minibrowser.server.m1.domain.ProjectMemberRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 项目隔离的第一层：成员校验（只挂在 {@code @Order(2)} 用户链上）。
 *
 * <p><b>为什么必须查表，不能只判"头在不在"</b>：只判空等于把各 Controller 里已有的
 * {@code requireProject()} 抄一遍，一个洞都堵不上——用户 A 拿用户 B 的 projectId
 * 发请求，头非空、格式合法，照样穿过。契约 {@code info.description} 写的是
 * "成员校验由平台鉴权层（M1）统一完成"，指的就是拿 JWT 的 {@code sub} + 请求头里的
 * projectId 去 {@code project_members} 查一次。这是第一层；第二层（资源归属）仍留在
 * 各模块的 SQL {@code where} 里，本过滤器不管，也管不了。
 *
 * <p><b>挂在 {@code BearerTokenAuthenticationFilter} 之后</b>：验签由它完成，
 * 这里只从 {@code SecurityContextHolder} 取 {@code JwtAuthenticationToken}，
 * 不重复解析 Authorization 头（重复解析等于同一件事有两份实现，迟早不一致）。
 *
 * <p><b>未认证时放行，不在这里返 401</b>：契约的 401 归 {@code AuthenticationEntryPoint}，
 * 403 才是本过滤器的职责。若这里对"没带 token"直接返 403，客户端会把"没登录"
 * 误当成"登录了但没权限"，去查项目权限而不是重新登录。
 *
 * <p><b>为什么用内部 {@code new} 而不是 {@code @Bean}</b>：与 {@link ServiceTokenFilter} 同理——
 * 过滤器一旦成为 Spring Bean，Boot 会把它自动注册到整个 servlet 容器，
 * 结果是服务链、{@code /error} 全被它拦住，且在安全链内还会被执行第二次。
 * 由 {@code SecurityConfig} 内部构造并 {@code addFilterAfter}，作用域才是这条链。
 *
 * <p><b>三类路径的语义不同，别合并</b>：
 * <ol>
 *   <li><b>不要求认证</b>（health、GET media、WS 握手、/error）：连用户身份都没有，
 *       无从校验，直接放行。</li>
 *   <li><b>不要求项目头，但一旦带了就必须校验</b>（{@code /api/auth/**}、{@code /api/projects}）：
 *       正常请求不会带这个头；但"没人要你带，你偏带一个别人的项目 ID 来"同样是越权试探，
 *       必须 403，不能因为"这个接口本来不需要头"就整条跳过。</li>
 *   <li><b>必须带头并校验</b>：其余全部，含契约里 44 个引用了 {@code ProjectId} 的 operation。</li>
 * </ol>
 */
public class ProjectMembershipFilter extends OncePerRequestFilter {

    /** 契约 {@code components.parameters.ProjectId} 定义的请求头名。 */
    public static final String HEADER = "X-Project-Id";

    private final ProjectMemberRepository members;
    private final ProblemResponder problemResponder;

    public ProjectMembershipFilter(ProjectMemberRepository members, ProblemResponder problemResponder) {
        this.members = members;
        this.problemResponder = problemResponder;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (isAnonymous(request)) {
            filterChain.doFilter(request, response);
            return;
        }

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken jwtAuthentication)) {
            // 没认证：交给后面的 AuthorizationFilter 决定（白名单放行 / 其余 401）。
            filterChain.doFilter(request, response);
            return;
        }

        String projectId = request.getHeader(HEADER);
        boolean blank = projectId == null || projectId.isBlank();
        if (blank) {
            if (isHeaderOptional(request)) {
                filterChain.doFilter(request, response);
                return;
            }
            // 契约 ProjectId 参数原文：缺失本头返 403 project-mismatch，不返 400。
            problemResponder.write(response, request, HttpServletResponse.SC_FORBIDDEN,
                    ErrorCode.PROJECT_MISMATCH,
                    "缺少 X-Project-Id 请求头：无法判断当前请求属于哪个项目");
            return;
        }

        Long userId = subjectOf(jwtAuthentication);
        // 取不出 userId 或不是成员，一律 403：契约锁定"跨项目统一 403，不返 404"，
        // 也不区分"项目不存在"和"你不是成员"，避免泄露项目是否存在。
        if (userId == null || !members.existsByUserIdAndProjectId(userId, projectId)) {
            problemResponder.write(response, request, HttpServletResponse.SC_FORBIDDEN,
                    ErrorCode.PROJECT_MISMATCH,
                    "无权访问：当前身份不是该项目的成员");
            return;
        }

        filterChain.doFilter(request, response);
    }

    /**
     * JWT 的 {@code sub} 就是 users.id。取不出说明凭证形态不符合契约（我们自己签的 token
     * 不会出现这种情况），此时返回 {@code null} 让调用方按 403 拒绝，而不是放行。
     */
    private static Long subjectOf(JwtAuthenticationToken authentication) {
        try {
            return Long.valueOf(authentication.getToken().getSubject());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /**
     * 连用户身份都不需要、无法校验的路径。用排除法而不是列 44 条接口：
     * 契约里新增接口默认就要项目上下文，漏配的后果是"新接口没校验"（危险），
     * 而白名单漏配的后果是"新接口被拦住"（明显、立刻能被发现）。
     *
     * <p>每一项的来源与理由：
     * <ul>
     *   <li>{@code /api/health}——契约 {@code security: []}。</li>
     *   <li><b>只放 GET</b> {@code /api/media/**}——{@code GET /media/{key}} 契约是
     *       {@code security: []}，地址自带 {@code exp+sig}，浏览器 {@code <img src>} 发不出头；
     *       而 {@code POST /media/{key}/re-sign} 引用了 {@code ProjectId}，必须校验，
     *       用方法限定才不会把换签一起放掉。</li>
     *   <li>{@code /ws/sessions/**}——WebSocket 握手由浏览器发起，{@code WebSocket} API
     *       不支持自定义请求头，鉴权走 {@code ?ticket=}（{@code ws/v0.1.md} §2.1）。</li>
     *   <li>{@code /error}——容器错误转发。这条的成因要说准，否则下一个人会当成多余的：
     *       {@link OncePerRequestFilter#shouldNotFilterErrorDispatch()} 默认返回 {@code true}，
     *       所以 <b>本过滤器正常情况下根本不会处理 ERROR 分发</b>，不是"它会拦 /error"。
     *       真正会拦 /error 的是 Spring Security 的 {@code AuthorizationFilter}——它默认对所有
     *       dispatch 类型生效，所以 {@code /error} 必须同时进 {@code authorizeHttpRequests}
     *       的 {@code permitAll}，否则未处理异常转发到 /error 时会被判成未认证，真实的 500
     *       变成 401。这里再显式写一遍，是为了不依赖"过滤器默认跳过 ERROR 分发"这个隐含默认值：
     *       一旦以后有人覆盖 {@code shouldNotFilter} 或换掉基类，/error 不会静默退化成被 403。</li>
     * </ul>
     */
    private static boolean isAnonymous(HttpServletRequest request) {
        String path = request.getRequestURI();

        if (path.equals("/error")) {
            return true;
        }
        if (path.equals("/api/health")) {
            return true;
        }
        if (HttpMethod.GET.matches(request.getMethod()) && path.startsWith("/api/media/")) {
            return true;
        }
        return path.startsWith("/ws/sessions/");
    }

    /**
     * 不要求项目头、但带了就要校验的路径：契约里这几条 operation 没有引用
     * {@code ProjectId} 参数（{@code /auth/me}、{@code GET|POST /projects}），
     * 正常调用不带这个头。{@code /api/projects} 用精确匹配：将来真加了
     * {@code /api/projects/{id}}，它会自动落进"必须带头"那一档。
     */
    private static boolean isHeaderOptional(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/api/auth/") || path.equals("/api/projects");
    }
}
