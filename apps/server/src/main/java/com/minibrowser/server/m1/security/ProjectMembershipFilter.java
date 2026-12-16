package com.minibrowser.server.m1.security;

import com.minibrowser.server.contract.model.ErrorCode;
import com.minibrowser.server.m1.config.ProblemResponder;
import com.minibrowser.server.m1.domain.ProjectMemberRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 项目隔离的强制出口：把 {@code X-Project-Id} 与当前 JWT 用户的项目成员关系对起来。
 *
 * <p><b>为什么必须是过滤器而不是各 Controller 自己判</b>：各模块的 Controller 现在只校验了
 * "请求头非空"，没有任何模块查过当前用户是不是这个项目的成员。只要有一个接口漏判，
 * 任何登录用户拿着别人的项目 UUID 就能读写别人的数据。放在用户链的认证之后统一判定，
 * 所有模块（包括以后新增的）自动继承这条规则，不依赖某个作者记得写。
 *
 * <p><b>只信 JWT 的 subject</b>：用户主键只从已验签的 {@link Jwt#getSubject()} 解析，
 * 不读任何 {@code X-User-Id} / body 字段 / query 参数。项目归属的唯一判据是
 * {@link ProjectMemberRepository#existsByUserIdAndProjectId(Long, String)}。
 *
 * <p><b>判定规则</b>（只作用于用户链里已认证为 {@link Jwt} 的 {@code /api/**} 请求）：
 * <ul>
 *   <li>带有非空 {@code X-Project-Id}：必须是该项目的成员，否则 403 {@code project-mismatch}。
 *       这条对白名单里"不要求项目头"的接口同样生效（带了就要是真的），避免前端拿着过期项目
 *       上下文继续调用时产生难以解释的行为。</li>
 *   <li>未带或空白 {@code X-Project-Id}：属于项目作用域的 {@code /api/**} 一律 403
 *       {@code project-mismatch}；只有 {@code /api/auth/**}、{@code /api/projects}、{@code /api/projects/**}、
 *       {@code /api/health} 以及匿名可读的 {@code GET /api/media/**} 不需要项目头。</li>
 * </ul>
 *
 * <p><b>不拦哪些请求</b>：
 * <ul>
 *   <li>匿名请求（没有 JWT）：白名单接口（健康检查、注册登录、{@code GET /api/media/**}、
 *       WS 握手）继续匿名可用，其余接口由授权规则返回 401。</li>
 *   <li>{@code GET /api/media/**}：地址自带 {@code exp + sig}，是匿名预签名资源，直接放行不查头。</li>
 *   <li>{@code /ws/sessions/**}：不在 {@code /api/**} 下，鉴权走一次性 ticket，不经过本过滤器。</li>
 *   <li>服务链两个接口（{@code POST /api/profiles/{profileId}/observations}、
 *       {@code POST /api/storage-refs/redeem}）：由 {@code @Order(1)} 的
 *       {@code ServiceTokenFilter} 先匹配，principal 是 {@code ROLE_SERVICE} 而非 {@link Jwt}，
 *       不会进入这里；契约规定它们不读 {@code X-Project-Id}。</li>
 * </ul>
 *
 * <p>请求路径取 {@code requestURI} 去掉 contextPath，而不是只看 servletPath：
 * MockMvc 下 servletPath 可能为空，真实容器里两者一致，这样两条环境走同一套匹配。
 * 不做任何转发/错误页分发（{@link OncePerRequestFilter} 默认跳过 ERROR/ASYNC dispatch），
 * 所以 500 错误页不会被误判成缺项目头。
 */
public class ProjectMembershipFilter extends OncePerRequestFilter {

    /** 契约 {@code ProjectId} 参数对应的请求头名。 */
    public static final String PROJECT_HEADER = "X-Project-Id";

    /** 契约 X-Project-Id 说明：缺失或不是成员统一 403，错误码只有这一个。 */
    public static final ErrorCode FORBIDDEN_CODE = ErrorCode.PROJECT_MISMATCH;

    private static final Logger log = LoggerFactory.getLogger(ProjectMembershipFilter.class);
    private static final AntPathMatcher PATHS = new AntPathMatcher();

    /**
     * 不要求携带 {@code X-Project-Id} 的路径（仍需登录）。逐一对应 Controller 的真实用法：
     * <ul>
     *   <li>{@code /api/auth/**}：登录/注册/当前用户，login 与 register 在白名单匿名，me 只要 JWT；</li>
     *   <li>{@code /api/projects}、{@code /api/projects/**}：建项目（ID 服务端生成）与
     *       列出"我参与的项目"（在选项目之前调用）；</li>
     *   <li>{@code /api/health}：健康检查（匿名白名单）。</li>
     * </ul>
     * 其余 {@code /api/**} 全部视为项目作用域——包括契约未单独点名但 Controller 实际读取
     * {@code X-Project-Id} 的 {@code /api/runs/**}、{@code POST /api/media/{key}/re-sign}。
     * 新增不需要项目头的接口必须在这里显式登记，默认是"需要"。
     */
    private static final String[] PROJECT_OPTIONAL_PATHS = {
            "/api/auth/**",
            "/api/projects",
            "/api/projects/**",
            "/api/health"
    };

    private final ProjectMemberRepository memberRepository;
    private final ProblemResponder problemResponder;

    public ProjectMembershipFilter(ProjectMemberRepository memberRepository, ProblemResponder problemResponder) {
        this.memberRepository = memberRepository;
        this.problemResponder = problemResponder;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = pathOf(request);

        // 只处理 /api/**。WS /ws/sessions/** 用一次性 ticket 鉴权，不归本项目成员判定。
        if (!PATHS.match("/api/**", path)) {
            filterChain.doFilter(request, response);
            return;
        }

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        boolean jwtUser = authentication != null
                && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof Jwt;
        if (!jwtUser) {
            // 匿名 / 其他认证方式：交给 authorizeHttpRequests（白名单放行，其余 401）。
            filterChain.doFilter(request, response);
            return;
        }
        Jwt jwt = (Jwt) authentication.getPrincipal();

        // 匿名预签名资源读取（契约 security: []，地址自带 exp+sig）：即使请求顺手带了
        // Authorization 也不查 X-Project-Id，否则浏览器直接加载图片的流程会被拦死。
        if ("GET".equalsIgnoreCase(request.getMethod()) && PATHS.match("/api/media/**", path)) {
            filterChain.doFilter(request, response);
            return;
        }

        String projectId = request.getHeader(PROJECT_HEADER);
        boolean headerPresent = projectId != null && !projectId.isBlank();
        if (!headerPresent) {
            if (isProjectOptional(path)) {
                filterChain.doFilter(request, response);
                return;
            }
            reject(response, request, "缺少 X-Project-Id 请求头或该请求头为空白："
                    + "该接口按项目隔离，必须携带当前用户所属项目的 X-Project-Id");
            return;
        }

        long userId;
        try {
            userId = Long.parseLong(jwt.getSubject());
        } catch (RuntimeException ex) {
            // 验签已通过但 subject 不是数字：token 不是本服务按契约签出的，身份无效。
            log.warn("JWT sub 不是合法用户主键，拒绝访问 {} {}", request.getMethod(), path);
            problemResponder.write(response, request, HttpServletResponse.SC_UNAUTHORIZED,
                    ErrorCode.UNAUTHENTICATED, "未认证：访问令牌的 sub 不是合法的用户主键");
            return;
        }

        boolean member;
        try {
            member = memberRepository.existsByUserIdAndProjectId(userId, projectId);
        } catch (RuntimeException ex) {
            // 数据库故障不能降级成 403（那是在说"你没权限"）也不能放行；直接冒泡成 500。
            log.error("项目成员校验查询失败 userId={} projectId={} path={}", userId, projectId, path, ex);
            throw ex;
        }
        if (!member) {
            log.debug("用户 {} 不是项目 {} 的成员，拒绝 {} {}", userId, projectId, request.getMethod(), path);
            reject(response, request, "无权访问：当前用户不是 X-Project-Id 指定项目的成员");
            return;
        }

        filterChain.doFilter(request, response);
    }

    private void reject(HttpServletResponse response, HttpServletRequest request, String detail) throws IOException {
        problemResponder.write(response, request, HttpServletResponse.SC_FORBIDDEN, FORBIDDEN_CODE, detail);
    }

    private static boolean isProjectOptional(String path) {
        for (String pattern : PROJECT_OPTIONAL_PATHS) {
            if (PATHS.match(pattern, path)) {
                return true;
            }
        }
        return false;
    }

    private static String pathOf(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null) {
            path = request.getServletPath();
        }
        if (path == null) {
            return "";
        }
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        return path;
    }
}
