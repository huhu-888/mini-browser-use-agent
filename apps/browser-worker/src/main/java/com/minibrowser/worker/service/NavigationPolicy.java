package com.minibrowser.worker.service;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 会话级导航白名单策略（C1 全链路拦截）。
 *
 * <p>规则与 server 的 {@code SessionService.domainAllowed} 完全一致：
 * <ul>
 *   <li>{@code null} 或空列表 = 不限（匿名/无限制会话，不装路由，行为与修复前一样）；</li>
 *   <li>列表非空 = 受限：条目 trim + 小写，去掉前导 {@code *.} 或 {@code .}，
 *       空条目丢弃；host 等于某条目或以 {@code "." + 条目} 结尾才放行；</li>
 *   <li>列表非空但没有任何有效条目（比如 server 的拒绝哨兵 {@code [" "]}）= 全部拒绝，
 *       绝不能退化成"不限"；</li>
 *   <li>受限会话只允许绝对地址的 http/https（大小写不敏感）。</li>
 * </ul>
 *
 * <p>这个类只做纯字符串/URI 判定，不依赖 Playwright，因此可以直接做单元测试；
 * 真正的拦截在 {@link BrowserSessionService} 的 context 级 route 与
 * {@link PageAction} / {@link BrowserSessionService#navigate} 的预检+落地二次校验。
 */
public final class NavigationPolicy {

    /** 不限会话：始终放行。 */
    private static final NavigationPolicy UNRESTRICTED =
            new NavigationPolicy(false, List.of());

    /** 受限但没有任何有效域名：全部拒绝。 */
    private static final NavigationPolicy DENY_ALL =
            new NavigationPolicy(true, List.of());

    private final boolean restricted;
    private final List<String> allowedDomains;

    private NavigationPolicy(boolean restricted, List<String> allowedDomains) {
        this.restricted = restricted;
        this.allowedDomains = allowedDomains;
    }

    /** 不限会话的策略实例（不装 route，不做任何拦截）。 */
    public static NavigationPolicy unrestricted() {
        return UNRESTRICTED;
    }

    /**
     * 从启动请求的 {@code allowedDomains} 构造策略。
     *
     * @param allowedDomains 可能为 null/空（不限）；非空时按契约做后缀匹配
     */
    public static NavigationPolicy from(List<String> allowedDomains) {
        if (allowedDomains == null || allowedDomains.isEmpty()) {
            return UNRESTRICTED;
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String raw : allowedDomains) {
            if (raw == null) {
                continue;
            }
            String d = raw.trim().toLowerCase(Locale.ROOT);
            if (d.startsWith("*.")) {
                d = d.substring(2);
            } else if (d.startsWith(".")) {
                d = d.substring(1);
            }
            if (d.isEmpty()) {
                continue;
            }
            normalized.add(d);
        }
        if (normalized.isEmpty()) {
            // 列表非空却没有任何有效条目（如哨兵 [" "]）：这是"全部拒绝"，不是"不限"。
            return DENY_ALL;
        }
        return new NavigationPolicy(true, List.copyOf(normalized));
    }

    /** 是否受限（true 时需要安装路由并做预检/落地检查）。 */
    public boolean isRestricted() {
        return restricted;
    }

    /** 归一化后的有效域名列表（不可变，仅用于观测/测试，不参与安全判定之外的事）。 */
    public List<String> allowedDomains() {
        return Collections.unmodifiableList(allowedDomains);
    }

    /**
     * 判断一个请求 URL 是否允许发出。
     *
     * @param rawUrl 完整 URL（Playwright {@code request.url()} 或动作入参）
     */
    public boolean isAllowed(String rawUrl) {
        if (!restricted) {
            return true;
        }
        String host = hostOf(rawUrl);
        return host != null && matchesHost(host);
    }

    /**
     * 判断页面最终落地 URL 是否可接受。
     *
     * <p>受限会话额外放行 worker 自己导航的精确 {@code about:blank}（例如越界后的重置页）；
     * 其它非 http/https 地址一律不接受。
     */
    public boolean isAllowedPageUrl(String rawUrl) {
        if (!restricted) {
            return true;
        }
        if ("about:blank".equals(rawUrl)) {
            return true;
        }
        return isAllowed(rawUrl);
    }

    /** host 是否命中白名单（大小写不敏感；不限会话恒为 true）。 */
    public boolean matchesHost(String host) {
        if (!restricted) {
            return true;
        }
        if (host == null || host.isBlank()) {
            return false;
        }
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) {
            // FQDN 末尾的点不改变主机身份；去掉后再匹配，避免 "example.com." 绕过。
            h = h.substring(0, h.length() - 1);
        }
        for (String d : allowedDomains) {
            // 那个 "." 是全部安全性所在：少了它 example.com 会放过 evilexample.com。
            if (h.equals(d) || h.endsWith("." + d)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 从 URL 里提取规范化 host（小写）。只有 scheme 为 http/https、host 非空时才返回非 null；
     * 其它协议、畸形 URL、null 一律返回 null。
     */
    public static String hostOf(String rawUrl) {
        if (rawUrl == null) {
            return null;
        }
        String text = rawUrl.trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            URI uri = new URI(text);
            String scheme = uri.getScheme();
            if (scheme == null
                    || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                return null;
            }
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return null;
            }
            return host.toLowerCase(Locale.ROOT);
        } catch (URISyntaxException e) {
            return null;
        }
    }

    @Override
    public String toString() {
        return restricted
                ? "NavigationPolicy[restricted, domains=" + allowedDomains + "]"
                : "NavigationPolicy[unrestricted]";
    }
}
