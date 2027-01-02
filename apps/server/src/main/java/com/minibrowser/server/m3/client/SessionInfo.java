package com.minibrowser.server.m3.client;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true) public record SessionInfo(String sessionId, String projectId, String correlationId,
        String status, String controlHolder, int controlVersion, Long createdAt, Long readyAt, Long startedAt) {}
