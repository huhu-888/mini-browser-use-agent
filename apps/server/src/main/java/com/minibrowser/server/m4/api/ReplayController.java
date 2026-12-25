package com.minibrowser.server.m4.api;

import com.minibrowser.server.contract.model.ReplaySummary;
import com.minibrowser.server.m4.service.ReplayService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** C4 回放摘要入口。事件和 artifact 明细继续由 C3 分页接口提供。 */
@RestController
@RequestMapping("/api/runs")
public class ReplayController {

    private static final Logger log = LoggerFactory.getLogger(ReplayController.class);
    private static final MediaType PROBLEM_JSON =
            MediaType.parseMediaType("application/problem+json");

    private final ReplayService replays;

    public ReplayController(ReplayService replays) {
        this.replays = replays;
    }

    @GetMapping("/{runId}/replay")
    public ResponseEntity<Object> getReplay(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable("runId") String runIdText) {
        try {
            if (projectId == null || projectId.isBlank()) {
                throw new ReplayProblem(403, "project-mismatch",
                        "缺少 X-Project-Id 请求头，无法判断 Run 的项目归属");
            }
            UUID runId = parseRunId(runIdText);
            ReplaySummary summary = replays.get(projectId, authorization, runId);
            return ResponseEntity.ok()
                    // 响应可能含预签名 manifestUrl，不能被浏览器或网关缓存。
                    .cacheControl(CacheControl.noStore())
                    .body(summary);
        } catch (ReplayProblem problem) {
            return problem(problem);
        } catch (RuntimeException ex) {
            log.error("M4 回放摘要失败，runId={}", runIdText, ex);
            return problem(new ReplayProblem(500, "internal",
                    "回放摘要生成失败，请记录 runId=" + runIdText + " 后报给 M4"));
        }
    }

    /**
     * 非法 UUID 按“本项目内不存在该 Run”处理，与 M3 GET /runs/{runId} 的 404 run-not-found
     * 口径一致；契约的 getRunReplay 响应只声明了 200/401/403/404/500，不额外引入 400。
     */
    private static UUID parseRunId(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException | NullPointerException ex) {
            throw new ReplayProblem(404, "run-not-found", "本项目内不存在该 Run，或已过保留期");
        }
    }

    private static ResponseEntity<Object> problem(ReplayProblem problem) {
        return ResponseEntity.status(problem.status())
                .contentType(PROBLEM_JSON)
                .body(problem.toProblemBody());
    }
}
