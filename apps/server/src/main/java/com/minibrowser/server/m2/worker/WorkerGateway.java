package com.minibrowser.server.m2.worker;

import java.util.List;

/**
 * server 与 browser-worker 之间的唯一通道。
 *
 * <p>为什么抽一个接口：D5 阶段 worker 只有内存骨架，Week2 要换成真 Playwright 实现。
 * 如果 Service 里直接 {@code RestTemplate.postForObject(...)}，换实现那天要改 Service，
 * 而 Service 里有状态机——改状态机是这套代码里最贵的操作。接口把"怎么调"隔离出去，
 * 状态机不知道对面是 HTTP 还是进程内调用。
 *
 * <p>约定：本接口的实现**不许吞异常**。worker 挂了要抛 {@link WorkerUnavailableException}，
 * 让 Service 决定是转 503 还是把会话标 FAILED——那是业务判断，不是连接层能决定的。
 */
public interface WorkerGateway {

    /**
     * 起一个浏览器进程并返回 worker 标识。
     *
     * @param sessionId  会话 id，worker 用它做自己的 key，必须全局唯一
     * @param width      视口宽（CSS 像素）
     * @param height     视口高（CSS 像素）
     * @param storageRef C5 签发的一次性登录态凭据；<b>null 表示匿名会话</b>。
     *                   非空时 worker 会先兑换再注入 {@code storageState}，
     *                   兑换失败按启动失败处理（抛 {@link WorkerUnavailableException}），
     *                   不会退化成匿名浏览器——静默降级会让"已登录"这个前提凭空消失。
     *                   本参数只往下传一次，**不得进日志、不得进响应**。
     */
    WorkerHandle start(String sessionId, int width, int height, String storageRef);

    /** 关掉浏览器进程。幂等：会话已经不在 worker 上时不得抛错。 */
    void stop(String sessionId);

    /** worker 上这个会话是否还活着。用于"server 认为 READY 但 worker 已经没了"的核对。 */
    boolean isAlive(String sessionId);

    /**
     * 取一次观察：可交互节点表 + 一张 JPEG。
     *
     * <p>为什么把截图塞进同一个调用，而不是复用已有的"单独取图"通道：
     * 分两次取，两次之间页面可能已经跳转，交出去的就是「图是 A 页、节点是 B 页」。
     * 调用方照着图点下去会点到 B 页的坐标，而日志上看不出任何异常。
     *
     * <p>截图**可能为 null**（页面 hidden、渲染超时）。契约里 screenshot 本来就是可空字段，
     * 不能因为没截到图就让整次观察失败。
     *
     * @param observationId 本次观察的 id。worker 用它把元素表存在页面上下文里，
     *                      后续 {@link #act} 的 ref 就凭它反查——所以这个 id 必须由
     *                      调用方生成后一起传下去，不能让 worker 自己编一个。
     */
    Capture capture(String sessionId, String observationId, int quality, int maxNodes);

    /**
     * 执行一个原子动作。
     *
     * <p>**业务失败不抛异常**：元素找不到、点不动、超时都是 {@code ok=false} 的正常返回，
     * 由 Service 原样交给调用方（契约：200 + ok=false）。抛异常表达不了"执行了但没成功"，
     * 而这两件事对调用方的意义完全不同——一个该重新观察，一个该重试。
     *
     * @throws StaleObservationException observationId 不是 worker 记着的那一帧
     * @throws WorkerUnavailableException worker 上没有这个会话 / 调用失败
     */
    ActOutcome act(String sessionId, ActCommand cmd);

    /**
     * 只要一张当前帧的 JPEG，不要节点表。给 C4 的 {@code /snapshots} 用。
     *
     * <p>为什么不复用 {@link #capture}：存证帧不需要元素表，而多一次 evaluate
     * 就多一次"页面正在导航读不到"的失败机会。存证这件事只关心"这一刻长什么样"。
     *
     * @return 截图字节；取不到图时为 {@code null}（调用方按 503 处理，不是 500）
     */
    byte[] snapshot(String sessionId, int quality);

    /**
     * 执行一条**人工键鼠**（WS 上行 {@code input}）。
     *
     * <p>与 {@link #act} 的区别不只是"谁发起的"：{@code act} 等页面反应并回报
     * {@code ok / pageChanged}，因为调用方（M3/M6）要靠它判断下一步；人工输入**不等也不回报**，
     * 人的眼睛就是判据，画面本来就会在下一帧里出现。所以这里的契约只有"执行了/失败了"。
     *
     * @throws WorkerUnavailableException worker 上没有这个会话，或调用失败
     */
    void input(String sessionId, InputCommand cmd);

    /**
     * 从 worker 里那个活着的浏览器导出登录态，**拿到的是密文**。
     *
     * <p>为什么必须走这条：C5 的 {@code PUT /profiles/{profileId}/storage-ref} 要
     * AES-GCM 密文 + {@code keyVersion} + {@code sha256}，而密钥只注入 worker；
     * storageState 又只存在于那个 Chromium 进程里。所以"读明文并加密"只能发生在 worker 内，
     * server 这一层只做搬运，**不碰明文、不需要密钥**。
     *
     * @throws WorkerUnavailableException worker 上没有这个会话 / 调用失败 / 读不到 state
     */
    StorageState exportStorageState(String sessionId);

    /**
     * worker 导出的登录态密文，字段与契约 {@code UpdateStorageRefRequest} 的必填项同名，
     * 由调用方原样转给 C5，**server 不解密、不落库、不写日志**。
     *
     * @param cipher     密文经 base64 编码后的串（base64 解码后是 nonce || ciphertext || tag）
     * @param keyVersion 加密用的密钥版本，C5 存下来供下次兑换时选密钥
     * @param sha256     密文字节的 SHA-256（hex），C5 写入校验与兑换回显都用它
     */
    record StorageState(String cipher, int keyVersion, String sha256) {
    }

    record WorkerHandle(String workerId, String baseUrl) {
    }

    /**
     * 一条人工输入。形状与契约 {@code InputEventPayload} 一致——这一层是"给 worker 的输入"，
     * 但这里**故意不另立一套命名**：{@code act} 那层之所以要 {@code TargetSpec}，是因为
     * 契约的 {@code Target} 有三种定位方式而 worker 只需要一种；而人工键鼠没有这种压缩，
     * 换一套名字只会让"契约字段"和"worker 字段"多一次翻译、多一处能对不上的地方。
     *
     * @param kind    mouse / key / wheel / text
     * @param action  move / down / up / click / double / press / type / insert / scroll
     */
    record InputCommand(String kind, String action, Integer x, Integer y, String button,
                        Integer clickCount, String key, String text, List<String> modifiers,
                        Integer deltaX, Integer deltaY) {
    }

    record Bounds(int x, int y, int width, int height) {
    }

    record Node(int ref, String role, String name, String value, String htmlTag,
                Bounds bounds, boolean enabled, boolean focused, boolean inViewport) {
    }

    /**
     * @param jpeg      截图字节，null 表示这张没截到
     * @param shotWidth 截图的 CSS 像素宽，与 viewportWidth 一致（一期不做整页截图）
     * @param visibleText 页面渲染出来的可见文本，null 表示这一刻读不到；语义见 C2 契约
     */
    record Capture(String url, String title, int viewportWidth, int viewportHeight,
                   List<Node> nodes, int nodeTotal, boolean truncated,
                   String visibleText, boolean textTruncated, int textLength, String mainHeading,
                   byte[] jpeg, int shotWidth, int shotHeight) {
    }

    /**
     * 一个动作。字段是 worker 的输入形状，不是契约形状——两者的映射在
     * {@code HttpWorkerGateway} 里，这样契约改字段不会逼 worker 跟着改。
     */
    record ActCommand(String action, String observationId, Integer ref, TargetSpec target,
                      String text, String key, String optionValue,
                      Integer deltaX, Integer deltaY, Integer ms, String url) {
    }

    /** 三种定位方式，优先级 role+name > selector > 坐标（契约 {@code Target} 的原文）。 */
    record TargetSpec(String role, String name, Integer nth, String selector, Integer x, Integer y) {
    }

    /**
     * @param staleRef 指定了元素却没命中。已经是"执行过但没成"，不要再拿同一个 ref 重试
     */
    record ActOutcome(boolean ok, boolean pageChanged, boolean staleRef, String url,
                      String errorCode, String errorMessage) {
    }

    /** observationId 不是最新一帧。这不是失败，是"你得先重新观察"。 */
    class StaleObservationException extends RuntimeException {
        public StaleObservationException(String sessionId) {
            super("会话 " + sessionId + " 的 observationId 已过期");
        }
    }

    class WorkerUnavailableException extends RuntimeException {
        public WorkerUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }

        public WorkerUnavailableException(String message) {
            super(message);
        }
    }
}
