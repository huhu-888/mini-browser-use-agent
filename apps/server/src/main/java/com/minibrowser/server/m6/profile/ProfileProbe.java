package com.minibrowser.server.m6.profile;

/**
 * C5 验证 Profile 登录态的真实探测端口。
 *
 * <p>M6 自己不启动浏览器：探测通过 M2 创建一个短命会话、加载该 Profile 的
 * storageState、打开目标站点后看观察结果来判断是否已登录。把探测抽成接口是为了
 * 让 controller 测试可以替换掉真实会话，避免测试依赖 worker。
 */
public interface ProfileProbe {

    /** 探测判定结果，取值与契约 verifyProfile.result 一致。 */
    enum Outcome {
        LOGGED_IN,
        LOGIN_REQUIRED,
        UNKNOWN
    }

    /**
     * 对 Profile 的当前版本执行一次登录态探测。
     *
     * @param purpose M2 load 的用途：UNVERIFIED 用 {@code verify}，VALID 重新验证用 {@code run}
     */
    Outcome probe(String projectId, String profileId, String profileRef,
                  int version, String site, String purpose);
}
