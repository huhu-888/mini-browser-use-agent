package com.minibrowser.server.m3.agent;
import java.util.*;

public record AgentAction(String action, Map<String, Object> args, String rationale, Map<String, Object> result,
                          String question, List<String> options) {
    public static final Set<String> ACTIONS = Set.of(
            "click", "type", "select", "scroll", "navigate", "wait", "extract", "ask_human", "finish");
    public static final Set<String> ACTUATING = Set.of("click", "type", "select", "scroll", "navigate", "wait");
    public AgentAction {
        args = args == null ? Collections.emptyMap() : Collections.unmodifiableMap(new LinkedHashMap<>(args));
        result = result == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(result));
        options = options == null ? List.of() : List.copyOf(options);
    }

    public boolean actuating() { return ACTUATING.contains(action); }
}
