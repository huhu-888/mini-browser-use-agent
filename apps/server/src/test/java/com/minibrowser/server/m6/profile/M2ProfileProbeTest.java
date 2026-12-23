package com.minibrowser.server.m6.profile;

import com.minibrowser.server.m2.api.ActDtos;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.api.ObservationDtos;
import com.minibrowser.server.m2.api.SessionDtos;
import com.minibrowser.server.m2.service.SessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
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

    @Test
    void loggedInPageReturnsLoggedInAndStopsSession() {
        ObservationDtos.Observation obs = observation("https://example.com/home", "Example Domain",
                List.of(node("heading", "Welcome", "", "div")));
        when(sessions.observe(PROJECT, "s1")).thenReturn(obs);
        when(sessions.act(anyString(), anyString(), any())).thenReturn(navOk());

        assertThat(probe.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .isEqualTo(ProfileProbe.Outcome.LOGGED_IN);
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
        return new ObservationDtos.Observation(
                "obs-1", "s1", "READY", new SessionDtos.Control("AGENT", 1, 0L),
                url, title, new SessionDtos.Viewport(1280, 720), null,
                nodes, nodes.size(), false, null, 1L);
    }

    private static ObservationDtos.Node node(String role, String name, String value, String tag) {
        return new ObservationDtos.Node(
                1, role, name, value, tag,
                new ObservationDtos.Bounds(0, 0, 100, 20), true, false, true);
    }
}
