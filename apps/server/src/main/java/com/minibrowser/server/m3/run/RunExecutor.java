package com.minibrowser.server.m3.run;

import com.minibrowser.server.m3.agent.ActionExecutor;
import com.minibrowser.server.m3.agent.ActionParser;
import com.minibrowser.server.m3.agent.AgentAction;
import com.minibrowser.server.m3.agent.SensitiveAction;
import com.minibrowser.server.m3.agent.ChatMessage;
import com.minibrowser.server.m3.client.ObservationImage;
import com.minibrowser.server.m3.agent.ObservationExtractor;
import com.minibrowser.server.m3.agent.ResultFields;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import jakarta.annotation.PreDestroy;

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
    private final TransactionTemplate transactions;
    private final ScheduledThreadPoolExecutor decisionTimer = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "m3-decision-snapshot");
        thread.setDaemon(true);
        return thread;
    });

    public RunExecutor(AgentRunRepository runRepo, AgentTaskRepository taskRepo, RunFinisher finisher,
                       RunRegistry registry, RunCredentials credentials, SessionClient sessionClient,
                       ProfileClient profileClient, ModelClient modelClient, PromptBuilder promptBuilder,
                       ActionParser actionParser, ActionExecutor actionExecutor, RunEventWriter writer,
                       ObservationReporter observationReporter, M3Properties properties,
                       PlatformTransactionManager transactionManager) {
        decisionTimer.setRemoveOnCancelPolicy(true);
        this.transactions = new TransactionTemplate(transactionManager);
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

    @PreDestroy
    public void stopTimer() {
        decisionTimer.shutdownNow();
    }

    void rejectBeforeStart(String runId) {
        try {
            finisher.finishFailed(runId, RunFailReason.INTERNAL, "任务未能进入执行队列，请重新发起");
        } finally {
            credentials.remove(runId);
        }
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
        ResultFields resultFields = new ResultFields(task.getGoal());
        UsageAccumulator usage = new UsageAccumulator();
        List<String> history = new ArrayList<>();
        String correctionNote = null;
        String extractResult = null;
        String actionFeedback = null;
        String lastRejectNote = null;
        SensitiveAction pendingRisk = null;
        int riskSeq = 0;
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
            if (stopIfExpired(runId, deadlineAt)) return;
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

            // 只给下一次决策机会，过期、接管、观测变化和驳回都不会保留许可。
            var grant = handle.consumeApproval();
            SensitiveAction approved = grant != null && grant.seq() == riskSeq
                    && grant.version() == cur.getControlVersion() ? pendingRisk : null;
            pendingRisk = null;
            riskSeq = 0;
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
            if (stopIfExpired(runId, deadlineAt)) return;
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
                screenshots.captureTerminal(steps, TerminalEvidence.LOGIN_WALL);
                if (finisher.finishFailed(runId, RunFailReason.LOGIN_REQUIRED, "页面要求重新登录，请验证 Profile 后重新发起任务")) {
                    reportObservationBestEffort(task, runId, "LOGIN_REQUIRED", steps);
                }
                return;
            }
            ScreenshotInfo shot = obs.screenshot();
            String tempKey = shot == null ? null : shot.key();

            if (approved != null && grant.version() == obs.controlVersion()) {
                actionFeedback = "用户仅批准了刚才请求的点击。重新核对页面和目标，保持一致时才能执行。";
            }

            // ---- f: 构建 prompt + 调模型
            long modelStartNanos = System.nanoTime();
            if (!handle.beginDecision()) continue;
            ModelResponse response = null;
            RuntimeException failure = null;
            boolean validDecision;
            try (var watch = screenshots.new DecisionWatch(steps, deadlineAt)) {
                PromptBuilder.PromptInput input = new PromptBuilder.PromptInput(
                        task.getGoal(), task.getStartUrl(), maxSteps, budget, stepNo, obs,
                        new ArrayList<>(history), lastRejectNote, correctionNote, extractResult, actionFeedback);
                List<ChatMessage> messages = promptBuilder.build(input);
                if (task.getProfileId() == null && properties.getModel().isVisionEnabled() && !messages.isEmpty()) {
                    String jpeg = ObservationImage.read(properties.getContractBaseUrl(), sessionId, obs);
                    int last = messages.size() - 1;
                    if (jpeg != null && "user".equals(messages.get(last).role())) {
                        messages = new ArrayList<>(messages);
                        messages.set(last, new ChatMessage("user", messages.get(last).content(), jpeg));
                    }
                }
                if (handle.decisionActive() && !expired(deadlineAt)) response = modelClient.chat(messages);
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
            if (expired(deadlineAt)) {
                // 迟到的决策已消耗额度，只记用量，不执行动作也不进入确认。
                persistProgress(runId, steps, usage, startedAt);
                finisher.stopRun(runId, "deadline", Actor.SYSTEM);
                return;
            }
            if (!validDecision) {
                // 模型费用已产生，但人工接管前的结果（含 finish 和异常）不得再影响页面或终态。
                extractResult = null;
                actionFeedback = null;
                persistProgress(runId, steps, usage, startedAt);
                continue;
            }
            if (failure != null) {
                screenshots.captureTerminal(steps, TerminalEvidence.MODEL_FAILURE);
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
                screenshots.captureTerminal(steps, TerminalEvidence.LIMIT_BUDGET);
                finisher.finishFailed(runId, RunFailReason.LIMIT_BUDGET, "达到 token 预算 " + budget);
                return;
            }

            // ---- 解析决策（非法输出给模型一次纠正机会）
            AgentAction action;
            Map<String, Object> verifiedResult = null;
            String structured = null;
            String content = response == null ? null : response.content();
            try {
                action = actionParser.parse(content);
                if ("extract".equals(action.action()) && action.args().containsKey("schema")) {
                    structured = ObservationExtractor.extract(obs, action);
                } else if ("finish".equals(action.action())) {
                    verifiedResult = resultFields.verify(action.result() != null ? action.result() : action.args(), obs);
                }
            } catch (ModelOutputInvalidException ex) {
                invalidOutputs++;
                persistProgress(runId, steps, usage, startedAt);
                if (invalidOutputs >= MAX_INVALID_OUTPUT_ATTEMPTS) {
                    screenshots.captureTerminal(steps, TerminalEvidence.MODEL_OUTPUT_INVALID);
                    finisher.finishFailed(runId, RunFailReason.MODEL_OUTPUT_INVALID,
                            safeMessage("模型输出连续不合法: " + ex.getMessage()));
                    return;
                }
                correctionNote = ex.getMessage() != null && (ex.getMessage().startsWith("extract.schema ")
                        || ex.getMessage().startsWith("finish.result "))
                        ? ex.getMessage() : "无法解析为合法 JSON，请只输出一个合法 JSON 对象。";
                if (content != null) {
                    history.add("Step " + stepNo + " (格式错误，已省略原始输出)");
                    trimHistory(history);
                }
                continue;
            }
            invalidOutputs = 0;
            // 本次输出已合法解析；上一次的格式纠正不再适用。未知动作会在下方重新写入纠正提示。
            correctionNote = null;
            SensitiveAction risk = SensitiveAction.detect(obs, action);
            if (risk != null && (risk.manualOnly() || !risk.equals(approved)
                    || grant.version() != obs.controlVersion())) {
                action = risk.question();
            }
            String name = action.action();

            if (stopIfExpired(runId, deadlineAt)) return;
            // ---- g: 分派
            if ("finish".equals(name)) {
                persistProgress(runId, steps, usage, startedAt);
                String summary = action.rationale() != null && !action.rationale().isBlank()
                        ? action.rationale() : "任务完成";
                if (!verifiedResult.equals(action.result() != null ? action.result() : action.args())) {
                    summary = "已根据浏览器观测核对正文主标题，无法提取时保留空值。";
                }
                screenshots.captureTerminal(steps, TerminalEvidence.FINISH);
                if (finisher.finishSucceeded(runId, verifiedResult, summary)) return;
                // 可能已有接管或停止，交给循环顶部读取实际状态。
                continue;
            }

            if ("ask_human".equals(name)) {
                int opened = handleAskHuman(runId, sessionId, projectId, token, stepNo, action, tempKey,
                        controlVersion, usage, startedAt, screenshots, deadlineAt, risk != null && risk.manualOnly());
                if (opened > 0 && risk != null && !risk.manualOnly()) {
                    pendingRisk = risk;
                    riskSeq = opened;
                }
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
                String extracted = structured == null ? extractText(obs, action) : structured;
                Map<String, Object> args = new LinkedHashMap<>(action.args());
                int newSteps = steps + 1;
                writer.append(runId, RunEventType.AGENT_ACTION, Actor.AGENT, stepNo, "extract", RunStatus.RUNNING,
                        null, null, null, EventPayloads.agentAction(args, modelLatencyMs, in, cached, out));
                persistProgress(runId, newSteps, usage, startedAt);
                writer.append(runId, RunEventType.AGENT_OBSERVE, Actor.AGENT, stepNo, "extract", RunStatus.RUNNING,
                        null, null, null, EventPayloads.agentObserve(true, tempKey, null));
                screenshots.capture(stepNo);
                history.add("Step " + stepNo + ": extract(" + TextUtils.truncate(EventPayloads.safeArgs(args).toString(), 160) + ") -> "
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

            if (handle.isCancelled() || stopIfExpired(runId, deadlineAt)) return;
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
            if (handle.isCancelled() || stopIfExpired(runId, deadlineAt)) return;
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

    private static boolean expired(Instant deadline) {
        return deadline != null && !Instant.now().isBefore(deadline);
    }

    private boolean stopIfExpired(String runId, Instant deadline) {
        if (!expired(deadline)) return false;
        finisher.stopRun(runId, "deadline", Actor.SYSTEM);
        return true;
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
                    long remaining = deadlineAt == null ? 3_600_000L
                            : Math.max(0L, Duration.between(Instant.now(), deadlineAt).toMillis());
                    long delay = Math.min(remaining, Math.max(backoffMs, ex.retryAfterMs()));
                    if (!sleepInterruptibly(handle, delay)) {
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
                // 只有 M2 明确保证未创建可用会话的 503 才能重发一次。
                if (status == 503 && "worker-unavailable".equals(code)) {
                    if (++transientFailures == 1 && sleepInterruptibly(handle, 1000L)) continue;
                    if (!handle.isCancelled()) {
                        finisher.finishFailed(runId, RunFailReason.SESSION_LOST, "浏览器暂时不可用");
                    }
                    return null;
                }
                if (status == 0 || status >= 500) {
                    unknownSessionResult(runId, projectId, token, handle);
                } else {
                    finisher.finishFailed(runId, RunFailReason.INTERNAL, "创建会话失败: " + status + " " + code);
                }
                return null;
            } catch (RuntimeException ex) {
                log.warn("m3 createSession error runId={} type={}", runId, ex.getClass().getSimpleName());
                unknownSessionResult(runId, projectId, token, handle);
                return null;
            }
        }
    }

    private void unknownSessionResult(String runId, String projectId, String token, RunRegistry.RunHandle handle) {
        if (handle.isCancelled()) return;
        // POST 没有幂等保证，未查询到也可能只是上游尚未提交。
        String message = "无法确认会话是否已创建，请先检查浏览器会话列表再重试";
        try {
            if (sessionClient.hasReadySession(projectId, token, runId)) {
                message = "发现关联的浏览器会话，请先在会话列表中核对，避免重复创建";
            }
        } catch (RuntimeException ex) {
            log.warn("m3 session reconciliation unavailable runId={} type={}", runId, ex.getClass().getSimpleName());
        }
        if (!handle.isCancelled()) finisher.finishFailed(runId, RunFailReason.INTERNAL, message);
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

    private int handleAskHuman(String runId, String sessionId, String projectId, String token,
                                int stepNo, AgentAction action, String tempKey,
                                int controlVersionBeforeTransfer, UsageAccumulator usage, Instant startedAt,
                                StepScreenshots screenshots, Instant deadlineAt, boolean manualOnly) {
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
        if (registry.isCancelled(runId) || stopIfExpired(runId, deadlineAt)) return 0;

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
                return 0;
            }
            writer.append(runId, RunEventType.AGENT_OBSERVE, Actor.AGENT, stepNo, "ask_human", RunStatus.RUNNING,
                    StepErrorCode.SESSION_STATE_CONFLICT.name(), truncateMsg("transferControl 失败: " + code),
                    null, EventPayloads.agentObserve(false, tempKey, null));
            return 0; // 下一步重新 observe 同步控制权版本
        } catch (RuntimeException ex) {
            writer.append(runId, RunEventType.AGENT_OBSERVE, Actor.AGENT, stepNo, "ask_human", RunStatus.RUNNING,
                    StepErrorCode.SESSION_STATE_CONFLICT.name(), "transferControl 异常", null,
                    EventPayloads.agentObserve(false, tempKey, null));
            return 0;
        }
        if (stopIfExpired(runId, deadlineAt)) return 0;
        Integer newVersion = info == null ? null : info.version();
        int effectiveVersion = newVersion == null ? controlVersionBeforeTransfer : newVersion;

        // 与确认消费方一样，先锁定运行行再写事件。网络调用均在事务外。
        RuntimeException writeFailure = null;
        synchronized (registry.stateLock(runId)) {
            try {
                Integer opened = transactions.execute(tx -> {
                    if (runRepo.casControl(runId, RunStatus.RUNNING.name(), RunStatus.WAITING_CONFIRM.name(),
                            controlVersionBeforeTransfer, effectiveVersion) != 1) return 0;
                    Map<String, Object> payload = EventPayloads.confirmRequest(question, options, null);
                    if (manualOnly) payload.put("manualOnly", true);
                    int seq = writer.append(runId, RunEventType.CONFIRM_REQUEST, Actor.AGENT, stepNo, "ask_human", RunStatus.WAITING_CONFIRM,
                            null, null, evidenceKey, payload);
                    writer.append(runId, RunEventType.AGENT_OBSERVE, Actor.AGENT, stepNo, "ask_human", RunStatus.RUNNING,
                            null, null, null, EventPayloads.agentObserve(true, tempKey, null));
                    return seq;
                });
                if (opened != null && opened > 0) return opened;
            } catch (RuntimeException failure) {
                writeFailure = failure;
            }
        }
        // 状态变化或写入回滚，锁外尽力归还控制权。
        try {
            sessionClient.transferControl(sessionId, projectId, token, "AGENT", "user_release", effectiveVersion);
        } catch (RuntimeException ex) {
            log.debug("m3 ask_human revert transferControl failed runId={}: {}", runId, ex.toString());
        }
        if (writeFailure != null) throw writeFailure;
        return 0;
    }

    // ------------------------------------------------------------------ helpers

    /** 与动作帧分开记账的终态/强制证据类型；每次运行每个终点至多一张。 */
    private enum TerminalEvidence {
        LOGIN_WALL,
        MODEL_FAILURE,
        LIMIT_BUDGET,
        MODEL_OUTPUT_INVALID,
        FINISH
    }

    /** 每个执行循环独享。动作后取证；登录墙、模型失败等终态单独补证据帧，步骤号等于已完成动作步数。 */
    private final class StepScreenshots {
        private final RunRegistry.RunHandle handle;
        private final String sessionId;
        private final String projectId;
        private final String token;
        /** 最近一次成功持久化的动作/提取/确认帧步号；仅成功落库后推进，用于按步去重。 */
        private int lastActionStep = -1;
        /** 最近一次发起过取帧的步号（无论成功、快照失败还是持久化失败），finish 用它复用当前步证据。 */
        private int lastAttemptStep = -1;
        /** 截至该步的持久化结果不确定（提交可能已成功）；本轮自动循环不再重复写这些步。 */
        private int persistUncertainThroughStep = -1;
        private final Set<TerminalEvidence> attemptedTerminal = EnumSet.noneOf(TerminalEvidence.class);
        private final Set<TerminalEvidence> persistedTerminal = EnumSet.noneOf(TerminalEvidence.class);
        private long lastAttemptNanos;

        StepScreenshots(RunRegistry.RunHandle handle, String sessionId, String projectId, String token) {
            this.handle = handle;
            this.sessionId = sessionId;
            this.projectId = projectId;
            this.token = token;
        }

        /**
         * 动作/提取/确认帧：每步至多一张，只有持久化成功才占用步号。
         * 失败不占位，后续合法补帧仍可进行；持久化结果不确定时由
         * {@link #persistUncertainThroughStep} 阻止同一步的自动重复提交，留给后续步骤重试。
         */
        String capture(int step) {
            if (handle.isCancelled() || step <= lastActionStep || step <= persistUncertainThroughStep) return null;
            String key = captureAndPersist(step);
            if (key != null) lastActionStep = Math.max(lastActionStep, step);
            return key;
        }

        /**
         * 终态/强制证据帧：去重维度是“终点类型”而非动作步号，避免第 1 步动作帧落库后，
         * 同一步的登录墙/模型失败/预算耗尽/连续非法输出证据补帧被吞。同一终点至多尝试一张。
         * 步骤号沿用已完成动作步数 steps（可为 0），与 LOGIN_REQUIRED 上报的 stepIndex 一致。
         */
        String captureTerminal(int steps, TerminalEvidence evidence) {
            if (handle.isCancelled()) return null;
            if (attemptedTerminal.contains(evidence) || persistedTerminal.contains(evidence)) return null;
            int step = Math.max(0, steps);
            if (step <= persistUncertainThroughStep) return null;
            if (evidence == TerminalEvidence.FINISH && lastAttemptStep >= step) {
                // finish 不改变页面：当前步的证据帧已由动作/提取/确认流程取过（成功则复用该帧，
                // 失败则沿用当次失败结论），不再对同一页重复取帧或提交；若当前步从未取过帧
                // （如 0 步直接 finish、未知动作之后），仍补一张终态帧。
                return null;
            }
            attemptedTerminal.add(evidence);
            String key = captureAndPersist(step);
            if (key != null) persistedTerminal.add(evidence);
            return key;
        }

        /**
         * 模型决策可能跨越多个 HTTP 重试。只在同一次有效决策中续期，沿用已完成步号，
         * 不计为动作。close 等待已开始的快照结束，防止快照和下一次动作交错。
         */
        private final class DecisionWatch implements AutoCloseable {
            private final ScheduledFuture<?> timer;
            private boolean closed;

            DecisionWatch(int completed, Instant deadline) {
                long interval = Math.max(1000L, Math.min(300_000L, properties.getDecisionSnapshotIntervalMs()));
                timer = decisionTimer.scheduleWithFixedDelay(() -> {
                    synchronized (this) {
                        if (closed || !handle.decisionActive()
                                || (deadline != null && !Instant.now().isBefore(deadline))) return;
                        try {
                            captureAndPersist(completed, true);
                        } catch (RuntimeException ex) {
                            log.warn("m3 decision snapshot failed runId={} type={}", handle.runId(), ex.getClass().getSimpleName());
                        }
                    }
                }, interval, interval, TimeUnit.MILLISECONDS);
            }

            @Override public synchronized void close() {
                closed = true;
                timer.cancel(false);
            }
        }

        private String captureAndPersist(int step) {
            return captureAndPersist(step, false);
        }

        private String captureAndPersist(int step, boolean decision) {
            if (!decision) lastAttemptStep = Math.max(lastAttemptStep, step);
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
                    if (decision && !handle.decisionActive()) return null;
                    var snapshot = sessionClient.createSnapshot(sessionId, projectId, token, decision ? "decision" : "step", step);
                    if (decision && !handle.decisionActive()) return null;
                    if (snapshot == null) throw new IllegalStateException("empty snapshot");
                    phase = "persist";
                    String key = finisher.saveScreenshotIfRunning(handle.runId(), step, snapshot, decision);
                    if (decision && key != null) lastAttemptStep = Math.max(lastAttemptStep, step);
                    if (key == null) {
                        log.info("m3 screenshot discarded runId={} step={} reason=not-running", handle.runId(), step);
                    }
                    return key;
                } catch (RuntimeException ex) {
                    int status = ex instanceof M3ClientException client ? client.status() : -1;
                    if ("persist".equals(phase)) {
                        // 提交结果不确定（可能已落库）：本次调用不重试，同一轮自动循环也不对
                        // 这些步再次提交；失败不推进 lastActionStep，后续步骤仍会重新尝试取帧。
                        persistUncertainThroughStep = Math.max(persistUncertainThroughStep, step);
                    }
                    boolean retry = !decision && attempt == 1 && phase.equals("snapshot")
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
            sb.append(' ').append(EventPayloads.safeArgs(action.args()));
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
