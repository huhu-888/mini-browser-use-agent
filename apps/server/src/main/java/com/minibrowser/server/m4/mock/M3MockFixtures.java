package com.minibrowser.server.m4.mock;

import com.minibrowser.server.contract.model.ActionType;
import com.minibrowser.server.contract.model.RunArtifact;
import com.minibrowser.server.contract.model.RunDetail;
import com.minibrowser.server.contract.model.RunDetailEvidenceScreenshotsInner;
import com.minibrowser.server.contract.model.RunEventType;
import com.minibrowser.server.contract.model.RunStatus;
import com.minibrowser.server.contract.model.SessionStatus;
import com.minibrowser.server.contract.model.TaskDetail;
import com.minibrowser.server.contract.model.TaskEvent;
import com.minibrowser.server.contract.model.TaskHistoryItem;
import com.minibrowser.server.contract.model.TaskSource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * M3 Mock 的固定契约样例：一个成功 Run、一个失败 Run。
 *
 * <p>所有值都按 OpenAPI 生成模型构造，不使用数据库。M3 真实实现完成后，
 * 关闭 {@code app.m4.mock-c3.enabled} 即可整组退出，不改变 M4 页面和聚合逻辑。
 */
public final class M3MockFixtures {

    public static final UUID SUCCESS_TASK_ID =
            UUID.fromString("11111111-1111-4111-8111-111111111111");
    public static final UUID SUCCESS_RUN_ID =
            UUID.fromString("11111111-1111-4111-8111-222222222222");
    public static final UUID FAILURE_TASK_ID =
            UUID.fromString("22222222-2222-4222-8222-333333333333");
    public static final UUID FAILURE_RUN_ID =
            UUID.fromString("22222222-2222-4222-8222-444444444444");

    public static final String SUCCESS_SESSION_ID = "m4-demo-session-success";
    public static final String FAILURE_SESSION_ID = "m4-demo-session-failed";

    private static final long BASE_TIME = Instant.parse("2026-12-15T02:00:00Z").toEpochMilli();
    private static final long SUCCESS_STARTED_AT = BASE_TIME + 500;
    private static final long FAILURE_STARTED_AT = BASE_TIME + 1_000;
    private static final long RETENTION_UNTIL =
            BASE_TIME + Duration.ofDays(30).toMillis();

    private static final RunDetail SUCCESS_RUN = successRun();
    private static final RunDetail FAILURE_RUN = failureRun();
    private static final TaskDetail SUCCESS_TASK = successTask();
    private static final TaskDetail FAILURE_TASK = failureTask();
    private static final List<TaskEvent> SUCCESS_EVENTS = List.copyOf(successEvents());
    private static final List<TaskEvent> FAILURE_EVENTS = List.copyOf(failureEvents());
    private static final List<RunArtifact> SUCCESS_ARTIFACTS =
            List.copyOf(successArtifacts());
    private static final List<RunArtifact> FAILURE_ARTIFACTS =
            List.copyOf(failureArtifacts());

    private M3MockFixtures() {
    }

    public static Optional<TaskDetail> findTask(UUID taskId, UUID requestedRunId) {
        TaskDetail task;
        if (SUCCESS_TASK_ID.equals(taskId)) {
            task = SUCCESS_TASK;
        } else if (FAILURE_TASK_ID.equals(taskId)) {
            task = FAILURE_TASK;
        } else {
            return Optional.empty();
        }
        if (requestedRunId != null && !requestedRunId.equals(task.getCurrentRun().getRunId())) {
            return Optional.empty();
        }
        return Optional.of(task);
    }

    public static Optional<RunDetail> findRun(UUID runId) {
        if (SUCCESS_RUN_ID.equals(runId)) {
            return Optional.of(SUCCESS_RUN);
        }
        if (FAILURE_RUN_ID.equals(runId)) {
            return Optional.of(FAILURE_RUN);
        }
        return Optional.empty();
    }

    public static List<TaskEvent> events(UUID runId) {
        if (SUCCESS_RUN_ID.equals(runId)) {
            return SUCCESS_EVENTS;
        }
        if (FAILURE_RUN_ID.equals(runId)) {
            return FAILURE_EVENTS;
        }
        return List.of();
    }

    public static List<RunArtifact> artifacts(UUID runId) {
        if (SUCCESS_RUN_ID.equals(runId)) {
            return SUCCESS_ARTIFACTS;
        }
        if (FAILURE_RUN_ID.equals(runId)) {
            return FAILURE_ARTIFACTS;
        }
        return List.of();
    }

    private static RunDetail successRun() {
        String firstShot = evidenceKey(SUCCESS_SESSION_ID, 1, 4);
        String secondShot = evidenceKey(SUCCESS_SESSION_ID, 2, 6);
        return new RunDetail(SUCCESS_RUN_ID, SUCCESS_TASK_ID, RunStatus.SUCCEEDED, 1, BASE_TIME)
                .sessionId(SUCCESS_SESSION_ID)
                .sessionStatus(SessionStatus.STOPPED)
                .stepsUsed(2)
                .maxSteps(10)
                .budgetTokens(200_000)
                .tokensUsed(1_240)
                .inputTokens(900)
                .cachedTokens(100)
                .outputTokens(340)
                .durationMs(4_200)
                .result(Map.of("summary", "示例订单已提交"))
                .evidenceScreenshots(List.of(
                        new RunDetailEvidenceScreenshotsInner(1, firstShot),
                        new RunDetailEvidenceScreenshotsInner(2, secondShot)
                ))
                .startedAt(SUCCESS_STARTED_AT)
                .deadlineAt(BASE_TIME + 600_000)
                .finishedAt(BASE_TIME + 4_700)
                .evidenceRetentionUntil(RETENTION_UNTIL)
                .createdAt(BASE_TIME);
    }

    private static RunDetail failureRun() {
        String firstShot = evidenceKey(FAILURE_SESSION_ID, 1, 4);
        String failedShot = evidenceKey(FAILURE_SESSION_ID, 2, 6);
        return new RunDetail(FAILURE_RUN_ID, FAILURE_TASK_ID, RunStatus.FAILED, 1, BASE_TIME)
                .sessionId(FAILURE_SESSION_ID)
                .sessionStatus(SessionStatus.STOPPED)
                .stepsUsed(2)
                .maxSteps(10)
                .budgetTokens(200_000)
                .tokensUsed(980)
                .inputTokens(700)
                .cachedTokens(80)
                .outputTokens(280)
                .durationMs(2_600)
                .errorCode("MODEL_ERROR")
                .errorMessage("页面元素在动作执行前已失效")
                .failureSeq(6L)
                .evidenceScreenshots(List.of(
                        new RunDetailEvidenceScreenshotsInner(1, firstShot),
                        new RunDetailEvidenceScreenshotsInner(2, failedShot)
                ))
                .startedAt(FAILURE_STARTED_AT)
                .deadlineAt(BASE_TIME + 600_000)
                .finishedAt(BASE_TIME + 3_600)
                .evidenceRetentionUntil(RETENTION_UNTIL)
                .createdAt(BASE_TIME);
    }

    private static TaskDetail successTask() {
        TaskDetail task = new TaskDetail(
                SUCCESS_TASK_ID,
                "M4 成功回放样例",
                "打开示例商城并完成一次下单",
                "https://shop.example.test/checkout",
                BASE_TIME
        );
        task.setCurrentRun(SUCCESS_RUN);
        task.setHistory(List.of(new TaskHistoryItem(
                SUCCESS_RUN_ID, RunStatus.SUCCEEDED, BASE_TIME)));
        task.setSource(TaskSource.MANUAL);
        return task;
    }

    private static TaskDetail failureTask() {
        TaskDetail task = new TaskDetail(
                FAILURE_TASK_ID,
                "M4 失败回放样例",
                "打开示例商城并提交订单",
                "https://shop.example.test/checkout",
                BASE_TIME
        );
        task.setCurrentRun(FAILURE_RUN);
        TaskHistoryItem history = new TaskHistoryItem(
                FAILURE_RUN_ID, RunStatus.FAILED, BASE_TIME);
        history.setErrorCode("MODEL_ERROR");
        task.setHistory(List.of(history));
        task.setSource(TaskSource.MANUAL);
        return task;
    }

    private static List<TaskEvent> successEvents() {
        List<TaskEvent> events = new ArrayList<>();
        events.add(event(SUCCESS_RUN_ID, 1, BASE_TIME,
                RunEventType.RUN_CREATED, TaskEvent.ActorEnum.SYSTEM,
                null, null, null, null, null, null,
                payload("goal", "打开示例商城并完成一次下单",
                        "startUrl", "https://shop.example.test/checkout")));
        events.add(event(SUCCESS_RUN_ID, 2, SUCCESS_STARTED_AT,
                RunEventType.RUN_STEP_START,
                TaskEvent.ActorEnum.SYSTEM, 1, null, null, null, null, null,
                payload("step", 1)));
        events.add(event(SUCCESS_RUN_ID, 3, SUCCESS_STARTED_AT + 400,
                RunEventType.AGENT_ACTION,
                TaskEvent.ActorEnum.AGENT, 1, ActionType.NAVIGATE, null, null, null, null,
                actionPayload(Map.of("url", "https://shop.example.test/checkout"))));
        events.add(event(SUCCESS_RUN_ID, 4, SUCCESS_STARTED_AT + 900,
                RunEventType.AGENT_OBSERVE,
                TaskEvent.ActorEnum.AGENT, 1, null, null, null, null,
                evidenceKey(SUCCESS_SESSION_ID, 1, 4),
                observePayload(true, true)));
        events.add(event(SUCCESS_RUN_ID, 5, SUCCESS_STARTED_AT + 1_800,
                RunEventType.AGENT_ACTION,
                TaskEvent.ActorEnum.AGENT, 2, ActionType.CLICK, null, null, null, null,
                actionPayload(Map.of("ref", 3, "text", "提交订单"))));
        events.add(event(SUCCESS_RUN_ID, 6, SUCCESS_STARTED_AT + 2_300,
                RunEventType.AGENT_OBSERVE,
                TaskEvent.ActorEnum.AGENT, 2, null, null, null, null,
                evidenceKey(SUCCESS_SESSION_ID, 2, 6),
                observePayload(true, true)));
        events.add(event(SUCCESS_RUN_ID, 7, SUCCESS_STARTED_AT + 4_200,
                RunEventType.RUN_FINISHED,
                TaskEvent.ActorEnum.SYSTEM, null, null, RunStatus.SUCCEEDED,
                null, null, null,
                finishedPayload(2, 4_200, 1_240, null)));
        return events;
    }

    private static List<TaskEvent> failureEvents() {
        List<TaskEvent> events = new ArrayList<>();
        events.add(event(FAILURE_RUN_ID, 1, BASE_TIME,
                RunEventType.RUN_CREATED, TaskEvent.ActorEnum.SYSTEM,
                null, null, null, null, null, null,
                payload("goal", "打开示例商城并提交订单",
                        "startUrl", "https://shop.example.test/checkout")));
        events.add(event(FAILURE_RUN_ID, 2, FAILURE_STARTED_AT,
                RunEventType.RUN_STEP_START,
                TaskEvent.ActorEnum.SYSTEM, 1, null, null, null, null, null,
                payload("step", 1)));
        events.add(event(FAILURE_RUN_ID, 3, FAILURE_STARTED_AT + 300,
                RunEventType.AGENT_ACTION,
                TaskEvent.ActorEnum.AGENT, 1, ActionType.CLICK, null, null, null, null,
                actionPayload(Map.of("ref", 3, "text", "提交订单"))));
        events.add(event(FAILURE_RUN_ID, 4, FAILURE_STARTED_AT + 800,
                RunEventType.AGENT_OBSERVE,
                TaskEvent.ActorEnum.AGENT, 1, null, null, null, null,
                evidenceKey(FAILURE_SESSION_ID, 1, 4),
                observePayload(true, true)));
        events.add(event(FAILURE_RUN_ID, 5, FAILURE_STARTED_AT + 1_500,
                RunEventType.AGENT_ACTION,
                TaskEvent.ActorEnum.AGENT, 2, ActionType.TYPE, null, null, null, null,
                actionPayload(Map.of("text", "备注：请尽快发货"))));
        events.add(event(FAILURE_RUN_ID, 6, FAILURE_STARTED_AT + 2_000,
                RunEventType.AGENT_OBSERVE,
                TaskEvent.ActorEnum.AGENT, 2, null, null,
                TaskEvent.ErrorCodeEnum.STALE_REF, "页面元素在动作执行前已失效",
                evidenceKey(FAILURE_SESSION_ID, 2, 6),
                observePayload(false, false)));
        events.add(event(FAILURE_RUN_ID, 7, FAILURE_STARTED_AT + 2_600,
                RunEventType.RUN_FINISHED,
                TaskEvent.ActorEnum.SYSTEM, null, null, RunStatus.FAILED,
                TaskEvent.ErrorCodeEnum.MODEL_ERROR, "页面元素在动作执行前已失效",
                null, finishedPayload(2, 2_600, 980, 6L)));
        return events;
    }

    private static List<RunArtifact> successArtifacts() {
        return List.of(
                artifact(4, SUCCESS_STARTED_AT + 900, 1, SUCCESS_RUN_ID, SUCCESS_SESSION_ID),
                artifact(6, SUCCESS_STARTED_AT + 2_300, 2, SUCCESS_RUN_ID, SUCCESS_SESSION_ID)
        );
    }

    private static List<RunArtifact> failureArtifacts() {
        return List.of(
                artifact(4, FAILURE_STARTED_AT + 800, 1, FAILURE_RUN_ID, FAILURE_SESSION_ID),
                artifact(6, FAILURE_STARTED_AT + 2_000, 2, FAILURE_RUN_ID, FAILURE_SESSION_ID)
        );
    }

    private static RunArtifact artifact(long seq,
                                        long ts,
                                        int step,
                                        UUID runId,
                                        String sessionId) {
        return new RunArtifact(
                evidenceKey(sessionId, step, seq),
                RunArtifact.KindEnum.SCREENSHOT,
                seq,
                ts,
                "step-" + step + "-seq-" + seq + ".jpg",
                "image/jpeg",
                48_128L,
                "/api/runs/" + runId + "/artifacts/content?seq=" + seq
        )
                .step(step)
                .width(1280)
                .height(720)
                .retentionUntil(RETENTION_UNTIL);
    }

    private static TaskEvent event(UUID runId,
                                   long seq,
                                   long ts,
                                   RunEventType type,
                                   TaskEvent.ActorEnum actor,
                                   Integer step,
                                   ActionType action,
                                   RunStatus status,
                                   TaskEvent.ErrorCodeEnum errorCode,
                                   String errorMessage,
                                   String screenshotKey,
                                   Map<String, Object> payload) {
        return new TaskEvent(
                runId.toString(),
                seq, ts, type, actor, step, action, status, errorCode,
                errorMessage, screenshotKey, payload
        );
    }

    private static Map<String, Object> actionPayload(Map<String, Object> args) {
        return payload(
                "args", args,
                "latencyMs", 0,
                "usage", payload("inputTokens", 120, "cachedTokens", 20, "outputTokens", 40)
        );
    }

    private static Map<String, Object> observePayload(boolean ok, boolean pageChanged) {
        return payload(
                "ok", ok,
                "tempScreenshotKey", null,
                "pageChanged", pageChanged
        );
    }

    private static Map<String, Object> finishedPayload(int steps,
                                                       long durationMs,
                                                       int tokensUsed,
                                                       Long failureSeq) {
        return payload(
                "result", Map.of("summary", failureSeq == null ? "示例完成" : "未完成"),
                "steps", steps,
                "durationMs", durationMs,
                "tokensUsed", tokensUsed,
                "failureSeq", failureSeq
        );
    }

    private static Map<String, Object> payload(Object... pairs) {
        Map<String, Object> value = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            value.put((String) pairs[i], pairs[i + 1]);
        }
        return value;
    }

    private static String evidenceKey(String sessionId, int step, long seq) {
        return "snap-" + sessionId + "-step-" + step + "-seq-" + seq + ".jpg";
    }
}
