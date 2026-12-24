package com.minibrowser.server.m3.support;

import java.util.ArrayList;
import java.util.List;

/**
 * 运行核心的字符串/JSON 截断与脱敏小工具（不含任何第三方依赖，方便单测）。
 */
public final class TextUtils {

    private TextUtils() {
    }

    /**
     * 按 UTF-16 字符数截断；null 原样返回。截断时追加省略号并保证总长不超过 max。
     * 不会在代理对（如 emoji）中间切断；为避免留下孤立高代理项，结果可能比 max 少一个 char。
     */
    public static String truncate(String value, int max) {
        if (value == null) return null;
        if (max <= 0) return "";
        if (value.length() <= max) return stripTrailingHighSurrogate(value);
        if (max <= 3) return value.substring(0, safeCutIndex(value, max));
        return value.substring(0, safeCutIndex(value, max - 3)) + "...";
    }

    /** 返回不超过 end 的 UTF-16 切分点；若切点前是孤立/未配对的高代理项则回退一位。 */
    private static int safeCutIndex(String value, int end) {
        int cut = Math.min(end, value.length());
        while (cut > 0 && Character.isHighSurrogate(value.charAt(cut - 1))) {
            cut--;
        }
        return cut;
    }

    /** 输入本身以孤立高代理项结尾（例如上游按 UTF-16 单元截断过）时去掉末尾的坏字符。 */
    private static String stripTrailingHighSurrogate(String value) {
        int end = value.length();
        while (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return end == value.length() ? value : value.substring(0, end);
    }

    /** 把多行文本压成一行（用于 result_summary），空白折叠。 */
    public static String oneLine(String value, int max) {
        if (value == null) return null;
        String flat = value.replaceAll("\\s+", " ").trim();
        if (flat.isEmpty()) return null;
        return truncate(flat, max);
    }

    /**
     * 从一段文本中粗略抹掉可能泄漏的凭据：Bearer xxx、JWT（eyJ...）、URL 查询串中的
     * token/code/access_token/refresh_token/id_token 参数值。用于 errorMessage / 模型回显清洗。
     */
    public static String redactSecrets(String text) {
        if (text == null || text.isEmpty()) return text;
        String s = text;
        // URL 查询参数中的 token/code 等
        s = s.replaceAll("(?i)([?&](?:token|code|access_token|refresh_token|id_token|idToken|jwt)=)[^&#\\s]*", "$1***");
        // Bearer <jwt>
        s = s.replaceAll("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]+", "$1***");
        // 裸 JWT
        s = s.replaceAll("eyJ[A-Za-z0-9_-]{4,}\\.[A-Za-z0-9_-]{4,}\\.[A-Za-z0-9_-]{4,}", "***");
        return s;
    }

    /** 截断 + 脱敏：error_message（≤512）、errorCode 说明等。 */
    public static String sanitizeMessage(String text, int max) {
        return truncate(redactSecrets(text), max);
    }

    /**
     * 把任意 JSON 文本截断为 &lt;= maxChars 的合法 JSON 字符串：
     * 超出时返回 {"truncated":true,"originalLength":N,"preview":"..."}，preview 按转义后的真实长度回退。
     */
    public static String truncateJson(com.fasterxml.jackson.databind.ObjectMapper mapper, String json, int maxChars) {
        if (json == null) return null;
        if (json.length() <= maxChars) return json;
        try {
            int originalLength = json.length();
            int keep = Math.max(0, maxChars - 64);
            while (true) {
                java.util.LinkedHashMap<String, Object> wrapper = new java.util.LinkedHashMap<>();
                wrapper.put("truncated", true);
                wrapper.put("originalLength", originalLength);
                wrapper.put("preview", json.substring(0, keep));
                String out = mapper.writeValueAsString(wrapper);
                if (out.length() <= maxChars || keep == 0) {
                    return out.length() <= maxChars ? out : mapper.writeValueAsString(wrapper);
                }
                int over = out.length() - maxChars;
                keep = Math.max(0, keep - Math.max(1, over));
            }
        } catch (Exception e) {
            // 兜底：理论上不会走到这里；返回一个最小合法 JSON
            return "{\"truncated\":true}";
        }
    }

    /** 读取 Map 的字符串字段，不存在或非字符串返回 null。 */
    public static String str(java.util.Map<String, Object> map, String key) {
        if (map == null) return null;
        Object v = map.get(key);
        if (v == null) return null;
        return String.valueOf(v);
    }

    /** 读取 Map 的整数字段（Number/String 均可），否则 null。 */
    public static Integer integer(java.util.Map<String, Object> map, String key) {
        if (map == null) return null;
        Object v = map.get(key);
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.valueOf(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 读取 Map 的 long 字段，否则 null。 */
    public static Long longVal(java.util.Map<String, Object> map, String key) {
        if (map == null) return null;
        Object v = map.get(key);
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try {
            return Long.valueOf(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 返回非 null 的不可变字符串列表；支持 List/数组/单字符串。 */
    public static List<String> stringList(Object value) {
        if (value == null) return new ArrayList<>();
        if (value instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object o : list) {
                if (o != null) out.add(String.valueOf(o));
            }
            return out;
        }
        if (value instanceof String[] arr) return new ArrayList<>(List.of(arr));
        List<String> out = new ArrayList<>();
        out.add(String.valueOf(value));
        return out;
    }
}
