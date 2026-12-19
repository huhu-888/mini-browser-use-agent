package com.minibrowser.server.m3.model;

import com.fasterxml.jackson.annotation.JsonValue;

/** C3 事件类型（11 值闭合），wire 值带点号。 */
public enum RunEventType {
    RUN_CREATED("run.created"),
    RUN_STEP_START("run.step.start"),
    AGENT_ACTION("agent.action"),
    AGENT_OBSERVE("agent.observe"),
    HUMAN_TAKEOVER("human.takeover"),
    HUMAN_RETURN("human.return"),
    CONFIRM_REQUEST("confirm.request"),
    CONFIRM_RESOLVED("confirm.resolved"),
    ARTIFACT_SCREENSHOT("artifact.screenshot"),
    RUN_WAITING_CONFIG("run.waiting_config"),
    RUN_FINISHED("run.finished");

    private final String wire;

    RunEventType(String wire) { this.wire = wire; }

    @JsonValue
    public String wire() { return wire; }

    public static RunEventType fromWire(String value) {
        for (RunEventType t : values()) if (t.wire.equals(value)) return t;
        throw new IllegalArgumentException("Unknown run event type: " + value);
    }
}
