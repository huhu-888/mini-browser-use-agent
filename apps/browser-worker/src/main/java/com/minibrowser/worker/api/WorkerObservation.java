package com.minibrowser.worker.api;

import com.minibrowser.worker.service.BrowserSessionService;
import com.minibrowser.worker.service.PageProbe;

import java.util.Base64;
import java.util.List;

/**
 * worker 交给 server 的观察结果。**这是内部结构，不是 C2 契约**——
 * 字段名故意和契约里的 {@code Observation} 不完全一样（这里坐标是扁平的 x/y/w/h，
 * 契约里是嵌套的 bounds），免得哪天有人看见长得像就直接把这个类当 DTO 对外返回。
 *
 * <p>截图用 base64 挂在同一个 JSON 里，而不是让 server 再发一次请求去取 JPEG：
 * 两次请求之间页面可能已经变了，交出去的就是"图是这一帧、节点是另一帧"。
 * 一次请求里带上，至少能保证两者出自同一瞬间。多花的编码开销是 33%，
 * 一张 70% 质量的 720p JPEG 约 60KB，多 20KB 换一致性，值。
 */
public record WorkerObservation(String url,
                                String title,
                                Viewport viewport,
                                int nodeTotal,
                                boolean truncated,
                                List<Node> nodes,
                                String visibleText,
                                boolean textTruncated,
                                int textLength,
                                String mainHeading,
                                Shot screenshot) {

    public record Viewport(int width, int height) {
    }

    public record Bounds(int x, int y, int width, int height) {
    }

    public record Node(int ref, String role, String name, String value, String htmlTag,
                       Bounds bounds, boolean enabled, boolean focused, boolean inViewport) {
    }

    /** screenshot 为 null 表示这次没截到图，不是"截了一张空图"。 */
    public record Shot(int width, int height, String format, String base64) {
    }

    public static WorkerObservation from(BrowserSessionService.Snapshot snap) {
        PageProbe.Probe p = snap.probe();
        List<Node> nodes = p.nodes().stream()
                .map(n -> new Node(n.ref(), n.role(), n.name(), n.value(), n.htmlTag(),
                        new Bounds(n.x(), n.y(), n.w(), n.h()),
                        n.enabled(), n.focused(), n.inViewport()))
                .toList();
        Shot shot = snap.jpeg() == null || snap.jpeg().length == 0
                ? null
                : new Shot(p.viewportWidth(), p.viewportHeight(), "jpeg",
                           Base64.getEncoder().encodeToString(snap.jpeg()));
        return new WorkerObservation(p.url(), p.title(),
                new Viewport(p.viewportWidth(), p.viewportHeight()),
                p.nodeTotal(), p.truncated(), nodes,
                p.visibleText(), p.textTruncated(), p.textLength(), p.mainHeading(), shot);
    }
}
