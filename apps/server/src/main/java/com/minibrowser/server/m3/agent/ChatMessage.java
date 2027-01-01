package com.minibrowser.server.m3.agent;
import java.util.LinkedHashMap;
import java.util.List;

public record ChatMessage(String role, String content, String jpegBase64) {
    public ChatMessage(String role, String content) { this(role, content, null); }
    @Override public String toString() { return "ChatMessage[role=" + role + ", image=" + (jpegBase64 != null) + "]"; }
    public static ChatMessage system(String content) { return new ChatMessage("system", content); }
    public static ChatMessage user(String content) { return new ChatMessage("user", content); }
    public static ChatMessage assistant(String content) { return new ChatMessage("assistant", content); }
    public java.util.Map<String, Object> toWire() {
        java.util.Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        String text = content == null ? "" : content;
        if (jpegBase64 == null || !"user".equals(role)) m.put("content", text);
        else m.put("content", List.of(java.util.Map.of("type", "text", "text", text), java.util.Map.of("type", "image_url", "image_url",
                        java.util.Map.of("url", "data:image/jpeg;base64," + jpegBase64))));
        return m;
    }
    public static List<ChatMessage> of(List<ChatMessage> messages) { return messages == null ? List.of() : messages; }
}
