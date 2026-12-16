package com.minibrowser.server.m4.service;

import com.minibrowser.server.contract.model.Recording;
import com.minibrowser.server.contract.model.ReplayStatus;
import com.minibrowser.server.contract.model.ReplaySummary;
import com.minibrowser.server.contract.model.RunDetail;
import com.minibrowser.server.m4.api.ReplayProblem;
import com.minibrowser.server.m4.port.RecordingReader;
import com.minibrowser.server.m4.port.RunReader;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.UUID;

/**
 * 回放首屏聚合。只组合 C2/C3 已经冻结的读取接口，不复制事件、artifact 或 Recording 数据。
 *
 * <p>归属校验只有一个入口：先按 (X-Project-Id, runId) 读取 C3 的 Run（C3 在服务端校验 Run 与项目的
 * 归属，跨项目返回 403 project-mismatch、本项目查无返回 404 run-not-found），并校验返回的
 * runId/taskId 与请求一致；随后只用同一个 projectId 读取该 Run 自己 sessionId 的 Recording。
 * M4 不存在“只按 runId 查询”的旁路，也不接收调用方传入的 taskId/sessionId 作为查询条件。
 */
@Service
public class ReplayService {

    private final RunReader runs;
    private final RecordingReader recordings;
    private final ReplayStatusResolver statuses;

    public ReplayService(RunReader runs, RecordingReader recordings, ReplayStatusResolver statuses) {
        this.runs = runs;
        this.recordings = recordings;
        this.statuses = statuses;
    }

    public ReplaySummary get(String projectId, String authorization, UUID runId) {
        if (projectId == null || projectId.isBlank()) {
            throw new ReplayProblem(403, "project-mismatch",
                    "缺少 X-Project-Id，无法判断 Run 的项目归属");
        }
        if (runId == null) {
            throw new ReplayProblem(400, "invalid-argument", "runId 不能为空");
        }

        // 所有对 C3 的 Run 读取都必须带 projectId；C3 是 Run 归属的权威判定方。
        RunDetail run = runs.get(projectId, authorization, runId);
        if (run == null) {
            throw new ReplayProblem(500, "internal", "C3 返回了空的 Run 响应");
        }
        if (!runId.equals(run.getRunId())) {
            // 上游错配/串数据：请求的是 A，却拿到 B 的 Run。宁可 500 也不回显 B 的数据。
            throw new ReplayProblem(500, "internal", "C3 返回的 Run 与请求的 runId 不一致");
        }
        if (run.getTaskId() == null) {
            throw new ReplayProblem(500, "internal", "C3 返回的 Run 缺少 taskId");
        }

        Recording recording = null;
        if (run.getSessionId() != null && !run.getSessionId().isBlank()) {
            // 只用本次已通过 C3 归属校验的 Run 自带的 sessionId，并沿用同一个 projectId。
            recording = recordings.find(projectId, authorization, run.getSessionId()).orElse(null);
        }

        ReplayStatus status = statuses.resolve(run, recording, Instant.now().toEpochMilli());
        ReplaySummary summary = new ReplaySummary(run, status);
        if (recording != null) {
            summary.setRecording(recording);
        }
        return summary;
    }
}
