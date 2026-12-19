package com.minibrowser.server.m3.client;

/**
 * M2 媒体对象客户端（归 M3 使用的出站端口）：给已存在的对象换签一条新的预签名地址。
 *
 * <p>契约：{@code POST /api/media/{key}/re-sign}（tag 是 C4 产物，实现归 M2）。
 * 存证帧 / 回放帧的对象 key 是永久的，但 {@code GET /media/{key}} 的地址只有约 300 秒且不可续期，
 * 过期后只能调本接口拿一条新地址。{@code GET /artifacts/content} 需要 302 到对象存储时，
 * 由调用方先用本接口换签，再把返回的 {@code url} 作为 Location。
 */
public interface MediaClient {

    /**
     * 给一个已存在的对象换签新地址。
     *
     * @param projectId   项目 ID，作为 {@code X-Project-Id} 请求头发送（必填，决定对象归属校验）
     * @param bearerToken 调用方 JWT；裸 token 会自动补 {@code Bearer } 前缀，已带前缀则原样使用
     * @param key         对象 key（单段、不含斜杠，必须是服务端在响应里给过的 key，如 {@code snap-<sessionId>-<uuid>.jpg}）
     * @return 新的预签名地址（来自响应 {@code MediaUrl.url}），可直接作为 302 的 Location 或 {@code <img src>}
     * @throws M3ClientException 上游返回非 2xx（如 404 {@code media-not-found}、403 {@code project-mismatch}、
     *                           400 {@code invalid-argument}、401 {@code unauthenticated}），
     *                           上游 2xx 但响应不符合契约（502 {@code invalid-response}），
     *                           或网络层失败（status=0，{@code network-error}）
     * @throws IllegalArgumentException {@code projectId} 或 {@code key} 为空
     */
    String reSign(String projectId, String bearerToken, String key);
}
