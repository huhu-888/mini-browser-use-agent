package com.minibrowser.server.m3.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 行为动作执行结果（由 M2 {@code ActResult} 扁平化而来）。
 *
 * <p>注意：HTTP 200 且 {@code ok == false} 表示业务层面的动作失败（如目标未找到、超时、导航被拦截），
 * 不是 HTTP 错误，不会抛异常；只有非 2xx 响应才抛 {@link M3ClientException}。
 *
 * @param ok            是否执行成功
 * @param action        实际执行的动作名
 * @param durationMs    执行耗时（毫秒）
 * @param pageChanged   页面是否发生变化（可空）
 * @param staleRef      是否因 ref 已过期而失败（可空）
 * @param url           动作完成后的页面地址
 * @param controlVersion 动作完成后的控制权版本（M2 返回 control 时才有值）
 * @param controlHolder  动作完成后的控制权持有者（M2 返回 control 时才有值）
 * @param errorCode     ok=false 时的错误码：TARGET_NOT_FOUND / TARGET_NOT_INTERACTABLE / TIMEOUT /
 *                      NAVIGATION_BLOCKED / EVALUATION_ERROR
 * @param errorMessage  ok=false 时的错误说明
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ActionOutcome(
        boolean ok,
        String action,
        Integer durationMs,
        Boolean pageChanged,
        Boolean staleRef,
        String url,
        Integer controlVersion,
        String controlHolder,
        String errorCode,
        String errorMessage
) {
}
