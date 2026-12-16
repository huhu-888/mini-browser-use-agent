package com.minibrowser.server.m6.profile;

import com.minibrowser.server.m2.storage.ObjectStore;
import com.minibrowser.server.m2.storage.ObjectStoreJanitor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 纯单测：验证 ObjectStoreJanitor 对 profile 密文对象的留存判定。
 *
 * <p>不依赖 Spring / 文件系统：mock ProfileRepository 与 ObjectStore，只断言
 * “哪些 key 被列入长留存豁免集合、哪些 key 被 store.delete 显式删除、24h pass 是否跳过 profile-”。
 */
class ProfileRetentionJanitorTest {

    private ObjectStore store;
    private ProfileRepository repository;
    private ObjectStoreJanitor janitor;

    @BeforeEach
    void setUp() {
        store = mock(ObjectStore.class);
        repository = mock(ProfileRepository.class);
        when(store.cleanupOlderThan(any(Duration.class), anySetOfString())).thenReturn(0);
        when(store.delete(anyString())).thenReturn(true);
        janitor = new ObjectStoreJanitor(store, 24, 30, repository);
    }

    @SuppressWarnings("unchecked")
    private static Set<String> anySetOfString() {
        return (Set<String>) any(Set.class);
    }

    private static ProfileEntity profile(String id, int currentVersion) {
        ProfileEntity p = new ProfileEntity();
        p.setId(id);
        p.setProjectId("proj-1");
        p.setName("demo");
        p.setStatus(ProfileStatus.UNVERIFIED);
        p.setCurrentVersion(currentVersion);
        p.setKeyVersion(1);
        p.setProfileRef("prf_" + id + "@v" + currentVersion);
        p.setCreatedAt(Instant.now().minus(Duration.ofDays(60)));
        p.setUpdatedAt(Instant.now().minus(Duration.ofDays(60)));
        return p;
    }

    private static String key(String profileId, int version) {
        return "profile-" + profileId + "-v" + version + ".enc";
    }

    @Test
    void transientPassNeverTouchesProfileCipherObjects() {
        when(repository.findAllByOrderByIdAsc()).thenReturn(List.of());

        janitor.purgeExpired();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Set<String>> keep = ArgumentCaptor.forClass(Set.class);
        verify(store).cleanupOlderThan(eq(Duration.ofHours(24)), keep.capture());
        assertThat(keep.getValue()).contains("profile-", "snap-", "rec-", "recf-");
    }

    @Test
    void activeProfileCurrentVersionIsAlwaysKeptButSupersededVersionsExpire() {
        ProfileEntity p = profile("prof_a", 3);
        // 即使 retentionUntil 已经过期，存活档案的当前版本也必须保留。
        p.setRetentionUntil(Instant.now().minus(Duration.ofDays(5)));
        when(repository.findAllByOrderByIdAsc()).thenReturn(List.of(p));

        janitor.purgeExpired();

        verify(store).delete(key("prof_a", 1));
        verify(store).delete(key("prof_a", 2));
        verify(store, never()).delete(key("prof_a", 3));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Set<String>> keep = ArgumentCaptor.forClass(Set.class);
        verify(store).cleanupOlderThan(eq(Duration.ofDays(30)), keep.capture());
        // 长留存 pass 只豁免仍应保留的 key（当前版本 + snap-）；已到期的旧版本让它可被回收。
        assertThat(keep.getValue()).contains("snap-", key("prof_a", 3));
        assertThat(keep.getValue()).doesNotContain(key("prof_a", 1), key("prof_a", 2));
    }

    @Test
    void activeProfileSupersededVersionsAreKeptUntilRetention() {
        ProfileEntity p = profile("prof_b", 2);
        p.setRetentionUntil(Instant.now().plus(Duration.ofDays(10)));
        when(repository.findAllByOrderByIdAsc()).thenReturn(List.of(p));

        janitor.purgeExpired();

        verify(store, never()).delete(anyString());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Set<String>> keep = ArgumentCaptor.forClass(Set.class);
        verify(store).cleanupOlderThan(eq(Duration.ofDays(30)), keep.capture());
        assertThat(keep.getValue()).contains(key("prof_b", 1), key("prof_b", 2));
    }

    @Test
    void deletedProfileKeepsAllVersionsUntilRetentionThenDeletesAll() {
        ProfileEntity retained = profile("prof_c", 2);
        retained.setDeletedAt(Instant.now().minus(Duration.ofDays(5)));
        retained.setRetentionUntil(Instant.now().plus(Duration.ofDays(25)));
        ProfileEntity expired = profile("prof_d", 2);
        expired.setDeletedAt(Instant.now().minus(Duration.ofDays(40)));
        expired.setRetentionUntil(Instant.now().minus(Duration.ofDays(10)));
        when(repository.findAllByOrderByIdAsc()).thenReturn(List.of(retained, expired));

        janitor.purgeExpired();

        verify(store, never()).delete(key("prof_c", 1));
        verify(store, never()).delete(key("prof_c", 2));
        verify(store, times(1)).delete(key("prof_d", 1));
        verify(store, times(1)).delete(key("prof_d", 2));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Set<String>> keep = ArgumentCaptor.forClass(Set.class);
        verify(store).cleanupOlderThan(eq(Duration.ofDays(30)), keep.capture());
        assertThat(keep.getValue()).contains(key("prof_c", 1), key("prof_c", 2));
        assertThat(keep.getValue()).doesNotContain(key("prof_d", 1), key("prof_d", 2));
    }

    @Test
    void legacyDeletedProfileWithoutRetentionFallsBackToDeletedAtPlusThirtyDays() {
        ProfileEntity recent = profile("prof_e", 1);
        recent.setDeletedAt(Instant.now().minus(Duration.ofDays(10)));
        ProfileEntity old = profile("prof_f", 1);
        old.setDeletedAt(Instant.now().minus(Duration.ofDays(31)));
        when(repository.findAllByOrderByIdAsc()).thenReturn(List.of(recent, old));

        janitor.purgeExpired();

        verify(store, never()).delete(key("prof_e", 1));
        verify(store, times(1)).delete(key("prof_f", 1));
    }

    @Test
    void longPassUsesAtLeastThirtyDayFloorForOrphanProfileObjects() {
        // 录像留存配置比 30 天短时，长 pass 仍至少 30 天，避免孤儿 profile 对象早于保留期被删。
        ObjectStoreJanitor shorter = new ObjectStoreJanitor(store, 24, 7, repository);
        when(repository.findAllByOrderByIdAsc()).thenReturn(List.of());

        shorter.purgeExpired();

        verify(store).cleanupOlderThan(eq(Duration.ofDays(30)), anySetOfString());
    }

    @Test
    void singleDeleteFailureDoesNotAbortRemainingCleanup() {
        ProfileEntity expired = profile("prof_g", 2);
        expired.setDeletedAt(Instant.now().minus(Duration.ofDays(40)));
        expired.setRetentionUntil(Instant.now().minus(Duration.ofDays(10)));
        when(repository.findAllByOrderByIdAsc()).thenReturn(List.of(expired));
        when(store.delete(key("prof_g", 1))).thenThrow(new IllegalStateException("io"));
        when(store.delete(key("prof_g", 2))).thenReturn(true);

        janitor.purgeExpired();

        verify(store).delete(key("prof_g", 1));
        verify(store).delete(key("prof_g", 2));
    }
}
