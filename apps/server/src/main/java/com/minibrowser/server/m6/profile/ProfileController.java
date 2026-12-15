package com.minibrowser.server.m6.profile;

import com.minibrowser.server.m2.api.ApiException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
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

    public ProfileController(ProfileService profiles) {
        this.profiles = profiles;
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

    private static String requireProject(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            throw new ApiException(403, "project-mismatch",
                    "缺少 X-Project-Id 请求头。Profile 按项目隔离，没有这个头无法判断归属");
        }
        return projectId;
    }
}
