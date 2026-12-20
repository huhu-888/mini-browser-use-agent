package com.minibrowser.server.m3.client;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 行为动作的定位目标：优先使用 {@code ref}；需要额外定位时使用 target 中的 role/name/nth/selector 或坐标。
 * 为 null 的字段不会出现在请求体中。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ActTarget(
        String role,
        String name,
        Integer nth,
        String selector,
        Integer x,
        Integer y
) {
}
