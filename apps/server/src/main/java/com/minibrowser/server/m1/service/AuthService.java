package com.minibrowser.server.m1.service;

import com.minibrowser.server.contract.model.ErrorCode;
import com.minibrowser.server.contract.model.LoginRequest;
import com.minibrowser.server.contract.model.LoginResponse;
import com.minibrowser.server.contract.model.RegisterRequest;
import com.minibrowser.server.contract.model.UserSummary;
import com.minibrowser.server.m1.domain.UserEntity;
import com.minibrowser.server.m1.domain.UserRepository;
import com.minibrowser.server.m1.error.ProblemException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

/**
 * 注册与登录。
 *
 * <p><b>邮箱一律由服务端转小写</b>：契约 {@code UserSummary.email} 写明"统一小写存储"，
 * {@code LoginRequest.email} 写明"比对时服务端统一转小写"。前端也转只是体验优化，
 * 不能当成唯一保证——H2 与 PostgreSQL 的 VARCHAR 都区分大小写，服务端漏转就会出现
 * {@code Foo@x.com} 和 {@code foo@x.com} 两个账号，而唯一约束拦不住。
 *
 * <p><b>登录失败不区分"邮箱不存在"和"密码错"</b>：两者都返回 {@code 401 auth-invalid-credentials}。
 * 分开提示等于给了一个免费的账号枚举接口。
 */
@Service
public class AuthService {

    private static final int MAX_DISPLAY_NAME = 50;

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final TokenService tokenService;

    public AuthService(UserRepository userRepository,
                       PasswordEncoder passwordEncoder,
                       TokenService tokenService) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.tokenService = tokenService;
    }

    /**
     * 注册。成功只返回 {@code UserSummary}，<b>不签发 token</b>——契约要求注册完后
     * 再调一次登录，前端据此切回登录模式并提示"注册成功，请登录"。
     */
    @Transactional
    public UserSummary register(RegisterRequest request) {
        String email = normalizeEmail(request.getEmail());

        // 提前查重只是为了给出友好提示；真正的并发安全由 uq_users_email 唯一约束兜底
        if (userRepository.existsByEmail(email)) {
            throw new ProblemException(409, ErrorCode.AUTH_EMAIL_TAKEN, "该邮箱已注册，请直接登录");
        }

        UserEntity user = UserEntity.newUser();
        user.setEmail(email);
        user.setPasswordHash(passwordEncoder.encode(request.getPassword()));
        user.setDisplayName(normalizeDisplayName(request.getDisplayName()));

        try {
            userRepository.save(user);
        } catch (DataIntegrityViolationException ex) {
            // 两个请求同时通过上面的 existsByEmail，后插入的那个会撞唯一约束
            throw new ProblemException(409, ErrorCode.AUTH_EMAIL_TAKEN, "该邮箱已注册，请直接登录");
        }
        return toSummary(user);
    }

    /** 登录成功返回 token + 用户摘要；失败统一 {@code auth-invalid-credentials}。 */
    @Transactional(readOnly = true)
    public LoginResponse login(LoginRequest request) {
        String email = normalizeEmail(request.getEmail());
        UserEntity user = userRepository.findByEmail(email).orElse(null);

        // 短路求值：用户不存在时不会跑 BCrypt，比"密码错"快一个哈希的成本。
        // 已知差异，一期接受——真正要防的账号枚举已经在响应上统一（同样的 401、同样的 detail），
        // 靠这几十毫秒反推邮箱是否存在，成本高于收益。
        boolean passwordOk = user != null
                && passwordEncoder.matches(request.getPassword(), user.getPasswordHash());
        if (!passwordOk) {
            throw new ProblemException(401, ErrorCode.AUTH_INVALID_CREDENTIALS,
                    "邮箱或密码不正确");
        }

        TokenService.IssuedToken issued = tokenService.issue(user.getId());
        return new LoginResponse()
                .token(issued.token())
                .tokenType(LoginResponse.TokenTypeEnum.BEARER)
                .expiresIn(issued.expiresInSeconds())
                .user(toSummary(user));
    }

    /**
     * 当前登录用户。
     *
     * <p>token 有效但用户已被删除时返回 {@code 401 unauthenticated} 而不是 404：
     * 契约 {@code getCurrentUser} 只定义了 401 与 500，没有"用户不存在"这一档；
     * 对调用方来说，"这枚 token 代表的人已经不存在"就是身份失效，重新登录是唯一动作。
     */
    @Transactional(readOnly = true)
    public UserSummary me(long userId) {
        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> new ProblemException(401, ErrorCode.UNAUTHENTICATED,
                        "令牌对应的用户已不存在，请重新登录"));
        return toSummary(user);
    }

    private static String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    /** 昵称去首尾空格；空串按"没填"处理，落库为 NULL 而不是空字符串。 */
    private static String normalizeDisplayName(String displayName) {
        if (displayName == null) {
            return null;
        }
        String trimmed = displayName.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        // 契约 maxLength=50 已由 Bean Validation 拦，这里只做兜底截断，不制造第二种失败路径
        return trimmed.length() > MAX_DISPLAY_NAME ? trimmed.substring(0, MAX_DISPLAY_NAME) : trimmed;
    }

    private static UserSummary toSummary(UserEntity user) {
        return new UserSummary()
                .id(user.getId())
                .email(user.getEmail())
                .displayName(user.getDisplayName());
    }
}
