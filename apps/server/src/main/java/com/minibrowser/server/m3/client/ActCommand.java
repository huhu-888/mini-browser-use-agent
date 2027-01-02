package com.minibrowser.server.m3.client;
import com.fasterxml.jackson.annotation.JsonInclude;

// 所有动作均需 observationId。可选项为 null 时省略，ref 只在当前观测内有效。
@JsonInclude(JsonInclude.Include.NON_NULL) public record ActCommand(String action, String observationId, Integer ref,
        ActTarget target, String text, String key, String optionValue, Integer deltaX, Integer deltaY, Integer ms, String url,
        Integer expectedVersion) {}
