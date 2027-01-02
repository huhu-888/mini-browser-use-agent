package com.minibrowser.server.m3.agent;
public record ModelResponse(String content, long promptTokens, long completionTokens, long cachedTokens) {}
