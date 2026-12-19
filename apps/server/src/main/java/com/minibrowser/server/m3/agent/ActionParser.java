package com.minibrowser.server.m3.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m3.support.TextUtils;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 从模型 content 中提取 JSON 决策并校验（任务书 3 / ActionParser）。
 *
 * <p>容忍：前后空白、```json / ``` 代码块包裹、JSON 前后有少量解释文字（取首个 { 到末个 }）。
 * 不做"胡乱修复"：明显非法 JSON、action 不在 9 类、关键参数缺失/类型错误一律抛
 * {@link ModelOutputInvalidException}，由循环决定追加纠正提示重试或终态 MODEL_OUTPUT_INVALID。
 */
@Component
public class ActionParser {

    private static final Set<String> TOP_KEYS = Set.of("action", "args", "rationale", "result", "question", "options");
    private final ObjectMapper mapper = new ObjectMapper();

    /** 解析并校验；任何不合法都抛 ModelOutputInvalidException。 */
    public AgentAction parse(String content) {
        if (content == null || content.isBlank()) {
            throw new ModelOutputInvalidException("empty-content");
        }
        String json = extractJsonObject(content);
        JsonNode root;
        try {
            root = mapper.readTree(json);
        } catch (Exception e) {
            throw new ModelOutputInvalidException("输出不是合法 JSON: " + TextUtils.truncate(e.getMessage(), 160), e);
        }
        if (root == null || !root.isObject()) {
            throw new ModelOutputInvalidException("输出必须是单一 JSON 对象");
        }
        JsonNode actionNode = root.get("action");
        if (actionNode == null || !actionNode.isTextual() || actionNode.asText().isBlank()) {
            throw new ModelOutputInvalidException("缺少 action 字段");
        }
        String action = actionNode.asText().trim().toLowerCase();
        if (!AgentAction.ACTIONS.contains(action)) {
            throw new ModelOutputInvalidException("action 不在允许的 9 类中: " + TextUtils.truncate(action, 40));
        }

        Map<String, Object> args = new LinkedHashMap<>();
        JsonNode argsNode = root.get("args");
        if (argsNode != null && !argsNode.isNull()) {
            if (!argsNode.isObject()) {
                throw new ModelOutputInvalidException("args 必须是 JSON 对象");
            }
            args.putAll(toMap(argsNode));
        }
        // 容忍模型把动作参数平铺在顶层（如 {"action":"click","ref":3}）
        Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> f = fields.next();
            if (!TOP_KEYS.contains(f.getKey()) && !args.containsKey(f.getKey()) && !f.getValue().isNull()) {
                args.put(f.getKey(), toJava(f.getValue()));
            }
        }

        String rationale = root.hasNonNull("rationale") ? root.get("rationale").asText() : null;
        Map<String, Object> result = null;
        JsonNode resultNode = root.has("result") ? root.get("result") : null;
        if (resultNode == null || resultNode.isNull()) {
            if (args.get("result") instanceof Map<?, ?> m) {
                result = toStringKeyMap(m);
            }
        } else if (resultNode.isObject()) {
            result = toMap(resultNode);
        } else {
            Map<String, Object> wrapped = new LinkedHashMap<>();
            wrapped.put("value", toJava(resultNode));
            result = wrapped;
        }

        String question = null;
        if (root.hasNonNull("question")) question = root.get("question").asText();
        if ((question == null || question.isBlank()) && args.get("question") != null) {
            question = String.valueOf(args.get("question"));
        }
        List<String> options = new ArrayList<>();
        JsonNode optionsNode = root.has("options") ? root.get("options") : null;
        if (optionsNode != null && !optionsNode.isNull()) {
            if (optionsNode.isArray()) {
                for (JsonNode o : optionsNode) if (!o.isNull()) options.add(o.isTextual() ? o.asText() : o.toString());
            } else {
                throw new ModelOutputInvalidException("options 必须是字符串数组");
            }
        } else if (args.get("options") != null) {
            options.addAll(TextUtils.stringList(args.get("options")));
        }

        validate(action, args, question, result, root);
        return new AgentAction(action, args, rationale, result, question, options);
    }

    private void validate(String action, Map<String, Object> args, String question, Map<String, Object> result, JsonNode root) {
        switch (action) {
            case "click" -> {
                Integer ref = asInt(args.get("ref"));
                boolean hasRefKey = args.containsKey("ref") && args.get("ref") != null;
                if (hasRefKey && ref == null) throw new ModelOutputInvalidException("click.ref 必须是整数");
                if (ref == null) {
                    boolean hasTarget = isTargetLike(args.get("target")) || hasTargetLikeRoot(args);
                    if (!hasTarget) throw new ModelOutputInvalidException("click 需要 ref 或 target（role/name/selector/x/y）");
                }
            }
            case "type" -> {
                requireRef(args, "type");
                if (!args.containsKey("text") && !args.containsKey("value")) {
                    throw new ModelOutputInvalidException("type 需要 text");
                }
                Object text = args.get("text") != null ? args.get("text") : args.get("value");
                if (text != null && !(text instanceof String) && !(text instanceof Number) && !(text instanceof Boolean)) {
                    throw new ModelOutputInvalidException("type.text 必须是字符串");
                }
            }
            case "select" -> {
                requireRef(args, "select");
                if (optionValue(args) == null) throw new ModelOutputInvalidException("select 需要 optionValue/option/value");
            }
            case "scroll" -> {
                boolean any = false;
                for (String k : List.of("deltaX", "deltaY", "dx", "dy", "scrollX", "scrollY")) {
                    if (args.get(k) != null) {
                        if (asInt(args.get(k)) == null) throw new ModelOutputInvalidException("scroll." + k + " 必须是整数");
                        any = true;
                    }
                }
                if (!any) throw new ModelOutputInvalidException("scroll 需要 deltaX 或 deltaY");
            }
            case "navigate" -> {
                Object url = args.get("url");
                if (!(url instanceof String s) || s.isBlank() || !(s.startsWith("http://") || s.startsWith("https://"))) {
                    throw new ModelOutputInvalidException("navigate 需要 http(s) url");
                }
            }
            case "wait" -> {
                Object ms = args.get("ms") != null ? args.get("ms") : args.get("milliseconds");
                Integer v = asInt(ms);
                if (v == null || v < 0 || v > 60000) throw new ModelOutputInvalidException("wait 需要 0..60000 的 ms");
            }
            case "ask_human" -> {
                if (question == null || question.isBlank()) throw new ModelOutputInvalidException("ask_human 需要 question");
            }
            case "finish" -> {
                // result 可空（空对象兜底），不做强校验
                if (result == null) { /* allow */ }
            }
            case "extract" -> {
                // args 可空：无 ref 时提取当前页面文本
                if (args.containsKey("ref") && args.get("ref") != null && asInt(args.get("ref")) == null) {
                    throw new ModelOutputInvalidException("extract.ref 必须是整数");
                }
            }
            default -> throw new ModelOutputInvalidException("不支持的 action: " + action);
        }
    }

    private void requireRef(Map<String, Object> args, String action) {
        if (!args.containsKey("ref") || args.get("ref") == null) {
            throw new ModelOutputInvalidException(action + " 需要 ref（当前观察节点 ref）");
        }
        if (asInt(args.get("ref")) == null) throw new ModelOutputInvalidException(action + ".ref 必须是整数");
    }

    private static boolean isTargetLike(Object target) {
        if (!(target instanceof Map<?, ?> m) || m.isEmpty()) return false;
        for (String k : List.of("role", "name", "nth", "selector", "x", "y")) {
            if (m.get(k) != null) return true;
        }
        return false;
    }

    private static boolean hasTargetLikeRoot(Map<String, Object> args) {
        for (String k : List.of("selector", "x", "y", "role", "nth")) {
            if (args.get(k) != null) return true;
        }
        return false;
    }

    /** select 选项值：optionValue > option > value。 */
    public static String optionValue(Map<String, Object> args) {
        if (args == null) return null;
        for (String k : List.of("optionValue", "option", "value")) {
            Object v = args.get(k);
            if (v != null) return String.valueOf(v);
        }
        return null;
    }

    /** 整数/整数字符串 → Integer；其它返回 null。 */
    public static Integer asInt(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) {
            double d = n.doubleValue();
            if (d != Math.floor(d) || Double.isInfinite(d)) return null;
            return n.intValue();
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                return Integer.valueOf(s.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /** 从可能带 markdown 代码块/前后说明文字的 content 中取出 JSON 对象文本。 */
    public static String extractJsonObject(String content) {
        String c = content.trim();
        if (c.startsWith("```")) {
            int firstNl = c.indexOf('\n');
            if (firstNl > 0) {
                c = c.substring(firstNl + 1);
            } else {
                c = c.substring(3);
            }
            int endFence = c.lastIndexOf("```");
            if (endFence >= 0) c = c.substring(0, endFence);
            c = c.trim();
            if (c.startsWith("{")) return c;
        }
        int start = c.indexOf('{');
        int end = c.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return c.substring(start, end + 1);
        }
        return c;
    }

    private Map<String, Object> toMap(JsonNode node) {
        try {
            return mapper.convertValue(node, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (Exception e) {
            throw new ModelOutputInvalidException("无法解析 JSON 对象字段", e);
        }
    }

    private Object toJava(JsonNode node) {
        try {
            return mapper.convertValue(node, Object.class);
        } catch (Exception e) {
            return node.asText();
        }
    }

    private static Map<String, Object> toStringKeyMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) out.put(String.valueOf(e.getKey()), e.getValue());
        return out;
    }
}
