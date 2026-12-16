package com.minibrowser.server.m2.ws;

import com.minibrowser.server.m1.domain.ProjectMemberRepository;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.api.SessionDtos;
import com.minibrowser.server.m2.api.WsTicketDtos;
import com.minibrowser.server.m2.service.SessionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.stereotype.Service;

import java.util.Locale;

/**
 * 签发一次性 WS ticket。契约 {@code createWsTicket} 要求**发券前两道校验，缺一不可**：
 *
 * <ol>
 *   <li><b>Authorization 里的 JWT 必须是有效主体</b>：本类用 M1 的 {@link JwtDecoder}
 *       （与 HTTP 鉴权同一个 Bean、同一把 HMAC 密钥）验签并校验 exp/nbf，取 {@code sub}
 *       作为用户 id。缺失、格式错、验签失败、过期一律 401 {@code unauthenticated}。</li>
 *   <li><b>用 JWT 主体 + X-Project-Id 反查归属</b>：主体必须是该项目的成员
 *       （{@link ProjectMemberRepository#existsByUserIdAndProjectId}），且会话属于该项目
 *       （{@link SessionService#get} 的 403/404）。主体不是项目成员时直接 403
 *       {@code project-mismatch}，不签发、不暴露会话是否存在。</li>
 * </ol>
 *
 * <p>票据本身记录签发时的 {@code userId}，与 {@code sessionId}/{@code projectId} 绑定；
 * 握手侧消费票据时仍会再核对一次 {@code projectId} 与会话归属（契约 §2.3）。
 * 票据一次性、TTL 从签发算起（见 {@link WsTicketStore}）。
 */
@Service
public class WsTicketService {

    private static final Logger log = LoggerFactory.getLogger(WsTicketService.class);
    private static final String BEARER_PREFIX = "bearer ";

    private final WsTicketStore tickets;
    private final SessionService sessions;
    private final JwtDecoder jwtDecoder;
    private final ProjectMemberRepository members;
    private final String publicBaseUrl;

    public WsTicketService(WsTicketStore tickets,
                           SessionService sessions,
                           JwtDecoder jwtDecoder,
                           ProjectMemberRepository members,
                           @Value("${app.m2.ws-public-base:ws://localhost:8080}") String publicBaseUrl) {
        this.tickets = tickets;
        this.sessions = sessions;
        this.jwtDecoder = jwtDecoder;
        this.members = members;
        this.publicBaseUrl = publicBaseUrl;
    }

    /**
     * 换一张票。
     *
     * <p>**会话不在 READY 也照发**，这一点是刻意的：契约给这个接口列的状态码只有
     * 401/403/404/500，没有 409。如果这里因为"会话已 STOPPED"返 409，调用方要么
     * 现编一个状态码分支，要么按 409 的通用规矩去"重新 getSession"——而它刚刚就是
     * 从 getSession 知道会话停了的。
     *
     * <p>照发之后，握手侧对终态会话回 {@code close(1000)}，语义正好是契约 §2.4 第一行
     * "会话已进入 STOPPED / FAILED，不要重连，按终态处理"。比 4401 好：4401 是
     * **唯一该自动重试的码**，发给一个死掉的会话会让前端一直换票重连。
     *
     * @param authorization 原始 {@code Authorization} 头，必须是有效的 {@code Bearer <JWT>}
     */
    public WsTicketDtos.WsTicket issue(String projectId, String sessionId, String authorization) {
        long userId = authenticate(authorization);

        // ② 归属校验：JWT 主体不是项目成员 → 403；会话不存在 → 404；不属于本项目 → 403。都不签发。
        if (!members.existsByUserIdAndProjectId(userId, projectId)) {
            throw new ApiException(403, "project-mismatch", "当前用户不是该项目的成员，无权订阅此会话");
        }
        SessionDtos.SessionResponse session = sessions.get(projectId, sessionId);

        String ticket = tickets.issue(session.sessionId(), projectId, userId);
        log.debug("M2 会话 {} 为用户 {} 签发 WS ticket（status={}，ttl={}s）",
                sessionId, userId, session.status(), tickets.ttlSeconds());
        return new WsTicketDtos.WsTicket(ticket, wsUrl(sessionId), (int) tickets.ttlSeconds());
    }

    /**
     * 校验 Bearer JWT 并返回用户 id（{@code sub}）。
     * 任何不满足"有效主体"的情况都归一到 401 {@code unauthenticated}——
     * 契约对 401 的定义是"JWT 缺失或过期"，不向调用方区分验签失败/格式错/主体非法。
     */
    private long authenticate(String authorization) {
        if (authorization == null || authorization.isBlank()) {
            throw new ApiException(401, "unauthenticated", "缺少 Authorization 头，无法签发 WS ticket");
        }
        String trimmed = authorization.trim();
        if (trimmed.length() <= BEARER_PREFIX.length()
                || !trimmed.substring(0, BEARER_PREFIX.length()).toLowerCase(Locale.ROOT).equals(BEARER_PREFIX)) {
            throw new ApiException(401, "unauthenticated", "Authorization 必须使用 Bearer 方案");
        }
        String token = trimmed.substring(BEARER_PREFIX.length()).trim();
        if (token.isEmpty()) {
            throw new ApiException(401, "unauthenticated", "Authorization 中缺少 JWT");
        }
        try {
            Jwt jwt = jwtDecoder.decode(token);
            String subject = jwt.getSubject();
            if (subject == null || subject.isBlank()) {
                throw new ApiException(401, "unauthenticated", "JWT 缺少主体标识");
            }
            return Long.parseLong(subject.trim());
        } catch (JwtException ex) {
            throw new ApiException(401, "unauthenticated", "JWT 无效或已过期，请重新登录");
        } catch (NumberFormatException ex) {
            throw new ApiException(401, "unauthenticated", "JWT 主体标识非法");
        }
    }

    /**
     * 帧通道地址。**不带 ticket**——见 {@link WsTicketDtos.WsTicket} 的注释。
     *
     * <p>路径以 {@code /frames} 结尾而不是 {@code /ws/sessions/{id}}：契约 §2.0 专门解释了这件事
     * （将来加一条不推画面的 WS 时不撞名），且 {@code TakeoverResponse.frameWsUrl} 的描述
     * 就是这个形状。两处必须一致，否则 M4 拼出来的地址连不上。
     */
    private String wsUrl(String sessionId) {
        String base = publicBaseUrl == null ? "" : publicBaseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/ws/sessions/" + sessionId + "/frames";
    }
}
