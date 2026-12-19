package com.minibrowser.server.m3.agent;

import java.util.LinkedHashMap;
import java.util.List;

/** 一条对话消息（role = system / user / assistant）。 */
public record ChatMessage(String role, String content) {

    public static ChatMessage system(String content) {
        return new ChatMessage("system", content);
    }

    public static ChatMessage user(String content) {
        return new ChatMessage("user", content);
    }

    public static ChatMessage assistant(String content) {
        return new ChatMessage("assistant", content);
    }

    public java.util.Map<String, Object> toWire() {
        java.util.Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content == null ? "" : content);
        return m;
    }

    public static List<ChatMessage> of(List<ChatMessage> messages) {
        return messages == null ? List.of() : messages;
    }
}
