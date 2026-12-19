package com.minibrowser.server.m3.client;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 会话行为动作请求（M2 {@code ActRequest}）。
 *
 * <p>action 取值：click / type / key / scroll / select / hover / navigate / wait。
 * 所有为 null 的字段序列化时不会发送（对应 M2 {@code @JsonInclude(NON_NULL)}）。
 *
 * @param action         动作类型（必填）
 * @param observationId  观测 ID；目标动作（click/type/...）必填，对应版本用于过期检测
 * @param ref            observation 内节点引用序号（按 ref 定位时填写）
 * @param target         高级定位目标（按 role/name/nth/selector/坐标定位时填写，可空）
 * @param text           type 动作要输入的文字
 * @param key            key 动作的按键名（如 Enter、Escape）
 * @param optionValue    select 动作要选择的选项值
 * @param deltaX         scroll 动作水平滚动量
 * @param deltaY         scroll 动作垂直滚动量
 * @param ms             wait 动作等待毫秒数
 * @param url            navigate 动作目标地址
 * @param expectedVersion 期望的会话控制权版本（可选）
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ActCommand(
        String action,
        String observationId,
        Integer ref,
        ActTarget target,
        String text,
        String key,
        String optionValue,
        Integer deltaX,
        Integer deltaY,
        Integer ms,
        String url,
        Integer expectedVersion
) {
}
