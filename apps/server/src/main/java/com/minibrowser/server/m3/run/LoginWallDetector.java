package com.minibrowser.server.m3.run;

import com.minibrowser.server.m3.client.ObservationInfo;

import java.net.URI;
import java.util.regex.Pattern;

/** 上报会影响项目内其他任务的 Profile 状态。仅同源、信号相互印证时判定登录墙。 */
final class LoginWallDetector {
    private static final Pattern LOGIN_PATH = Pattern.compile(
            "(?i)/(?:log[-_]?in|sign[-_]?in|登录)(?:[./;]|$)");
    private static final Pattern LOGIN = Pattern.compile(
            "(?i)登录|登入|\\b(?:sign|log)[ -]?in\\b");
    private static final Pattern LOGOUT = Pattern.compile(
            "(?i)退出登录|注销|\\b(?:sign|log)[ -]?out\\b");
    private static final Pattern EXPIRED = Pattern.compile(
            "(?i)请重新登[录入]|登录(?:状态|态)?已?(?:过期|失效)|session (?:has )?expired|sign in again");

    private LoginWallDetector() {}

    static boolean detected(String site, ObservationInfo page) {
        if (site == null || site.isBlank() || page.url() == null) return false;
        URI origin;
        URI url;
        try {
            String value = site.trim();
            origin = URI.create(value.contains("://") ? value : "https://" + value);
            url = URI.create(page.url());
        } catch (IllegalArgumentException ignored) {
            return false;
        }
        if (origin.getHost() == null || !origin.getHost().equalsIgnoreCase(url.getHost())
                || !("https".equalsIgnoreCase(origin.getScheme()) || "http".equalsIgnoreCase(origin.getScheme()))
                || !origin.getScheme().equalsIgnoreCase(url.getScheme()) || port(origin) != port(url)) return false;

        String title = page.title() == null ? "" : page.title();
        boolean loginPath = LOGIN_PATH.matcher(url.getPath()).find();
        boolean loginTitle = LOGIN.matcher(title).find() && !LOGOUT.matcher(title).find();
        boolean password = false;
        boolean submit = false;
        for (var node : page.nodes()) {
            if (!node.enabled()) continue;
            String name = node.name() == null ? "" : node.name();
            if (LOGOUT.matcher(name).find()) return false;
            if ("password".equalsIgnoreCase(node.role())) password = true;
            if ("button".equalsIgnoreCase(node.role()) && LOGIN.matcher(name).find()) submit = true;
        }
        // 普通导航栏登录链接、修改密码表单以及单独的查询参数均不足以判定。
        boolean expired = page.visibleText() != null && EXPIRED.matcher(page.visibleText()).find();
        return (loginPath && (loginTitle || password || submit))
                || (password && (loginTitle || submit))
                || (expired && (submit || loginTitle || loginPath));
    }

    private static int port(URI uri) {
        if (uri.getPort() >= 0) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }
}
