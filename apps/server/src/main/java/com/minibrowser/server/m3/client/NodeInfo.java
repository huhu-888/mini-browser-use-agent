package com.minibrowser.server.m3.client;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.regex.Pattern;

@JsonIgnoreProperties(ignoreUnknown = true) public record NodeInfo(int ref, String role, String name, String value,
        String htmlTag, BoundsInfo bounds, boolean enabled, boolean focused, boolean inViewport) {
    private static final Pattern SENSITIVE = Pattern.compile(
            "password|passcode|one-time|(?:verification|security)[ _-]?code|credit.card|cc-(number|csc)|"
            + "验证码|密码|口令|银行卡|信用卡|安全码|" + "(?:^|[^a-z])(otp|cvv|cvc|pin)(?:[^a-z]|$)", Pattern.CASE_INSENSITIVE);
    // 兼容旧 Worker。
    public NodeInfo { if (sensitive(role, name)) value = null; }
    public boolean sensitiveInput() {
        // 缺少值时保守回退到纯文本。
        return sensitive(role, name) || (value == null && ("input".equalsIgnoreCase(htmlTag)
                || "textarea".equalsIgnoreCase(htmlTag) || "select".equalsIgnoreCase(htmlTag)));
    }

    private static boolean sensitive(String role, String name) { return SENSITIVE.matcher(role + " " + name).find(); }
}
