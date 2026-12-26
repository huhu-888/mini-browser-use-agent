package com.minibrowser.server.m6.profile;

import com.minibrowser.server.m2.api.ActDtos;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.api.ObservationDtos;
import com.minibrowser.server.m2.api.SessionDtos;
import com.minibrowser.server.m2.service.SessionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 通过 M2 会话真实探测 Profile 登录态的默认实现。
 *
 * <p>流程：
 * <ol>
 *   <li>创建一次性的 M2 会话（带 profileRef、purpose、allowedDomains=[站点 host]，关闭录像）；</li>
 *   <li>用动作通道 navigate 打开 Profile 的站点；</li>
 *   <li>轮询 observe，读取最终 URL / 标题 / 可访问性节点 / 页面可见正文；</li>
 *   <li>按密码框、登录页 URL/标题、登录/退出文案（含正文）等信号判定登录态；</li>
 *   <li>无论成功失败都在 finally 里 stop 会话。</li>
 * </ol>
 *
 * <p>探测失败（worker 不可用、导航被拦、页面始终空白等）返回 UNKNOWN，调用方据此
 * 不改变 Profile 状态；这样验证接口不会因为环境问题把用户的登录态误标成失效。
 *
 * <p>判定是启发式的，必然有误判边界：公开首页/错误页可能被当成 LOGGED_IN，所以宁可
 * 在页面不稳定或没有把握时返回 UNKNOWN（不改状态、不写 lastVerifiedAt）。强信号
 * （密码框、登录路径/标题）优先于“退出”文案，避免登录页上出现无关的“退出”字样时
 * 被反判成已登录。
 */
@Component
public class M2ProfileProbe implements ProfileProbe {

    private static final Logger log = LoggerFactory.getLogger(M2ProfileProbe.class);

    private static final Pattern LOGIN_PATH = Pattern.compile(
            "/(login|log-in|signin|sign-in|sign_in|auth|sso|passport|account/login|accounts/login|user/login)"
                    + "(/|$|\\.|\\?|#)");

    private static final List<String> LOGIN_TITLE_WORDS = List.of(
            "登录", "登入", "login", "sign in", "log in", "ログイン", "로그인");
    private static final List<String> LOGIN_TEXT_WORDS = List.of(
            "登录", "登入", "sign in", "log in", "login", "ログイン", "로그인");
    private static final List<String> LOGOUT_WORDS = List.of(
            "退出登录", "退出账号", "注销", "sign out", "log out", "logout");
    private static final List<String> PASSWORD_WORDS = List.of("密码", "password", "passcode");

    private final SessionService sessions;
    private final long pollIntervalMs;
    private final long maxWaitMs;

    public M2ProfileProbe(
            SessionService sessions,
            @Value("${app.m6.verify.poll-interval-ms:400}") long pollIntervalMs,
            @Value("${app.m6.verify.max-wait-ms:12000}") long maxWaitMs) {
        this.sessions = sessions;
        this.pollIntervalMs = Math.max(100L, pollIntervalMs);
        this.maxWaitMs = Math.max(this.pollIntervalMs, maxWaitMs);
    }

    @Override
    public Outcome probe(String projectId, String profileId, String profileRef,
                         int version, String site, String purpose) {
        String targetUrl = normalizeSite(site);
        if (targetUrl == null) {
            return Outcome.UNKNOWN;
        }
        String host = hostOf(targetUrl);
        if (host == null) {
            return Outcome.UNKNOWN;
        }

        String sessionId = null;
        try {
            SessionDtos.CreateRequest req = new SessionDtos.CreateRequest(
                    profileRef,
                    "m6-verify-" + profileId + "-v" + version,
                    purpose,
                    new SessionDtos.CreateRequest.Viewport(1280, 720),
                    allowedDomains(host),
                    new SessionDtos.CreateRequest.RecordingOptions(false, null, null),
                    900);
            SessionDtos.SessionResponse created = sessions.create(projectId, req);
            sessionId = created.sessionId();

            ObservationDtos.Observation before = sessions.observe(projectId, sessionId);
            int controlVersion = before.control() == null ? 0 : before.control().version();
            ActDtos.ActResult nav = sessions.act(projectId, sessionId,
                    new ActDtos.ActRequest(
                            "navigate", before.observationId(), null, null, null, null,
                            null, null, null, null, targetUrl, controlVersion));
            if (!nav.ok()) {
                log.info("M6 Profile {} v{} 探测导航失败: {}", profileId, version,
                        nav.error() == null ? "unknown" : nav.error().code());
                return Outcome.UNKNOWN;
            }

            ObservationDtos.Observation last = null;
            String prevSig = null;
            int stable = 0;
            boolean settled = false;
            long deadline = System.nanoTime() + maxWaitMs * 1_000_000L;
            while (System.nanoTime() < deadline) {
                sleep(pollIntervalMs);
                if (Thread.currentThread().isInterrupted()) {
                    return Outcome.UNKNOWN;
                }
                ObservationDtos.Observation cur = sessions.observe(projectId, sessionId);
                last = cur;
                if (!isLoadablePage(cur)) {
                    prevSig = null;
                    stable = 0;
                    continue;
                }
                String sig = signature(cur);
                if (sig.equals(prevSig)) {
                    stable++;
                    if (stable >= 2) {
                        settled = true;
                        break;
                    }
                } else {
                    prevSig = sig;
                    stable = 1;
                }
            }
            if (!settled) {
                log.info("M6 Profile {} v{} 探测页面在 {}ms 内未稳定，返回 UNKNOWN",
                        profileId, version, maxWaitMs);
                return Outcome.UNKNOWN;
            }
            return judge(last);
        } catch (ApiException e) {
            log.warn("M6 Profile {} v{} 探测失败（{} {}）: {}", profileId, version,
                    e.getStatus(), e.getCode(), e.getMessage());
            return Outcome.UNKNOWN;
        } catch (RuntimeException e) {
            log.warn("M6 Profile {} v{} 探测异常", profileId, version, e);
            return Outcome.UNKNOWN;
        } finally {
            if (sessionId != null) {
                try {
                    sessions.stop(projectId, sessionId);
                } catch (RuntimeException e) {
                    log.debug("M6 Profile {} 探测会话 {} 停止失败: {}", profileId, sessionId, e.toString());
                }
            }
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean isLoadablePage(ObservationDtos.Observation obs) {
        if (obs == null || obs.url() == null || obs.url().isBlank()) {
            return false;
        }
        String url = obs.url().toLowerCase(Locale.ROOT);
        if (url.contains("about:blank") || url.startsWith("chrome-error:")) {
            return false;
        }
        return true;
    }

    static String signature(ObservationDtos.Observation obs) {
        StringBuilder sig = new StringBuilder();
        sig.append(String.valueOf(obs.url())).append('\n')
                .append(String.valueOf(obs.title())).append('\n');
        List<ObservationDtos.Node> nodes = obs.nodes() == null ? List.of() : obs.nodes();
        sig.append(nodes.size()).append('\n');
        for (ObservationDtos.Node node : nodes) {
            sig.append(String.valueOf(node.role())).append('\u001f')
                    .append(String.valueOf(node.name())).append('\u001f')
                    .append(String.valueOf(node.value())).append('\u001f')
                    .append(String.valueOf(node.htmlTag())).append('\n');
        }
        String visibleText = obs.visibleText();
        if (visibleText == null) {
            // null = 这一刻读不到；用独立标记与“读到但没字”的空串区分。
            sig.append("N\n");
        } else {
            sig.append('S').append(visibleText.length()).append(':')
                    .append(visibleText).append('\n');
        }
        sig.append(obs.visibleTextTruncated()).append('\u001f')
                .append(obs.visibleTextLength());
        return sig.toString();
    }

    private static Outcome judge(ObservationDtos.Observation obs) {
        if (!isLoadablePage(obs)) {
            return Outcome.UNKNOWN;
        }
        String title = obs.title() == null ? "" : obs.title().toLowerCase(Locale.ROOT);
        List<ObservationDtos.Node> nodes = obs.nodes() == null ? List.of() : obs.nodes();

        boolean passwordField = false;
        StringBuilder names = new StringBuilder();
        for (ObservationDtos.Node node : nodes) {
            String name = node.name() == null ? "" : node.name().toLowerCase(Locale.ROOT);
            String value = node.value() == null ? "" : node.value().toLowerCase(Locale.ROOT);
            String tag = node.htmlTag() == null ? "" : node.htmlTag().toLowerCase(Locale.ROOT);
            names.append(' ').append(name).append(' ').append(value);
            if ("input".equals(tag) && containsAny(name, PASSWORD_WORDS)) {
                passwordField = true;
            }
            if ("textbox".equalsIgnoreCase(node.role()) && containsAny(name, PASSWORD_WORDS)) {
                passwordField = true;
            }
        }
        String nodeText = names.toString();
        String visibleText = obs.visibleText() == null
                ? null
                : obs.visibleText().toLowerCase(Locale.ROOT);

        boolean loginUrl = isLoginPath(obs.url());
        boolean loginTitle = containsAny(title, LOGIN_TITLE_WORDS);
        if (loginUrl || loginTitle || passwordField) {
            return Outcome.LOGIN_REQUIRED;
        }
        if (containsAny(nodeText, LOGOUT_WORDS)
                || (visibleText != null && containsAny(visibleText, LOGOUT_WORDS))) {
            return Outcome.LOGGED_IN;
        }
        if (containsAny(nodeText, LOGIN_TEXT_WORDS)
                || (visibleText != null && containsAny(visibleText, LOGIN_TEXT_WORDS))) {
            return Outcome.LOGIN_REQUIRED;
        }
        // 兜底一律 UNKNOWN：看不出登录痕迹时，正确答案是「不知道」，不是「已登录」。
        //
        // 原来这里写的是「title 非空 / 节点非空 / 正文非空 → LOGGED_IN」，方向是反的。
        // 一个不需要登录的公开页必然满足「有标题、有内容」，于是必然被判成已登录：
        // 2026-12-26 实测 https://example.com 就落在这条上（title=Example Domain、
        // 1 个节点、正文 911 字），而它从没登录过任何账号。
        //
        // UNKNOWN 的落库口径由 M6 定：不改状态、不刷新 lastVerifiedAt
        // （见 ProfileStorageService.applyVerifyResult），调用方据此维持原状态，
        // 既不会误伤原本有效的 Profile，也不会把「没验证成功」伪造成「刚验证成功」。
        return Outcome.UNKNOWN;
    }

    private static boolean isLoginPath(String url) {
        String path;
        String fragment = null;
        try {
            URI uri = URI.create(url);
            path = uri.getPath();
            fragment = uri.getFragment();
        } catch (IllegalArgumentException e) {
            path = url;
        }
        if (matchesLoginPath(path)) {
            return true;
        }
        return fragment != null && matchesLoginPath(fragment.startsWith("/") ? fragment : "/" + fragment);
    }

    private static boolean matchesLoginPath(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.contains("callback") || lower.contains("oauth")) {
            return false;
        }
        return LOGIN_PATH.matcher(lower).find();
    }

    private static boolean containsAny(String text, List<String> words) {
        for (String word : words) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    static String normalizeSite(String site) {
        if (site == null || site.isBlank()) {
            return null;
        }
        String s = site.trim();
        if (!s.contains("://")) {
            s = "https://" + s;
        }
        try {
            URI uri = URI.create(s);
            String scheme = uri.getScheme();
            if (scheme == null
                    || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
                return null;
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                return null;
            }
            return s;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static String hostOf(String url) {
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            return host == null || host.isBlank() ? null : host.toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * 站点本身配了 www 前缀时，登录页/站点常见地会跳到裸域（或反过来），
     * 把裸域一并放进白名单，避免同一站点内部跳转被 allowedDomains 误拦。
     */
    private static List<String> allowedDomains(String host) {
        if (host.startsWith("www.") && host.length() > 4) {
            return List.of(host, host.substring(4));
        }
        return List.of(host);
    }
}
