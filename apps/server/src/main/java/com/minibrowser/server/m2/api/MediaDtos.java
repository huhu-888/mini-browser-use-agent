package com.minibrowser.server.m2.api;

/**
 * 换签接口的响应体。**只有这一个结构**，所以不单开一个 Dtos 大杂烩。
 *
 * <p>形状对着契约 {@code MediaUrl} 抄：{@code key} / {@code url} / {@code expiresAt}，
 * 三个都必填。多给字段会被生成出来的 TS 类型和别的语言版本对不上；少给一个，
 * 调用方就得自己猜过期时刻，而猜错的表现是"图片突然裂了"，最难查的那一类。
 */
public final class MediaDtos {

    private MediaDtos() {
    }

    /**
     * @param key       原样回显请求里的 key，省得调用方自己拼
     * @param url       新的预签名地址，形状与 {@code SnapshotRef.url} 一致，可直接给 {@code <img src>}
     * @param expiresAt 过期时刻，**Unix 秒**（契约写的就是 int64 秒，不是毫秒——
     *                  和 {@code capturedAt} 那种毫秒字段不同，混用会让前端算出 1970 年）
     */
    public record MediaUrl(String key, String url, long expiresAt) {
    }
}
