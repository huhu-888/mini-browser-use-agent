package com.minibrowser.server.m3.client;
// M2 读不出 JPEG 尺寸时整个字段不下发，这里就收到 null ——调用方遇到 null 必须跳过、不许当 0 用（0 字节 / 0 宽会被前端当真渲染）。
public record SnapshotRefInfo(String key, String url, long capturedAt, Long sizeBytes, Integer width, Integer height) {
    public SnapshotRefInfo(String key, String url, long capturedAt) { this(key, url, capturedAt, null, null, null); }
}
