package com.minibrowser.server.m1.config;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;

/**
 * JWT 签发与验签（HS256 对称密钥）。
 *
 * <p><b>为什么必须显式声明 {@link JwtDecoder} Bean</b>：对称密钥只能这样配。
 * {@code spring.security.oauth2.resourceserver.jwt.*} 这组配置前缀只支持
 * {@code jwk-set-uri} / {@code issuer-uri} / {@code public-key-location}，
 * 没有任何一项能表达"一把共享的 HMAC 密钥"。不声明 Bean，resource server 启动时
 * 找不到 decoder 会直接失败。
 *
 * <p><b>为什么密钥长度要在这里硬校验</b>：HS256 的规范要求密钥不少于 256 bit（32 字节）。
 * 不足时 {@code SecretKeySpec} 本身不报错，问题要到第一次签发才以
 * {@code KeyLengthException} 的形式冒出来——那时已经在跑业务流量了。
 * 放在 Bean 构造期校验，配错就在启动那一刻失败，而不是等第一个用户登录。
 *
 * <p><b>为什么用 Nimbus 不用 jjwt</b>：{@code spring-security-oauth2-jose} 由
 * {@code spring-boot-starter-oauth2-resource-server} 传递引入，已经是 Spring Security
 * 官方支持的实现。再引 jjwt 等于同一件事装两套库，还多一个要跟版本的安全依赖。
 */
@Configuration
public class JwtConfig {

    /**
     * HS256 的最小密钥长度：256 bit。
     *
     * <p>不是"建议值"，是算法本身的硬约束。低于它，Nimbus 在签发时会抛
     * {@code KeyLengthException}，所以这里提前拦。
     */
    private static final int MIN_SECRET_BYTES = 32;

    /**
     * 仓库里曾经公开过的开发占位密钥前缀。该值已经进入版本历史，任何人都能用它伪造任意
     * 用户的 JWT；即使有人把它原样塞回 {@code JWT_SECRET}，也必须在启动时拒绝。
     */
    private static final String LEGACY_PLACEHOLDER_PREFIX = "dev-only-placeholder";

    /**
     * 从 {@code app.security.jwt-secret} 构造对称密钥。
     *
     * <p>密钥是"原样字节"，不做 base64 解码：配置里写什么就是什么。
     * 这样 {@code JWT_SECRET} 环境变量的值可以直接是人能读的字符串，
     * 部署时不需要先跑一遍编码。
     *
     * <p><b>没有默认密钥</b>：{@code application.yml} 写的是 {@code ${JWT_SECRET:}}，没有兜底值。
     * 未配置（空）、过短、或仍是旧的公开占位密钥时，在这里（Bean 构造期 = 启动期）立即抛
     * {@link IllegalStateException}，并在消息里点明要设置 {@code JWT_SECRET}。
     * 绝不能让应用带着一个仓库里公开的串启动并签发可被伪造的令牌。
     */
    @Bean
    public SecretKey jwtSecretKey(@Value("${app.security.jwt-secret:}") String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException(
                    "app.security.jwt-secret 未配置或为空白（环境变量 JWT_SECRET 为空）。"
                            + "请设置环境变量 JWT_SECRET 为不少于 " + MIN_SECRET_BYTES + " 字节的随机串；"
                            + "仓库不再提供默认签名密钥。");
        }
        if (secret.trim().startsWith(LEGACY_PLACEHOLDER_PREFIX)) {
            throw new IllegalStateException(
                    "app.security.jwt-secret 仍是仓库里公开过的开发占位密钥（" + LEGACY_PLACEHOLDER_PREFIX + "*），"
                            + "任何人都能伪造令牌。请设置环境变量 JWT_SECRET 为不少于 " + MIN_SECRET_BYTES
                            + " 字节的全新随机串。");
        }
        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(
                    "app.security.jwt-secret 只有 " + keyBytes.length + " 字节，HS256 要求至少 "
                            + MIN_SECRET_BYTES + " 字节。请设置环境变量 JWT_SECRET 为不少于 32 字节的随机串。");
        }
        return new SecretKeySpec(keyBytes, "HmacSHA256");
    }

    /**
     * 签发端。claims 只放 {@code sub} / {@code iat} / {@code exp}，不放角色、不放项目——
     * 项目归属一律由 {@code X-Project-Id} 请求头表达，token 里没有它（契约 C1）。
     */
    @Bean
    public JwtEncoder jwtEncoder(SecretKey jwtSecretKey) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(jwtSecretKey));
    }

    /**
     * 验签端。{@code exp} / {@code nbf} 由 resource server 自带的
     * {@code JwtTimestampValidator} 自动校验，这里不要重复写 claims 校验。
     */
    @Bean
    public JwtDecoder jwtDecoder(SecretKey jwtSecretKey) {
        return NimbusJwtDecoder.withSecretKey(jwtSecretKey)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
    }
}
