package com.minibrowser.server.m6.profile;

import com.fasterxml.jackson.databind.JsonNode;
import com.minibrowser.server.m2.api.ApiException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * C5 Profile 的 HTTP 面。
 *
 * <p>Controller 只取 X-Project-Id、转发、包装状态码；项目隔离和状态判断都在
 * {@link ProfileService}。和 C2 的 SessionController 保持同一形状，方便 M2 对接。
 */
@RestController
@RequestMapping("/api/profiles")
public class ProfileController {

    private final ProfileService profiles;
    private final ProfileStorageService storage;
    private final ProfileVerifier verifier;
    private final ProfileObservationService observations;

    public ProfileController(
            ProfileService profiles,
            ProfileStorageService storage,
            ProfileVerifier verifier,
            ProfileObservationService observations) {
        this.profiles = profiles;
        this.storage = storage;
        this.verifier = verifier;
        this.observations = observations;
    }

    @PostMapping
    public ResponseEntity<ProfileDtos.ProfileMeta> create(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @RequestBody(required = false) ProfileDtos.CreateProfileRequest req) {
        return ResponseEntity.status(201).body(profiles.create(requireProject(projectId), req));
    }

    @GetMapping
    public ProfileDtos.ProfileList list(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId) {
        return profiles.list(requireProject(projectId));
    }

    @GetMapping("/{profileId}")
    public ProfileDtos.ProfileMeta get(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String profileId) {
        return profiles.get(requireProject(projectId), profileId);
    }

    @DeleteMapping("/{profileId}")
    public ResponseEntity<Void> delete(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String profileId) {
        profiles.delete(requireProject(projectId), profileId);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/{profileId}/storage-ref")
    public ProfileDtos.ProfileMeta updateStorage(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String profileId,
            @RequestBody(required = false) JsonNode body) {
        return storage.updateStorage(requireProject(projectId), profileId, body);
    }

    @PostMapping("/load")
    public ResponseEntity<ProfileDtos.StorageRefResponse> load(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @RequestBody(required = false) JsonNode body) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(storage.load(requireProject(projectId), body));
    }

    @PostMapping("/{profileId}/verify")
    public ProfileDtos.VerifyProfileResult verify(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String profileId) {
        return verifier.verify(requireProject(projectId), profileId);
    }

    /**
     * serviceAuth 端点：由 SecurityConfig 的 service chain 校验 X-Service-Token，
     * 不要求 X-Project-Id（契约规定项目归属来自 token，而不是再引入第二个来源）。
     */
    @PostMapping("/{profileId}/observations")
    public ResponseEntity<ProfileDtos.ProfileObservationAck> observe(
            @PathVariable String profileId,
            @RequestBody(required = false) JsonNode body) {
        ProfileObservationService.Outcome outcome = observations.observe(profileId, body);
        ProfileDtos.ProfileObservationAck ack =
                new ProfileDtos.ProfileObservationAck(outcome.stored(), outcome.profileStatus());
        return ResponseEntity.status(outcome.replay() ? 202 : 200).body(ack);
    }

    private static String requireProject(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            throw new ApiException(403, "project-mismatch",
                    "缺少 X-Project-Id 请求头。Profile 按项目隔离，没有这个头无法判断归属");
        }
        return projectId;
    }
}
