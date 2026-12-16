package com.minibrowser.server.m3.client;

/**
 * 读取 Profile 元数据的跨模块客户端（M3 -> M6）。
 */
public interface ProfileClient {

    /**
     * 查询 Profile 元数据：{@code GET /api/profiles/{profileId}}。
     *
     * @param projectId   项目 ID，作为 {@code X-Project-Id} 头发送（必填）
     * @param bearerToken 用户原始 JWT（不带 {@code Bearer } 前缀；如已带前缀也兼容），可为空
     * @param profileId   Profile ID（必填）
     * @return Profile 元数据
     * @throws M3ClientException 上游非 2xx（保留 status 与 problem code）、网络异常（status=0）或坏响应
     */
    ProfileInfo getProfile(String projectId, String bearerToken, String profileId);
}
