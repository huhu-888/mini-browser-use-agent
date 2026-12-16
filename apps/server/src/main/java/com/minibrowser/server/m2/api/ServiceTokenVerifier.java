package com.minibrowser.server.m2.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 服务间接口的令牌校验（契约 {@code securitySchemes.serviceAuth}）。
 *
 * <p><b>为什么这个类不在 {@code SecurityConfig} 里</b>：那条过滤器链现在还是过渡态
 * （全放行），拆成"服务链 + 用户链"要等 M1 的 {@code JwtDecoder}、401/403 的
 * {@code problem+json} 处理器都就位，才好在同一天切换。把 redeem 单独挂在服务链上、
 * 而其余接口仍走过渡态，会造成"同一份配置里一半在收紧、一半没收紧"，
 * 排查时很难判断一次 401 是策略还是 bug。所以这一步只在端点内部校验，
 * 等鉴权 PR 落地时把这段逻辑挪进 {@code @Order(1)} 的服务链，行为不变。
 *
 * <p><b>为什么不解析令牌前缀</b>：契约把 {@code mbs_} 前缀明确为"仅用于日志识别，
 * 不参与分流"。按前缀分流会让"前缀写错但字面正确"的令牌被拒，也会让人误以为前缀有语义。
 * 整串比较、不解析、不做正则。
 *
 * <p><b>为什么用 {@link MessageDigest#isEqual} 而不是 {@code equals}</b>：{@code equals}
 * 在第一个不同的字节就返回，逐字节的耗时差足以让人把令牌一位一位试出来。
 * 这个接口的产出是登录态密文，把比较时间做成侧信道没有任何借口。
 */
@Component
public class ServiceTokenVerifier {

    private static final Logger log = LoggerFactory.getLogger(ServiceTokenVerifier.class);

    /** 契约规定的 header 名。**不是** {@code Authorization}，也不带 {@code Bearer} 前缀。 */
    public static final String HEADER = "X-Service-Token";

    private final byte[] expected;

    public ServiceTokenVerifier(@Value("${SERVICE_TOKEN:}") String configured) {
        this.expected = configured == null
                ? new byte[0]
                : configured.trim().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 校验令牌，不通过直接抛 {@link ApiException}。
     *
     * <p>未配置令牌时一律 500 {@code internal}，不是 401：那是部署漏了环境变量，
     * 属于服务端配置错误。返 401 会让运维去查"是不是 worker 的令牌填错了"，
     * 而真正的原因在 server 这一侧，这个误导会拖掉一整轮排查。
     */
    public void verify(String presented) {
        if (expected.length == 0) {
            log.error("SERVICE_TOKEN 未配置，服务间接口不可用");
            throw new ApiException(500, "internal",
                    "服务端未配置 SERVICE_TOKEN，服务间接口暂不可用。这是部署配置问题，不是调用方的问题");
        }
        if (presented == null || presented.isBlank()) {
            throw new ApiException(401, "unauthenticated",
                    "缺少 " + HEADER + " 请求头。本接口只接受服务令牌，用户 JWT 在这里一律无效");
        }
        byte[] actual = presented.trim().getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, actual)) {
            log.debug("服务令牌不匹配，长度 {} != {}", actual.length, expected.length);
            throw new ApiException(401, "unauthenticated",
                    HEADER + " 无效。本接口只接受服务令牌，用户 JWT 在这里一律无效");
        }
    }
}
