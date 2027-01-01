package com.minibrowser.server.m3.event;
import com.minibrowser.server.m3.model.RunFailReason;
import com.minibrowser.server.m3.model.RunStatus;
import java.util.*;

public final class EventPayloads {
    private EventPayloads() {}
    public static Map<String, Object> payload(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) map.put(String.valueOf(kv[i]), kv[i + 1]);
        return map;
    }
    public static Map<String, Object> runCreated(String taskId, Integer maxSteps, Integer budgetTokens, Object deadlineAt) {
        return payload("taskId", taskId, "maxSteps", maxSteps, "budgetTokens", budgetTokens, "deadlineAt", deadlineAt);
    }
    public static Map<String, Object> runStepStart(String url) { return payload("url", url); }

    private static final Set<String> INPUT_KEYS = Set.of("text", "value", "option", "optionvalue",
            "password", "passcode", "otp", "pin", "cvv", "cvc", "token", "authorization", "secret", "apikey");
    // 仅在记录或展示时使用，不能修改即将交给浏览器的原始参数。
    public static Map<String, Object> safeArgs(Map<?, ?> args) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (args == null) return copy;
        args.forEach((key, value) -> {
            String name = String.valueOf(key);
            String normalized = name.replace("_", "").replace("-", "").toLowerCase(Locale.ROOT);
            copy.put(name, INPUT_KEYS.contains(normalized) ? "[已隐藏]" : safeValue(value));
        });
        return copy;
    }
    private static Object safeValue(Object value) {
        if (value instanceof Map<?, ?> map) return safeArgs(map);
        if (value instanceof List<?> list) return list.stream().map(EventPayloads::safeValue).toList();
        return value;
    }
    public static Map<String, Object> agentAction(Map<String, Object> args, Long latencyMs,
                                                  long inputTokens, long cachedTokens, long outputTokens) {
        return payload("args", safeArgs(args), "latencyMs", latencyMs, "usage", usage(inputTokens, cachedTokens, outputTokens));
    }
    public static Map<String, Object> usage(long inputTokens, long cachedTokens, long outputTokens) {
        return payload("inputTokens", inputTokens, "cachedTokens", cachedTokens, "outputTokens", outputTokens);
    }
    public static Map<String, Object> agentObserve(boolean ok, String tempScreenshotKey, Boolean pageChanged) {
        return payload("ok", ok, "tempScreenshotKey", tempScreenshotKey, "pageChanged", pageChanged);
    }
    public static Map<String, Object> confirmRequest(String question, List<String> options, Object blockingDialog) {
        return payload("question", question, "options", options == null ? Collections.emptyList() : options,
                "blockingDialog", blockingDialog);
    }

    public static Map<String, Object> confirmResolved(String decision, String note, Integer rejectCount) {
        return payload("decision", decision, "note", note, "rejectCount", rejectCount);
    }
    public static Map<String, Object> waitingConfig(Integer profileVersion, String reason) {
        return payload("profileVersion", profileVersion, "reason", reason);
    }
    // run.waiting_config：兼容契约的 requestedVersion/currentVersion/status 形态。
    public static Map<String, Object> waitingConfigDetailed(Integer requestedVersion, Integer currentVersion,
                                                            String status, String reason) {
        return payload("profileVersion", currentVersion, "reason", reason, "requestedVersion", requestedVersion,
                "currentVersion", currentVersion, "status", status);
    }

    public static Map<String, Object> runFinished(RunStatus status, RunFailReason errorCode, String errorMessage,
                                                  Object result, int steps, Long durationMs,
                                                  long inputTokens, long cachedTokens, long outputTokens, Integer failureSeq) {
        return payload("status", status == null ? null : status.name(),
                "errorCode", errorCode == null ? null : errorCode.name(), "errorMessage", errorMessage,
                "result", result, "steps", steps, "durationMs", durationMs,
                "tokensUsed", payload("input", inputTokens, "cached", cachedTokens, "output", outputTokens), "failureSeq", failureSeq);
    }
    // 未知类型的兜底：把 kv 原样放入 map。
    public static Map<String, Object> of(Object... kv) { return payload(kv); }
    public static List<String> list(String... values) {
        if (values == null) return new ArrayList<>();
        return new ArrayList<>(Arrays.asList(values));
    }
}
