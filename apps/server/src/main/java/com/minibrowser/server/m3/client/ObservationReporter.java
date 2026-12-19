package com.minibrowser.server.m3.client;

/**
 * Profile 观测结果上报客户端（M3 -> M6 {@code POST /api/profiles/{profileId}/observations}）。
 *
 * <p>这是 best-effort 遥测：不重试、不抛异常；失败仅记录 warn 日志并返回 {@code false}，
 * 不得影响会话主流程。
 */
public interface ObservationReporter {

    /**
     * 上报一次 Profile 观测结果。
     *
     * <p>请求体只包含且必须包含：profileVersion、result、runId、stepIndex、observedAt。
     *
     * @param profileId      Profile ID（非空）
     * @param profileVersion run 绑定的 Profile 版本，&gt;=1
     * @param result         LOGGED_IN / LOGIN_REQUIRED / UNKNOWN
     * @param runId          产生该观测的 runId（非空，最长 255）
     * @param stepIndex      步骤序号（&gt;=0）
     * @param observedAt     观测时间（epoch 毫秒）
     * @return 上游返回 2xx（含 200 与 202 重放）时为 {@code true}；未配置 service-token、参数不完整或上报失败时为 {@code false}
     */
    boolean report(String profileId, Integer profileVersion, String result, String runId, int stepIndex, long observedAt);
}
