package com.minibrowser.server.m3.event;

import com.minibrowser.server.m3.model.RunFailReason;
import com.minibrowser.server.m3.model.RunStatus;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 事件 payload 的构造工具：键名与 types.ts / 详细设计 §3.4 对齐。
 *
 * <p>约定：所有 payload 均为 JSON 对象（Map）。run.finished / run.created 同时把关键字段平铺在
 * payload 内（API 层与 M4 都读取 payload），顶层 errorCode / errorMessage 仍由事件列承载。
 * 无内容的字段显式写 null，不省略键。
 */
public final class EventPayloads {

    private EventPayloads() {
    }

    /** 通用 builder：payload("k1", v1, "k2", v2)。 */
    public static Map<String, Object> payload(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            map.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return map;
    }

    /** run.created（由 API 层写入）：{taskId, maxSteps, budgetTokens, deadlineAt}。 */
    public static Map<String, Object> runCreated(String taskId, Integer maxSteps, Integer budgetTokens, Object deadlineAt) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("taskId", taskId);
        m.put("maxSteps", maxSteps);
        m.put("budgetTokens", budgetTokens);
        m.put("deadlineAt", deadlineAt);
        return m;
    }

    /** run.step.start：{url}。 */
    public static Map<String, Object> runStepStart(String url) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("url", url);
        return m;
    }

    /** agent.action：{args, latencyMs, usage{inputTokens, cachedTokens, outputTokens}}。 */
    public static Map<String, Object> agentAction(Map<String, Object> args, Long latencyMs,
                                                  long inputTokens, long cachedTokens, long outputTokens) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("args", args == null ? new LinkedHashMap<>() : args);
        m.put("latencyMs", latencyMs);
        m.put("usage", usage(inputTokens, cachedTokens, outputTokens));
        return m;
    }

    /** usage：{inputTokens, cachedTokens, outputTokens}。 */
    public static Map<String, Object> usage(long inputTokens, long cachedTokens, long outputTokens) {
        Map<String, Object> u = new LinkedHashMap<>();
        u.put("inputTokens", inputTokens);
        u.put("cachedTokens", cachedTokens);
        u.put("outputTokens", outputTokens);
        return u;
    }

    /** agent.observe：{ok, tempScreenshotKey, pageChanged}。 */
    public static Map<String, Object> agentObserve(boolean ok, String tempScreenshotKey, Boolean pageChanged) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", ok);
        m.put("tempScreenshotKey", tempScreenshotKey);
        m.put("pageChanged", pageChanged);
        return m;
    }

    /** confirm.request：{question, options, blockingDialog}。 */
    public static Map<String, Object> confirmRequest(String question, List<String> options, Object blockingDialog) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("question", question);
        m.put("options", options == null ? Collections.emptyList() : options);
        m.put("blockingDialog", blockingDialog);
        return m;
    }

    /** confirm.resolved：{decision, note, rejectCount}。 */
    public static Map<String, Object> confirmResolved(String decision, String note, Integer rejectCount) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("decision", decision);
        m.put("note", note);
        m.put("rejectCount", rejectCount);
        return m;
    }

    /** run.waiting_config：{profileVersion, reason}。 */
    public static Map<String, Object> waitingConfig(Integer profileVersion, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("profileVersion", profileVersion);
        m.put("reason", reason);
        return m;
    }

    /** run.waiting_config：兼容契约的 requestedVersion/currentVersion/status 形态。 */
    public static Map<String, Object> waitingConfigDetailed(Integer requestedVersion, Integer currentVersion,
                                                            String status, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("profileVersion", currentVersion);
        m.put("reason", reason);
        m.put("requestedVersion", requestedVersion);
        m.put("currentVersion", currentVersion);
        m.put("status", status);
        return m;
    }

    /** run.finished：{status, errorCode, errorMessage, result, steps, durationMs, tokensUsed, failureSeq}。 */
    public static Map<String, Object> runFinished(RunStatus status, RunFailReason errorCode, String errorMessage,
                                                  Object result, int steps, Long durationMs,
                                                  long inputTokens, long cachedTokens, long outputTokens,
                                                  Integer failureSeq) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", status == null ? null : status.name());
        m.put("errorCode", errorCode == null ? null : errorCode.name());
        m.put("errorMessage", errorMessage);
        m.put("result", result);
        m.put("steps", steps);
        m.put("durationMs", durationMs);
        Map<String, Object> tu = new LinkedHashMap<>();
        tu.put("input", inputTokens);
        tu.put("cached", cachedTokens);
        tu.put("output", outputTokens);
        m.put("tokensUsed", tu);
        m.put("failureSeq", failureSeq);
        return m;
    }

    /** 未知类型的兜底：把 kv 原样放入 map。 */
    public static Map<String, Object> of(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }

    /** 把可选字符串数组转 List。 */
    public static List<String> list(String... values) {
        if (values == null) return new ArrayList<>();
        return new ArrayList<>(Arrays.asList(values));
    }
}
