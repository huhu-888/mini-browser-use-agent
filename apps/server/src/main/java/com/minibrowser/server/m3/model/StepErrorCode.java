package com.minibrowser.server.m3.model;

/** 单步失败码（5 值闭合），只出现在 agent.observe.errorCode。 */
public enum StepErrorCode { OBSERVATION_STALE, SESSION_STATE_CONFLICT, STALE_REF, ACTION_FAILED, OBSERVE_FAILED }
