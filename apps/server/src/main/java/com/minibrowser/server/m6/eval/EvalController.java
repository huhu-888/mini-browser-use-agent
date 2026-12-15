package com.minibrowser.server.m6.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.minibrowser.server.contract.model.EvalReport;
import com.minibrowser.server.contract.model.EvalRun;
import com.minibrowser.server.contract.model.EvalRunList;
import com.minibrowser.server.contract.model.EvalTaskResultList;
import com.minibrowser.server.m2.api.ApiException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * C6 评测中心的 HTTP 面（6 个操作）。
 *
 * <p>形状与 M6/ProfileController 保持一致：只取 X-Project-Id、转发、包装
 * 201；项目隔离与状态判断都在 {@link EvalService}。
 */
@RestController
@RequestMapping("/api/eval/runs")
public class EvalController {

    private final EvalService evals;

    public EvalController(EvalService evals) {
        this.evals = evals;
    }

    @PostMapping
    public ResponseEntity<EvalRun> create(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @RequestBody(required = false) JsonNode body) {
        return ResponseEntity.status(201).body(evals.create(requireProject(projectId), body));
    }

    @GetMapping
    public EvalRunList list(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId) {
        return evals.list(requireProject(projectId));
    }

    @GetMapping("/{runId}")
    public EvalRun get(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String runId) {
        return evals.get(requireProject(projectId), runId);
    }

    @GetMapping("/{runId}/tasks")
    public EvalTaskResultList tasks(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String runId) {
        return evals.listTasks(requireProject(projectId), runId);
    }

    @GetMapping("/{runId}/report")
    public EvalReport report(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String runId) {
        return evals.report(requireProject(projectId), runId);
    }

    @PostMapping("/{runId}/cancel")
    public EvalRun cancel(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String runId) {
        return evals.cancel(requireProject(projectId), runId);
    }

    private static String requireProject(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            throw new ApiException(403, "project-mismatch",
                    "缺少 X-Project-Id 请求头。评测批次按项目隔离，没有这个头无法判断归属");
        }
        return projectId;
    }
}
