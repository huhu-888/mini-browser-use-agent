package com.minibrowser.server.m3.agent;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 模型一次决策解析后的动作（9 类闭合）。
 *
 * @param action    click|type|select|scroll|navigate|wait|extract|ask_human|finish
 * @param args      动作参数（已合并模型可能平铺在顶层的动作参数）
 * @param rationale 决策理由（可空）
 * @param result    finish 的结构化结果（可空）
 * @param question  ask_human 的问题（可空）
 * @param options   ask_human 的选项（可空列表）
 */
public record AgentAction(String action, Map<String, Object> args, String rationale, Map<String, Object> result,
                          String question, List<String> options) {

    /** 9 类模型动作。 */
    public static final Set<String> ACTIONS = Set.of(
            "click", "type", "select", "scroll", "navigate", "wait", "extract", "ask_human", "finish");

    /** 需要调用 M2 act 的动作（extract/ask_human/finish 不调 act）。 */
    public static final Set<String> ACTUATING = Set.of(
            "click", "type", "select", "scroll", "navigate", "wait");

    public AgentAction {
        args = args == null ? Collections.emptyMap() : Collections.unmodifiableMap(new LinkedHashMap<>(args));
        result = result == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(result));
        options = options == null ? List.of() : List.copyOf(options);
    }

    public boolean actuating() {
        return ACTUATING.contains(action);
    }
}
