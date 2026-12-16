package com.minibrowser.server.m2.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.Consumer;

/**
 * 每个会话当前活着几条画面订阅连接。
 *
 * <p>契约 §2.5：**同一个会话允许多条连接**——AI 在操作、人在旁边看、M4 在录、M6 在评测，
 * 这几件事本来就同时发生。上限 8 条，超了 4429。所以这个类不是"每会话一个连接"的锁，
 * 而是一张"谁在看"的表。
 *
 * <p>它同时是**下行文本帧的唯一出口**：{@code control} / {@code status} 的广播都从这里走，
 * 因为只有这里知道"现在有谁在听"。让服务层自己去遍历连接，等于把连接生命周期
 * （注册/注销/关闭）的知识散到业务代码里。
 *
 * <p><b>并发不变量</b>：{@code byViewers} 里同一 sessionId 只对应一个集合，对集合的结构性修改
 * （加入 / 移除 / 判空删 key / 容量判断）全部在 {@link ConcurrentHashMap#compute} 的同一 key
 * 回调里完成。以前 unregister 先在集合上 remove、再无条件 {@code byViewers.remove(sid, views)}，
 * 若期间同名会话重连（新集合已写入 map），旧线程的 remove 会把**新集合**从 map 里摘掉；
 * 或者旧线程拿着已被替换的旧集合做 remove，导致新连接不在表里、后续广播漏发。
 * 现在注册/注销都是对同一 key 的原子 compute，不会互相踩。
 */
@Component
public class WsConnectionRegistry {

    private static final Logger log = LoggerFactory.getLogger(WsConnectionRegistry.class);

    private final Map<String, Set<WsConnection>> byViewers = new ConcurrentHashMap<>();
    private final ObjectMapper json;
    private final int maxConnections;

    /** 连接被真正移除后的回调（用于控制权交接看门狗）。可为 null。 */
    private volatile Consumer<WsConnection> removedListener;
    /** 有控制权帧把 holder 设为 HUMAN 时的回调（参数为 sessionId）。可为 null。 */
    private volatile Consumer<String> humanControlListener;

    public WsConnectionRegistry(ObjectMapper json,
                                @Value("${app.m2.ws-max-connections:8}") int maxConnections) {
        this.json = json;
        this.maxConnections = maxConnections;
    }

    public void setRemovedListener(Consumer<WsConnection> listener) {
        this.removedListener = listener;
    }

    public void setHumanControlListener(Consumer<String> listener) {
        this.humanControlListener = listener;
    }

    public enum Admission {
        /** 收下了。 */
        OK,
        /** 该会话已经 8 条了。握手侧要回 4429。 */
        AT_CAPACITY
    }

    /**
     * 登记一条新连接。容量判断与加入在同一个 key 的原子 compute 回调里完成。
     */
    public Admission register(WsConnection conn) {
        Admission[] result = {Admission.OK};
        byViewers.compute(conn.sessionId(), (k, existing) -> {
            Set<WsConnection> views = existing == null ? new CopyOnWriteArraySet<>() : existing;
            if (views.size() >= maxConnections) {
                result[0] = Admission.AT_CAPACITY;
                return views;
            }
            views.add(conn);
            return views;
        });
        return result[0];
    }

    /**
     * 注销一条连接。移除和"空集合则删 key"在同一原子 compute 里完成：只有该连接确实从当前
     * 集合里被移除，且移除后集合为空，才把 key 摘掉；同名会话期间新注册的连接不会被误删。
     */
    public void unregister(WsConnection conn) {
        boolean[] removed = {false};
        byViewers.computeIfPresent(conn.sessionId(), (k, views) -> {
            removed[0] = views.remove(conn);
            return views.isEmpty() ? null : views;
        });
        if (removed[0]) {
            Consumer<WsConnection> listener = removedListener;
            if (listener != null) {
                try {
                    listener.accept(conn);
                } catch (RuntimeException ex) {
                    log.debug("M2 WS 连接移除回调异常: {}", ex.toString());
                }
            }
        }
    }

    public int count(String sessionId) {
        Set<WsConnection> views = byViewers.get(sessionId);
        return views == null ? 0 : views.size();
    }

    public List<WsConnection> connections(String sessionId) {
        Set<WsConnection> views = byViewers.get(sessionId);
        return views == null ? List.of() : new ArrayList<>(views);
    }

    /** 有观众才需要生产画面。帧泵按这个判断"这个会话要不要花钱截图"。 */
    public boolean hasViewers(String sessionId) {
        return count(sessionId) > 0;
    }

    public Set<String> viewedSessions() {
        return Set.copyOf(byViewers.keySet());
    }

    /**
     * 广播一条下行文本帧给某会话的所有连接。
     *
     * <p>序列化**只做一次**：一帧 {@code control} 发给 8 条连接却序列化 8 次，
     * 是那种"平时看不出来、压测时才发现"的浪费。序列化失败就整条广播放弃——
     * 半条 JSON 发出去会让客户端解析崩掉，那比"这次没通知到"严重得多。
     *
     * <p>若这条帧把控制权交给 HUMAN（{@code holder == "HUMAN"}），无论当时有没有连接，
     * 都通知看门狗：**一旦控制权在 HUMAN 手上就开始计时**，而不是等到发现断线才开始。
     */
    public void broadcast(String sessionId, Object frame) {
        if (frame instanceof WsDownlinkFrames.Control c && "HUMAN".equals(c.holder())) {
            Consumer<String> listener = humanControlListener;
            if (listener != null) {
                try {
                    listener.accept(sessionId);
                } catch (RuntimeException ex) {
                    log.debug("M2 WS HUMAN 控制权回调异常: {}", ex.toString());
                }
            }
        }
        String text = serialize(frame);
        if (text == null) {
            return;
        }
        for (WsConnection conn : connections(sessionId)) {
            conn.sendText(text);
        }
    }

    /**
     * 只把一条下行文本帧发给指定的一条连接（不广播给同会话的其它连接）。
     * 用于降帧提示这类只属于触发者本人的背压状态。
     *
     * @return 是否写入成功
     */
    public boolean sendTo(WsConnection conn, Object frame) {
        String text = serialize(frame);
        return text != null && conn.sendText(text);
    }

    private String serialize(Object frame) {
        try {
            return json.writeValueAsString(frame);
        } catch (Exception ex) {
            log.error("M2 WS 下行帧序列化失败，本次发送放弃: {}", frame, ex);
            return null;
        }
    }

    /** 关掉某会话的所有连接，并按契约语义给一个关闭码。 */
    public void closeSession(String sessionId, int code, String reason) {
        for (WsConnection conn : connections(sessionId)) {
            conn.close(code, reason);
            unregister(conn);
        }
    }

    /** 心跳用：所有会话的所有连接。 */
    public List<WsConnection> all() {
        List<WsConnection> all = new ArrayList<>();
        for (Set<WsConnection> views : byViewers.values()) {
            all.addAll(views);
        }
        return all;
    }
}
