package com.minibrowser.server.m3.run;

import com.minibrowser.server.m3.agent.ActionExecutor;
import com.minibrowser.server.m3.agent.ActionParser;
import com.minibrowser.server.m3.agent.AgentAction;
import com.minibrowser.server.m3.agent.ModelCallException;
import com.minibrowser.server.m3.agent.ModelClient;
import com.minibrowser.server.m3.agent.ModelOutputInvalidException;
import com.minibrowser.server.m3.agent.ModelResponse;
import com.minibrowser.server.m3.agent.ModelThrottledException;
import com.minibrowser.server.m3.agent.PromptBuilder;
import com.minibrowser.server.m3.agent.UsageAccumulator;
import com.minibrowser.server.m3.client.ActionOutcome;
import com.minibrowser.server.m3.client.ControlInfo;
import com.minibrowser.server.m3.client.CreateSessionCommand;
import com.minibrowser.server.m3.client.M3ClientException;
import com.minibrowser.server.m3.client.NodeInfo;
import com.minibrowser.server.m3.client.ObservationInfo;
import com.minibrowser.server.m3.client.ObservationReporter;
import com.minibrowser.server.m3.client.ProfileClient;
import com.minibrowser.server.m3.client.ProfileInfo;
import com.minibrowser.server.m3.client.ScreenshotInfo;
import com.minibrowser.server.m3.client.SessionClient;
import com.minibrowser.server.m3.client.SessionInfo;
import com.minibrowser.server.m3.client.ViewportInfo;
import com.minibrowser.server.m3.config.M3Properties;
import com.minibrowser.server.m3.entity.AgentRunEntity;
import com.minibrowser.server.m3.entity.AgentTaskEntity;
import com.minibrowser.server.m3.event.EventPayloads;
import com.minibrowser.server.m3.event.RunEventWriter;
import com.minibrowser.server.m3.model.Actor;
import com.minibrowser.server.m3.model.RunEventType;
import com.minibrowser.server.m3.model.RunFailReason;
import com.minibrowser.server.m3.model.RunStatus;
import com.minibrowser.server.m3.model.StepErrorCode;
import com.minibrowser.server.m3.repo.AgentRunRepository;
import com.minibrowser.server.m3.repo.AgentTaskRepository;
import com.minibrowser.server.m3.support.TextUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * M3 运行执行器：调度线程真正执行的 Agent 循环（详细设计 05 §2/§3）。
 *
 * <p>每个 run 一个调度线程。模型推理时可以交权并作废本轮决策。已发出的浏览器动作
 * 必须等结果和截图处理完再暂停，交还后重新观察页面。
 */
@Component
public class RunExecutor {

    private static final Logger log = LoggerFactory.getLogger(RunExecutor.class);

    private static final int MAX_HISTORY_LINES = 32;
    private static final int MAX_HISTORY_LINE_CHARS = 600;
    private static final int MAX_OBSERVE_ATTEMPTS = 3;
    private static final int MAX_INVALID_OUTPUT_ATTEMPTS = 2;
    private static final int MAX_CONFLICT_STREAK = 5;
    static final int MAX_EXTRACT_CHARS = 4000;

    private final AgentRunRepository runRepo;
    private final AgentTaskRepository taskRepo;
    private final RunFinisher finisher;
    private final RunRegistry registry;
    private final RunCredentials credentials;
    private final SessionClient sessionClient;
    private final ProfileClient profileClient;
    private final ModelClient modelClient;
    private final PromptBuilder promptBuilder;
    private final ActionParser actionParser;
    private final ActionExecutor actionExecutor;
    private final RunEventWriter writer;
    private final ObservationReporter observationReporter;
    private final M3Properties properties;

    public RunExecutor(AgentRunRepository runRepo, AgentTaskRepository taskRepo, RunFinisher finisher,
                       RunRegistry registry, RunCredentials credentials, SessionClient sessionClient,
                       ProfileClient profileClient, ModelClient modelClient, PromptBuilder promptBuilder,
                       ActionParser actionParser, ActionExecutor actionExecutor, RunEventWriter writer,
                       ObservationReporter observationReporter, M3Properties properties) {
        this.runRepo = runRepo;
        this.taskRepo = taskRepo;
        this.finisher = finisher;
        this.registry = registry;
        this.credentials = credentials;
        this.sessionClient = sessionClient;
        this.profileClient = profileClient;
        this.modelClient = modelClient;
        this.promptBuilder = promptBuilder;
        this.actionParser = actionParser;
        this.actionExecutor = actionExecutor;
        this.writer = writer;
        this.observationReporter = observationReporter;
        this.properties = properties;
    }

    /** RunScheduler 的回调入口：execute 返回即释放并发槽（异常不能逃逸）。 */
    public void execute(String runId) {
        AgentRunEntity initial = runRepo.findById(runId).orElse(null);
        if (initial == null || terminal(initial.getStatus())) {
            credentials.remove(runId);
            return;
        }
        String token = credentials.get(runId);
        AgentTaskEntity task = taskRepo.findById(initial.getTaskId()).orElse(null);
        if (token == null || task == null) {
            finisher.finishFailed(runId, RunFailReason.INTERNAL, "运行凭据或任务数据缺失");
            credentials.remove(runId);
            return;
        }
        RunRegistry.RunHandle handle = registry.register(runId);
        try {
            runLoop(runId, task, token, handle);
        } catch (Throwable t) {
            log.error("m3 run executor crashed runId={}: {}", runId, t.toString(), t);
            try {
                finisher.finishFailed(runId, RunFailReason.INTERNAL, "运行循环内部错误: " + t.getClass().getSimpleName());
            } catch (RuntimeException ex) {
                log.error("m3 run finish after crash failed runId={}: {}", runId, ex.toString());
            }
        } finally {
            registry.unregister(runId);
            credentials.remove(runId);
        }
    }

    // ------------------------------------------------------------------ main loop

    private void runLoop(String runId, AgentTaskEntity task, String token, RunRegistry.RunHandle handle) {
        final String projectId = task.getProjectId();
        final Instant deadlineAt = runRepo.findById(runId).map(AgentRunEntity::getDeadlineAt).orElse(null);
        final Instant startedAt = Instant.now();

        if (handle.isCancelled()) {
            return;
        }

        // queued -> 起跑（仅记录 dequeued；真正 RUNNING 在拿到会话后由 markRunning 写入）
        runRepo.casStatus(runId, List.of(RunStatus.CREATED.name(), RunStatus.QUEUED.name()), RunStatus.QUEUED.name());

        // 1) Profile 快照校验 + profileRef
        String profileRef = null;
        String profileSite = null;
        if (task.getProfileId() != null && !task.getProfileId().isBlank()) {
            ProfileInfo profile;
            try {
                profile = profileClient.getProfile(projectId, token, task.getProfileId());
            } catch (M3ClientException ex) {
                if (ex.status() == 404 || ex.status() == 410) {
                    finisher.finishFailed(runId, RunFailReason.PROFILE_DELETED, "任务绑定的 Profile 不存在或已删除");
                    return;
                }
                finisher.finishFailed(runId, RunFailReason.INTERNAL, "Profile 查询失败: " + ex.code());
                return;
            } catch (RuntimeException ex) {
                finisher.finishFailed(runId, RunFailReason.INTERNAL, "Profile 查询异常");
                return;
            }
            if (profile == null) {
                finisher.finishFailed(runId, RunFailReason.PROFILE_DELETED, "Profile 不存在或已删除");
                return;
            }
            if (profile.currentVersion() != null && task.getProfileVersion() != null
                    && !profile.currentVersion().equals(task.getProfileVersion())) {
                finisher.markWaitingConfig(runId, task.getProfileVersion(), "profile-version-conflict");
                return;
            }
            if (!"VALID".equals(profile.status())) {
                handleProfileConflict(task, runId, "EXPIRED".equals(profile.status())
                        ? "profile-login-required" : "profile-not-verified");
                return;
            }
            profileRef = profile.profileRef();
            profileSite = profile.site();
        }

        // 2) 创建会话（429 worker-capacity-exhausted：退避重试直到拿到额度或 deadline）
        SessionInfo session = createSessionWithBackoff(runId, projectId, token, task, profileRef, handle, deadlineAt);
        if (session == null || session.sessionId() == null || session.sessionId().isBlank()) {
            return;
        }
        String sessionId = session.sessionId();

        if (handle.isCancelled()) {
            stopSessionQuietly(sessionId, projectId, token);
            return;
        }
        boolean running = runRepo.markRunning(runId, sessionId, session.controlVersion(), startedAt) > 0;
        if (!running) {
            // 起跑前已被 stop / deadline 收口：释放刚创建的会话
            stopSessionQuietly(sessionId, projectId, token);
            return;
        }

        int controlVersion = session.controlVersion();
        StepScreenshots screenshots = new StepScreenshots(handle, sessionId, projectId, token);
        String lastUrl = task.getStartUrl();
        UsageAccumulator usage = new UsageAccumulator();
        List<String> history = new ArrayList<>();
        String correctionNote = null;
        String extractResult = null;
        String actionFeedback = null;
        String lastRejectNote = null;
        int conflictStreak = 0;
        int invalidOutputs = 0;
        long modelLatencyMs = 0L;

        while (true) {
            // ---- checkpoint a: 取消 / 终态
            if (handle.isCancelled()) {
                return;
            }
            AgentRunEntity cur = runRepo.findById(runId).orElse(null);
            if (cur == null) {
                return;
            }
            String status = cur.getStatus();
            if (terminal(status)) {
                return;
            }
            String confirmNote = registry.consumeConfirmNote(runId);
            if (confirmNote != null && !confirmNote.isBlank()) {
                lastRejectNote = confirmNote;
            }

            // ---- checkpoint b: 等待人工控制 / 确认
            if (registry.isTakeoverPending(runId) || RunStatus.WAITING_HUMAN.name().equals(status)
                    || RunStatus.WAITING_CONFIRM.name().equals(status)) {
                if (registry.isTakeoverPending(runId) || RunStatus.WAITING_HUMAN.name().equals(status)) {
                    // 接管期间用户可能改变页面，接管前的 extract 快照和动作反馈不再对应当前页面。
                    extractResult = null;
                    actionFeedback = null;
                }
                long waitMs = 1000L;
                if (deadlineAt != null) {
                    waitMs = Math.max(1L, Math.min(1000L, Duration.between(Instant.now(), deadlineAt).toMillis()));
                }
                handle.park(waitMs);
                continue;
            }
            if (!RunStatus.RUNNING.name().equals(status)) {
                handle.park(200L);
                continue;
            }

            // ---- checkpoint: deadline
            if (deadlineAt != null && !Instant.now().isBefore(deadlineAt)) {
                finisher.stopRun(runId, "deadline", Actor.SYSTEM);
                return;
            }

            // ---- checkpoint c: 步数 / 预算
            int steps = cur.getStepsUsed() == null ? 0 : cur.getStepsUsed();
            int maxSteps = cur.getMaxSteps() == null ? properties.getDefaultMaxSteps() : cur.getMaxSteps();
            Integer budget = cur.getBudgetTokens();
            if (steps >= maxSteps) {
                finisher.finishFailed(runId, RunFailReason.LIMIT_STEPS, "达到最大步数 " + maxSteps);
                return;
            }
            if (budget != null && usage.tokensUsed() >= budget) {
                finisher.finishFailed(runId, RunFailReason.LIMIT_BUDGET, "达到 token 预算 " + budget);
                return;
            }

            int stepNo = steps + 1;

            // ---- d: run.step.start
            writer.append(runId, RunEventType.RUN_STEP_START, Actor.SYSTEM, stepNo, null, RunStatus.RUNNING,
                    null, null, null, EventPayloads.runStepStart(lastUrl));

            // ---- e: observe（有限重试）
            ObservationInfo obs = observeWithRetry(runId, sessionId, projectId, token, handle, deadlineAt);
            if (obs == null) {
                return; // observeWithRetry 已经完成终态收口或 run 被取消
            }
            if (obs.url() != null && !obs.url().isBlank()) {
                lastUrl = obs.url();
            }
            int obsVersion = obs.controlVersion();
            if (obsVersion != controlVersion) {
                controlVersion = obsVersion;
                runRepo.updateControlVersion(runId, controlVersion);
            }
            String holder = obs.controlHolder();
            if (holder != null && !"AGENT".equalsIgnoreCase(holder)) {
                // 控制权不在 Agent：等待状态恢复（若 run 已被 takeover 标成 WAITING_HUMAN，下一轮 checkpoint 会 park）
                extractResult = null;
                actionFeedback = null;
                if (!sleepInterruptibly(handle, 300L)) {
                    return;
                }
                continue;
            }
            // 不把登录表单送给模型。只有成功抢到终态的线程才上报，避免用户停止后误改 Profile。
            if (LoginWallDetector.detected(profileSite, obs)) {
                if (handle.isCancelled()) return;
                if (registry.isTakeoverPending(runId)) continue;
                screenshots.capture(steps);
                if (finisher.finishFailed(runId, RunFailReason.LOGIN_REQUIRED, "页面要求重新登录，请验证 Profile 后重新发起任务")) {
                    reportObservationBestEffort(task, runId, "LOGIN_REQUIRED", steps);
                }
                return;
            }
            ScreenshotInfo shot = obs.screenshot();
            String tempKey = shot == null ? null : shot.key();

            // ---- f: 构建 prompt + 调模型
            long modelStartNanos = System.nanoTime();
            if (!handle.beginDecision()) continue;
            ModelResponse response = null;
            RuntimeException failure = null;
            boolean validDecision;
            try {
                PromptBuilder.PromptInput input = new PromptBuilder.PromptInput(
                        task.getGoal(), task.getStartUrl(), maxSteps, budget, stepNo, obs,
                        new ArrayList<>(history), lastRejectNote, correctionNote, extractResult, actionFeedback);
                List<com.minibrowser.server.m3.agent.ChatMessage> messages = promptBuilder.build(input);
                response = modelClient.chat(messages);
            } catch (RuntimeException ex) {
                failure = ex;
            } finally {
                validDecision = handle.endDecision();
            }
            modelLatencyMs = Math.max(0L, (System.nanoTime() - modelStartNanos) / 1_000_000L);
            if (response != null) {
                usage.add(response.promptTokens(), response.completionTokens(), response.cachedTokens());
            }
            if (handle.isCancelled()) return;
            if (!validDecision) {
                // 模型费用已产生，但人工接管前的结果（含 finish 和异常）不得再影响页面或终态。
                extractResult = null;
                actionFeedback = null;
                persistProgress(runId, steps, usage, startedAt);
                continue;
            }
            if (failure != null) {
                screenshots.capture(steps);
                if (failure instanceof ModelThrottledException) {
                    finisher.finishFailed(runId, RunFailReason.MODEL_THROTTLED, safeMessage("模型限流重试耗尽: " + failure.getMessage()));
                } else if (failure instanceof ModelCallException) {
                    finisher.finishFailed(runId, RunFailReason.MODEL_ERROR, safeMessage("模型调用失败: " + failure.getMessage()));
                } else {
                    log.error("m3 model call crashed runId={}: {}", runId, failure.toString());
                    finisher.finishFailed(runId, RunFailReason.MODEL_ERROR, "模型调用异常: " + failure.getClass().getSimpleName());
                }
                return;
            }
            long in = response == null ? 0 : response.promptTokens();
            long cached = response == null ? 0 : response.cachedTokens();
            long out = response == null ? 0 : response.completionTokens();

            // 预算在模型调用后立即复核（超预算的决策不再执行）
            if (budget != null && usage.tokensUsed() >= budget) {
                persistProgress(runId, steps, usage, startedAt);
                screenshots.capture(steps);
                finisher.finishFailed(runId, RunFailReason.LIMIT_BUDGET, "达到 token 预算 " + budget);
                return;
            }

            // ---- 解析决策（非法输出给模型一次纠正机会）
            AgentAction action;
            String content = response == null ? null : response.content();
            try {
                action = actionParser.parse(content);
            } catch (ModelOutputInvalidException ex) {
                invalidOutputs++;
                persistProgress(runId, steps, usage, startedAt);
                if (invalidOutputs >= MAX_INVALID_OUTPUT_ATTEMPTS) {
                    screenshots.capture(steps);
                    finisher.finishFailed(runId, RunFailReason.MODEL_OUTPUT_INVALID,
                            safeMessage("模型输出连续不合法: " + ex.getMessage()));
                    return;
                }
                correctionNote = "无法解析为合法 JSON，请只输出一个合法 JSON 对象。";
                if (content != null) {
                    history.add("Step " + stepNo + " (格式错误): " + TextUtils.truncate(content, 200));
                    trimHistory(history);
                }
                continue;
            }
            invalidOutputs = 0;
            // 本次输出已合法解析；上一次的格式纠正不再适用。未知动作会在下方重新写入纠正提示。
            correctionNote = null;
            String name = action.action();

            // ---- g: 分派
            if ("finish".equals(name)) {
                persistProgress(runId, steps, usage, startedAt);
                Map<String, Object> result = action.result() != null ? action.result() : action.args();
                String summary = action.rationale() != null && !action.rationale().isBlank()
                        ? action.rationale() : "任务完成";
                screenshots.capture(steps);
                finisher.finishSucceeded(runId, result == null ? new LinkedHashMap<>() : result, summary);
                return;
            }

            if ("ask_human".equals(name)) {
                handleAskHuman(runId, sessionId, projectId, token, stepNo, action, tempKey, controlVersion,
                        usage, startedAt, screenshots);
                controlVersion = Math.max(controlVersion, currentMirror(runId, controlVersion));
                history.add("Step " + stepNo + ": ask_human question=" + TextUtils.truncate(String.valueOf(action.question()), 200));
                trimHistory(history);
                correctionNote = null;
                extractResult = null;
                actionFeedback = null;
                // 下一轮顶部若为 WAITING_CONFIRM 则 park 等确认
                continue;
            }

            if ("extract".equals(name)) {
                String extracted = extractText(obs, action);
                Map<String, Object> args = new LinkedHashMap<>(action.args());
                int newSteps = steps + 1;
                writer.append(runId, RunEventType.AGENT_ACTION, Actor.AGENT, stepNo, "extract", RunStatus.RUNNING,
                        null, null, null, EventPayloads.agentAction(args, modelLatencyMs, in, cached, out));
                persistProgress(runId, newSteps, usage, startedAt);
                writer.append(runId, RunEventType.AGENT_OBSERVE, Actor.AGENT, stepNo, "extract", RunStatus.RUNNING,
                        null, null, null, EventPayloads.agentObserve(true, tempKey, null));
                screenshots.capture(stepNo);
                history.add("Step " + stepNo + ": extract(" + TextUtils.truncate(String.valueOf(args), 160) + ") -> "
                        + "已提取 " + extracted.length() + " 字符，结果见下轮 extract 结果区");
                trimHistory(history);
                extractResult = extracted;
                correctionNote = null;
                actionFeedback = null;
                continue;
            }

            if (!AgentAction.ACTUATING.contains(name)) {
                // 未知动作：按输出不合法处理
                correctionNote = "未知动作 " + name + "；允许: " + AgentAction.ACTIONS;
                extractResult = null;
                actionFeedback = null;
                history.add("Step " + stepNo + ": 未知动作 " + name);
                trimHistory(history);
                continue;
            }

            // ---- actuating
            // 执行前检查 run 是否仍为 RUNNING（takeover / confirm / stop 到达时不当场执行）
            AgentRunEntity fresh = runRepo.findById(runId).orElse(null);
            if (fresh == null || terminal(fresh.getStatus()) || handle.isCancelled()) {
                return;
            }
            if (registry.isTakeoverPending(runId) || !RunStatus.RUNNING.name().equals(fresh.getStatus())) {
                continue;
            }
            int newSteps = steps + 1;
            if (newSteps > maxSteps) {
                finisher.finishFailed(runId, RunFailReason.LIMIT_STEPS, "达到最大步数 " + maxSteps);
                return;
            }
            extractResult = null;
            actionFeedback = null;
            Map<String, Object> args = action.args();
            writer.append(runId, RunEventType.AGENT_ACTION, Actor.AGENT, stepNo, name, RunStatus.RUNNING,
                    null, null, null, EventPayloads.agentAction(args, modelLatencyMs, in, cached, out));
            persistProgress(runId, newSteps, usage, startedAt);

            ActionOutcome outcome = null;
            M3ClientException callError = null;
            try {
                outcome = actionExecutor.execute(sessionId, projectId, token, controlVersion, obs, action);
            } catch (M3ClientException ex) {
                callError = ex;
            } catch (RuntimeException ex) {
                log.warn("m3 act crashed runId={} step={}: {}", runId, stepNo, ex.toString());
                callError = new M3ClientException(0, "act-error", ex.getClass().getSimpleName());
            }

            // stop 和超时可在远程 act 期间完成，丢弃迟到的结果。
            if (handle.isCancelled()) return;
            if (callError != null) {
                int httpStatus = callError.status();
                String code = callError.code() == null ? "" : callError.code();
                if (httpStatus == 404) {
                    writer.append(runId, RunEventType.AGENT_OBSERVE, Actor.AGENT, stepNo, name, RunStatus.RUNNING,
                            null, null, null, EventPayloads.agentObserve(false, tempKey, null));
                    finisher.finishFailed(runId, RunFailReason.SESSION_EXPIRED, "浏览器会话已回收: " + code);
                    return;
                }
                if (httpStatus == 403) {
                    writer.append(runId, RunEventType.AGENT_OBSERVE, Actor.AGENT, stepNo, name, RunStatus.RUNNING,
                            null, null, null, EventPayloads.agentObserve(false, tempKey, null));
                    finisher.finishFailed(runId, RunFailReason.INTERNAL, "act 被拒绝: " + code);
                    return;
                }
                if (httpStatus == 503 || code.contains("worker-unavailable") || code.contains("session-lost")) {
                    writer.append(runId, RunEventType.AGENT_OBSERVE, Actor.AGENT, stepNo, name, RunStatus.RUNNING,
                            StepErrorCode.OBSERVE_FAILED.name(), truncateMsg(callError.detail()),
                            null, EventPayloads.agentObserve(false, tempKey, null));
                    finisher.finishFailed(runId, RunFailReason.SESSION_LOST, "浏览器会话丢失: " + code);
                    return;
                }
                boolean conflict = httpStatus == 409 && (code.contains("session-state-conflict")
                        || code.contains("session-version-conflict"));
                StepErrorCode stepCode;
                if (conflict) {
                    stepCode = StepErrorCode.SESSION_STATE_CONFLICT;
                } else if ("observation-stale".equals(code)) {
                    stepCode = StepErrorCode.OBSERVATION_STALE;
                } else {
                    stepCode = StepErrorCode.ACTION_FAILED;
                }
                String message = httpStatus == 400
                        ? "HTTP 400 " + code + "：" + callError.detail() : callError.detail();
                writer.append(runId, RunEventType.AGENT_OBSERVE, Actor.AGENT, stepNo, name, RunStatus.RUNNING,
                        stepCode.name(), truncateMsg(message), null,
                        EventPayloads.agentObserve(false, tempKey, null));
                if (!conflict) screenshots.capture(stepNo);
                history.add("Step " + stepNo + ": " + describe(action) + " -> 失败(" + stepCode.name() + ": "
                        + TextUtils.truncate(code, 80) + ")");
                trimHistory(history);
                if (conflict) {
                    conflictStreak++;
                    actionFeedback = "控制权或会话版本发生冲突，下一步将重新 observe 同步后再决策。";
                    if (conflictStreak >= MAX_CONFLICT_STREAK) {
                        finisher.finishFailed(runId, RunFailReason.SESSION_LOST, "会话控制权持续冲突");
                        return;
                    }
                } else if (httpStatus == 400) {
                    actionFeedback = "上一步动作参数被拒绝（HTTP 400），请检查动作字段和参数，不要因此更换网址或按断网重试。";
                } else {
                    actionFeedback = "上一步动作调用失败（" + stepCode.name() + "：" + code + "），请重新观察页面后再决策。";
                }
                continue;
            }

            conflictStreak = 0;

            // 同步控制权镜像（act 成功或业务失败都可能改变 version）
            if (outcome != null && outcome.controlVersion() != null && outcome.controlVersion() != controlVersion) {
                controlVersion = outcome.controlVersion();
                runRepo.updateControlVersion(runId, controlVersion);
            }
            boolean ok = outcome != null && outcome.ok();
            StepErrorCode stepError = null;
            String errMessage = null;
            String errorCodeText = outcome == null ? "EMPTY_OUTCOME" : outcome.errorCode();
            if (!ok) {
                if (outcome != null && Boolean.TRUE.equals(outcome.staleRef())) {
                    stepError = StepErrorCode.STALE_REF;
                } else if ("OBSERVATION_STALE".equals(errorCodeText) || "observation-stale".equals(errorCodeText)) {
                    stepError = StepErrorCode.OBSERVATION_STALE;
                } else if ("SESSION_STATE_CONFLICT".equals(errorCodeText) || "session-state-conflict".equals(errorCodeText)
                        || "session-version-conflict".equals(errorCodeText)) {
                    stepError = StepErrorCode.SESSION_STATE_CONFLICT;
                } else {
                    stepError = StepErrorCode.ACTION_FAILED;
                }
                errMessage = outcome == null ? "act 返回空结果"
                        : (outcome.errorMessage() != null && !outcome.errorMessage().isBlank()
                        ? outcome.errorMessage() : errorCodeText);
            }
            Boolean pageChanged = outcome == null ? null : outcome.pageChanged();
            writer.append(runId, RunEventType.AGENT_OBSERVE, Actor.AGENT, stepNo, name, RunStatus.RUNNING,
                    stepError == null ? null : stepError.name(), truncateMsg(errMessage), null,
                    EventPayloads.agentObserve(ok, tempKey, pageChanged));
            if (stepError != StepErrorCode.SESSION_STATE_CONFLICT) screenshots.capture(stepNo);
            history.add("Step " + stepNo + ": " + describe(action) + " -> "
                    + (ok ? "ok" + (Boolean.TRUE.equals(pageChanged) ? "（页面已变化）" : "") : "失败(" + errorCodeText + ")"));
            trimHistory(history);
            if (ok) {
                correctionNote = null;
                lastRejectNote = null;
                actionFeedback = null;
            } else if (stepError == StepErrorCode.SESSION_STATE_CONFLICT) {
                actionFeedback = "控制权或版本冲突，下一步会重新 observe 同步。";
            } else {
                actionFeedback = "上一步动作未成功（" + (errorCodeText == null ? "ACTION_FAILED" : errorCodeText)
                        + "），请重新观察页面并调整动作。";
            }
            // 控制权被人类拿走（WS 直接接管）时下一轮会检测到 holder=HUMAN 并等待
        }
    }

    // ------------------------------------------------------------------ session start

    private SessionInfo createSessionWithBackoff(String runId, String projectId, String token, AgentTaskEntity task,
                                                 String profileRef, RunRegistry.RunHandle handle, Instant deadlineAt) {
        CreateSessionCommand cmd = new CreateSessionCommand(runId, profileRef, "run", new ViewportInfo(1280, 720), null);
        long backoffMs = 1000L;
        int transientFailures = 0;
        while (true) {
            if (handle.isCancelled()) {
                return null;
            }
            if (deadlineAt != null && !Instant.now().isBefore(deadlineAt)) {
                finisher.stopRun(runId, "deadline", Actor.SYSTEM);
                return null;
            }
            try {
                return sessionClient.createSession(projectId, token, cmd);
            } catch (M3ClientException ex) {
                int status = ex.status();
                String code = ex.code() == null ? "" : ex.code();
                if (status == 429 || "worker-capacity-exhausted".equals(code)) {
                    if (!sleepInterruptibly(handle, backoffMs)) {
                        return null;
                    }
                    backoffMs = Math.min(15000L, backoffMs * 2);
                    continue;
                }
                if (code.startsWith("profile")) {
                    if (status == 404 || status == 410) {
                        finisher.finishFailed(runId, RunFailReason.PROFILE_DELETED, "Profile 不存在或已删除: " + code);
                        return null;
                    }
                    if (status == 409 || status == 400 || status == 422) {
                        handleProfileConflict(task, runId, code);
                        return null;
                    }
                }
                if (status == 403) {
                    finisher.finishFailed(runId, RunFailReason.INTERNAL, "无权创建会话: " + code);
                    return null;
                }
                if (status == 0 || status >= 500) {
                    transientFailures++;
                    if (transientFailures <= 2) {
                        if (!sleepInterruptibly(handle, 1000L * transientFailures)) {
                            return null;
                        }
                        continue;
                    }
                    finisher.finishFailed(runId, status >= 500 ? RunFailReason.SESSION_LOST : RunFailReason.INTERNAL,
                            "创建会话失败: " + code);
                    return null;
                }
                finisher.finishFailed(runId, RunFailReason.INTERNAL, "创建会话失败: " + status + " " + code);
                return null;
            } catch (RuntimeException ex) {
                transientFailures++;
                if (transientFailures <= 2) {
                    if (!sleepInterruptibly(handle, 1000L * transientFailures)) {
                        return null;
                    }
                    continue;
                }
                log.error("m3 createSession crashed runId={}: {}", runId, ex.toString());
                finisher.finishFailed(runId, RunFailReason.INTERNAL, "创建会话异常");
                return null;
            }
        }
    }

    // ------------------------------------------------------------------ observe

    private ObservationInfo observeWithRetry(String runId, String sessionId, String projectId, String token,
                                             RunRegistry.RunHandle handle, Instant deadlineAt) {
        M3ClientException last = null;
        for (int attempt = 1; attempt <= MAX_OBSERVE_ATTEMPTS; attempt++) {
            if (handle.isCancelled()) {
                return null;
            }
            if (deadlineAt != null && !Instant.now().isBefore(deadlineAt)) {
                finisher.stopRun(runId, "deadline", Actor.SYSTEM);
                return null;
            }
            try {
                ObservationInfo obs = sessionClient.observe(sessionId, projectId, token);
                if (obs != null) {
                    return obs;
                }
                last = new M3ClientException(0, "empty-observation", "M2 observe 返回空");
            } catch (M3ClientException ex) {
                int status = ex.status();
                String code = ex.code() == null ? "" : ex.code();
                if (status == 404 || status == 409) {
                    finisher.finishFailed(runId, RunFailReason.SESSION_EXPIRED, "浏览器会话已回收: " + code);
                    return null;
                }
                if (status == 503 || code.contains("worker-unavailable")) {
                    finisher.finishFailed(runId, RunFailReason.SESSION_LOST, "浏览器会话丢失: " + code);
                    return null;
                }
                if (status == 403) {
                    finisher.finishFailed(runId, RunFailReason.INTERNAL, "observe 被拒绝: " + code);
                    return null;
                }
                last = ex;
            } catch (RuntimeException ex) {
                last = new M3ClientException(0, "observe-error", ex.getClass().getSimpleName());
            }
            if (attempt < MAX_OBSERVE_ATTEMPTS) {
                if (!sleepInterruptibly(handle, 400L * attempt)) {
                    return null;
                }
            }
        }
        log.warn("m3 observe failed after retries runId={} sessionId={}: {}", runId, sessionId,
                last == null ? "unknown" : last.code());
        finisher.finishFailed(runId, RunFailReason.INTERNAL,
                "observe 重试耗尽: " + (last == null ? "unknown" : last.code()));
        return null;
    }

    // ------------------------------------------------------------------ ask_human

    private void handleAskHuman(String runId, String sessionId, String projectId, String token,
                                int stepNo, AgentAction action, String tempKey,
                                int controlVersionBeforeTransfer, UsageAccumulator usage, Instant startedAt,
                                StepScreenshots screenshots) {
        Map<String, Object> args = new LinkedHashMap<>(action.args());
        String question = action.question() != null ? action.question()
                : (args.get("question") == null ? "需要你的确认" : String.valueOf(args.get("question")));
        List<String> options = action.options() == null ? List.of() : action.options();
        args.putIfAbsent("question", question);
        args.putIfAbsent("options", options);

        // 1) agent.action 先写
        writer.append(runId, RunEventType.AGENT_ACTION, Actor.AGENT, stepNo, "ask_human", RunStatus.RUNNING,
                null, null, null, EventPayloads.agentAction(args, null, 0, 0, 0));
        persistProgress(runId, stepNo, usage, startedAt);
        String evidenceKey = screenshots.capture(stepNo);
        if (registry.isCancelled(runId)) return;

        // 2) M2 控制权转给 HUMAN（agent_handover）
        ControlInfo info;
        try {
            info = sessionClient.transferControl(sessionId, projectId, token, "HUMAN", "agent_handover",
                    controlVersionBeforeTransfer);
        } catch (M3ClientException ex) {
            int status = ex.status();
            String code = ex.code() == null ? "" : ex.code();
            if (status == 404) {
                writer.append(runId, RunEventType.AGENT_OBSERVE, Actor.AGENT, stepNo, "ask_human", RunStatus.RUNNING,
                        StepErrorCode.OBSERVE_FAILED.name(), "transferControl 404 " + code, null,
                        EventPayloads.agentObserve(false, tempKey, null));
                finisher.finishFailed(runId, RunFailReason.SESSION_EXPIRED, "浏览器会话已回收: " + code);
                return;
            }
            writer.append(runId, RunEventType.AGENT_OBSERVE, Actor.AGENT, stepNo, "ask_human", RunStatus.RUNNING,
                    StepErrorCode.SESSION_STATE_CONFLICT.name(), truncateMsg("transferControl 失败: " + code),
                    null, EventPayloads.agentObserve(false, tempKey, null));
            return; // 下一步重新 observe 同步控制权版本
        } catch (RuntimeException ex) {
            writer.append(runId, RunEventType.AGENT_OBSERVE, Actor.AGENT, stepNo, "ask_human", RunStatus.RUNNING,
                    StepErrorCode.SESSION_STATE_CONFLICT.name(), "transferControl 异常", null,
                    EventPayloads.agentObserve(false, tempKey, null));
            return;
        }
        Integer newVersion = info == null ? null : info.version();
        int effectiveVersion = newVersion == null ? controlVersionBeforeTransfer : newVersion;

        // 3) 本地状态与确认事件同序提交，stop 不得插入两者之间。
        synchronized (registry.stateLock(runId)) {
            int moved = runRepo.casControl(runId, RunStatus.RUNNING.name(), RunStatus.WAITING_CONFIRM.name(),
                    controlVersionBeforeTransfer, effectiveVersion);
            if (moved == 1) {
                writer.append(runId, RunEventType.CONFIRM_REQUEST, Actor.AGENT, stepNo, "ask_human", RunStatus.WAITING_CONFIRM,
                        null, null, evidenceKey, EventPayloads.confirmRequest(question, options, null));
                writer.append(runId, RunEventType.AGENT_OBSERVE, Actor.AGENT, stepNo, "ask_human", RunStatus.RUNNING,
                        null, null, null, EventPayloads.agentObserve(true, tempKey, null));
                return;
            }
        }
        // 状态已变化，锁外尽力归还控制权。
        try {
            sessionClient.transferControl(sessionId, projectId, token, "AGENT", "user_release", effectiveVersion);
        } catch (RuntimeException ex) {
            log.debug("m3 ask_human revert transferControl failed runId={}: {}", runId, ex.toString());
        }
    }

    // ------------------------------------------------------------------ helpers

    /** 每个执行循环独享。动作后取证，直接结束或首次决策失败时补第 1 帧。 */
    private final class StepScreenshots {
        private final RunRegistry.RunHandle handle;
        private final String sessionId;
        private final String projectId;
        private final String token;
        private int lastStep;
        private long lastAttemptNanos;

        StepScreenshots(RunRegistry.RunHandle handle, String sessionId, String projectId, String token) {
            this.handle = handle;
            this.sessionId = sessionId;
            this.projectId = projectId;
            this.token = token;
        }

        String capture(int steps) {
            int step = Math.max(1, steps);
            if (step <= lastStep || handle.isCancelled()) return null;
            lastStep = step;
            // 导航期间 M2 可能暂时没有帧。只重试取帧，不重试结果不确定的数据库提交。
            for (int attempt = 1; attempt <= 2; attempt++) {
                if (lastAttemptNanos != 0) {
                    long elapsedMs = (System.nanoTime() - lastAttemptNanos) / 1_000_000L;
                    if (elapsedMs < 300 && !sleepInterruptibly(handle, 300 - elapsedMs)) return null;
                }
                if (handle.isCancelled()) return null;
                lastAttemptNanos = System.nanoTime();
                String phase = "snapshot";
                try {
                    var snapshot = sessionClient.createSnapshot(sessionId, projectId, token, "step", step);
                    if (snapshot == null) throw new IllegalStateException("empty snapshot");
                    phase = "persist";
                    String key = finisher.saveScreenshotIfRunning(handle.runId(), step, snapshot);
                    if (key == null) {
                        log.info("m3 screenshot discarded runId={} step={} reason=not-running", handle.runId(), step);
                    }
                    return key;
                } catch (RuntimeException ex) {
                    int status = ex instanceof M3ClientException client ? client.status() : -1;
                    boolean retry = attempt == 1 && phase.equals("snapshot")
                            && (status == 0 || status == 429 || status >= 500)
                            && !handle.isCancelled() && !registry.isTakeoverPending(handle.runId());
                    log.warn("m3 screenshot {} runId={} step={} phase={} attempt={} status={} error={}",
                            retry ? "retry" : "skipped", handle.runId(), step, phase, attempt,
                            status, ex.getClass().getSimpleName());
                    if (!retry) return null;
                }
            }
            return null;
        }
    }

    private void persistProgress(String runId, int steps, UsageAccumulator usage, Instant startedAt) {
        long durationMs = Math.max(0L, Duration.between(startedAt, Instant.now()).toMillis());
        runRepo.updateProgress(runId, steps, usage.tokensUsed(), usage.inputTokens(), usage.cachedTokens(),
                usage.outputTokens(), durationMs);
    }

    private int currentMirror(String runId, int fallback) {
        return runRepo.findById(runId).map(AgentRunEntity::getControlVersion).filter(v -> v != null && v > 0)
                .orElse(fallback);
    }

    private void handleProfileConflict(AgentTaskEntity task, String runId, String code) {
        if (finisher.markWaitingConfig(runId, task.getProfileVersion(), code)
                && "profile-login-required".equals(code)) {
            reportObservationBestEffort(task, runId, "LOGIN_REQUIRED", 0);
        }
    }

    private void reportObservationBestEffort(AgentTaskEntity task, String runId, String result, int stepIndex) {
        if (observationReporter == null || task == null || task.getProfileId() == null || task.getProfileId().isBlank()) {
            return;
        }
        try {
            observationReporter.report(task.getProfileId(), task.getProfileVersion(), result, runId, stepIndex,
                    System.currentTimeMillis());
        } catch (RuntimeException ex) {
            log.warn("m3 report observation failed runId={} step={} error={}", runId, stepIndex, ex.getClass().getSimpleName());
        }
    }

    private static boolean terminal(String status) {
        if (status == null) {
            return true;
        }
        try {
            return RunStatus.valueOf(status).terminal();
        } catch (IllegalArgumentException ex) {
            return true;
        }
    }

    private static String describe(AgentAction action) {
        StringBuilder sb = new StringBuilder(action.action());
        if (action.args() != null && !action.args().isEmpty()) {
            sb.append(' ').append(action.args());
        }
        return TextUtils.truncate(sb.toString(), 400);
    }

    private static void trimHistory(List<String> history) {
        while (history.size() > MAX_HISTORY_LINES) {
            history.remove(0);
        }
        if (!history.isEmpty()) {
            int last = history.size() - 1;
            String line = history.get(last);
            if (line.length() > MAX_HISTORY_LINE_CHARS) {
                history.set(last, TextUtils.truncate(line, MAX_HISTORY_LINE_CHARS));
            }
        }
    }

    static String extractText(ObservationInfo obs, AgentAction action) {
        if (obs == null) return "尚未取得页面观测";
        Map<String, Object> args = action == null || action.args() == null ? Map.of() : action.args();
        Integer ref = ActionParser.asInt(args.get("ref"));
        StringBuilder sb = new StringBuilder();
        if (ref != null) {
            for (NodeInfo node : obs.nodes()) {
                if (node.ref() == ref) {
                    appendNode(sb, node);
                    break;
                }
            }
            if (sb.length() == 0) {
                sb.append("未找到 ref=").append(ref).append(" 对应的节点");
            }
            return TextUtils.truncate(sb.toString().trim(), MAX_EXTRACT_CHARS);
        }
        String visible = obs.visibleText();
        if (visible != null) {
            if (visible.isEmpty()) return "当前页面没有可见正文（visibleText 为空串）";
            return TextUtils.truncate(visible, MAX_EXTRACT_CHARS);
        }
        // 旧服务端没有正文三字段，或新服务端本帧正文不可用：保留原摘要回退。
        if (obs.title() != null) {
            sb.append("标题: ").append(obs.title()).append('\n');
        }
        if (obs.url() != null) {
            sb.append("URL: ").append(obs.url()).append('\n');
        }
        for (NodeInfo node : obs.nodes()) {
            sb.append('#').append(node.ref()).append(' ');
            appendNode(sb, node);
            sb.append('\n');
        }
        return TextUtils.truncate(sb.toString().trim(), MAX_EXTRACT_CHARS);
    }

    private static void appendNode(StringBuilder sb, NodeInfo node) {
        if (node.role() != null && !node.role().isBlank()) {
            sb.append('[').append(node.role()).append("] ");
        }
        if (node.name() != null && !node.name().isBlank()) {
            sb.append(node.name());
        }
        if (node.value() != null && !node.value().isBlank()) {
            sb.append(sb.length() > 0 ? " = " : "").append(TextUtils.truncate(node.value(), 1000));
        }
    }

    private void stopSessionQuietly(String sessionId, String projectId, String token) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            sessionClient.stopSession(sessionId, projectId, token);
        } catch (RuntimeException ex) {
            log.debug("m3 stopSession after race failed sessionId={}: {}", sessionId, ex.toString());
        }
    }

    private static boolean sleepInterruptibly(RunRegistry.RunHandle handle, long ms) {
        long end = System.currentTimeMillis() + Math.max(0L, ms);
        while (System.currentTimeMillis() < end) {
            if (handle.isCancelled()) {
                return false;
            }
            try {
                Thread.sleep(Math.min(100L, Math.max(1L, end - System.currentTimeMillis())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return !handle.isCancelled();
    }

    private static String safeMessage(String message) {
        return TextUtils.truncate(message == null ? "" : message, 500);
    }

    private static String truncateMsg(String message) {
        return message == null ? null : TextUtils.truncate(message, 500);
    }
}
