package com.minibrowser.server.m1.api;

import com.minibrowser.server.contract.model.CreateProjectRequest;
import com.minibrowser.server.contract.model.ProjectList;
import com.minibrowser.server.contract.model.ProjectSummary;
import com.minibrowser.server.m1.service.ProjectService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * M1 项目接口（契约 C1）。
 *
 * <p><b>这两个接口都不需要 {@code X-Project-Id}</b>：{@code GET /projects} 是"我参与了哪些项目"，
 * 在拿到项目上下文之前调用；{@code POST /projects} 是"新建一个项目"，
 * 项目 ID 由服务端生成。请求体里传 {@code projectId} 服务端一律忽略。
 *
 * <p>两条都在 {@code SecurityConfig} 里单独要求认证。
 */
@RestController
@RequestMapping("/api/projects")
public class ProjectController {

    private final ProjectService projectService;

    public ProjectController(ProjectService projectService) {
        this.projectService = projectService;
    }

    /** 当前用户是成员的项目；跨用户不可见。 */
    @GetMapping
    public ProjectList list(@AuthenticationPrincipal Jwt jwt) {
        return projectService.list(AuthController.subjectOf(jwt));
    }

    /** 新建项目。{@code 201}，创建者同时被写成 OWNER 成员（同一事务）。 */
    @PostMapping
    public ResponseEntity<ProjectSummary> create(@AuthenticationPrincipal Jwt jwt,
                                                 @Valid @RequestBody CreateProjectRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(projectService.create(AuthController.subjectOf(jwt), request));
    }
}
