package com.minibrowser.server.m3.model;
public enum RunStatus {
    CREATED, QUEUED, RUNNING, WAITING_HUMAN, WAITING_CONFIG, WAITING_CONFIRM, SUCCEEDED, FAILED, STOPPED;
    public boolean terminal() { return this == SUCCEEDED || this == FAILED || this == STOPPED; }
}
