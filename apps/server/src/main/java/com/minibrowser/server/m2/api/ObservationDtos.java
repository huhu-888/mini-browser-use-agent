package com.minibrowser.server.m2.api;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * C2 观察的对外结构，字段顺序与 {@code openapi/v0.1.json} 的 {@code Observation} 一致。
 *
 * <p>**必填字段用基本类型**（{@code ref}、{@code enabled}、{@code capturedAt}），
 * 这是故意的：包装类型一旦忘了赋值就变成 null，而 {@code @JsonInclude(NON_NULL)} 会把字段
 * 整个吞掉——客户端看到的是"字段缺失"，报的错却是"缺少必填字段"，排查方向全歪。
 * 用基本类型，编译器会替我盯着。
 *
 * <p>**可选字段用包装类型**，且真的可能为 null（{@code screenshot}、{@code dialog}）：
 * 这两个的 null 是**有语义的**——"这张没截到"和"没有阻塞弹窗"，不是"忘了填"。
 * 契约里它们本来就写着 nullable。
 */
public final class ObservationDtos {

    private ObservationDtos() {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Observation(
            String observationId,
            String sessionId,
            String status,
            SessionDtos.Control control,
            String url,
            String title,
            SessionDtos.Viewport viewport,
            Screenshot screenshot,
            List<Node> nodes,
            Integer nodeTotal,
            Boolean truncated,
            String visibleText,
            Boolean visibleTextTruncated,
            Integer visibleTextLength,
            String mainHeading,
            DialogInfo dialog,
            long capturedAt) {
    }

    /**
     * 截图。{@code key} 是对象的稳定标识，{@code url} 是 5 分钟有效的读取地址。
     *
     * <p>两者都给是有意的：{@code key} 能进日志、能进 M3 的事件轨迹做回查，
     * 但它**不是证据**（24h 就清）；{@code url} 能直接塞进 {@code <img src>}，但会过期。
     * 只给其中一个，总有一类用法要自己拼。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Screenshot(
            String key,
            String url,
            Integer expiresInSeconds,
            int width,
            int height,
            String format,
            long capturedAt) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Node(
            int ref,
            String role,
            String name,
            String value,
            String htmlTag,
            Bounds bounds,
            boolean enabled,
            boolean focused,
            boolean inViewport) {
    }

    public record Bounds(int x, int y, int width, int height) {
    }

    /*
     * 页面可见文本（Observation.visibleText / visibleTextTruncated / visibleTextLength）的语义：
     *
     * 为什么要它：nodes 只描述"能点什么"。2026-12-24 实测，agent 被要求"抄一句页面正文"时，
     * 八步里 prompt 一直是 700~930 token、零新增信息，最后步数耗尽——因为答案不是任何一个
     * 可交互元素。凡是"读内容/做汇总/判断页面写了什么"的任务，没有这个字段就必然失败，
     * 与站点、语言、是否反爬都无关。
     *
     * null 与空串的区别：null = 这一刻读不到（导航中、页面被冻结），空串 = 读到了但页面确实
     * 没有文字。调用方据此决定"重试"还是"这页真没内容"。
     *
     * 截断约定：超过 PageProbe.MAX_TEXT_CHARS（10000 字符）会被硬切，truncated=true、
     * length 给出完整长度。按字符硬切，不做段落挑选——服务端一旦开始筛内容，
     * 就等于替模型判断哪段重要。
     */

    /**
     * 页面阻塞态。一期**永远为 null**——Playwright 的 dialog 是阻塞式的，
     * 需要挂 handler 才能继续，而挂 handler 就得决定"由谁应答"。那是个产品决策
     * （自动 confirm 掉？还是交给人？），M2 没有资格替 M3 定，所以先不接。
     * 字段留着，Week2 接上时不用改契约。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DialogInfo(String kind, String message) {
    }
}
