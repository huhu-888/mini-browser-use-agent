package com.minibrowser.server.m3.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m3.client.ObservationInfo;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 从当前观察投影出扁平对象。仅接受明确支持的 schema 子集，拒绝忽略未知约束。 */
public final class ObservationExtractor {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> KEYS = Set.of("type", "properties", "required", "additionalProperties");
    private static final Map<String, String> TYPES = Map.of(
            "url", "string", "title", "string", "mainHeading", "string", "text", "string",
            "ref", "integer", "role", "string", "name", "string", "htmlTag", "string",
            "enabled", "boolean", "inViewport", "boolean");

    private ObservationExtractor() {}

    public static String extract(ObservationInfo obs, AgentAction action) {
        Object schema = action.args().get("schema");
        if (!(schema instanceof Map<?, ?> spec) || !"object".equals(spec.get("type"))
                || !KEYS.containsAll(spec.keySet()) || !(spec.get("properties") instanceof Map<?, ?> fields)
                || fields.isEmpty() || fields.size() > TYPES.size()
                || spec.containsKey("additionalProperties") && !(spec.get("additionalProperties") instanceof Boolean)) {
            throw invalid("仅支持声明 properties 的扁平 object");
        }
        var required = spec.containsKey("required") ? spec.get("required") : List.of();
        if (!(required instanceof List<?> keys) || !fields.keySet().containsAll(keys)) {
            throw invalid("required 必须引用已声明的字段");
        }
        Map<String, Object> source = new LinkedHashMap<>();
        Integer ref = ActionParser.asInt(action.args().get("ref"));
        if (ref == null) {
            source.put("url", obs.url());
            source.put("title", obs.title());
            source.put("mainHeading", obs.mainHeading());
            source.put("text", obs.visibleText());
            if (fields.containsKey("text") && Boolean.TRUE.equals(obs.visibleTextTruncated())) {
                throw invalid("页面正文被截断，请改用节点或普通文本抽取");
            }
        } else {
            var node = obs.nodes().stream().filter(n -> n.ref() == ref).findFirst()
                    .orElseThrow(() -> invalid("没有找到指定节点"));
            source.put("ref", node.ref());
            source.put("role", node.role());
            source.put("name", node.name());
            source.put("htmlTag", node.htmlTag());
            source.put("enabled", node.enabled());
            source.put("inViewport", node.inViewport());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (var entry : fields.entrySet()) {
            if (!(entry.getKey() instanceof String key) || !source.containsKey(key)
                    || !Map.of("type", TYPES.get(key)).equals(entry.getValue())) {
                throw invalid("字段、类型或约束不受支持");
            }
            Object value = source.get(key);
            if (value != null) result.put(key, value);
            else if (keys.contains(key)) throw invalid("观察中缺少必填字段 " + key);
        }
        try {
            String encoded = JSON.writeValueAsString(result);
            if (encoded.length() > PromptBuilder.MAX_EXTRACT_RESULT_CHARS) throw invalid("结果过长，请缩小选取范围");
            return encoded;
        } catch (JsonProcessingException ex) {
            throw invalid("无法编码结果");
        }
    }

    private static ModelOutputInvalidException invalid(String reason) {
        return new ModelOutputInvalidException("extract.schema " + reason);
    }
}
