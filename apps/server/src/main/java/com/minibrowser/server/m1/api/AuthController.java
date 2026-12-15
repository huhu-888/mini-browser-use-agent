package com.minibrowser.server.m1.api;

import com.minibrowser.server.contract.model.LoginRequest;
import com.minibrowser.server.contract.model.LoginResponse;
import com.minibrowser.server.contract.model.RegisterRequest;
import com.minibrowser.server.contract.model.UserSummary;
import com.minibrowser.server.m1.service.AuthService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * M1 认证接口（契约 C1）。
 *
 * <p>Controller 里**没有任何业务判断**：不查库、不比对密码、不构造 token，
 * 那些全在 {@link AuthService}。这里只做三件事：接参数、转调 Service、包装状态码。
 *
 * <p>入参出参一律用契约生成的 {@code com.minibrowser.server.contract.model.*}，
 * 不手写 DTO（COLLABORATION.md §4：类型从真源生成，禁止手写副本）。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    /**
     * 注册。成功 {@code 201}，body 只有 {@code UserSummary}，**不签发 token**。
     *
     * <p>契约要求注册后再调一次登录；前端据此切回登录模式并提示"注册成功，请登录"。
     */
    @PostMapping("/register")
    public ResponseEntity<UserSummary> register(@Valid @RequestBody RegisterRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(authService.register(request));
    }

    /** 登录。成功 {@code 200}，返回 token + tokenType + expiresIn + user。 */
    @PostMapping("/login")
    public LoginResponse login(@Valid @RequestBody LoginRequest request) {
        return authService.login(request);
    }

    /**
     * 当前登录用户，用于前端刷新页面后恢复登录态。
     *
     * <p>这条接口在 {@code SecurityConfig} 里单独要求认证（不是等全局收紧），
     * 所以走到这里时 {@code Jwt} 一定不为 null。
     */
    @GetMapping("/me")
    public UserSummary me(@AuthenticationPrincipal Jwt jwt) {
        return authService.me(subjectOf(jwt));
    }

    /**
     * 从 token 的 {@code sub} 取用户主键。
     *
     * <p>{@code sub} 是我们自己签的、一定是数字字符串；解析失败说明 token 是别处伪造的，
     * JWT 验签已经挡在前面，这里再抛就是真 bug，让它变成 500 比静默当成 0 更好。
     */
    static long subjectOf(Jwt jwt) {
        return Long.parseLong(jwt.getSubject());
    }
}
