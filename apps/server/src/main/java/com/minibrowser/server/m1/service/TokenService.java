package com.minibrowser.server.m1.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * 签发用户 JWT。
 *
 * <p><b>claims 只有 {@code sub} / {@code iat} / {@code exp}</b>：契约 C1 明文规定，
 * token 里不放角色、不放项目。项目归属一律由 {@code X-Project-Id} 请求头表达——
 * 放进去就要面对"用户切项目要不要换 token"这个问题，而一期没有这个概念。
 *
 * <p><b>为什么显式指定 {@link JwsHeader} 的算法</b>：{@code NimbusJwtEncoder} 默认按密钥
 * 推导算法，而 {@code ImmutableSecret} 的 JWK 没有 {@code alg} 字段，不指定就可能
 * 落到一个和 {@code JwtDecoder}（固定 HS256）不一致的算法上，表现为"签出来的 token
 * 自己验不过"。两处都写死 HS256，只有一种可能。
 */
@Service
public class TokenService {

    /** 契约 LoginResponse.tokenType 的唯一取值。 */
    public static final String TOKEN_TYPE = "Bearer";

    private final JwtEncoder jwtEncoder;
    private final long ttlSeconds;

    public TokenService(JwtEncoder jwtEncoder,
                        @Value("${app.security.token-ttl-seconds:7200}") long ttlSeconds) {
        this.jwtEncoder = jwtEncoder;
        this.ttlSeconds = ttlSeconds;
    }

    /**
     * 给用户签一枚 token。
     *
     * @param userId 用户主键，写进 {@code sub}
     */
    public IssuedToken issue(long userId) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .subject(Long.toString(userId))
                .issuedAt(now)
                .expiresAt(now.plusSeconds(ttlSeconds))
                .build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        String token = jwtEncoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new IssuedToken(token, ttlSeconds);
    }

    /** 签发结果：token 本体 + 有效期秒数（直接填进 LoginResponse.expiresIn）。 */
    public record IssuedToken(String token, long expiresInSeconds) {
    }
}
