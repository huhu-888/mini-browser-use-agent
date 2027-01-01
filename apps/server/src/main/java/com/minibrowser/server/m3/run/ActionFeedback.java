package com.minibrowser.server.m3.run;

import com.minibrowser.server.m3.client.ActionOutcome;
import com.minibrowser.server.m3.model.StepErrorCode;
import com.minibrowser.server.m3.support.TextUtils;

import static com.minibrowser.server.m3.model.StepErrorCode.*;

/** 将可继续执行的动作结果映射为事件、历史和下一轮提示，终态交给执行器处理。 */
record ActionFeedback(StepErrorCode error, String message, Boolean pageChanged, String history, String advice) {
    private static final String SYNC = "控制权或会话版本发生冲突，下一步将重新 observe 同步后再决策。";

    static ActionFeedback from(ActionOutcome result) {
        if (result == null) return failed(ACTION_FAILED, "EMPTY_OUTCOME", "act 返回空结果", null);
        Boolean changed = result.pageChanged();
        if (result.ok()) return new ActionFeedback(null, null, changed, Boolean.TRUE.equals(changed) ? "ok（页面已变化）" : "ok", null);
        String code = result.errorCode();
        StepErrorCode error = Boolean.TRUE.equals(result.staleRef()) ? STALE_REF : classify(code, true);
        String message = result.errorMessage();
        return failed(error, code, message == null || message.isBlank() ? code : message, changed);
    }

    private static ActionFeedback failed(StepErrorCode error, String code, String message, Boolean changed) {
        String hint = error == SESSION_STATE_CONFLICT ? SYNC :
                "上一步动作未成功（" + (code == null ? "ACTION_FAILED" : code) + "），请重新观察页面并调整动作。";
        return new ActionFeedback(error, message, changed, "失败(" + code + ")", hint);
    }

    static ActionFeedback rejected(int status, String code, String detail) {
        // M2 的 HTTP 错误码可能带服务前缀，业务响应则按枚举匹配。
        boolean conflict = status == 409 && code != null &&
                (code.contains("session-state-conflict") || code.contains("session-version-conflict"));
        StepErrorCode error = conflict ? SESSION_STATE_CONFLICT : classify(code, status == 409);
        String message = status == 400 ? "HTTP 400 " + code + "：" + detail : detail;
        String hint;
        if (error == SESSION_STATE_CONFLICT) hint = SYNC;
        else if (status == 400) hint = "上一步动作参数被拒绝（HTTP 400），请检查动作字段和参数，不要因此更换网址或按断网重试。";
        else hint = "上一步动作调用失败（" + error.name() + "：" + code + "），请重新观察页面后再决策。";
        return new ActionFeedback(error, message, null, "失败(" + error.name() + ": " + TextUtils.truncate(code, 80) + ")", hint);
    }

    private static StepErrorCode classify(String code, boolean allowConflict) {
        if (code == null) return ACTION_FAILED;
        return switch (code) {
            case "OBSERVATION_STALE", "observation-stale" -> OBSERVATION_STALE;
            case "SESSION_STATE_CONFLICT", "SESSION_VERSION_CONFLICT", "session-state-conflict", "session-version-conflict" ->
                    allowConflict ? SESSION_STATE_CONFLICT : ACTION_FAILED;
            default -> ACTION_FAILED;
        };
    }
}
