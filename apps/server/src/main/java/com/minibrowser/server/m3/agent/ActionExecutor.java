package com.minibrowser.server.m3.agent;
import com.minibrowser.server.m3.client.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import java.util.Map;
import static com.minibrowser.server.m3.agent.ActionParser.firstValue;

@Component @lombok.extern.slf4j.Slf4j
public class ActionExecutor {
    public static final String SYNC_PENDING = "sync-pending";
    private static final long DEFAULT_POLL_TIMEOUT_MS = 15_000L, DEFAULT_POLL_INITIAL_MS = 250L;
    private static final long MAX_POLL_DELAY_MS = 2_000L;
    private static final int MAX_WAIT_MS = 30_000;
    private final SessionClient sessionClient;
    private final long pollTimeoutMs, pollInitialMs;
    @Autowired public ActionExecutor(SessionClient sessionClient) {
        this(sessionClient, DEFAULT_POLL_TIMEOUT_MS, DEFAULT_POLL_INITIAL_MS);
    }

    public ActionExecutor(SessionClient sessionClient, long pollTimeoutMs, long pollInitialMs) {
        this.sessionClient = sessionClient;
        this.pollTimeoutMs = Math.max(0L, pollTimeoutMs);
        this.pollInitialMs = Math.max(1L, pollInitialMs);
    }
    public ActionOutcome execute(String sessionId, String projectId, String bearerToken,
                                 int controlVersion, ObservationInfo obs, AgentAction action) {
        ActCommand cmd = buildCommand(obs, action, controlVersion);
        ActionOutcome out = sessionClient.act(sessionId, projectId, bearerToken, cmd);
        if (out == null) return new ActionOutcome(false, cmd.action(), null, null, null, null, null, null, "EMPTY_OUTCOME", "M2 act 返回空结果");
        if (!out.ok() && isSyncPending(out.errorCode())) return pollSyncPending(sessionId, projectId, bearerToken, cmd, out, obs);
        return out;
    }
    public ActCommand buildCommand(ObservationInfo obs, AgentAction action, int controlVersion) {
        String name = action.action();
        Map<String, Object> args = action.args();
        String observationId = obs == null ? null : obs.observationId();
        // M2 对全部动作校验 observationId，包括不依赖元素的 navigate 和 wait。
        String text = null, option = null, url = null;
        Integer dx = null, dy = null, ms = null;
        switch (name) {
            case "click" -> { }
            case "type" -> text = java.util.Objects.toString(firstValue(args, "text", "value"), "");
            case "select" -> option = ActionParser.optionValue(args);
            case "navigate" -> url = java.util.Objects.toString(args.get("url"), null);
            case "wait" -> {
                Integer delay = ActionParser.asInt(firstValue(args, "ms", "milliseconds"));
                ms = Math.max(0, Math.min(MAX_WAIT_MS, delay == null ? 1000 : delay));
            }
            case "scroll" -> {
                dx = ActionParser.asInt(firstValue(args, "deltaX", "dx", "scrollX"));
                dy = ActionParser.asInt(firstValue(args, "deltaY", "dy", "scrollY"));
                if (dy == null) dy = dx == null ? 600 : 0;
                if (dx == null) dx = 0;
            }
            default -> throw new IllegalArgumentException("unsupported actuating action: " + name);
        }
        boolean element = switch (name) { case "click", "type", "select" -> true; default -> false; };
        Integer ref = element ? ActionParser.asInt(args.get("ref")) : null;
        ActTarget target = element && ref == null ? buildTarget(args) : null;
        return new ActCommand(name, observationId, ref, target,
                text, null, option, dx, dy, ms, url, controlVersion);
    }

    private static ActTarget buildTarget(Map<String, Object> args) {
        // 系统提示词引导模型使用 {"target":{role,name,selector,x,y,nth}} 的嵌套写法；M2 的 ActTarget 是平铺字段，这里把嵌套对象展开后再读取，同时兼容平铺写法。
        Map<String, Object> src = args;
        Object nested = args.get("target");
        if (nested instanceof Map<?, ?> m) {
            Map<String, Object> merged = new java.util.LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) { if (e.getKey() != null) merged.put(String.valueOf(e.getKey()), e.getValue()); }
            for (Map.Entry<String, Object> e : args.entrySet()) merged.putIfAbsent(e.getKey(), e.getValue());
            src = merged;
        }
        String role = asString(src.get("role")), name = asString(src.get("name"));
        Integer nth = ActionParser.asInt(src.get("nth"));
        String selector = asString(src.get("selector"));
        Integer x = ActionParser.asInt(src.get("x")), y = ActionParser.asInt(src.get("y"));
        if (role == null && name == null && nth == null && selector == null && x == null && y == null) return null;
        return new ActTarget(role, name, nth, selector, x, y);
    }
    private static String asString(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v);
        return s.isBlank() ? null : s;
    }
    static boolean isSyncPending(String errorCode) { return errorCode != null && SYNC_PENDING.equalsIgnoreCase(errorCode.trim()); }
    // sync-pending：小退避轮询 getSession，直到控制权/状态变化（→ 立即返回刷新后的 outcome）或超时/线程中断。
    private ActionOutcome pollSyncPending(String sessionId, String projectId, String token, ActCommand cmd,
                                          ActionOutcome pending, ObservationInfo obs) {
        long deadline = System.currentTimeMillis() + pollTimeoutMs, delay = pollInitialMs;
        Integer baseVersion = obs != null ? Integer.valueOf(obs.controlVersion()) : null;
        String baseHolder = obs != null ? obs.controlHolder() : null, baseStatus = null;
        long slept = 0L;
        while (true) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) break;
            long sleep = Math.min(delay, remaining);
            try { Thread.sleep(sleep); } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            slept += sleep;
            delay = Math.min(MAX_POLL_DELAY_MS, delay * 2);
            SessionStatusInfo info;
            try { info = sessionClient.getSession(sessionId, projectId, token); } catch (Exception ex) {
                log.debug("m3 action sync-pending poll failed: {}", ex.toString());
                break;
            }
            if (info == null) break;
            String status = info.status() == null ? baseStatus : info.status();
            String holder = info.control() != null ? info.control().holder() : null;
            Integer version = info.control() != null ? info.control().version() : null;
            if (baseStatus == null) baseStatus = status;
            boolean controlChanged;
            if (version != null && baseVersion != null) {
                controlChanged = !version.equals(baseVersion);
            } else { controlChanged = holder != null && !holder.equals(baseHolder); }
            boolean statusChanged = baseStatus != null && !baseStatus.equals(status);
            if (controlChanged || statusChanged) {
                log.info("m3 action sync-pending resolved after {}ms: control {}@{} -> {}@{} status={}",
                        slept, baseHolder, baseVersion, holder, version, status);
                return new ActionOutcome(false, cmd.action(), pending.durationMs(), pending.pageChanged(), pending.staleRef(),
                        pending.url(), version != null ? version : pending.controlVersion(), holder != null ? holder : pending.controlHolder(),
                        pending.errorCode(), pending.errorMessage());
            }
        }
        log.warn("m3 action sync-pending unresolved after {}ms (action={})", pollTimeoutMs, cmd.action());
        return pending;
    }
}
