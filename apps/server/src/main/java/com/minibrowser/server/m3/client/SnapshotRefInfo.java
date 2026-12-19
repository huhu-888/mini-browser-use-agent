package com.minibrowser.server.m3.client;

/**
 * 会话快照引用（M2 {@code SnapshotRef}）。
 *
 * @param key        对象存储 key
 * @param url        带签名的访问地址（短期有效）
 * @param capturedAt 截图采集时间（epoch 毫秒）
 */
public record SnapshotRefInfo(String key, String url, long capturedAt) {
}
