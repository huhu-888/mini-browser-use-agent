package com.minibrowser.server.m3.agent;

import com.minibrowser.server.m3.client.ObservationInfo;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 只解释用户明确声明的扁平键名清单。普通自由文本任务及嵌套结果按原样保留。 */
public final class ResultFields {
    private static final Pattern LIST = Pattern.compile(
            "(?:键名|字段名)严格为\\s*[：:]?\\s*([^。；;\\n]+)");
    private static final Pattern FIELD = Pattern.compile(
            "([\\p{L}_][\\p{L}\\p{N}_-]{0,63})(?:\\s*[（(]([^()（）]{1,80})[）)])?");
    private static final Set<String> HEADING_NAMES = Set.of("mainHeading", "mainTitle", "headingText",
            "heading", "h1", "正文主标题", "一级标题");
    private static final Set<String> HEADING_LABELS = Set.of("正文主标题", "一级标题", "正文一级标题", "h1", "H1");
    // 只在直接取值时要求默认键。统计标题个数、比较多页标题等自由任务仍可返回数字或列表。
    private static final Pattern DIRECT_HEADING = Pattern.compile(
            "(?:^|[，,。；;\\s])(?:请)?(?:提取|读取|返回|获取)(?:页面的?)?(?:正文主标题|一级标题)"
                    + "(?=$|[，,。、；;\\s]|和最终|及最终)");
    private final Map<String, String> fields;
    private final boolean stringsOnly;
    private final boolean wantsHeading;

    public ResultFields(String goal) {
        String text = goal == null ? "" : goal;
        fields = declaredFields(text);
        stringsOnly = text.contains("字符串字段");
        wantsHeading = DIRECT_HEADING.matcher(text).find();
    }

    private static Map<String, String> declaredFields(String goal) {
        var list = LIST.matcher(goal);
        if (!list.find()) return Map.of();
        String declaration = list.group(1).split("[，,]\\s*(?:不得|不要|不能|不允许|禁止)", 2)[0];
        Map<String, String> fields = new LinkedHashMap<>();
        for (String part : declaration.split("[、,，]")) {
            var field = FIELD.matcher(part.strip());
            // 无法完整识别时，不按局部匹配误删用户字段。
            if (!field.matches() || fields.containsKey(field.group(1))) return Map.of();
            fields.put(field.group(1), field.group(2) == null ? "" : field.group(2).strip());
        }
        return fields;
    }

    /** 与 extract.schema 共用模型纠错预算。字段来源仅取自任务和当前帧，不信任模型自行声明的来源。 */
    public Map<String, Object> verify(Map<String, Object> output, ObservationInfo obs) {
        if (!fields.isEmpty()) {
            if (!fields.keySet().equals(output.keySet())) {
                throw invalid("请严格按任务中的字段清单返回，不能缺少、增加或改名。");
            }
            if (stringsOnly && output.values().stream().anyMatch(v -> !(v instanceof String))) {
                throw invalid("指定字段必须全部为字符串。");
            }
        }
        if (!wantsHeading && fields.values().stream().noneMatch(HEADING_LABELS::contains)) return output;
        Map<String, Object> result = new LinkedHashMap<>(output);
        boolean found = false;
        for (String key : output.keySet()) {
            String label = fields.getOrDefault(key, "");
            if (!HEADING_LABELS.contains(label) && !(wantsHeading && label.isEmpty() && HEADING_NAMES.contains(key))) continue;
            if (obs.url() == null || obs.url().isBlank() || "about:blank".equals(obs.url())) {
                throw invalid("请先打开任务指定的网页，再读取正文主标题。");
            }
            result.put(key, obs.mainHeading() == null ? "" : obs.mainHeading());
            found = true;
        }
        if (!found && fields.isEmpty() && wantsHeading) {
            throw invalid("请使用 mainHeading 键返回正文主标题，未观测到时用空字符串。");
        }
        return result;
    }

    private static ModelOutputInvalidException invalid(String reason) {
        return new ModelOutputInvalidException("finish.result " + reason);
    }
}
