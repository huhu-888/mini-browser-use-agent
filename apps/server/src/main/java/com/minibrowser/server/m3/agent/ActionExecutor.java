package com.minibrowser.server.m3.agent;

import com.minibrowser.server.m3.client.ActionOutcome;
import com.minibrowser.server.m3.client.ActCommand;
import com.minibrowser.server.m3.client.ActTarget;
import com.minibrowser.server.m3.client.ObservationInfo;
import com.minibrowser.server.m3.client.SessionClient;
import com.minibrowser.server.m3.client.SessionStatusInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 把模型输出的 {@link AgentAction} 翻译成 M2 {@code ActCommand} 并调用 {@code SessionClient.act}。
 *
 * <p>只处理会触发页面变化/等待的 6 个动作：click / type / select / scroll / navigate / wait。
 * 目标优先使用 {@code ref}（M3 要求模型优先按 ref 定位）；无 ref 时把 args 里的 role/name/selector/x/y/nth 组装为 {@link ActTarget}。
 * 所有命令都带 {@code expectedVersion = 本地镜像的 controlVersion}。
 *
 * <p>{@code sync-pending}：M2 在同步等待页面稳定时可能返回 {@code ok=false, errorCode="sync-pending"}；
 * 本类会小退避轮询 {@code getSession}（初始 250ms 倍增，封顶 15s），一旦观察到控制权版本/持有者或会话状态变化立即返回
 * （刷新 outcome 的 controlVersion/controlHolder），否则超时后原样返回 {@code sync-pending} 让上层记为 ACTION_FAILED。
 */
@Component
public class ActionExecutor {

    private static final Logger log = LoggerFactory.getLogger(ActionExecutor.class);
    public static final String SYNC_PENDING = "sync-pending";
    private static final long DEFAULT_POLL_TIMEOUT_MS = 15_000L;
    private static final long DEFAULT_POLL_INITIAL_MS = 250L;
    private static final long MAX_POLL_DELAY_MS = 2_000L;
    private static final int MAX_WAIT_MS = 30_000;

    private final SessionClient sessionClient;
    private final long pollTimeoutMs;
    private final long pollInitialMs;

    @Autowired
    public ActionExecutor(SessionClient sessionClient) {
        this(sessionClient, DEFAULT_POLL_TIMEOUT_MS, DEFAULT_POLL_INITIAL_MS);
    }

    public ActionExecutor(SessionClient sessionClient, long pollTimeoutMs, long pollInitialMs) {
        this.sessionClient = sessionClient;
        this.pollTimeoutMs = Math.max(0L, pollTimeoutMs);
        this.pollInitialMs = Math.max(1L, pollInitialMs);
    }

    /**
     * 执行一个 actuating 动作。
     *
     * @throws IllegalArgumentException 非 actuating 动作或缺少必要参数
     */
    public ActionOutcome execute(String sessionId, String projectId, String bearerToken,
                                 int controlVersion, ObservationInfo obs, AgentAction action) {
        ActCommand cmd = buildCommand(obs, action, controlVersion);
        ActionOutcome out = sessionClient.act(sessionId, projectId, bearerToken, cmd);
        if (out == null) {
            return new ActionOutcome(false, cmd.action(), null, null, null, null, null, null,
                    "EMPTY_OUTCOME", "M2 act 返回空结果");
        }
        if (!out.ok() && isSyncPending(out.errorCode())) {
            return pollSyncPending(sessionId, projectId, bearerToken, cmd, out, obs);
        }
        return out;
    }

    /** 组装 M2 ActCommand；target 仅当没有 ref 且 args 中存在 role/name/selector/x/y/nth 时非空。 */
    public ActCommand buildCommand(ObservationInfo obs, AgentAction action, int controlVersion) {
        String name = action.action();
        Map<String, Object> args = action.args() == null ? Map.of() : action.args();
        String observationId = obs == null ? null : obs.observationId();
        if (!AgentAction.ACTUATING.contains(name)) {
            throw new IllegalArgumentException("not an actuating action: " + name);
        }
        Integer ref = ActionParser.asInt(args.get("ref"));
        ActTarget target = (ref == null) ? buildTarget(args) : null;
        switch (name) {
            case "click":
                return new ActCommand("click", observationId, ref, target, null, null, null, null, null, null, null, controlVersion);
            case "type": {
                Object textVal = args.get("text");
                String text = textVal == null ? "" : String.valueOf(textVal);
                return new ActCommand("type", observationId, ref, target, text, null, null, null, null, null, null, controlVersion);
            }
            case "select": {
                Object v = args.containsKey("value") ? args.get("value")
                        : (args.containsKey("optionValue") ? args.get("optionValue") : args.get("option"));
                String optionValue = v == null ? null : String.valueOf(v);
                return new ActCommand("select", observationId, ref, target, null, null, optionValue, null, null, null, null, controlVersion);
            }
            case "scroll": {
                Integer dx = ActionParser.asInt(args.get("deltaX"));
                Integer dy = ActionParser.asInt(args.get("deltaY"));
                if (dx == null && dy == null) dy = 600;
                if (dx == null) dx = 0;
                if (dy == null) dy = 0;
                return new ActCommand("scroll", observationId, null, null, null, null, null, dx, dy, null, null, controlVersion);
            }
            case "navigate": {
                Object u = args.get("url");
                // observationId 必须带：M2 的 validateAct 对**所有** action 都要求它非空
                // （SessionService:861），navigate/wait 这两个「不作用于元素」的动作也不例外。
                // 早先这里传 null，M2 直接 400 invalid-argument，而 M3 的 HTTP 层把这个 400
                // 包成了 "I/O error ... 网络异常"，事件里记成 network-error，于是 Agent 以为
                // 是断网、换着 URL 重试 5 次后收工，最后一条端到端 Demo 停在 about:blank。
                // 2026-12-20 实机定位。navigate 时 obs 一定已经取到（RunExecutor 每步先 observe），
                // 所以这里不会退化成 null。
                return new ActCommand("navigate", observationId, null, null, null, null, null, null, null, null,
                        u == null ? null : String.valueOf(u), controlVersion);
            }
            case "wait": {
                Integer ms = ActionParser.asInt(args.get("ms"));
                if (ms == null) ms = 1000;
                ms = Math.max(0, Math.min(MAX_WAIT_MS, ms));
                // 同 navigate：observationId 不能为 null。
                return new ActCommand("wait", observationId, null, null, null, null, null, null, null, ms, null, controlVersion);
            }
            default:
                throw new IllegalArgumentException("unsupported actuating action: " + name);
        }
    }

    private static ActTarget buildTarget(Map<String, Object> args) {
        // 系统提示词引导模型使用 {"target":{role,name,selector,x,y,nth}} 的嵌套写法；
        // M2 的 ActTarget 是平铺字段，这里把嵌套对象展开后再读取，同时兼容平铺写法。
        Map<String, Object> src = args;
        Object nested = args.get("target");
        if (nested instanceof Map<?, ?> m) {
            Map<String, Object> merged = new java.util.LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getKey() != null) merged.put(String.valueOf(e.getKey()), e.getValue());
            }
            for (Map.Entry<String, Object> e : args.entrySet()) {
                merged.putIfAbsent(e.getKey(), e.getValue());
            }
            src = merged;
        }
        String role = asString(src.get("role"));
        String name = asString(src.get("name"));
        Integer nth = ActionParser.asInt(src.get("nth"));
        String selector = asString(src.get("selector"));
        Integer x = ActionParser.asInt(src.get("x"));
        Integer y = ActionParser.asInt(src.get("y"));
        if (role == null && name == null && nth == null && selector == null && x == null && y == null) return null;
        return new ActTarget(role, name, nth, selector, x, y);
    }

    private static String asString(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v);
        return s.isBlank() ? null : s;
    }

    static boolean isSyncPending(String errorCode) {
        return errorCode != null && SYNC_PENDING.equalsIgnoreCase(errorCode.trim());
    }

    /**
     * sync-pending：小退避轮询 getSession，直到控制权/状态变化（→ 立即返回刷新后的 outcome）或超时/线程中断。
     * getSession 调用本身失败（404/409/网络）→ 直接返回原 outcome，让上层按 ACTION_FAILED 处理并在下一步 observe 时收敛。
     */
    private ActionOutcome pollSyncPending(String sessionId, String projectId, String token, ActCommand cmd,
                                          ActionOutcome pending, ObservationInfo obs) {
        long deadline = System.currentTimeMillis() + pollTimeoutMs;
        long delay = pollInitialMs;
        Integer baseVersion = obs != null ? Integer.valueOf(obs.controlVersion()) : null;
        String baseHolder = obs != null ? obs.controlHolder() : null;
        String baseStatus = null;
        long slept = 0L;
        while (true) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) break;
            long sleep = Math.min(delay, remaining);
            try {
                Thread.sleep(sleep);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            slept += sleep;
            delay = Math.min(MAX_POLL_DELAY_MS, delay * 2);
            SessionStatusInfo info;
            try {
                info = sessionClient.getSession(sessionId, projectId, token);
            } catch (Exception ex) {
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
            } else {
                controlChanged = holder != null && !holder.equals(baseHolder);
            }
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
