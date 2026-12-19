package com.minibrowser.server.m5.api;

import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m5.service.WorkflowService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * M5 工作流的 HTTP 面，6 个操作：模板 CRUD（4）+ 运行（1）+ 运行历史（1）。
 *
 * <p>与 {@code SessionController} 同一套约定：这里**不判断任何业务**，只做三件事——
 * 取 {@code X-Project-Id}、转发给 Service、包装状态码。参数合法性、占位符渲染、
 * 调 M3 的顺序都在 {@link WorkflowService}。
 *
 * <p>缺 {@code X-Project-Id} 返 403 而不是 400：和 C1 一致，缺头和越权在调用方看来
 * 是同一件事（「你没资格」），400 会误导对方去改请求体。
 */
@RestController
@RequestMapping("/api/workflows")
public class WorkflowController {

    private final WorkflowService workflows;

    public WorkflowController(WorkflowService workflows) {
        this.workflows = workflows;
    }

    /** 创建模板。201 而不是 200：这是创建资源（契约 createWorkflow 的响应码）。 */
    @PostMapping
    public ResponseEntity<WorkflowDtos.WorkflowView> create(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @RequestBody(required = false) WorkflowDtos.UpsertRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(workflows.create(requireProject(projectId), req));
    }

    @GetMapping
    public WorkflowDtos.ListPage list(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return workflows.list(requireProject(projectId), page, size);
    }

    @GetMapping("/{workflowId}")
    public WorkflowDtos.WorkflowView get(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String workflowId) {
        return workflows.get(requireProject(projectId), workflowId);
    }

    /** 更新模板：PUT 整量替换，语义与创建一致。 */
    @PutMapping("/{workflowId}")
    public WorkflowDtos.WorkflowView update(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String workflowId,
            @RequestBody(required = false) WorkflowDtos.UpsertRequest req) {
        return workflows.update(requireProject(projectId), workflowId, req);
    }

    /**
     * 运行一次：服务端渲染参数 → 调 M3 {@code POST /runs} → 写留痕。
     *
     * <p>202 而不是 200：M3 是「受理即返回」，不是执行完成。M5 的响应同样只承诺
     * 「已提交」，执行进度用 runId 去 M3 查。
     *
     * <p>{@code Authorization} 接住并透传给 M3：M1 的 JWT 解析还没接，但现在就把它
     * 声明在这里，M1 落地那天只改服务层，接口形状不用动。
     */
    @PostMapping("/{workflowId}/run")
    public ResponseEntity<WorkflowDtos.RunResponse> run(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String workflowId,
            @RequestBody(required = false) WorkflowDtos.RunRequest req) {
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(workflows.run(requireProject(projectId), workflowId, req, authorization));
    }

    @GetMapping("/{workflowId}/runs")
    public WorkflowDtos.RunListPage listRuns(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String workflowId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return workflows.listRuns(requireProject(projectId), workflowId, page, size);
    }

    private static String requireProject(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            throw new ApiException(403, "project-mismatch",
                    "缺少 X-Project-Id 请求头。工作流按项目隔离，没有这个头无法判断归属");
        }
        return projectId;
    }
}
