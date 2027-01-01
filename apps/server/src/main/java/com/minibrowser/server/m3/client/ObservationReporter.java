package com.minibrowser.server.m3.client;
// 这是 best-effort 遥测：不重试、不抛异常；失败仅记录 warn 日志并返回 false， 不得影响会话主流程。
public interface ObservationReporter {
    // 请求体只包含且必须包含：profileVersion、result、runId、stepIndex、observedAt。
    boolean report(String profileId, Integer profileVersion, String result, String runId, int stepIndex, long observedAt);
}
