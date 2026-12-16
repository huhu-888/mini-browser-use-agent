package com.minibrowser.worker.storage;

/**
 * 登录态密文的加解密失败。
 *
 * <p>分类的唯一目的是<b>把"配置问题"和"数据问题"分开</b>——这两类失败的排查方向完全相反，
 * 混成一个"解密失败"会让人先去翻密文，而真实原因其实是这台 worker 少配了一个环境变量。
 */
public class ProfileCipherException extends RuntimeException {

    public enum Reason {

        /**
         * 手上这个 {@code keyVersion} 在这台 worker 上没有对应密钥。
         *
         * <p><b>这是部署问题，不是密文问题</b>：说明档案是用某个版本的密钥加密的，
         * 而这台机器只配了另外几个版本。重试一百次也不会好，得把缺的那把密钥配上。
         */
        KEY_VERSION_UNKNOWN,

        /**
         * 启动时密钥材料本身非法（不是 base64、解出来不是 32 字节）。
         *
         * <p>这一档在构造期就抛，让进程起不来：配错的密钥能启动、但要等到第一次
         * 恢复登录态时才炸，那时候已经有人在等结果了。
         */
        KEY_INVALID,

        /**
         * 密文长度不合法，连 nonce 都凑不齐。
         *
         * <p>正常路径下不可能出现：长度在写入时由本类的 {@code seal} 决定，
         * 出现即说明对象被截断或被别的东西覆盖过。
         */
        MALFORMED_CIPHER,

        /**
         * GCM 认证标签校验失败。
         *
         * <p>只有两种可能：<b>密文被改过</b>，或<b>用错了密钥版本</b>。
         * 前者是数据事故，后者是版本号记错——所以异常里要带上是哪个版本、哪把密钥试的。
         */
        TAG_MISMATCH
    }

    private final Reason reason;

    public ProfileCipherException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public ProfileCipherException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }

    /** 是不是"这台机器的配置不对"，而不是这份密文有问题。 */
    public boolean isDeploymentProblem() {
        return reason == Reason.KEY_VERSION_UNKNOWN || reason == Reason.KEY_INVALID;
    }
}
