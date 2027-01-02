package com.minibrowser.server.m3.client;
import com.fasterxml.jackson.annotation.JsonInclude;

// 为 null 的字段不会出现在请求体中。
@JsonInclude(JsonInclude.Include.NON_NULL) public record ActTarget(String role, String name, Integer nth, String selector,
        Integer x, Integer y) {}
