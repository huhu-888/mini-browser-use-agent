package com.minibrowser.worker.service;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link NavigationPolicy} 的纯策略测试：不启动 Chromium，覆盖白名单归一化、
 * 后缀匹配、前缀绕过、协议限制与"空名单不限 / 无有效条目全拒"的契约语义。
 */
class NavigationPolicyTest {

    private static NavigationPolicy policy(String... domains) {
        return NavigationPolicy.from(Arrays.asList(domains));
    }

    @Test
    @DisplayName("null 或空列表表示不限：不装路由、全部放行")
    void emptyListMeansUnrestricted() {
        NavigationPolicy none = NavigationPolicy.from(null);
        assertThat(none.isRestricted()).isFalse();
        assertThat(none.isAllowed("https://anything.example/x")).isTrue();
        assertThat(none.isAllowed("http://127.0.0.1:8080/")).isTrue();

        NavigationPolicy empty = NavigationPolicy.from(List.of());
        assertThat(empty.isRestricted()).isFalse();
        assertThat(empty.isAllowed("https://anything.example/x")).isTrue();
    }

    @Test
    @DisplayName("精确域名与子域名匹配，大小写与端口归一化")
    void exactAndSubdomainMatch() {
        NavigationPolicy p = policy("Example.COM");
        assertThat(p.isRestricted()).isTrue();
        assertThat(p.isAllowed("https://example.com/")).isTrue();
        assertThat(p.isAllowed("https://EXAMPLE.com/path?q=1")).isTrue();
        assertThat(p.isAllowed("http://sub.example.com/a")).isTrue();
        assertThat(p.isAllowed("http://a.b.example.com:8080/x")).isTrue();
        assertThat(p.allowedDomains()).containsExactly("example.com");
    }

    @Test
    @DisplayName("前缀绕过 evilexample.com 与后缀伪装 example.com.evil.com 都被拒绝")
    void prefixAndSuffixBypassRejected() {
        NavigationPolicy p = policy("example.com");
        assertThat(p.isAllowed("https://evilexample.com/")).isFalse();
        assertThat(p.isAllowed("https://notexample.com/")).isFalse();
        assertThat(p.isAllowed("https://example.com.evil.com/")).isFalse();
        assertThat(p.isAllowed("https://sub.example.com.evil.com/")).isFalse();
        assertThat(p.isAllowed("https://example.com-other.test/")).isFalse();
    }

    @Test
    @DisplayName("userinfo 技巧按真实 host 判定：example.com@evil.com 不放行")
    void userInfoTricksUseRealHost() {
        NavigationPolicy p = policy("example.com");
        assertThat(p.isAllowed("https://example.com@evil.com/")).isFalse();
        assertThat(p.isAllowed("https://evil.com/?next=https://example.com")).isFalse();
        assertThat(p.isAllowed("https://evil.com#https://example.com")).isFalse();
    }

    @Test
    @DisplayName("*.example.com 与 .example.com 归一化成 example.com，并按后缀匹配")
    void wildcardAndLeadingDotNormalized() {
        NavigationPolicy wildcard = policy("*.example.com");
        assertThat(wildcard.allowedDomains()).containsExactly("example.com");
        assertThat(wildcard.isAllowed("https://a.example.com/")).isTrue();
        assertThat(wildcard.isAllowed("https://example.com/")).isTrue();
        assertThat(wildcard.isAllowed("https://evilexample.com/")).isFalse();

        NavigationPolicy dotted = policy(" .Example.com ");
        assertThat(dotted.allowedDomains()).containsExactly("example.com");
        assertThat(dotted.isAllowed("https://sub.example.com/")).isTrue();
    }

    @Test
    @DisplayName("列表非空但没有任何有效条目（如哨兵 [\" \"]）时全部拒绝")
    void nonEmptyButNoValidEntryDeniesAll() {
        NavigationPolicy sentinel = policy(" ");
        assertThat(sentinel.isRestricted()).isTrue();
        assertThat(sentinel.allowedDomains()).isEmpty();
        assertThat(sentinel.isAllowed("https://example.com/")).isFalse();
        assertThat(sentinel.isAllowed("https://anything.test/")).isFalse();

        NavigationPolicy nullEntry = NavigationPolicy.from(Arrays.asList((String) null));
        assertThat(nullEntry.isRestricted()).isTrue();
        assertThat(nullEntry.isAllowed("https://example.com/")).isFalse();

        NavigationPolicy onlyStars = policy("*.");
        assertThat(onlyStars.isRestricted()).isTrue();
        assertThat(onlyStars.allowedDomains()).isEmpty();
        assertThat(onlyStars.isAllowed("https://example.com/")).isFalse();
    }

    @Test
    @DisplayName("白名单会话只允许 http/https，其它协议与畸形 URL 一律拒绝")
    void restrictedSessionAllowsOnlyHttpAndHttps() {
        NavigationPolicy p = policy("example.com");
        assertThat(p.isAllowed("http://example.com/")).isTrue();
        assertThat(p.isAllowed("https://example.com/")).isTrue();
        assertThat(p.isAllowed("ftp://example.com/file")).isFalse();
        assertThat(p.isAllowed("file:///etc/passwd")).isFalse();
        assertThat(p.isAllowed("javascript:alert(1)")).isFalse();
        assertThat(p.isAllowed("data:text/html,<h1>x</h1>")).isFalse();
        assertThat(p.isAllowed("ws://example.com/socket")).isFalse();
        assertThat(p.isAllowed("wss://example.com/socket")).isFalse();
        assertThat(p.isAllowed("about:blank")).isFalse();
        assertThat(p.isAllowed(null)).isFalse();
        assertThat(p.isAllowed("   ")).isFalse();
        assertThat(p.isAllowed("not a url")).isFalse();
        assertThat(p.isAllowed("//example.com/no-scheme")).isFalse();
        assertThat(p.isAllowed("http:///no-host")).isFalse();
    }

    @Test
    @DisplayName("isAllowedPageUrl 额外放行 worker 自己放的 about:blank，其余仍按网络规则")
    void pageUrlCheckAllowsAboutBlankOnly() {
        NavigationPolicy p = policy("example.com");
        assertThat(p.isAllowedPageUrl("about:blank")).isTrue();
        assertThat(p.isAllowedPageUrl("https://example.com/x")).isTrue();
        assertThat(p.isAllowedPageUrl("https://evil.com/x")).isFalse();
        assertThat(p.isAllowedPageUrl("data:text/html,evil")).isFalse();
        assertThat(p.isAllowedPageUrl("about:srcdoc")).isFalse();
        assertThat(p.isAllowedPageUrl(null)).isFalse();

        // 不限会话对任何落地页都不做拦截
        assertThat(NavigationPolicy.unrestricted().isAllowedPageUrl("https://evil.com/x")).isTrue();
    }

    @Test
    @DisplayName("hostOf 只提取规范化 host，非网络协议返回 null")
    void hostOfExtractsNormalizedHost() {
        assertThat(NavigationPolicy.hostOf("https://Sub.Example.COM:8443/x")).isEqualTo("sub.example.com");
        assertThat(NavigationPolicy.hostOf("http://example.com@evil.com/")).isEqualTo("evil.com");
        assertThat(NavigationPolicy.hostOf("about:blank")).isNull();
        assertThat(NavigationPolicy.hostOf("data:text/html,x")).isNull();
        assertThat(NavigationPolicy.hostOf("not a url")).isNull();
        assertThat(NavigationPolicy.hostOf(null)).isNull();
    }
}
