package com.minibrowser.server.m3.client;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true) public record ObservationInfo(String observationId, String controlHolder,
        int controlVersion, String url, String title, ViewportInfo viewport, ScreenshotInfo screenshot, List<NodeInfo> nodes,
        Integer nodeTotal, Boolean truncated, DialogInfo dialog, long capturedAt, String visibleText,
        Boolean visibleTextTruncated, Integer visibleTextLength, String mainHeading) {
    public ObservationInfo { nodes = nodes == null ? List.of() : List.copyOf(nodes); }
    public ObservationInfo(String observationId, String controlHolder, int controlVersion, String url, String title,
                           ViewportInfo viewport, ScreenshotInfo screenshot, List<NodeInfo> nodes, Integer nodeTotal,
                           Boolean truncated, DialogInfo dialog, long capturedAt, String visibleText,
                           Boolean visibleTextTruncated, Integer visibleTextLength) {
        this(observationId, controlHolder, controlVersion, url, title, viewport, screenshot, nodes, nodeTotal,
                truncated, dialog, capturedAt, visibleText, visibleTextTruncated, visibleTextLength, null);
    }
    // 兼容旧服务端（不提供页面正文三字段）与旧调用方的 12 参构造。
    public ObservationInfo(String observationId, String controlHolder, int controlVersion, String url, String title,
                           ViewportInfo viewport, ScreenshotInfo screenshot, List<NodeInfo> nodes, Integer nodeTotal,
                           Boolean truncated, DialogInfo dialog, long capturedAt) {
        this(observationId, controlHolder, controlVersion, url, title, viewport, screenshot, nodes, nodeTotal,
                truncated, dialog, capturedAt, null, null, null);
    }
}
