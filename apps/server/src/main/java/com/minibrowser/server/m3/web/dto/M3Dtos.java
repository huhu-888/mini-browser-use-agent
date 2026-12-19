package com.minibrowser.server.m3.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.minibrowser.server.m3.model.ArtifactKind;
import com.minibrowser.server.m3.model.RunEventType;
import com.minibrowser.server.m3.model.RunStatus;
import com.minibrowser.server.m3.model.TaskSource;

import java.util.List;
import java.util.Map;

/**
 * M3 HTTP 契约 DTO（与 packages/contracts/src/types.ts / openapi v0.1 逐字段对齐）。
 * 全部用不可变 record；时间对外一律 UTC 毫秒 long，JSON 字段名由组件名决定。
 */
public final class M3Dtos {
    private M3Dtos() {}

    public record RunTaskRequest(
            String goal,
            String startUrl,
            String title,
            String caseId,
            String profileId,
            Integer profileVersion,
            Integer maxSteps,
            Integer deadlineSeconds,
            Integer budgetTokens,
            TaskSource source) {}

    public record RunTaskResponse(String taskId, String runId, RunStatus status, long createdAt) {}

    public record StopRunRequest(String reason) {}

    public record RunStatusResponse(String runId, RunStatus status, int controlVersion, boolean asyncPending) {}

    public record TakeoverResponse(String runId, RunStatus status, int controlVersion, String sessionId, String frameWsUrl) {}

    public record ConfirmRequest(String decision, String note, Integer controlVersion) {}

    public record ConfirmResponse(String runId, RunStatus status, Integer rejectCount) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record TaskEvent(
            String runId,
            int seq,
            long ts,
            RunEventType type,
            String actor,
            Integer step,
            String action,
            RunStatus status,
            String errorCode,
            String errorMessage,
            String screenshotKey,
            Map<String, Object> payload) {}

    public record TaskEventPage(String runId, List<TaskEvent> items, int nextAfterSeq, boolean hasMore) {}

    public record EvidenceShot(int step, String objectKey) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record RunDetail(
            String runId,
            String taskId,
            RunStatus status,
            String sessionId,
            String sessionStatus,
            int controlVersion,
            int stepsUsed,
            int maxSteps,
            int budgetTokens,
            int tokensUsed,
            int inputTokens,
            int cachedTokens,
            int outputTokens,
            Integer durationMs,
            Map<String, Object> result,
            String errorCode,
            String errorMessage,
            Integer failureSeq,
            List<EvidenceShot> evidenceScreenshots,
            Long startedAt,
            Long deadlineAt,
            Long finishedAt,
            Long evidenceRetentionUntil,
            long createdAt) {}

    public record TaskSummary(
            String taskId,
            String title,
            String currentRunId,
            RunStatus status,
            Integer stepsUsed,
            Integer maxSteps,
            Integer tokensUsed,
            Integer durationMs,
            String resultSummary,
            long createdAt,
            TaskSource source) {}

    public record TaskList(List<TaskSummary> items, long total, int page, int size) {}

    public record TaskHistoryItem(String runId, RunStatus status, String errorCode, long createdAt) {}

    public record TaskDetail(
            String taskId,
            String title,
            String goal,
            String startUrl,
            String caseId,
            String profileId,
            Integer profileVersion,
            long createdAt,
            RunDetail currentRun,
            List<TaskHistoryItem> history,
            TaskSource source) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record RunArtifact(
            String artifactKey,
            ArtifactKind kind,
            Integer step,
            int seq,
            long ts,
            String fileName,
            String mimeType,
            long sizeBytes,
            Integer width,
            Integer height,
            String contentPath,
            Long retentionUntil) {}

    public record RunArtifactPage(String runId, List<RunArtifact> items, int nextAfterSeq, boolean hasMore) {}

    public record CaseParam(
            String key,
            String label,
            String type,
            String defaultValue,
            Boolean required,
            List<String> options) {}

    public record CaseItem(
            String caseId,
            String code,
            String title,
            String description,
            String startUrl,
            String goalTemplate,
            List<CaseParam> params) {}

    public record CaseList(List<CaseItem> items) {}
}
