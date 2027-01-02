package com.minibrowser.server.m3.run;
import com.minibrowser.server.m3.client.ObservationInfo;
import java.net.URI;
import java.util.regex.Pattern;

final class LoginWallDetector {
    private static final Pattern LOGIN_PATH = Pattern.compile("(?i)/(?:log[-_]?in|sign[-_]?in|登录)(?:[./;]|$)");
    private static final Pattern LOGIN = Pattern.compile("(?i)登录|登入|\\b(?:sign|log)[ -]?in\\b");
    // 退出登录/注销只是页面上的普通导航动作，不能作为登录墙的正向或负向证据。
    private static final Pattern LOGOUT = Pattern.compile(
            "(?i)注销登录|退出(?:当前)?(?:账号|帐号|账户)?登录|退出账号|退出帐号|退出账户|注销帐号|注销账号|登出|注销|\\b(?:sign|log)[ -]?(?:out|off)\\b");
    private static final Pattern EXPIRED = Pattern.compile("(?i)请重新登[录入]|登录(?:状态|态)?已?(?:过期|失效)|session (?:has )?expired|sign in again");
    private static final Pattern PASSWORD_CHANGE = Pattern.compile("(?i)旧密码|原密码|当前密码|新密码|确认密码|确认新密码"
                    + "|(?:修改|更改|变更|更新)[^，。,.!?;；\\s]{0,8}密码" + "|密码[^，。,.!?;；\\s]{0,8}(?:修改|更改|变更|更新)"
                    + "|\\b(?:change|update|modify)[ -]?(?:your[ -])?password\\b" + "|\\bpassword[ -]?(?:change|update)\\b"
                    + "|\\b(?:old|current|new|confirm|re-?enter)[ -]?password\\b");
    private static final Pattern NEW_PASSWORD_FIELD = Pattern.compile("(?i)新密码|确认密码|\\b(?:new|confirm)[ -]?password\\b");
    private static final Pattern PASSWORD_RESET = Pattern.compile("(?i)重置(?:登录)?密码|重新设置(?:登录)?密码|设置(?:新|登录)?密码"
                    + "|\\b(?:reset|set)[ -]?(?:your[ -])?(?:new[ -])?password\\b" + "|\\bpassword[ -]?(?:reset|setup|recovery)\\b");
    // “忘记密码/找回密码”是登录页常见入口文案，标题里出现时只作为弱 reset 语境：不能压过明确的登录表单证据，只在没有登录表单证据时排除登录墙。
    private static final Pattern FORGOT_PASSWORD = Pattern.compile("(?i)忘记(?:登录|登陆)?密码|找回(?:登录|登陆)?密码|\\bforgot(?:ten)?[ -]?password\\b");
    private static final Pattern PASSWORD_MANAGEMENT_PATH = Pattern.compile(
            "(?i)/(?:forgot|reset|change|update|modify|set|edit|new)[-_]?(?:login[-_]?)?(?:password|pwd)"
                    + "|/(?:password|pwd)/(?:reset|change|forgot|update|edit|settings?)"
                    + "|/(?:account|accounts|user|users|profile|profiles|security|settings?)"
                    + "/(?:password|login[-_]?password|security|change[-_]?password|reset[-_]?password)");
    private static final Pattern ACCOUNT_SECURITY = Pattern.compile("(?i)账号安全|帐户安全|账户安全|安全设置|安全中心|账号设置|账户设置|帐户设置"
                    + "|\\baccount (?:security|settings)\\b|\\bsecurity (?:settings|center)\\b");
    private static final Pattern PASSWORD_ACTION = Pattern.compile("(?i)修改|更改|变更|更新|重置|找回|设置"
                    + "|\\b(?:change|reset|update|modify|forgot|recover|set)\\b");
    private LoginWallDetector() {}
    static boolean detected(String site, ObservationInfo page) {
        if (site == null || site.isBlank() || page.url() == null) return false;
        URI origin;
        URI url;
        try {
            String value = site.trim();
            origin = URI.create(value.contains("://") ? value : "https://" + value);
            url = URI.create(page.url());
        } catch (IllegalArgumentException ignored) { return false; }
        if (origin.getHost() == null || !origin.getHost().equalsIgnoreCase(url.getHost())
                || !("https".equalsIgnoreCase(origin.getScheme()) || "http".equalsIgnoreCase(origin.getScheme()))
                || !origin.getScheme().equalsIgnoreCase(url.getScheme()) || port(origin) != port(url)) return false;
        String viewportTitle = page.title() == null ? "" : page.title();
        // 标题里的“退出登录/注销”既不是登录标题，也不能用来否定真正的登录页。
        String title = LOGOUT.matcher(viewportTitle).replaceAll(" ");
        String path = url.getPath() == null ? "" : url.getPath();
        String visibleText = page.visibleText() == null ? "" : page.visibleText();
        boolean loginPath = LOGIN_PATH.matcher(path).find();
        // 先剥离改密/重置/账号安全/忘记密码短语再判断登录标题，避免把“修改登录密码/重置密码/设置登录密码”里的“登录”误当登录标题证据。
        String loginTitleText = PASSWORD_CHANGE.matcher(title).replaceAll(" ");
        loginTitleText = PASSWORD_RESET.matcher(loginTitleText).replaceAll(" ");
        loginTitleText = ACCOUNT_SECURITY.matcher(loginTitleText).replaceAll(" ");
        loginTitleText = FORGOT_PASSWORD.matcher(loginTitleText).replaceAll(" ");
        boolean loginTitle = LOGIN.matcher(loginTitleText).find(), password = false, submit = false;
        int passwordFields = 0;
        // 安全中心可能原地显示重新登录表单，标题和路径只能用于辅助判断。
        boolean securityContext = ACCOUNT_SECURITY.matcher(title).find() || PASSWORD_MANAGEMENT_PATH.matcher(path).find();
        // 这类辅助入口不能掩盖真正的登录表单；只有在缺少真正登录提交按钮时才作为排除证据。
        boolean weakResetContext = PASSWORD_CHANGE.matcher(title).find() || PASSWORD_RESET.matcher(title).find()
                || FORGOT_PASSWORD.matcher(title).find();
        if (page.nodes() != null) {
            for (var node : page.nodes()) {
                if (!node.enabled()) continue;
                String role = node.role() == null ? "" : node.role();
                String name = node.name() == null ? "" : node.name();
                boolean passwordField = "password".equalsIgnoreCase(role);
                boolean button = "button".equalsIgnoreCase(role), textbox = "textbox".equalsIgnoreCase(role);
                if (passwordField) {
                    if (NEW_PASSWORD_FIELD.matcher(name).find() || PASSWORD_RESET.matcher(name).find()) return false;
                    password = true;
                    passwordFields++;
                }
                // “退出登录/注销”可能包含“登录/注销”字样：不能把退出按钮误当登录提交，也不能因为页面带退出入口就否定整个登录墙。
                String nameWithoutLogout = LOGOUT.matcher(name).replaceAll(" ");
                if (button && LOGIN.matcher(nameWithoutLogout).find() && !PASSWORD_ACTION.matcher(name).find()) submit = true;
                if ((passwordField || textbox || button) && (PASSWORD_CHANGE.matcher(name).find()
                                || PASSWORD_RESET.matcher(name).find())) { weakResetContext = true; }
            }
        }
        // 旧密码+新密码、新密码+确认密码等成组密码框只出现在改密/重置密码表单。
        if (passwordFields >= 2) return false;
        boolean expired = EXPIRED.matcher(visibleText).find();
        if (securityContext && !(password && submit && (loginTitle || loginPath || expired))) return false;
        boolean loginFormEvidence = (loginPath && (loginTitle || password || submit)) || (password && (loginTitle || submit));
        // 存在弱 reset 语境但没有真正的登录提交按钮（登录提交已排除改密/重置动作按钮）时，
        // 按改密/重置/找回流程排除：例如挂在 /login/forgot 下的邮箱找回步骤即使带登录标题、
        // 登录页带“修改密码/重置密码/Reset password”辅助按钮，也不会仅凭 path+title 误判。
        // 有真正登录提交按钮时仍按登录表单证据判定。
        if (weakResetContext && !submit) return false;
        // 整页 visibleText 只用于过期提示检测，不做改密/重置关键词裸匹配。
        return loginFormEvidence || (expired && (submit || loginTitle || loginPath));
    }
    private static int port(URI uri) {
        if (uri.getPort() >= 0) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }
}
