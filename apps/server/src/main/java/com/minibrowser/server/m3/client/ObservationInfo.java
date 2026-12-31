package com.minibrowser.server.m3.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * 一次观测结果（由 M2 {@code GET /api/sessions/{id}/observation} 的 {@code Observation} 扁平化而来）。
 *
 * @param observationId  观测 ID，该 ID 内节点 ref 有效；M2 每次 observe 生成新 observationId（旧 ID 失效）
 * @param controlHolder  当时控制权持有者（AGENT / HUMAN）
 * @param controlVersion 当时控制权版本号
 * @param url            当前页面地址
 * @param title          当前页面标题
 * @param viewport       视口尺寸（可空）
 * @param screenshot     截图引用 {key, url}（可空）
 * @param nodes          可交互节点列表（空列表表示暂无节点）
 * @param nodeTotal      节点总数（可空）
 * @param truncated      节点列表是否被截断（可空）
 * @param dialog         原生对话框（可空）
 * @param capturedAt     观测采集时间（epoch 毫秒）
 * @param visibleText    当前帧页面可见正文（可空；旧服务端缺字段时为 null）
 * @param visibleTextTruncated 上游页面正文是否被截断（可空）
 * @param visibleTextLength    上游页面正文截断前的字符数（可空）
 * @param mainHeading 可见一级标题，空串表示未找到，null 表示未提供或不可用
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ObservationInfo(
        String observationId,
        String controlHolder,
        int controlVersion,
        String url,
        String title,
        ViewportInfo viewport,
        ScreenshotInfo screenshot,
        List<NodeInfo> nodes,
        Integer nodeTotal,
        Boolean truncated,
        DialogInfo dialog,
        long capturedAt,
        String visibleText,
        Boolean visibleTextTruncated,
        Integer visibleTextLength,
        String mainHeading
) {

    public ObservationInfo {
        nodes = nodes == null ? List.of() : List.copyOf(nodes);
    }

    public ObservationInfo(String observationId, String controlHolder, int controlVersion, String url, String title,
                           ViewportInfo viewport, ScreenshotInfo screenshot, List<NodeInfo> nodes, Integer nodeTotal,
                           Boolean truncated, DialogInfo dialog, long capturedAt, String visibleText,
                           Boolean visibleTextTruncated, Integer visibleTextLength) {
        this(observationId, controlHolder, controlVersion, url, title, viewport, screenshot, nodes, nodeTotal,
                truncated, dialog, capturedAt, visibleText, visibleTextTruncated, visibleTextLength, null);
    }

    /** 兼容旧服务端（不提供页面正文三字段）与旧调用方的 12 参构造。 */
    public ObservationInfo(String observationId, String controlHolder, int controlVersion, String url, String title,
                           ViewportInfo viewport, ScreenshotInfo screenshot, List<NodeInfo> nodes, Integer nodeTotal,
                           Boolean truncated, DialogInfo dialog, long capturedAt) {
        this(observationId, controlHolder, controlVersion, url, title, viewport, screenshot, nodes, nodeTotal,
                truncated, dialog, capturedAt, null, null, null);
    }
}
