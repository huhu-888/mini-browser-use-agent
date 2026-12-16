package com.minibrowser.worker.storage;

/**
 * 兑换 {@code storageRef} 失败。<b>分类的唯一目的是告诉调用方「接下来该做什么」</b>，
 * 而不是把服务端的错误码原样运过来——原样运的话，调用方还是得写一遍这个 switch。
 *
 * <p><b>为什么失败原因要分到这么细</b>：{@code storageRef} 是一次性凭据，
 * 失败后"能不能重试"这个问题的答案在每种原因下都不同，而答错一次的代价是
 * 白白烧掉一张本来还能用的 ref：
 * <ul>
 *   <li>{@link Reason#REF_EXPIRED}：ref 超过 600 秒没被用，<b>换一张新的还能继续</b>；
 *       但如果把 {@code REF_CONSUMED} 也当成这个处理，就会在"其实已经成功过"的情况下重发。</li>
 *   <li>{@link Reason#REF_CONSUMED}：已经兑换过。<b>绝不重试</b>——重试只会再撞一次 410，
 *       而真正的动作是回去查"上一次兑换的结果去哪了"。</li>
 *   <li>{@link Reason#OUTCOME_UNKNOWN}：请求发出去了，响应没回来。<b>这是最危险的一档</b>，
 *       因为 ref 可能已经被消费掉了。此时任何重试都可能把"一次成功 + 一次失败"
 *       变成一个没人能解释的谜团，所以它必须和"请求根本没发出去"分开。</li>
 * </ul>
 *
 * <p>{@link Reason#TOKEN_NOT_CONFIGURED} 与 {@link Reason#TOKEN_REJECTED} 单独成组：
 * 它们说明的是<b>部署配置错</b>而不是某一张 ref 有问题。这一组一旦出现，
 * 本 worker 上的所有会话都会以同样方式失败，光重试某一单没有意义，得有人去看环境变量。
 */
public class StorageRefException extends RuntimeException {

    /** 失败原因。每个值对应调用方一个不同的动作，不要合并。 */
    public enum Reason {

        /** worker 侧没有 SERVICE_TOKEN。请求根本没发出去。 */
        TOKEN_NOT_CONFIGURED,

        /** 服务端拒绝了这张令牌（401）。请求已发出，ref 未被消费。 */
        TOKEN_REJECTED,

        /** ref 超过 600 秒有效期或被清理（410 storage-ref-expired）。换新的可以继续。 */
        REF_EXPIRED,

        /** ref 已经被兑换过（410 storage-ref-consumed）。重试无意义，要去查上一次的结果。 */
        REF_CONSUMED,

        /** ref 形状非法或它指向的密文不在了（400/410 storage-ref-invalid）。 */
        REF_INVALID,

        /** 服务端给的密文与响应里的 sha256 对不上。数据在传输或存储中坏了，必须留痕。 */
        INTEGRITY_MISMATCH,

        /** 连接都没建立起来（连接超时 / 拒绝连接）。请求没发出去，ref 一定没被消费。 */
        UNREACHABLE,

        /** 请求发出去了，但读响应超时或连接中断。<b>ref 可能已被消费，不能当失败重试。</b> */
        OUTCOME_UNKNOWN,

        /** 服务端 5xx。ref 大概率没被消费，但也不该由 worker 自作主张重试。 */
        SERVER_ERROR,

        /** 响应不符合契约（缺字段、Base64 非法、数值越界）。 */
        BAD_RESPONSE
    }

    private final Reason reason;

    public StorageRefException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public StorageRefException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }

    /**
     * 是不是"部署配置错了"，而不是某一单业务失败。
     *
     * <p>调用方应该据此上报/告警而不是给用户弹一个"稍后重试"——用户重试一百次也不会好。
     */
    public boolean isDeploymentProblem() {
        return reason == Reason.TOKEN_NOT_CONFIGURED || reason == Reason.TOKEN_REJECTED;
    }

    /**
     * ref 是否可能已经被消费掉。
     *
     * <p>{@code true} 时<b>不允许自动重试</b>：要么人工确认，要么换一张新 ref。
     * 这个判断之所以由异常给出而不是让调用方自己猜，是因为它取决于"请求有没有真的到达服务端"，
     * 而这个信息只有这一层知道。
     */
    public boolean refMayBeConsumed() {
        return reason == Reason.OUTCOME_UNKNOWN || reason == Reason.REF_CONSUMED;
    }
}
