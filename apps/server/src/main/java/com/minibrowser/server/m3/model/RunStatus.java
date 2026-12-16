package com.minibrowser.server.m3.model;

/** run 状态（9 值闭合），见 packages/contracts/openapi/v0.1.json RunStatus。 */
public enum RunStatus {
    CREATED, QUEUED, RUNNING, WAITING_HUMAN, WAITING_CONFIG, WAITING_CONFIRM, SUCCEEDED, FAILED, STOPPED;

    public boolean terminal() {
        return this == SUCCEEDED || this == FAILED || this == STOPPED;
    }
}
