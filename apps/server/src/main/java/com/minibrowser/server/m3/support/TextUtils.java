package com.minibrowser.server.m3.support;
import java.util.ArrayList;
import java.util.List;

// 运行核心的字符串/JSON 截断与脱敏小工具（不含任何第三方依赖，方便单测）。
public final class TextUtils {
    private TextUtils() {}
    // 按 UTF-16 字符数截断；null 原样返回。
    public static String truncate(String value, int max) {
        if (value == null) return null;
        if (max <= 0) return "";
        if (value.length() <= max) return stripTrailingHighSurrogate(value);
        if (max <= 3) return value.substring(0, safeCutIndex(value, max));
        return value.substring(0, safeCutIndex(value, max - 3)) + "...";
    }
    // 返回不超过 end 的 UTF-16 切分点；若切点前是孤立/未配对的高代理项则回退一位。
    private static int safeCutIndex(String value, int end) {
        int cut = Math.min(end, value.length());
        while (cut > 0 && Character.isHighSurrogate(value.charAt(cut - 1))) cut--;
        return cut;
    }
    // 输入本身以孤立高代理项结尾（例如上游按 UTF-16 单元截断过）时去掉末尾的坏字符。
    private static String stripTrailingHighSurrogate(String value) {
        int end = value.length();
        while (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return end == value.length() ? value : value.substring(0, end);
    }
    public static String oneLine(String value, int max) {
        if (value == null) return null;
        String flat = value.replaceAll("\\s+", " ").trim();
        if (flat.isEmpty()) return null;
        return truncate(flat, max);
    }
    // 错误信息与模型消息使用相同的凭据遮蔽规则。
    public static String redactSecrets(String text) { return CredentialRedactor.text(text); }
    // 截断 + 脱敏：error_message（≤512）、errorCode 说明等。
    public static String sanitizeMessage(String text, int max) { return truncate(redactSecrets(text), max); }
    public static String truncateJson(com.fasterxml.jackson.databind.ObjectMapper mapper, String json, int maxChars) {
        if (json == null) return null;
        if (json.length() <= maxChars) return json;
        try {
            int originalLength = json.length(), keep = Math.max(0, maxChars - 64);
            while (true) {
                java.util.LinkedHashMap<String, Object> wrapper = new java.util.LinkedHashMap<>();
                wrapper.put("truncated", true);
                wrapper.put("originalLength", originalLength);
                wrapper.put("preview", json.substring(0, keep));
                String out = mapper.writeValueAsString(wrapper);
                if (out.length() <= maxChars || keep == 0) return out.length() <= maxChars ? out : mapper.writeValueAsString(wrapper);
                int over = out.length() - maxChars;
                keep = Math.max(0, keep - Math.max(1, over));
            }
        } catch (Exception e) {
            // 兜底：理论上不会走到这里；返回一个最小合法 JSON
            return "{\"truncated\":true}";
        }
    }
    public static String str(java.util.Map<String, Object> map, String key) {
        if (map == null) return null;
        Object v = map.get(key);
        if (v == null) return null;
        return String.valueOf(v);
    }
    public static Integer integer(java.util.Map<String, Object> map, String key) {
        if (map == null) return null;
        Object v = map.get(key);
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        try { return Integer.valueOf(String.valueOf(v).trim()); } catch (NumberFormatException e) { return null; }
    }
    public static Long longVal(java.util.Map<String, Object> map, String key) {
        if (map == null) return null;
        Object v = map.get(key);
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try { return Long.valueOf(String.valueOf(v).trim()); } catch (NumberFormatException e) { return null; }
    }
    // 返回非 null 的不可变字符串列表；支持 List/数组/单字符串。
    public static List<String> stringList(Object value) {
        if (value == null) return new ArrayList<>();
        if (value instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object o : list) { if (o != null) out.add(String.valueOf(o)); }
            return out;
        }
        if (value instanceof String[] arr) return new ArrayList<>(List.of(arr));
        List<String> out = new ArrayList<>();
        out.add(String.valueOf(value));
        return out;
    }
}
