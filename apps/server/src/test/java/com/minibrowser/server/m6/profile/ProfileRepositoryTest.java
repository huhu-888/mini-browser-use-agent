package com.minibrowser.server.m6.profile;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
class ProfileRepositoryTest {

    @Autowired
    private ProfileRepository repository;

    @Test
    void saveFindAndCas() {
        ProfileEntity profile = new ProfileEntity();
        profile.setId("prof_test");
        profile.setProjectId("proj_1");
        profile.setName("demo");
        profile.setCreatedBy("u1");
        repository.save(profile);

        ProfileEntity found = repository.findByIdAndDeletedAtIsNull("prof_test").orElseThrow();
        assertThat(found.getName()).isEqualTo("demo");
        assertThat(found.getCurrentVersion()).isEqualTo(1);
        assertThat(repository.existsByProjectIdAndNameAndDeletedAtIsNull("proj_1", "demo")).isTrue();

        Instant now = Instant.now();
        Instant retainUntil = now.plus(ProfileService.RETENTION_AFTER_DELETE);
        int updated = repository.casUpdateStorage(
                "prof_test", 1, 2, ProfileStatus.VALID, "prf_prof_test@v2", now, retainUntil);
        assertThat(updated).isEqualTo(1);

        ProfileEntity after = repository.findById("prof_test").orElseThrow();
        assertThat(after.getCurrentVersion()).isEqualTo(2);
        assertThat(after.getKeyVersion()).isEqualTo(2);
        assertThat(after.getStatus()).isEqualTo(ProfileStatus.VALID);
        assertThat(after.getProfileRef()).isEqualTo("prf_prof_test@v2");
        assertThat(after.getRetentionUntil()).isEqualTo(retainUntil);

        // 版本过期后 CAS 不生效（已不是 expectedVersion=1）。
        int stale = repository.casUpdateStorage(
                "prof_test", 1, 3, ProfileStatus.UNVERIFIED, "prf_prof_test@v2", now, retainUntil);
        assertThat(stale).isZero();
    }
}
