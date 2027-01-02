package com.minibrowser.server.m3.support;
import java.util.*;
import java.util.regex.Pattern;

// 不改浏览器动作和鉴权请求。
public final class CredentialRedactor {
    private CredentialRedactor() {}
    private static final String NAME = "pass(?:word|code)|pwd|api[-_]?key|client[-_]?secret|"
            + "(?:(?:access|refresh|id|service|session|auth)[-_]?)?token|jwt|" + "otp|one[-_]?time[-_]?code|验证码|密码|口令";
    private static final String LABEL = NAME + "|authorization|proxy-authorization|cookie|set-cookie|secret|cvv|cvc";
    private static final Pattern PRIVATE_KEY = Pattern.compile("(?i)(?:" + LABEL + ")");
    // 限于单行，避免吞掉后续正常提示。
    private static final List<Pattern> RULES = List.of(
            Pattern.compile("(?i)(\\b(?:proxy-authorization|authorization|cookie|set-cookie)[ \\t]*+:[ \\t]*+)[^\\r\\n]+"),
            Pattern.compile("(?i)(\\bbearer[ \\t]++)[a-z0-9._~+/=-]++"),
            Pattern.compile("(?i)([?&#](?:" + NAME + "|code|sig|signature|x-amz-signature)=)[^&#\\s\"'<>]++"),
            Pattern.compile("(?i)(\\bhttps?://)[^/:\\s@?#]++:[^/\\s@?#]++(?=@)"),
            Pattern.compile("(?i)((?<![a-z0-9_-])[\"']?(?:" + LABEL + ")[\"']?[ \\t]*+[:：=][ \\t]*+)"
                    + "(\"(?:\\\\.|[^\"\\\\\\r\\n])*+\"?|'(?:\\\\.|[^'\\\\\\r\\n])*+'?|[^\\s,，;；&#\"'<>}]++)"),
            Pattern.compile("()eyJ[A-Za-z0-9_-]{4,}+\\.[A-Za-z0-9_-]{4,}+\\.[A-Za-z0-9_-]{4,}+"));
    public static boolean containsCredentials(String text) {
        if (text == null || text.isEmpty()) return false;
        for (var rule : RULES) if (rule.matcher(text).find()) return true;
        return false;
    }
    public static String text(String text) {
        if (text == null || text.isEmpty()) return text;
        for (var rule : RULES) {
            // 不扩大原文长度，保留 prompt、摘要与历史字段各自的长度上限。
            text = rule.matcher(text).replaceAll(match -> {
                int length = match.end() - match.end(1);
                if (match.groupCount() == 2) {
                    String value = match.group(2);
                    char quote = value.charAt(0);
                    if ((quote == '"' || quote == '\'') && length >= 2 && quote == value.charAt(length - 1))
                        return "$1" + quote + mask(length - 2) + quote;
                }
                return "$1" + mask(length);
            });
        }
        return text;
    }
    private static String mask(int length) { return "*".repeat(Math.min(3, length)); }
    // 先按结构脱敏再编码，以免破坏 JSON、打乱字段顺序或把中间值写入截断预览。
    public static Map<String, Object> fields(Map<?, ?> source) {
        if (source == null) return null;
        var result = new LinkedHashMap<String, Object>();
        source.forEach((key, value) -> {
            String name = String.valueOf(key);
            result.put(name, value != null && PRIVATE_KEY.matcher(name).matches() ? "***" : copy(value));
        });
        return result;
    }
    private static Object copy(Object value) {
        if (value instanceof String s) return text(s);
        if (value instanceof Map<?, ?> map) return fields(map);
        if (value instanceof List<?> list) return list.stream().map(CredentialRedactor::copy).toList();
        return value;
    }
}
