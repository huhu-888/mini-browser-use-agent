package com.minibrowser.server.m2.ws;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 一次性 WS ticket 的存根。契约 {@code ws/v0.1.md} §2.1 / §2.2 的全部要求都在这个类里。
 *
 * <p><b>为什么要有这个东西</b>：浏览器的 {@code new WebSocket(url)} 不支持自定义请求头，
 * {@code Authorization} 带不进去；把 JWT 塞进查询串又会被网关、代理、浏览器历史、{@code Referer}
 * 到处留副本，而且长连接期间没法吊销。所以授权在 HTTP 上完成一次，再把"已经验过了"这件事
 * 用一个一次性票据搬到握手上。
 *
 * <p><b>它不是授权凭证</b>（契约原话）。票据只是搬运载体，所以握手侧拿到票之后
 * 仍然要把票里绑的 {@code projectId} 和会话上的 {@code project_id} 再比一次——
 * 这个类只负责"这张票是谁的、还活着吗、用没用过"，不负责判断"他配不配"。
 *
 * <p><b>为什么放内存不放 Redis</b>：和 {@link com.minibrowser.server.m2.service.ObservationRegistry}
 * 同一个理由——票的有效期只有 300 秒，且只在握手那一瞬间有用。持久化带来的唯一好处是
 * "server 重启后票还能用"，而那种票指向的会话在重启后本来就该重新握手。多一个 Redis
 * 就多一个"票据在、会话没了"的失败模式。
 *
 * <p><b>并发语义</b>：{@code consume} 必须是"删掉并返回"的原子动作，否则两条连接同时拿同一张票
 * 握手会双双成功，一次性就退化成"300 秒内可重复使用"。这里用 {@code synchronized} 做这件事，
 * 而不是 {@code ConcurrentHashMap.remove} —— 因为除了原子性还要求按签发顺序淘汰（见 {@link #MAX_LIVE}）。
 */
@Component
public class WsTicketStore {

    /**
     * 活着（未过期、未消费）的票上限。
     *
     * <p>没有这个上限，{@code POST /ws-ticket} 就是一个"无限增长的内存表"：
     * 300 秒的窗口里灌 100 万张票，进程先 OOM 再谈鉴权。上限到了**不拒绝签发**，
     * 而是淘汰最早签发的那张——因为拒绝会让一次合法请求失败（客户端只看到 429，
     * 而契约里这个接口没有 429），而被淘汰的票最坏结果是握手拿到 4401、换一张再来。
     * 两者对调用方的影响差一个数量级。
     */
    private static final int MAX_LIVE = 4096;

    private final Map<String, Issued> byTicket = new LinkedHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final long ttlSeconds;

    /**
     * 一张已签发的票。{@code sessionId} / {@code projectId} / {@code userId} 是签发时绑定、
     * 握手侧要再核对的几项。
     *
     * @param userId    签发时 JWT 的主体（已认证用户 id）。票据把"已完成授权的主体"搬到握手上；
     *                  握手侧据此核对 {@code projectId} 归属。
     * @param expiresAt 从**签发**算起，不从握手算起（契约 §2.2）。长连接跨过 300 秒没问题，
     *                  票只在握手那一瞬有用，握手完成后票据和连接再没有关系。
     */
    public record Issued(String sessionId, String projectId, Long userId, Instant expiresAt) {
    }

    public WsTicketStore(@Value("${app.m2.ws-ticket-ttl-seconds:300}") long ttlSeconds) {
        this.ttlSeconds = ttlSeconds;
    }

    public long ttlSeconds() {
        return ttlSeconds;
    }

    /**
     * 签一张票。调用方必须**已经**做完归属校验——这里不做任何判断，它只发号。
     *
     * @return 32 字节随机数的 base64url（无填充）。不用 UUID：UUIDv4 只有 122 位随机，
     *         而且第 3、4 段是版本位和变体位，肉眼看不出但会削弱"猜不到"这条性质。
     */
    public synchronized String issue(String sessionId, String projectId, long userId) {
        if (sessionId == null || projectId == null) {
            throw new IllegalArgumentException("签发 WS ticket 需要 sessionId 与 projectId");
        }
        sweepExpired();
        while (byTicket.size() >= MAX_LIVE) {
            Iterator<String> it = byTicket.keySet().iterator();
            if (!it.hasNext()) {
                break;
            }
            it.next();
            it.remove();
        }
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        byTicket.put(ticket, new Issued(sessionId, projectId, userId, Instant.now().plusSeconds(ttlSeconds)));
        return ticket;
    }

    /**
     * 校验并**立即作废**这张票。
     *
     * <p>顺序是刻意的：先从表里删掉，再判断过没过期。反过来（先判断、通过了才删）会留下
     * "过期的票留在表里"的垃圾，更重要的是并发下会退化——两条连接同时判断"未过期"都通过，
     * 然后都删（其中一次删空），两条都成功握手。一次性必须在**第一次判断之前**就生效。
     *
     * <p>过期和不存在都返回 {@link Optional#empty()}：对握手侧来说这两件事的处置完全相同
     * （4401，换一张再来）。区分它们只会让日志更清楚，不该让调用方多一个分支。
     */
    public synchronized Optional<Issued> consume(String ticket) {
        if (ticket == null || ticket.isBlank()) {
            return Optional.empty();
        }
        Issued issued = byTicket.remove(ticket);
        if (issued == null) {
            return Optional.empty();
        }
        if (issued.expiresAt().isBefore(Instant.now())) {
            return Optional.empty();
        }
        return Optional.of(issued);
    }

    /** 当前活票数。给测试和排查用，业务代码不该依赖它。 */
    public synchronized int liveCount() {
        sweepExpired();
        return byTicket.size();
    }

    /**
     * 清掉过期的票，避免"签了没人来握手"的票一直占着表。
     *
     * <p>惰性清（在 {@link #issue} 里顺手做）而不是 {@code @Scheduled}：票据总量本来就小
     * （上限 4096），一次全表扫描是几微秒；再加一个定时任务只会多一处"什么时候跑、跑多久"
     * 需要解释的地方。
     */
    private void sweepExpired() {
        Instant now = Instant.now();
        byTicket.entrySet().removeIf(e -> e.getValue().expiresAt().isBefore(now));
    }
}
