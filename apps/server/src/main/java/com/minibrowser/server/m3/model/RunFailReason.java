package com.minibrowser.server.m3.model;

/** run 终态失败码（13 值闭合），只出现在 run.finished.errorCode。 */
public enum RunFailReason {
    LIMIT_STEPS, LIMIT_TIME, LIMIT_BUDGET, MODEL_ERROR, MODEL_OUTPUT_INVALID, MODEL_THROTTLED,
    SESSION_LOST, SESSION_EXPIRED, REJECTED_TWICE, USER_STOP, LOGIN_REQUIRED, PROFILE_DELETED, INTERNAL
}
