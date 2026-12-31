package com.minibrowser.server.m6.profile;

import com.minibrowser.server.m2.api.ActDtos;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.api.ObservationDtos;
import com.minibrowser.server.m2.api.SessionDtos;
import com.minibrowser.server.m2.service.SessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class M2ProfileProbeTest {

    private static final String PROJECT = "proj-1";
    private static final String PROFILE = "prof_1";
    private static final String REF = "prf_prof_1@v2";
    private static final String SITE = "https://example.com";

    private SessionService sessions;
    private M2ProfileProbe probe;

    @BeforeEach
    void setUp() {
        sessions = mock(SessionService.class);
        probe = new M2ProfileProbe(sessions, 100, 150);
        when(sessions.create(anyString(), any())).thenReturn(session());
    }

    /**
     * 没有任何登录信号的页面一律 UNKNOWN，且探测完必须停会话。
     *
     * <p>本用例原名 {@code loggedInPageReturnsLoggedInAndStopsSession}、断言 LOGGED_IN，
     * 但它的观测里 title 是 "Example Domain"、只有一个 heading「Welcome」，
     * 从来没有任何登录证据——那是「把公开页当成已登录」这个假通过的固化。
     * 2026-12-26 用真实站点复现：{@code https://example.com} 落在同一条兜底分支上
     * 被判成 LOGGED_IN，而它从未登录过任何账号。
     *
     * <p>「探测完要停会话」这条与判定结论无关，保留验证。
     */
    @Test
    void pageWithoutLoginSignalsReturnsUnknownAndStopsSession() {
        ObservationDtos.Observation obs = observation("https://example.com/home", "Example Domain",
                List.of(node("heading", "Welcome", "", "div")));
        when(sessions.observe(PROJECT, "s1")).thenReturn(obs);
        when(sessions.act(anyString(), anyString(), any())).thenReturn(navOk());

        assertThat(probe.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .isEqualTo(ProfileProbe.Outcome.UNKNOWN);
        verify(sessions).stop(PROJECT, "s1");
        verify(sessions).create(anyString(), any());
    }

    @Test
    void loginPageWithPasswordFieldReturnsLoginRequired() {
        ObservationDtos.Observation obs = observation("https://example.com/account", "Sign in",
                List.of(node("textbox", "Password", "", "input")));
        when(sessions.observe(PROJECT, "s1")).thenReturn(obs);
        when(sessions.act(anyString(), anyString(), any())).thenReturn(navOk());

        assertThat(probe.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .isEqualTo(ProfileProbe.Outcome.LOGIN_REQUIRED);
        verify(sessions).stop(PROJECT, "s1");
    }

    @Test
    void loginPathWithoutPasswordStillReturnsLoginRequired() {
        ObservationDtos.Observation obs = observation("https://example.com/login?next=/home", "Welcome",
                List.of(node("heading", "Welcome", "", "div")));
        when(sessions.observe(PROJECT, "s1")).thenReturn(obs);
        when(sessions.act(anyString(), anyString(), any())).thenReturn(navOk());

        assertThat(probe.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .isEqualTo(ProfileProbe.Outcome.LOGIN_REQUIRED);
    }

    @Test
    void logoutSignalWinsOverLoginText() {
        ObservationDtos.Observation obs = observation("https://example.com/home", "Home",
                List.of(node("button", "Sign out", "", "button"),
                        node("link", "Sign in", "", "a")));
        when(sessions.observe(PROJECT, "s1")).thenReturn(obs);
        when(sessions.act(anyString(), anyString(), any())).thenReturn(navOk());

        assertThat(probe.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .isEqualTo(ProfileProbe.Outcome.LOGGED_IN);
    }

    @Test
    void navigateBlockedReturnsUnknownAndStopsSession() {
        when(sessions.observe(PROJECT, "s1")).thenReturn(
                observation("about:blank", "", List.of()));
        when(sessions.act(anyString(), anyString(), any())).thenReturn(
                new ActDtos.ActResult(false, "navigate", 0, false, false, null, null,
                        new ActDtos.ActError(ActDtos.ActError.NAVIGATION_BLOCKED, "blocked")));

        assertThat(probe.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .isEqualTo(ProfileProbe.Outcome.UNKNOWN);
        verify(sessions).stop(PROJECT, "s1");
    }

    @Test
    void createFailureReturnsUnknownWithoutStop() {
        when(sessions.create(anyString(), any()))
                .thenThrow(new ApiException(503, "worker-unavailable", "worker down"));

        assertThat(probe.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .isEqualTo(ProfileProbe.Outcome.UNKNOWN);
        verify(sessions, never()).stop(anyString(), anyString());
    }

    @Test
    void siteNormalization() {
        assertThat(M2ProfileProbe.normalizeSite("example.com")).isEqualTo("https://example.com");
        assertThat(M2ProfileProbe.normalizeSite("http://example.com/path")).isEqualTo("http://example.com/path");
        assertThat(M2ProfileProbe.normalizeSite("ftp://example.com")).isNull();
        assertThat(M2ProfileProbe.normalizeSite(" ")).isNull();
        assertThat(M2ProfileProbe.hostOf("https://Example.com/a")).isEqualTo("example.com");
    }

    @Test
    void commonLoginPathsWithExtensionOrHashReturnLoginRequired() {
        for (String url : List.of(
                "https://example.com/login.html",
                "https://example.com/user/login.aspx",
                "https://example.com/#/login",
                "https://example.com/#/login?next=/home")) {
            SessionService s = mock(SessionService.class);
            M2ProfileProbe p = new M2ProfileProbe(s, 100, 150);
            when(s.create(anyString(), any())).thenReturn(session());
            when(s.observe(PROJECT, "s1")).thenReturn(observation(url, "Example",
                    List.of(node("link", "Home", "", "a"))));
            when(s.act(anyString(), anyString(), any())).thenReturn(navOk());

            assertThat(p.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                    .as("login path %s", url)
                    .isEqualTo(ProfileProbe.Outcome.LOGIN_REQUIRED);
            verify(s).stop(PROJECT, "s1");
        }
    }

    @Test
    void strongLoginSignalWinsOverLogoutText() {
        ObservationDtos.Observation obs = observation("https://example.com/home", "Home",
                List.of(node("textbox", "Password", "", "input"),
                        node("button", "退出登录", "", "button")));
        when(sessions.observe(PROJECT, "s1")).thenReturn(obs);
        when(sessions.act(anyString(), anyString(), any())).thenReturn(navOk());

        assertThat(probe.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .isEqualTo(ProfileProbe.Outcome.LOGIN_REQUIRED);
    }

    @Test
    void unstablePageTimesOutAndReturnsUnknown() {
        M2ProfileProbe quick = new M2ProfileProbe(sessions, 100, 350);
        ObservationDtos.Observation a = observation("https://example.com/home", "Home",
                List.of(node("heading", "A", "", "div")));
        ObservationDtos.Observation b = observation("https://example.com/home", "Home",
                List.of(node("heading", "B", "", "div"), node("link", "More", "", "a")));
        int[] calls = {0};
        when(sessions.observe(PROJECT, "s1")).thenAnswer(inv -> (calls[0]++ % 2 == 0) ? a : b);
        when(sessions.act(anyString(), anyString(), any())).thenReturn(navOk());

        assertThat(quick.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .isEqualTo(ProfileProbe.Outcome.UNKNOWN);
        verify(sessions).stop(PROJECT, "s1");
    }

    @Test
    void observeFailureDuringPollingReturnsUnknownAndStopsSession() {
        ObservationDtos.Observation before = observation("about:blank", "", List.of());
        when(sessions.observe(PROJECT, "s1"))
                .thenReturn(before)
                .thenThrow(new RuntimeException("observe failed"));
        when(sessions.act(anyString(), anyString(), any())).thenReturn(navOk());

        assertThat(probe.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .isEqualTo(ProfileProbe.Outcome.UNKNOWN);
        verify(sessions).stop(PROJECT, "s1");
    }

    @Test
    void createRequestCarriesProfilePurposeAndAllowedDomain() {
        when(sessions.observe(PROJECT, "s1")).thenReturn(
                observation("https://example.com/home", "Example", List.of(node("heading", "Welcome", "", "div"))));
        when(sessions.act(anyString(), anyString(), any())).thenReturn(navOk());

        probe.probe(PROJECT, PROFILE, REF, 2, SITE, "verify");

        ArgumentCaptor<SessionDtos.CreateRequest> captor = ArgumentCaptor.forClass(SessionDtos.CreateRequest.class);
        verify(sessions).create(eq(PROJECT), captor.capture());
        SessionDtos.CreateRequest req = captor.getValue();
        assertThat(req.profileRef()).isEqualTo(REF);
        assertThat(req.purpose()).isEqualTo("verify");
        assertThat(req.allowedDomains()).containsExactly("example.com");
        assertThat(req.recording().enabled()).isFalse();
    }

    @Test
    void wwwSiteAlsoAllowsApexDomain() {
        SessionService s = mock(SessionService.class);
        M2ProfileProbe p = new M2ProfileProbe(s, 100, 150);
        when(s.create(anyString(), any())).thenReturn(session());
        when(s.observe(PROJECT, "s1")).thenReturn(
                observation("https://www.example.com/home", "Example",
                        List.of(node("heading", "Welcome", "", "div"))));
        when(s.act(anyString(), anyString(), any())).thenReturn(navOk());

        p.probe(PROJECT, PROFILE, REF, 2, "https://www.example.com", "verify");

        ArgumentCaptor<SessionDtos.CreateRequest> captor = ArgumentCaptor.forClass(SessionDtos.CreateRequest.class);
        verify(s).create(eq(PROJECT), captor.capture());
        assertThat(captor.getValue().allowedDomains())
                .containsExactly("www.example.com", "example.com");
    }

    @Test
    void visibleTextLogoutInParagraphReturnsLoggedIn() {
        ObservationDtos.Observation obs = observation("https://example.com/home", "",
                List.of(), "欢迎回来，退出登录");
        when(sessions.observe(PROJECT, "s1")).thenReturn(obs);
        when(sessions.act(anyString(), anyString(), any())).thenReturn(navOk());

        assertThat(probe.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .isEqualTo(ProfileProbe.Outcome.LOGGED_IN);
    }

    @Test
    void visibleTextLoginInParagraphReturnsLoginRequired() {
        ObservationDtos.Observation obs = observation("https://example.com/home", "Example",
                List.of(node("heading", "Welcome", "", "div")), "请登录后查看订单");
        when(sessions.observe(PROJECT, "s1")).thenReturn(obs);
        when(sessions.act(anyString(), anyString(), any())).thenReturn(navOk());

        assertThat(probe.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .isEqualTo(ProfileProbe.Outcome.LOGIN_REQUIRED);
    }

    @Test
    void visibleTextTruncatedStillDetectsLogout() {
        ObservationDtos.Observation obs = observation("https://example.com/home", "Home",
                List.of(node("heading", "Welcome", "", "div")), "退出登录 其余内容……", true);
        when(sessions.observe(PROJECT, "s1")).thenReturn(obs);
        when(sessions.act(anyString(), anyString(), any())).thenReturn(navOk());

        assertThat(probe.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .isEqualTo(ProfileProbe.Outcome.LOGGED_IN);
    }

    /**
     * visibleText 为 null 时不能 NPE，且没有登录信号时仍返回 UNKNOWN。
     *
     * <p>本用例原名 {@code nullVisibleTextFallsBackToTitleAndNodes}，断言「靠 title / nodes
     * 兜底判成 LOGGED_IN」——兜底方向本来就错了，所以连同断言一起改。
     * 保留 {@code null} 入参，是为了继续锁住「null 不参与文本匹配、也不触发空指针」这条。
     */
    @Test
    void nullVisibleTextWithoutLoginSignalsReturnsUnknown() {
        ObservationDtos.Observation obs = observation("https://example.com/home", "Example",
                List.of(node("heading", "Welcome", "", "div")), null);
        when(sessions.observe(PROJECT, "s1")).thenReturn(obs);
        when(sessions.act(anyString(), anyString(), any())).thenReturn(navOk());

        assertThat(probe.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .isEqualTo(ProfileProbe.Outcome.UNKNOWN);
    }

    @Test
    void emptyVisibleTextOnlyReturnsUnknown() {
        ObservationDtos.Observation obs = observation("https://example.com/home", "",
                List.of(), "");
        when(sessions.observe(PROJECT, "s1")).thenReturn(obs);
        when(sessions.act(anyString(), anyString(), any())).thenReturn(navOk());

        assertThat(probe.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .isEqualTo(ProfileProbe.Outcome.UNKNOWN);
    }

    @Test
    void logoutFullscreenLabelDoesNotMaskLoginSignal() {
        ObservationDtos.Observation obs = observation("https://example.com/home", "Settings",
                List.of(node("button", "退出全屏", "", "button"),
                        node("link", "Sign in", "", "a")), "退出全屏");
        when(sessions.observe(PROJECT, "s1")).thenReturn(obs);
        when(sessions.act(anyString(), anyString(), any())).thenReturn(navOk());

        assertThat(probe.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .isEqualTo(ProfileProbe.Outcome.LOGIN_REQUIRED);
    }

    @Test
    void changedVisibleTextResetsStabilityBeforeJudging() {
        M2ProfileProbe p = new M2ProfileProbe(sessions, 100, 550);
        ObservationDtos.Observation before = observation("about:blank", "", List.of(), "");
        ObservationDtos.Observation welcome = observation("https://example.com/home", "Home",
                List.of(node("heading", "Welcome", "", "div")), "Welcome");
        ObservationDtos.Observation signIn = observation("https://example.com/home", "Home",
                List.of(node("heading", "Welcome", "", "div")), "Sign in to continue");
        when(sessions.observe(PROJECT, "s1"))
                .thenReturn(before, welcome, signIn, signIn);
        when(sessions.act(anyString(), anyString(), any())).thenReturn(navOk());

        assertThat(p.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .isEqualTo(ProfileProbe.Outcome.LOGIN_REQUIRED);
    }

    @Test
    void signatureKeepsNullEmptyAndTruncatedVisibleTextApart() {
        String url = "https://example.com/home";
        String title = "Home";
        List<ObservationDtos.Node> nodes = List.of(node("heading", "Welcome", "", "div"));
        String base = M2ProfileProbe.signature(observation(url, title, nodes, "正文", false));
        String changed = M2ProfileProbe.signature(observation(url, title, nodes, "正文（更新）", false));
        String truncated = M2ProfileProbe.signature(observation(url, title, nodes, "正文", true));
        String nullText = M2ProfileProbe.signature(observation(url, title, nodes, null, false));
        String emptyText = M2ProfileProbe.signature(observation(url, title, nodes, "", false));

        assertThat(base).isNotEqualTo(changed);
        assertThat(base).isNotEqualTo(truncated);
        assertThat(nullText).isNotEqualTo(emptyText);
    }

    private static SessionDtos.SessionResponse session() {
        return new SessionDtos.SessionResponse(
                "s1", PROJECT, null, "READY",
                new SessionDtos.Control("AGENT", 1, 0L),
                new SessionDtos.Viewport(1280, 720), null, null,
                0L, 0L, null, null, 0L, 900);
    }

    private static ActDtos.ActResult navOk() {
        return new ActDtos.ActResult(true, "navigate", 10, true, false,
                SITE, new SessionDtos.Control("AGENT", 1, 0L), null);
    }

    private static ObservationDtos.Observation observation(
            String url, String title, List<ObservationDtos.Node> nodes) {
        return observation(url, title, nodes, "示例正文：该域名仅用于文档示例。", false);
    }

    private static ObservationDtos.Observation observation(
            String url, String title, List<ObservationDtos.Node> nodes, String visibleText) {
        return observation(url, title, nodes, visibleText, false);
    }

    private static ObservationDtos.Observation observation(
            String url, String title, List<ObservationDtos.Node> nodes,
            String visibleText, boolean visibleTextTruncated) {
        return new ObservationDtos.Observation(
                "obs-1", "s1", "READY", new SessionDtos.Control("AGENT", 1, 0L),
                url, title, new SessionDtos.Viewport(1280, 720), null,
                nodes, nodes.size(), false,
                visibleText, visibleTextTruncated,
                visibleText == null ? null
                        : (visibleTextTruncated ? visibleText.length() + 1000 : visibleText.length()),
                null, null, 1L);
    }

    private static ObservationDtos.Node node(String role, String name, String value, String tag) {
        return new ObservationDtos.Node(
                1, role, name, value, tag,
                new ObservationDtos.Bounds(0, 0, 100, 20), true, false, true);
    }
}
