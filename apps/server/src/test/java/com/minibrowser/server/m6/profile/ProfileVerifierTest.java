package com.minibrowser.server.m6.profile;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ProfileVerifierTest {

    private static final String PROJECT = "proj-1";
    private static final String PROFILE = "prof_1";
    private static final String REF = "prf_prof_1@v2";
    private static final String SITE = "https://example.com";

    private final ProfileStorageService storage = mock(ProfileStorageService.class);
    private final ProfileProbe probe = mock(ProfileProbe.class);
    private final ProfileVerifier verifier = new ProfileVerifier(storage, probe);

    @Test
    void unverifiedWithCipherProbesWithVerifyPurposeAndAppliesResult() {
        snapshot(ProfileStatus.UNVERIFIED, true, SITE);
        when(probe.probe(PROJECT, PROFILE, REF, 2, SITE, "verify"))
                .thenReturn(ProfileProbe.Outcome.LOGGED_IN);
        ProfileDtos.VerifyProfileResult expected =
                new ProfileDtos.VerifyProfileResult(PROFILE, 2, "LOGGED_IN", "VALID", 1L, 2L);
        when(storage.applyVerifyResult(eq(PROJECT), eq(PROFILE), eq(2), eq("LOGGED_IN"), anyLong()))
                .thenReturn(expected);

        assertThat(verifier.verify(PROJECT, PROFILE)).isSameAs(expected);
        verify(probe).probe(PROJECT, PROFILE, REF, 2, SITE, "verify");
    }

    @Test
    void validProfileReverifiesWithRunPurpose() {
        snapshot(ProfileStatus.VALID, true, SITE);
        when(probe.probe(PROJECT, PROFILE, REF, 2, SITE, "run"))
                .thenReturn(ProfileProbe.Outcome.LOGGED_IN);
        when(storage.applyVerifyResult(eq(PROJECT), eq(PROFILE), eq(2), eq("LOGGED_IN"), anyLong()))
                .thenReturn(new ProfileDtos.VerifyProfileResult(PROFILE, 2, "LOGGED_IN", "VALID", 1L, 2L));

        verifier.verify(PROJECT, PROFILE);
        verify(probe).probe(PROJECT, PROFILE, REF, 2, SITE, "run");
    }

    @Test
    void expiredStatusSkipsProbeAndReportsLoginRequired() {
        snapshot(ProfileStatus.EXPIRED, true, SITE);
        when(storage.applyVerifyResult(eq(PROJECT), eq(PROFILE), eq(2), eq("LOGIN_REQUIRED"), anyLong()))
                .thenReturn(new ProfileDtos.VerifyProfileResult(PROFILE, 2, "LOGIN_REQUIRED", "EXPIRED", 1L, 2L));

        verifier.verify(PROJECT, PROFILE);
        verifyNoInteractions(probe);
        verify(storage).applyVerifyResult(eq(PROJECT), eq(PROFILE), eq(2), eq("LOGIN_REQUIRED"), anyLong());
    }

    @Test
    void missingCipherOrSiteSkipsProbeAndReportsUnknown() {
        snapshot(ProfileStatus.UNVERIFIED, false, SITE);
        when(storage.applyVerifyResult(eq(PROJECT), eq(PROFILE), eq(2), eq("UNKNOWN"), anyLong()))
                .thenReturn(new ProfileDtos.VerifyProfileResult(PROFILE, 2, "UNKNOWN", "UNVERIFIED", 1L, 2L));
        verifier.verify(PROJECT, PROFILE);
        verifyNoInteractions(probe);
        verify(storage).applyVerifyResult(eq(PROJECT), eq(PROFILE), eq(2), eq("UNKNOWN"), anyLong());

        snapshot(ProfileStatus.UNVERIFIED, true, " ");
        verifier.verify(PROJECT, PROFILE);
        verify(probe, never()).probe(anyString(), anyString(), anyString(), anyInt(), anyString(), anyString());
    }

    private void snapshot(ProfileStatus status, boolean cipher, String site) {
        when(storage.snapshotForVerify(PROJECT, PROFILE)).thenReturn(
                new ProfileStorageService.VerifySnapshot(PROFILE, 2, REF, site, status, cipher));
    }
}
