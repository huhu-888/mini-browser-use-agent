package com.minibrowser.server.m3.run;

import com.minibrowser.server.m3.agent.*;
import com.minibrowser.server.m3.client.*;
import com.minibrowser.server.m3.config.M3Properties;
import com.minibrowser.server.m3.entity.AgentRunEntity;
import com.minibrowser.server.m3.entity.AgentTaskEntity;
import com.minibrowser.server.m3.event.EventPayloads;
import com.minibrowser.server.m3.event.RunEventWriter;
import com.minibrowser.server.m3.model.*;
import com.minibrowser.server.m3.repo.AgentRunRepository;
import com.minibrowser.server.m3.repo.AgentTaskRepository;
import com.minibrowser.server.m3.support.TextUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import jakarta.annotation.PreDestroy;

// 每轮在安全点检查接管、截止时间和预算。过期决策仅计费用，不能再作用于页面。
@Component
@lombok.RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class RunExecutor {
    private static final int MAX_HISTORY_LINES = 32, MAX_HISTORY_LINE_CHARS = 600, MAX_OBSERVE_ATTEMPTS = 3;
    private static final int MAX_INVALID_OUTPUT_ATTEMPTS = 2, MAX_CONFLICT_STREAK = 5;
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
    private final PlatformTransactionManager transactionManager;
    private final ScheduledThreadPoolExecutor decisionTimer = createDecisionTimer();

    private static ScheduledThreadPoolExecutor createDecisionTimer() {
        var timer = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "m3-decision-snapshot");
            thread.setDaemon(true);
            return thread;
        });
        timer.setRemoveOnCancelPolicy(true);
        return timer;
    }
    @PreDestroy public void stopTimer() { decisionTimer.shutdownNow(); }
    void rejectBeforeStart(String runId) {
        try { finisher.finishFailed(runId, RunFailReason.INTERNAL, "任务未能进入执行队列，请重新发起"); } finally { credentials.remove(runId); }
    }

    // 启动读取也可能失败。凭据的生命周期覆盖整个队列回调，不能依赖已成功注册句柄。
    public void execute(String runId) {
        RunRegistry.RunHandle handle = null;
        try {
            AgentRunEntity initial = runRepo.findById(runId).orElse(null);
            if (initial == null || terminal(initial.getStatus())) return;
            String token = credentials.get(runId);
            AgentTaskEntity task = taskRepo.findById(initial.getTaskId()).orElse(null);
            if (token == null || task == null) {
                finisher.finishFailed(runId, RunFailReason.INTERNAL, "运行凭据或任务数据缺失");
                return;
            }
            handle = registry.register(runId);
            new Execution(runId, task, token, handle, initial.getDeadlineAt()).runLoop();
        } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
            // JVM 或类加载已不可靠，保留原错误；finally 仍释放凭据和句柄。
            throw fatal;
        } catch (Throwable error) {
            // 此处是单次运行的最外层边界。断言失败也要收尾，避免任务一直等到超时。
            log.error("m3 run crashed runId={} type={}", runId, error.getClass().getSimpleName());
            try {
                finisher.finishFailed(runId, RunFailReason.INTERNAL, "运行循环内部错误: " + error.getClass().getSimpleName());
            } catch (RuntimeException ex) {
                log.error("m3 failed to finalize runId={} type={}", runId, ex.getClass().getSimpleName());
            }
        } finally {
            credentials.remove(runId);
            if (handle != null) registry.unregister(runId);
        }
    }

    private enum Flow { NEXT, STOP }
    private record Step(int number, int maxSteps, Integer budget, ObservationInfo obs, SensitiveAction approved) {
        int completed() { return number - 1; }
        String key() { return obs.screenshot() == null ? null : obs.screenshot().key(); }
    }

    // 每次执行独占一份循环状态。计时器和控制接口只能通过 RunHandle 协作。
    private final class Execution {
        private final String runId, projectId, token;
        private final AgentTaskEntity task;
        private final RunRegistry.RunHandle handle;
        private final Instant deadlineAt, startedAt = Instant.now();
        private final UsageAccumulator usage = new UsageAccumulator();
        private final List<String> history = new ArrayList<>();
        private final ResultFields resultFields;
        private StepScreenshots screenshots;
        private String sessionId, profileSite, lastUrl;
        private String correctionNote, extractResult, actionFeedback, lastRejectNote;
        private int controlVersion, conflictStreak, invalidOutputs, riskSeq;
        private SensitiveAction pendingRisk;

        Execution(String runId, AgentTaskEntity task, String token, RunRegistry.RunHandle handle, Instant deadlineAt) {
            this.runId = runId;
            this.task = task;
            this.token = token;
            this.handle = handle;
            this.deadlineAt = deadlineAt;
            projectId = task.getProjectId();
            lastUrl = task.getStartUrl();
            resultFields = new ResultFields(task.getGoal());
        }

        void runLoop() {
            if (handle.isCancelled() || !openSession()) return;
            while (!handle.isCancelled()) {
                var run = runRepo.findById(runId).orElse(null);
                if (run == null || terminal(run.getStatus()) || stopIfExpired(runId, deadlineAt)) return;
                String note = handle.consumeConfirmNote();
                if (note != null && !note.isBlank()) lastRejectNote = note;
                if (waitForControl(run.getStatus())) continue;
                if (advance(run) == Flow.STOP) return;
            }
        }

        private boolean openSession() {
            runRepo.casStatus(runId, List.of("CREATED", "QUEUED"), RunStatus.QUEUED.name());
            String profileRef = null;
            if (task.getProfileId() != null && !task.getProfileId().isBlank()) {
                ProfileInfo profile = validatedProfile();
                if (profile == null) return false;
                profileSite = profile.site();
                profileRef = profile.profileRef();
            }
            var session = createSessionWithBackoff(profileRef);
            if (session == null) return false;
            sessionId = session.sessionId();
            controlVersion = session.controlVersion();
            // 未成功绑定的会话不属于终态清理路径，取消、CAS 失败及数据库异常都须释放。
            boolean bound = false;
            try {
                bound = !handle.isCancelled() && runRepo.markRunning(runId, sessionId, controlVersion, startedAt) > 0;
            } finally {
                if (!bound) stopSessionQuietly(sessionId, projectId, token);
            }
            if (bound) screenshots = new StepScreenshots(handle, sessionId, projectId, token);
            return bound;
        }

        private ProfileInfo validatedProfile() {
            ProfileInfo profile;
            try {
                profile = profileClient.getProfile(projectId, token, task.getProfileId());
            } catch (M3ClientException ex) {
                if (ex.status() == 404 || ex.status() == 410)
                    fail(RunFailReason.PROFILE_DELETED, "任务绑定的 Profile 不存在或已删除");
                else fail(RunFailReason.INTERNAL, "Profile 查询失败: " + ex.code());
                return null;
            } catch (RuntimeException ex) {
                fail(RunFailReason.INTERNAL, "Profile 查询异常");
                return null;
            }
            if (profile == null) {
                fail(RunFailReason.PROFILE_DELETED, "Profile 不存在或已删除");
            } else if (profile.currentVersion() != null && task.getProfileVersion() != null
                    && !profile.currentVersion().equals(task.getProfileVersion())) {
                finisher.markWaitingConfig(runId, task.getProfileVersion(), "profile-version-conflict");
            } else if (!"VALID".equals(profile.status())) {
                handleProfileConflict(task, runId, "EXPIRED".equals(profile.status()) ? "profile-login-required" : "profile-not-verified");
            } else return profile;
            return null;
        }

        private boolean waitForControl(String status) {
            boolean human = registry.isTakeoverPending(runId) || RunStatus.WAITING_HUMAN.name().equals(status);
            if (human) clearPageFeedback();
            if (human || RunStatus.WAITING_CONFIRM.name().equals(status)) {
                handle.park(Math.max(1, Math.min(1000, remainingMillis())));
            } else if (!RunStatus.RUNNING.name().equals(status)) {
                handle.park(200);
            } else return false;
            return true;
        }

        private Flow advance(AgentRunEntity run) {
            int steps = Objects.requireNonNullElse(run.getStepsUsed(), 0);
            int max = Objects.requireNonNullElse(run.getMaxSteps(), properties.getDefaultMaxSteps());
            Integer budget = run.getBudgetTokens();
            if (steps >= max) return fail(RunFailReason.LIMIT_STEPS, "达到最大步数 " + max);
            if (overBudget(budget)) return fail(RunFailReason.LIMIT_BUDGET, "达到 token 预算 " + budget);

            // 许可只消费一次，同时匹配确认序号、库中版本和本次观测版本。
            var grant = handle.consumeApproval();
            SensitiveAction risk = pendingRisk;
            pendingRisk = null;
            writer.append(runId, RunEventType.RUN_STEP_START, Actor.SYSTEM, steps + 1, null, RunStatus.RUNNING,
                    null, null, null, EventPayloads.runStepStart(lastUrl));
            ObservationInfo obs = observeWithRetry();
            if (obs == null || stopped()) return Flow.STOP;
            if (obs.url() != null && !obs.url().isBlank()) lastUrl = obs.url();
            syncVersion(obs.controlVersion());
            if (obs.controlHolder() != null && !"AGENT".equalsIgnoreCase(obs.controlHolder())) {
                clearPageFeedback();
                return sleepInterruptibly(handle, 300) ? Flow.NEXT : Flow.STOP;
            }
            if (LoginWallDetector.detected(profileSite, obs)) return loginRequired(steps);
            boolean matches = grant != null && grant.seq() == riskSeq && Objects.equals(run.getControlVersion(), grant.version())
                    && grant.version() == obs.controlVersion();
            return decide(new Step(steps + 1, max, budget, obs, matches ? risk : null));
        }

        private Flow loginRequired(int steps) {
            if (handle.isCancelled()) return Flow.STOP;
            if (registry.isTakeoverPending(runId)) return Flow.NEXT;
            screenshots.captureTerminal(steps, TerminalEvidence.LOGIN_WALL);
            if (finisher.finishFailed(runId, RunFailReason.LOGIN_REQUIRED, "页面要求重新登录，请验证 Profile 后重新发起任务"))
                reportObservationBestEffort(task, runId, "LOGIN_REQUIRED", steps);
            return Flow.STOP;
        }

        private Flow decide(Step step) {
            if (!handle.beginDecision()) return Flow.NEXT;
            long start = System.nanoTime();
            ModelResponse response = null;
            RuntimeException failure = null;
            boolean valid;
            try (var watch = screenshots.new DecisionWatch(step.completed(), deadlineAt)) {
                var messages = prompt(step);
                if (handle.decisionActive() && !expired(deadlineAt)) response = modelClient.chat(messages);
            } catch (RuntimeException ex) {
                failure = ex;
            } finally {
                valid = handle.endDecision();
            }
            long latency = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            usage.add(response);
            if (handle.isCancelled()) return Flow.STOP;
            // 迟到的决策已花费额度，只记用量。即使接管后立即归还，旧动作也不能再执行。
            if (expired(deadlineAt) || !valid) {
                persistProgress(step.completed());
                clearPageFeedback();
                return stopIfExpired(runId, deadlineAt) ? Flow.STOP : Flow.NEXT;
            }
            if (failure != null) return modelFailure(step, failure);
            if (overBudget(step.budget)) {
                persistProgress(step.completed());
                screenshots.captureTerminal(step.completed(), TerminalEvidence.LIMIT_BUDGET);
                return fail(RunFailReason.LIMIT_BUDGET, "达到 token 预算 " + step.budget);
            }
            return dispatch(step, response, latency);
        }

        private List<ChatMessage> prompt(Step step) {
            String feedback = step.approved == null ? actionFeedback : "用户仅批准了刚才请求的点击。重新核对页面和目标，保持一致时才能执行。";
            var messages = promptBuilder.build(new PromptBuilder.PromptInput(task.getGoal(), task.getStartUrl(),
                    step.maxSteps, step.budget, step.number, step.obs, new ArrayList<>(history),
                    lastRejectNote, correctionNote, extractResult, feedback));
            if (task.getProfileId() != null || !properties.getModel().isVisionEnabled() || messages.isEmpty()) return messages;
            int last = messages.size() - 1;
            if (!"user".equals(messages.get(last).role())) return messages;
            String jpeg = ObservationImage.read(properties.getContractBaseUrl(), sessionId, step.obs);
            if (jpeg == null) return messages;
            var withImage = new ArrayList<>(messages);
            withImage.set(last, new ChatMessage("user", messages.get(last).content(), jpeg));
            return withImage;
        }

        private Flow modelFailure(Step step, RuntimeException failure) {
            screenshots.captureTerminal(step.completed(), TerminalEvidence.MODEL_FAILURE);
            if (failure instanceof ModelThrottledException)
                return fail(RunFailReason.MODEL_THROTTLED, safeMessage("模型限流重试耗尽: " + failure.getMessage()));
            if (failure instanceof ModelCallException)
                return fail(RunFailReason.MODEL_ERROR, safeMessage("模型调用失败: " + failure.getMessage()));
            return fail(RunFailReason.MODEL_ERROR, "模型调用异常: " + failure.getClass().getSimpleName());
        }

        private Flow dispatch(Step step, ModelResponse response, long latency) {
            String content = response == null ? null : response.content();
            AgentAction action;
            Map<String, Object> result = null;
            String structured = null;
            try {
                action = actionParser.parse(content);
                if ("extract".equals(action.action()) && action.args().containsKey("schema"))
                    structured = ObservationExtractor.extract(step.obs, action);
                if ("finish".equals(action.action())) result = resultFields.verify(proposedResult(action), step.obs);
            } catch (ModelOutputInvalidException ex) {
                return invalidOutput(step, content, ex.getMessage());
            }
            invalidOutputs = 0;
            correctionNote = null;
            if (stopped()) return Flow.STOP;
            SensitiveAction risk = SensitiveAction.detect(step.obs, action);
            if (risk != null && (risk.manualOnly() || !risk.equals(step.approved))) action = risk.question();
            return switch (action.action()) {
                case "finish" -> finish(step, action, result);
                case "ask_human" -> requestConfirmation(step, action, risk);
                case "extract" -> extract(step, action, structured, response, latency);
                default -> act(step, action, response, latency);
            };
        }

        private Flow invalidOutput(Step step, String content, String message) {
            persistProgress(step.completed());
            if (++invalidOutputs >= MAX_INVALID_OUTPUT_ATTEMPTS) {
                screenshots.captureTerminal(step.completed(), TerminalEvidence.MODEL_OUTPUT_INVALID);
                return fail(RunFailReason.MODEL_OUTPUT_INVALID, safeMessage("模型输出连续不合法: " + message));
            }
            correctionNote = message != null && (ActionParser.WAIT_CORRECTION.equals(message)
                    || message.startsWith("extract.schema ") || message.startsWith("finish.result "))
                    ? message : "无法解析为合法 JSON，请只输出一个合法 JSON 对象。";
            if (content != null) remember("Step " + step.number + " (格式错误，已省略原始输出)");
            return Flow.NEXT;
        }

        private Map<String, Object> proposedResult(AgentAction action) {
            return action.result() == null ? action.args() : action.result();
        }

        private Flow finish(Step step, AgentAction action, Map<String, Object> result) {
            persistProgress(step.completed());
            String summary = action.rationale();
            if (summary == null || summary.isBlank()) summary = "任务完成";
            if (!result.equals(proposedResult(action))) summary = "已根据浏览器观测核对正文主标题，无法提取时保留空值。";
            screenshots.captureTerminal(step.completed(), TerminalEvidence.FINISH);
            return finisher.finishSucceeded(runId, result, summary) ? Flow.STOP : Flow.NEXT;
        }

        private Flow requestConfirmation(Step step, AgentAction action, SensitiveAction risk) {
            boolean manualOnly = risk != null && risk.manualOnly();
            int opened = handleAskHuman(step, action, manualOnly);
            if (opened > 0 && !manualOnly) {
                riskSeq = opened;
                pendingRisk = risk;
            }
            controlVersion = Math.max(controlVersion, currentMirror(runId, controlVersion));
            remember("Step " + step.number + ": ask_human question=" + TextUtils.truncate(String.valueOf(action.question()), 200));
            clearPageFeedback();
            return Flow.NEXT;
        }

        private void recordAction(Step step, AgentAction action, ModelResponse response, long latency) {
            writer.append(runId, RunEventType.AGENT_ACTION, Actor.AGENT, step.number, action.action(), RunStatus.RUNNING,
                    null, null, null, EventPayloads.agentAction(action.args(), latency,
                            response.promptTokens(), response.cachedTokens(), response.completionTokens()));
            persistProgress(step.number);
        }

        private Flow extract(Step step, AgentAction action, String structured, ModelResponse response, long latency) {
            extractResult = structured == null ? extractText(step.obs, action) : structured;
            actionFeedback = null;
            recordAction(step, action, response, latency);
            recordObservation(runId, step.number, "extract", step.key(), true, null, null, null);
            screenshots.capture(step.number);
            remember("Step " + step.number + ": extract(" + TextUtils.truncate(EventPayloads.safeArgs(action.args()).toString(), 160)
                    + ") -> 已提取 " + extractResult.length() + " 字符，结果见下轮 extract 结果区");
            return Flow.NEXT;
        }

        private Flow act(Step step, AgentAction action, ModelResponse response, long latency) {
            if (!action.actuating()) {
                correctionNote = "未知动作 " + action.action() + "；允许: " + AgentAction.ACTIONS;
                clearPageFeedback();
                remember("Step " + step.number + ": 未知动作 " + action.action());
                return Flow.NEXT;
            }
            var fresh = runRepo.findById(runId).orElse(null);
            if (fresh == null || terminal(fresh.getStatus()) || handle.isCancelled()) return Flow.STOP;
            if (registry.isTakeoverPending(runId) || !RunStatus.RUNNING.name().equals(fresh.getStatus())) return Flow.NEXT;
            clearPageFeedback();
            recordAction(step, action, response, latency);
            if (stopped()) return Flow.STOP;
            ActionOutcome outcome;
            try {
                outcome = actionExecutor.execute(sessionId, projectId, token, controlVersion, step.obs, action);
            } catch (M3ClientException ex) {
                return actionFailure(step, action, ex);
            } catch (RuntimeException ex) {
                log.warn("m3 act crashed runId={} step={} type={}", runId, step.number, ex.getClass().getSimpleName());
                return actionFailure(step, action, new M3ClientException(0, "act-error", ex.getClass().getSimpleName()));
            }
            // stop 或 deadline 可能在远程 act 期间完成，不能在终态事件之后追加观测。
            if (stopped()) return Flow.STOP;
            if (outcome != null && outcome.controlVersion() != null) syncVersion(outcome.controlVersion());
            return recordResult(step, action, ActionFeedback.from(outcome));
        }

        private Flow actionFailure(Step step, AgentAction action, M3ClientException error) {
            if (stopped()) return Flow.STOP;
            int status = error.status();
            String code = error.code();
            if (status == 404 || status == 403) {
                recordObservation(runId, step.number, action.action(), step.key(), false, null, null, null);
                return status == 404 ? fail(RunFailReason.SESSION_EXPIRED, "浏览器会话已回收: " + code)
                        : fail(RunFailReason.INTERNAL, "act 被拒绝: " + code);
            }
            if (status == 503 || code.contains("worker-unavailable") || code.contains("session-lost")) {
                recordObservation(runId, step.number, action.action(), step.key(), false, null,
                        StepErrorCode.OBSERVE_FAILED.name(), truncateMsg(error.detail()));
                return fail(RunFailReason.SESSION_LOST, "浏览器会话丢失: " + code);
            }
            return recordResult(step, action, ActionFeedback.rejected(status, code, error.detail()));
        }

        private Flow recordResult(Step step, AgentAction action, ActionFeedback result) {
            var error = result.error();
            recordObservation(runId, step.number, action.action(), step.key(), error == null, result.pageChanged(),
                    error == null ? null : error.name(), truncateMsg(result.message()));
            boolean conflict = error == StepErrorCode.SESSION_STATE_CONFLICT;
            if (!conflict) screenshots.capture(step.number);
            remember("Step " + step.number + ": " + describe(action) + " -> " + result.history());
            actionFeedback = result.advice();
            if (error == null) lastRejectNote = null;
            // 传输层 409 和 200 响应里的业务冲突共用连续计数。其他结果会中断这一串冲突。
            conflictStreak = conflict ? conflictStreak + 1 : 0;
            return conflictStreak >= MAX_CONFLICT_STREAK ? fail(RunFailReason.SESSION_LOST, "会话控制权持续冲突") : Flow.NEXT;
        }

        private void syncVersion(int version) {
            if (version == controlVersion) return;
            controlVersion = version;
            runRepo.updateControlVersion(runId, version);
        }

        private Flow fail(RunFailReason reason, String message) {
            finisher.finishFailed(runId, reason, message);
            return Flow.STOP;
        }

        private boolean stopped() { return handle.isCancelled() || stopIfExpired(runId, deadlineAt); }
        private boolean overBudget(Integer budget) { return budget != null && usage.tokensUsed() >= budget; }
        private void clearPageFeedback() { extractResult = null; actionFeedback = null; }

        private void remember(String line) {
            if (history.size() >= MAX_HISTORY_LINES) history.remove(0);
            history.add(TextUtils.truncate(line, MAX_HISTORY_LINE_CHARS));
        }

        private void persistProgress(int steps) {
            long durationMs = Math.max(0L, Duration.between(startedAt, Instant.now()).toMillis());
            runRepo.updateProgress(runId, steps, usage.tokensUsed(), usage.inputTokens(), usage.cachedTokens(),
                    usage.outputTokens(), durationMs);
        }

        private long remainingMillis() {
            return deadlineAt == null ? 3_600_000L : Math.max(0L, Duration.between(Instant.now(), deadlineAt).toMillis());
        }

        private SessionInfo createSessionWithBackoff(String profileRef) {
            CreateSessionCommand cmd = new CreateSessionCommand(runId, profileRef, "run", new ViewportInfo(1280, 720), null);
            long backoffMs = 1000L;
            int transientFailures = 0;
            while (true) {
                if (stopped()) return null;
                try {
                    SessionInfo session = sessionClient.createSession(projectId, token, cmd);
                    if (session != null && session.sessionId() != null && !session.sessionId().isBlank()) return session;
                    break;
                } catch (M3ClientException ex) {
                    int status = ex.status();
                    String code = ex.code();
                    if (status == 429 || "worker-capacity-exhausted".equals(code)) {
                        long delay = Math.min(remainingMillis(), Math.max(backoffMs, ex.retryAfterMs()));
                        if (!sleepInterruptibly(handle, delay)) return null;
                        backoffMs = Math.min(15000L, backoffMs * 2);
                        continue;
                    }
                    // 只有 M2 明确保证未创建可用会话的 503 才能重发一次。
                    if (status == 503 && "worker-unavailable".equals(code)) {
                        if (++transientFailures == 1 && sleepInterruptibly(handle, 1000L)) continue;
                        if (!handle.isCancelled()) fail(RunFailReason.SESSION_LOST, "浏览器暂时不可用");
                        return null;
                    }
                    sessionFailure(status, code);
                    return null;
                } catch (RuntimeException ex) {
                    log.warn("m3 createSession error runId={} type={}", runId, ex.getClass().getSimpleName());
                    break;
                }
            }
            // 上游可能已创建会话，缺少会话编号时只做诊断，不重发 POST。
            unknownSessionResult();
            return null;
        }

        private void sessionFailure(int status, String code) {
            if (code.startsWith("profile") && (status == 404 || status == 410)) {
                fail(RunFailReason.PROFILE_DELETED, "Profile 不存在或已删除: " + code);
            } else if (code.startsWith("profile") && (status == 409 || status == 400 || status == 422)) {
                handleProfileConflict(task, runId, code);
            } else if (status == 403) fail(RunFailReason.INTERNAL, "无权创建会话: " + code);
            else if (status == 0 || status >= 500) unknownSessionResult();
            else fail(RunFailReason.INTERNAL, "创建会话失败: " + status + " " + code);
        }

        private void unknownSessionResult() {
            if (handle.isCancelled()) return;
            // POST 没有幂等保证，未查询到也可能只是上游尚未提交。
            String message = "无法确认会话是否已创建，请先检查浏览器会话列表再重试";
            try {
                if (sessionClient.hasReadySession(projectId, token, runId)) { message = "发现关联的浏览器会话，请先在会话列表中核对，避免重复创建"; }
            } catch (RuntimeException ex) {
                log.warn("m3 session reconciliation unavailable runId={} type={}", runId, ex.getClass().getSimpleName());
            }
            if (!handle.isCancelled()) finisher.finishFailed(runId, RunFailReason.INTERNAL, message);
        }

        private ObservationInfo observeWithRetry() {
            M3ClientException last = null;
            for (int attempt = 1; attempt <= MAX_OBSERVE_ATTEMPTS; attempt++) {
                if (stopped()) return null;
                try {
                    ObservationInfo obs = sessionClient.observe(sessionId, projectId, token);
                    if (obs != null) return obs;
                    last = new M3ClientException(0, "empty-observation", "M2 observe 返回空");
                } catch (M3ClientException ex) {
                    int status = ex.status();
                    String code = ex.code();
                    if (status == 404 || status == 409) {
                        finisher.finishFailed(runId, RunFailReason.SESSION_EXPIRED, "浏览器会话已回收: " + code);
                        return null;
                    }
                    if (status == 503 || code.contains("worker-unavailable")) {
                        finisher.finishFailed(runId, RunFailReason.SESSION_LOST, "浏览器会话丢失: " + code);
                        return null;
                    }
                    if (status == 403) { finisher.finishFailed(runId, RunFailReason.INTERNAL, "observe 被拒绝: " + code); return null; }
                    last = ex;
                } catch (RuntimeException ex) { last = new M3ClientException(0, "observe-error", ex.getClass().getSimpleName()); }
                if (attempt < MAX_OBSERVE_ATTEMPTS && !sleepInterruptibly(handle, 400L * attempt)) return null;
            }
            log.warn("m3 observe failed after retries runId={} sessionId={}: {}", runId, sessionId, last == null ? "unknown" : last.code());
            finisher.finishFailed(runId, RunFailReason.INTERNAL, "observe 重试耗尽: " + (last == null ? "unknown" : last.code()));
            return null;
        }
        private int handleAskHuman(Step step, AgentAction action, boolean manualOnly) {
            Map<String, Object> args = new LinkedHashMap<>(action.args());
            String question = action.question() != null ? action.question()
                    : (args.get("question") == null ? "需要你的确认" : String.valueOf(args.get("question")));
            args.putIfAbsent("question", question);
            args.putIfAbsent("options", action.options());
            writer.append(runId, RunEventType.AGENT_ACTION, Actor.AGENT, step.number, "ask_human", RunStatus.RUNNING,
                    null, null, null, EventPayloads.agentAction(args, null, 0, 0, 0));
            persistProgress(step.number);
            String evidenceKey = screenshots.capture(step.number);
            if (registry.isCancelled(runId) || stopIfExpired(runId, deadlineAt)) return 0;
            Map<String, Object> payload = EventPayloads.confirmRequest(question, action.options(), null);
            if (manualOnly) payload.put("manualOnly", true);
            ControlInfo info;
            try {
                info = sessionClient.transferControl(sessionId, projectId, token, "HUMAN", "agent_handover", controlVersion);
            } catch (RuntimeException ex) {
                transferFailed(step, ex);
                return 0;
            }
            int version = info == null || info.version() == null ? controlVersion : info.version();
            return commitConfirmation(step, payload, evidenceKey, version);
        }

        private void transferFailed(Step step, RuntimeException ex) {
            if (ex instanceof M3ClientException client && client.status() == 404) {
                recordObservation(runId, step.number, "ask_human", step.key(), false, null,
                        StepErrorCode.OBSERVE_FAILED.name(), "transferControl 404 " + client.code());
                fail(RunFailReason.SESSION_EXPIRED, "浏览器会话已回收: " + client.code());
                return;
            }
            String error = ex instanceof M3ClientException client ? truncateMsg("transferControl 失败: " + client.code()) : "transferControl 异常";
            recordObservation(runId, step.number, "ask_human", step.key(), false, null, StepErrorCode.SESSION_STATE_CONFLICT.name(), error);
        }

        private int commitConfirmation(Step step, Map<String, Object> payload, String evidenceKey, int version) {
            boolean committed = false;
            try {
                if (stopped()) return 0;
                synchronized (registry.stateLock(runId)) {
                    // 与确认消费方一样，先锁定运行行再写事件。
                    Integer opened = new TransactionTemplate(transactionManager).execute(tx -> {
                        if (runRepo.casControl(runId, RunStatus.RUNNING.name(), RunStatus.WAITING_CONFIRM.name(),
                                controlVersion, version) != 1) return 0;
                        int seq = writer.append(runId, RunEventType.CONFIRM_REQUEST, Actor.AGENT, step.number, "ask_human", RunStatus.WAITING_CONFIRM,
                                null, null, evidenceKey, payload);
                        recordObservation(runId, step.number, "ask_human", step.key(), true, null, null, null);
                        return seq;
                    });
                    committed = opened != null && opened > 0;
                    return committed ? opened : 0;
                }
            } finally {
                // 状态变化或写入回滚，锁外尽力归还控制权，不覆盖原异常。
                if (!committed) revertTransfer(version);
            }
        }

        private void revertTransfer(int version) {
            try {
                sessionClient.transferControl(sessionId, projectId, token, "AGENT", "user_release", version);
            } catch (RuntimeException ex) {
                log.warn("m3 ask_human revert transferControl failed runId={} type={}", runId, ex.getClass().getSimpleName());
            }
        }
    }

    private void recordObservation(String runId, int step, String action, String key, boolean ok, Boolean pageChanged,
                                   String errorCode, String message) {
        writer.append(runId, RunEventType.AGENT_OBSERVE, Actor.AGENT, step, action, RunStatus.RUNNING,
                errorCode, message, null, EventPayloads.agentObserve(ok, key, pageChanged));
    }

    private static boolean expired(Instant deadline) { return deadline != null && !Instant.now().isBefore(deadline); }
    private boolean stopIfExpired(String runId, Instant deadline) {
        if (!expired(deadline)) return false;
        finisher.stopRun(runId, "deadline", Actor.SYSTEM);
        return true;
    }

    private enum TerminalEvidence { LOGIN_WALL, MODEL_FAILURE, LIMIT_BUDGET, MODEL_OUTPUT_INVALID, FINISH }
    @lombok.RequiredArgsConstructor
    private final class StepScreenshots {
        private final RunRegistry.RunHandle handle;
        private final String sessionId, projectId, token;
        private int lastActionStep = -1, lastAttemptStep = -1;
        // 截至该步的持久化结果不确定（提交可能已成功）；本轮自动循环不再重复写这些步。
        private int persistUncertainThroughStep = -1;
        private final Set<TerminalEvidence> attemptedTerminal = EnumSet.noneOf(TerminalEvidence.class);
        private long lastAttemptNanos;
        // 动作/提取/确认帧：每步至多一张，只有持久化成功才占用步号。
        String capture(int step) {
            if (handle.isCancelled() || step <= lastActionStep || step <= persistUncertainThroughStep) return null;
            String key = captureAndPersist(step, false);
            if (key != null) lastActionStep = Math.max(lastActionStep, step);
            return key;
        }
        // 终态/强制证据帧：去重维度是“终点类型”而非动作步号，避免第 1 步动作帧落库后，同一步的登录墙/模型失败/预算耗尽/连续非法输出证据补帧被吞。
        String captureTerminal(int steps, TerminalEvidence evidence) {
            if (handle.isCancelled()) return null;
            int step = Math.max(0, steps);
            if (step <= persistUncertainThroughStep) return null;
            // finish 不改变页面，当前步已尝试取帧时沿用该结果。
            if (evidence == TerminalEvidence.FINISH && lastAttemptStep >= step) return null;
            return attemptedTerminal.add(evidence) ? captureAndPersist(step, false) : null;
        }
        // close 等待已开始的快照结束，防止快照和下一次动作交错。
        private final class DecisionWatch implements AutoCloseable {
            private final ScheduledFuture<?> timer;
            private boolean closed;
            DecisionWatch(int completed, Instant deadline) {
                long interval = Math.max(1000L, Math.min(300_000L, properties.getDecisionSnapshotIntervalMs()));
                timer = decisionTimer.scheduleWithFixedDelay(() -> {
                    synchronized (this) {
                        if (closed || !handle.decisionActive() || expired(deadline)) return;
                        try { captureAndPersist(completed, true); } catch (RuntimeException ex) {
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
        private boolean awaitSnapshotSlot() {
            if (lastAttemptNanos != 0) {
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastAttemptNanos);
                if (elapsedMs < 300 && !sleepInterruptibly(handle, 300 - elapsedMs)) return false;
            }
            if (handle.isCancelled()) return false;
            lastAttemptNanos = System.nanoTime();
            return true;
        }

        private String captureAndPersist(int step, boolean decision) {
            if (!decision) lastAttemptStep = Math.max(lastAttemptStep, step);
            // 导航期间 M2 可能暂时没有帧。
            for (int attempt = 1; attempt <= 2; attempt++) {
                if (!awaitSnapshotSlot()) return null;
                boolean persisting = false;
                try {
                    if (decision && !handle.decisionActive()) return null;
                    var snapshot = sessionClient.createSnapshot(sessionId, projectId, token, decision ? "decision" : "step", step);
                    if (decision && !handle.decisionActive()) return null;
                    if (snapshot == null) throw new IllegalStateException("empty snapshot");
                    persisting = true;
                    String key = finisher.saveScreenshotIfRunning(handle.runId(), step, snapshot, decision);
                    if (decision && key != null) lastAttemptStep = Math.max(lastAttemptStep, step);
                    if (key == null) log.info("m3 screenshot discarded runId={} step={} reason=not-running", handle.runId(), step);
                    return key;
                } catch (RuntimeException ex) {
                    int status = ex instanceof M3ClientException client ? client.status() : -1;
                    if (persisting) {
                        // 提交结果不确定（可能已落库）：本次调用不重试，同一轮自动循环也不对这些步再次提交；失败不推进 lastActionStep，后续步骤仍会重新尝试取帧。
                        persistUncertainThroughStep = Math.max(persistUncertainThroughStep, step);
                    }
                    boolean retry = !decision && attempt == 1 && !persisting
                            && (status == 0 || status == 429 || status >= 500)
                            && !handle.isCancelled() && !registry.isTakeoverPending(handle.runId());
                    log.warn("m3 screenshot {} runId={} step={} phase={} attempt={} status={} error={}",
                            retry ? "retry" : "skipped", handle.runId(), step, persisting ? "persist" : "snapshot",
                            attempt, status, ex.getClass().getSimpleName());
                    if (!retry) return null;
                }
            }
            return null;
        }
    }

    private int currentMirror(String runId, int fallback) {
        return runRepo.findById(runId).map(AgentRunEntity::getControlVersion).filter(v -> v != null && v > 0).orElse(fallback);
    }
    private void handleProfileConflict(AgentTaskEntity task, String runId, String code) {
        if (finisher.markWaitingConfig(runId, task.getProfileVersion(), code) && "profile-login-required".equals(code))
            reportObservationBestEffort(task, runId, "LOGIN_REQUIRED", 0);
    }

    private void reportObservationBestEffort(AgentTaskEntity task, String runId, String result, int stepIndex) {
        if (observationReporter == null || task == null || task.getProfileId() == null || task.getProfileId().isBlank()) return;
        try {
            observationReporter.report(task.getProfileId(), task.getProfileVersion(), result, runId, stepIndex,
                    System.currentTimeMillis());
        } catch (RuntimeException ex) {
            log.warn("m3 report observation failed runId={} step={} error={}", runId, stepIndex, ex.getClass().getSimpleName());
        }
    }

    private static boolean terminal(String status) {
        if (status == null) return true;
        try { return RunStatus.valueOf(status).terminal(); } catch (IllegalArgumentException ex) { return true; }
    }

    private static String describe(AgentAction action) {
        StringBuilder sb = new StringBuilder(action.action());
        if (!action.args().isEmpty()) sb.append(' ').append(EventPayloads.safeArgs(action.args()));
        return TextUtils.truncate(sb.toString(), 400);
    }
    static String extractText(ObservationInfo obs, AgentAction action) {
        if (obs == null) return "尚未取得页面观测";
        Integer ref = action == null ? null : ActionParser.asInt(action.args().get("ref"));
        StringBuilder sb = new StringBuilder();
        if (ref != null) {
            for (NodeInfo node : obs.nodes()) {
                if (node.ref() == ref) { appendNode(sb, node); break; }
            }
            if (sb.length() == 0) sb.append("未找到 ref=").append(ref).append(" 对应的节点");
            return TextUtils.truncate(sb.toString().trim(), MAX_EXTRACT_CHARS);
        }
        String visible = obs.visibleText();
        if (visible != null) {
            if (visible.isEmpty()) return "当前页面没有可见正文（visibleText 为空串）";
            return TextUtils.truncate(visible, MAX_EXTRACT_CHARS);
        }
        // 旧服务端没有正文三字段，或新服务端本帧正文不可用：保留原摘要回退。
        if (obs.title() != null) sb.append("标题: ").append(obs.title()).append('\n');
        if (obs.url() != null) sb.append("URL: ").append(obs.url()).append('\n');
        for (NodeInfo node : obs.nodes()) {
            sb.append('#').append(node.ref()).append(' ');
            appendNode(sb, node);
            sb.append('\n');
        }
        return TextUtils.truncate(sb.toString().trim(), MAX_EXTRACT_CHARS);
    }
    private static void appendNode(StringBuilder sb, NodeInfo node) {
        if (node.role() != null && !node.role().isBlank()) sb.append('[').append(node.role()).append("] ");
        if (node.name() != null && !node.name().isBlank()) sb.append(node.name());
        if (node.value() != null && !node.value().isBlank())
            sb.append(sb.length() > 0 ? " = " : "").append(TextUtils.truncate(node.value(), 1000));
    }

    private void stopSessionQuietly(String sessionId, String projectId, String token) {
        if (sessionId == null || sessionId.isBlank()) return;
        try { sessionClient.stopSession(sessionId, projectId, token); } catch (RuntimeException ex) {
            log.debug("m3 stopSession after race failed sessionId={}: {}", sessionId, ex.toString());
        }
    }

    private static boolean sleepInterruptibly(RunRegistry.RunHandle handle, long ms) {
        long end = System.currentTimeMillis() + Math.max(0L, ms);
        while (System.currentTimeMillis() < end) {
            if (handle.isCancelled()) return false;
            try { Thread.sleep(Math.min(100L, Math.max(1L, end - System.currentTimeMillis()))); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return !handle.isCancelled();
    }
    private static String safeMessage(String message) { return TextUtils.truncate(message == null ? "" : message, 500); }
    private static String truncateMsg(String message) { return message == null ? null : TextUtils.truncate(message, 500); }
}
