package com.minibrowser.server.m4.service;

import com.minibrowser.server.contract.model.Recording;
import com.minibrowser.server.contract.model.ReplayStatus;
import com.minibrowser.server.contract.model.ReplaySummary;
import com.minibrowser.server.contract.model.RunDetail;
import com.minibrowser.server.m4.port.RecordingReader;
import com.minibrowser.server.m4.port.RunReader;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.UUID;

/**
 * 回放首屏聚合。只组合 C2/C3 已经冻结的读取接口，不复制事件、artifact 或 Recording 数据。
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
        RunDetail run = runs.get(projectId, authorization, runId);

        Recording recording = null;
        if (run.getSessionId() != null && !run.getSessionId().isBlank()) {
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
