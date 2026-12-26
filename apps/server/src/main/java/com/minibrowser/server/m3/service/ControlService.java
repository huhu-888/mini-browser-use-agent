package com.minibrowser.server.m3.service;

import com.minibrowser.server.m3.client.ControlInfo;
import com.minibrowser.server.m3.client.M3ClientException;
import com.minibrowser.server.m3.client.SessionClient;
import com.minibrowser.server.m3.config.M3Properties;
import com.minibrowser.server.m3.entity.AgentRunEntity;
import com.minibrowser.server.m3.event.EventPayloads;
import com.minibrowser.server.m3.event.RunEventWriter;
import com.minibrowser.server.m3.model.Actor;
import com.minibrowser.server.m3.model.RunEventType;
import com.minibrowser.server.m3.model.RunStatus;
import com.minibrowser.server.m3.repo.AgentRunRepository;
import com.minibrowser.server.m3.run.RunCredentials;
import com.minibrowser.server.m3.run.RunFinisher;
import com.minibrowser.server.m3.run.RunRegistry;
import com.minibrowser.server.m3.web.M3ApiException;
import com.minibrowser.server.m3.web.dto.M3Dtos.ConfirmRequest;
import com.minibrowser.server.m3.web.dto.M3Dtos.ConfirmResponse;
import com.minibrowser.server.m3.web.dto.M3Dtos.RunStatusResponse;
import com.minibrowser.server.m3.web.dto.M3Dtos.StopRunRequest;
import com.minibrowser.server.m3.web.dto.M3Dtos.TakeoverResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * M3 运行控制：stop / takeover / return / confirm。
 *
 * <p>语义见 docs/开发文档/03-接口契约实现清单.md §2.4–2.7 与 06-跨模块集成对接.md §3：
 * M2 控制权转移是唯一事实来源；每次成功转移后把 M2 返回的新版本写入 agent_run.control_version 镜像。
 * M2 失败不改本地状态（takeover 需回滚 WAITING_HUMAN→RUNNING），M2 报 409 统一映射为 HTTP 409
 * {@code session-version-conflict}（confirm 在 WAITING_CONFIRM 前置校验失败为 {@code session-state-conflict}）。
 * 例外：WAITING_CONFIRM 下 ask_human 已把 M2 控制锁转给 HUMAN（agent_handover）并镜像了新版本，
 * 确认门页的人工接管只需本地 CAS WAITING_CONFIRM→WAITING_HUMAN，不再调用 M2、controlVersion 保持不变。
 */
@Service
public class ControlService {

    private static final Logger log = LoggerFactory.getLogger(ControlService.class);
    private static final long PARK_TIMEOUT_MS = 3000L;
    private static final Set<String> STOP_REASONS = Set.of("user", "system", "deadline");
    private static final int MAX_NOTE_LENGTH = 500;

    private final AgentRunRepository runRepo;
    private final RunFinisher finisher;
    private final RunRegistry registry;
    private final SessionClient sessionClient;
    private final RunCredentials credentials;
    private final RunEventWriter writer;
    private final M3Properties properties;
    /** 每个 run 一把进程内串行锁，避免 takeover/return/confirm 在同一 run 上交错。 */
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

    public ControlService(AgentRunRepository runRepo, RunFinisher finisher, RunRegistry registry,
                          SessionClient sessionClient, RunCredentials credentials, RunEventWriter writer,
                          M3Properties properties) {
        this.runRepo = runRepo;
        this.finisher = finisher;
        this.registry = registry;
        this.sessionClient = sessionClient;
        this.credentials = credentials;
        this.writer = writer;
        this.properties = properties;
    }

    // ------------------------------------------------------------------ stop

    /** POST /runs/{runId}/stop：先 CAS 终态再 best-effort 停会话；asyncPending=调用时当前步是否仍在执行。 */
    public RunStatusResponse stop(String projectId, String runId, StopRunRequest request) {
        AgentRunEntity run = requireRun(projectId, runId);
        String reason = request == null || request.reason() == null || request.reason().isBlank()
                ? "user" : request.reason().trim().toLowerCase();
        if (!STOP_REASONS.contains(reason)) {
            throw M3ApiException.invalidArgument("reason 只能是 user / system / deadline");
        }
        if (RunStatus.valueOf(run.getStatus()).terminal()) {
            throw M3ApiException.conflict("session-state-conflict", "运行已处于终态，不能停止");
        }
        boolean asyncPending = registry.isBusy(runId);
        Actor actor = "user".equals(reason) ? Actor.HUMAN : Actor.SYSTEM;
        boolean ok = finisher.stopRun(runId, reason, actor);
        AgentRunEntity fresh = runRepo.findById(runId).orElse(run);
        if (!ok || !RunStatus.valueOf(fresh.getStatus()).terminal()) {
            throw M3ApiException.conflict("session-state-conflict", "运行状态已变化，不能停止");
        }
        return new RunStatusResponse(runId, RunStatus.valueOf(fresh.getStatus()), cv(fresh), asyncPending);
    }

    // ------------------------------------------------------------------ takeover

    /**
     * 人工接管：RUNNING 先预约安全点，动作和截图完成后才允许转移控制权；
     * WAITING_CONFIRM 下控制锁已在 HUMAN，只需本地 CAS 迁移状态。
     */
    public TakeoverResponse takeover(String projectId, String bearer, String runId) {
        AgentRunEntity run = requireRun(projectId, runId);
        if (RunStatus.WAITING_CONFIRM.name().equals(run.getStatus())) {
            return takeoverFromConfirm(projectId, runId);
        }
        if (!RunStatus.RUNNING.name().equals(run.getStatus())) {
            throw M3ApiException.conflict("session-state-conflict", "只有 RUNNING 或 WAITING_CONFIRM 的运行可以接管");
        }
        String sessionId = run.getSessionId();
        if (sessionId == null || sessionId.isBlank()) {
            throw M3ApiException.conflict("session-state-conflict", "运行尚未建立浏览器会话，不能接管");
        }
        // 等待时不持有状态锁，允许在途动作完成留证，stop 仍能随时取消。
        if (!registry.reserveTakeover(runId, PARK_TIMEOUT_MS)) {
            throw M3ApiException.conflict("session-state-conflict", "Agent 未停在安全点，请刷新后重试");
        }
        try {
            synchronized (lockFor(runId)) {
                // 锁内重读，避免把等待安全点期间已变化的 stale 状态/版本写进去。
                AgentRunEntity fresh = requireRun(projectId, runId);
                if (!RunStatus.RUNNING.name().equals(fresh.getStatus())) {
                    throw M3ApiException.conflict("session-state-conflict", "运行状态已变化，请刷新后重试");
                }
                String freshSessionId = fresh.getSessionId();
                if (freshSessionId == null || freshSessionId.isBlank()) {
                    throw M3ApiException.conflict("session-state-conflict", "运行尚未建立浏览器会话，不能接管");
                }
                return transferToHuman(projectId, bearer, runId, freshSessionId, cv(fresh));
            }
        } finally {
            registry.releaseTakeover(runId);
        }
    }

    /**
     * 确认门直接接管：ask_human 已把 M2 控制锁转给 HUMAN（agent_handover）并镜像了新版本，
     * 这里只做本地 WAITING_CONFIRM→WAITING_HUMAN 迁移，不调用 M2 transferControl，controlVersion 不递增。
     * 锁顺序与 confirm/return 一致：lockFor → stateLock。
     */
    private TakeoverResponse takeoverFromConfirm(String projectId, String runId) {
        synchronized (lockFor(runId)) {
            AgentRunEntity run = requireRun(projectId, runId);
            if (!RunStatus.WAITING_CONFIRM.name().equals(run.getStatus())) {
                throw M3ApiException.conflict("session-state-conflict", "运行状态已变化，请刷新后重试");
            }
            String sessionId = run.getSessionId();
            if (sessionId == null || sessionId.isBlank()) {
                throw M3ApiException.conflict("session-state-conflict", "运行尚未建立浏览器会话，不能接管");
            }
            int mirror = cv(run);
            synchronized (registry.stateLock(runId)) {
                if (runRepo.casControl(runId, RunStatus.WAITING_CONFIRM.name(), RunStatus.WAITING_HUMAN.name(),
                        mirror, mirror) == 0) {
                    throw M3ApiException.conflict("session-state-conflict", "运行状态已变化，请刷新后重试");
                }
                writer.append(runId, RunEventType.HUMAN_TAKEOVER, Actor.HUMAN, null, null, RunStatus.WAITING_HUMAN,
                        null, null, null, EventPayloads.payload("holder", "HUMAN", "controlVersion", mirror));
            }
            return new TakeoverResponse(runId, RunStatus.WAITING_HUMAN, mirror, sessionId,
                    "/ws/sessions/" + sessionId + "/frames");
        }
    }

    private TakeoverResponse transferToHuman(String projectId, String bearer, String runId, String sessionId, int mirror) {
        if (runRepo.casControl(runId, RunStatus.RUNNING.name(), RunStatus.WAITING_HUMAN.name(), mirror, mirror) == 0) {
            throw M3ApiException.conflict("session-state-conflict", "运行状态已变化，请刷新后重试");
        }
        ControlInfo info;
        try {
            info = sessionClient.transferControl(sessionId, projectId, credential(runId, bearer),
                    "HUMAN", "user_takeover", mirror);
        } catch (M3ClientException ex) {
            rollbackToRunning(runId, mirror);
            if (ex.status() == 409) {
                throw M3ApiException.conflict("session-version-conflict", "会话控制权版本已变化，请刷新后重试");
            }
            log.warn("m3 takeover transferControl failed runId={} sessionId={}: {}", runId, sessionId, ex.toString());
            throw new M3ApiException(500, "internal", "会话控制权转移失败");
        } catch (RuntimeException ex) {
            rollbackToRunning(runId, mirror);
            log.warn("m3 takeover transferControl error runId={} sessionId={}: {}", runId, sessionId, ex.toString());
            throw new M3ApiException(500, "internal", "会话控制权转移失败");
        }
        int newVer = info.version() == null ? mirror : info.version();
        synchronized (registry.stateLock(runId)) {
            if (runRepo.casControl(runId, RunStatus.WAITING_HUMAN.name(), RunStatus.WAITING_HUMAN.name(),
                    mirror, newVer) == 0) {
                throw M3ApiException.conflict("session-state-conflict", "接管期间运行状态已变化，请刷新后重试");
            }
            writer.append(runId, RunEventType.HUMAN_TAKEOVER, Actor.HUMAN, null, null, RunStatus.WAITING_HUMAN,
                    null, null, null, EventPayloads.payload("holder", "HUMAN", "controlVersion", newVer));
        }
        return new TakeoverResponse(runId, RunStatus.WAITING_HUMAN, newVer, sessionId,
                "/ws/sessions/" + sessionId + "/frames");
    }

    // ------------------------------------------------------------------ return

    /** POST /runs/{runId}/return：WAITING_HUMAN→ M2 AGENT → RUNNING → 写 human.return → 唤醒循环。 */
    public RunStatusResponse returnControl(String projectId, String bearer, String runId) {
        synchronized (lockFor(runId)) {
            AgentRunEntity run = requireRun(projectId, runId);
            if (!RunStatus.WAITING_HUMAN.name().equals(run.getStatus())) {
                throw M3ApiException.conflict("session-state-conflict", "只有人工接管中的运行可以交还");
            }
            String sessionId = run.getSessionId();
            if (sessionId == null || sessionId.isBlank()) {
                throw M3ApiException.conflict("session-state-conflict", "运行尚未建立浏览器会话，不能交还");
            }
            int mirror = cv(run);
            ControlInfo info;
            try {
                info = sessionClient.transferControl(sessionId, projectId, credential(runId, bearer),
                        "AGENT", "user_release", mirror);
            } catch (M3ClientException ex) {
                if (ex.status() == 409) {
                    throw M3ApiException.conflict("session-version-conflict", "会话控制权版本已变化，请刷新后重试");
                }
                log.warn("m3 return transferControl failed runId={} sessionId={}: {}", runId, sessionId, ex.toString());
                throw new M3ApiException(500, "internal", "会话控制权转移失败");
            } catch (RuntimeException ex) {
                log.warn("m3 return transferControl error runId={} sessionId={}: {}", runId, sessionId, ex.toString());
                throw new M3ApiException(500, "internal", "会话控制权转移失败");
            }
            synchronized (registry.stateLock(runId)) {
                int newVer = info.version() == null ? mirror : info.version();
                if (runRepo.casControl(runId, RunStatus.WAITING_HUMAN.name(), RunStatus.RUNNING.name(), mirror, newVer) == 0) {
                    log.warn("m3 return CAS failed after M2 success runId={} mirror={} newVer={}", runId, mirror, newVer);
                    throw M3ApiException.conflict("session-state-conflict", "运行状态已变化，请刷新后重试");
                }
                writer.append(runId, RunEventType.HUMAN_RETURN, Actor.HUMAN, null, null, RunStatus.RUNNING,
                        null, null, null, EventPayloads.payload("holder", "AGENT", "controlVersion", newVer));
                registry.wake(runId);
                return new RunStatusResponse(runId, RunStatus.RUNNING, newVer, false);
            }
        }
    }

    // ------------------------------------------------------------------ confirm

    /** POST /runs/{runId}/confirm：approve 放行；reject 计数并回灌 note；达到 maxRejects 终态 FAILED/REJECTED_TWICE。 */
    public ConfirmResponse confirm(String projectId, String bearer, String runId, ConfirmRequest request) {
        String decision = request == null || request.decision() == null ? "" : request.decision().trim().toLowerCase();
        if (!"approve".equals(decision) && !"reject".equals(decision)) {
            throw M3ApiException.invalidArgument("decision 只能是 approve / reject");
        }
        Integer requestVersion = request == null ? null : request.controlVersion();
        if (requestVersion == null) {
            throw M3ApiException.invalidArgument("controlVersion 必填");
        }
        String note = request.note() == null ? null : request.note().trim();
        if ("reject".equals(decision)) {
            if (note == null || note.isEmpty()) {
                throw M3ApiException.invalidArgument("reject 必须填写 note 说明原因");
            }
            if (note.length() > MAX_NOTE_LENGTH) {
                throw M3ApiException.invalidArgument("note 长度不能超过 500 字符");
            }
        } else if (note != null && note.length() > MAX_NOTE_LENGTH) {
            note = note.substring(0, MAX_NOTE_LENGTH);
        }
        synchronized (lockFor(runId)) {
            AgentRunEntity run = requireRun(projectId, runId);
            if (!RunStatus.WAITING_CONFIRM.name().equals(run.getStatus())) {
                throw M3ApiException.conflict("session-state-conflict", "只有等待确认的运行可以确认");
            }
            int mirror = cv(run);
            if (requestVersion != mirror) {
                throw M3ApiException.conflict("session-version-conflict", "controlVersion 已过期，请刷新后重试");
            }
            String sessionId = run.getSessionId();
            if (sessionId == null || sessionId.isBlank()) {
                throw M3ApiException.conflict("session-state-conflict", "运行尚未建立浏览器会话，不能确认");
            }
            // 确认门期间锁在 HUMAN 手里，先把控制权交回 AGENT 再推进本地状态
            ControlInfo info;
            try {
                info = sessionClient.transferControl(sessionId, projectId, credential(runId, bearer),
                        "AGENT", "agent_handover", mirror);
            } catch (M3ClientException ex) {
                if (ex.status() == 409) {
                    throw M3ApiException.conflict("session-version-conflict", "会话控制权版本已变化，请刷新后重试");
                }
                log.warn("m3 confirm transferControl failed runId={} sessionId={}: {}", runId, sessionId, ex.toString());
                throw new M3ApiException(500, "internal", "会话控制权转移失败");
            } catch (RuntimeException ex) {
                log.warn("m3 confirm transferControl error runId={} sessionId={}: {}", runId, sessionId, ex.toString());
                throw new M3ApiException(500, "internal", "会话控制权转移失败");
            }
            synchronized (registry.stateLock(runId)) {
                int newVer = info.version() == null ? mirror : info.version();

                if ("approve".equals(decision)) {
                    if (runRepo.casControl(runId, RunStatus.WAITING_CONFIRM.name(), RunStatus.RUNNING.name(), mirror, newVer) == 0) {
                        log.warn("m3 confirm approve CAS failed after M2 success runId={} mirror={}", runId, mirror);
                        throw M3ApiException.conflict("session-state-conflict", "运行状态已变化，请刷新后重试");
                    }
                    writer.append(runId, RunEventType.CONFIRM_RESOLVED, Actor.HUMAN, run.getStepsUsed(), null, RunStatus.RUNNING,
                            null, null, null, EventPayloads.confirmResolved("approve", note, nz(run.getRejectCount())));
                    registry.wake(runId);
                    return new ConfirmResponse(runId, RunStatus.RUNNING, nz(run.getRejectCount()));
                }

                // reject
                int maxRejects = properties == null ? 2 : Math.max(1, properties.getMaxRejects());
                int nextCount = nz(run.getRejectCount()) + 1;
                boolean terminal = nextCount >= maxRejects;
                String toStatus = terminal ? RunStatus.FAILED.name() : RunStatus.RUNNING.name();
                if (runRepo.casConfirmReject(runId, toStatus, mirror, newVer) == 0) {
                    log.warn("m3 confirm reject CAS failed after M2 success runId={} mirror={}", runId, mirror);
                    throw M3ApiException.conflict("session-state-conflict", "运行状态已变化，请刷新后重试");
                }
                AgentRunEntity fresh = runRepo.findById(runId).orElse(run);
                int rejectCount = nz(fresh.getRejectCount());
                writer.append(runId, RunEventType.CONFIRM_RESOLVED, Actor.HUMAN, fresh.getStepsUsed(), null,
                        terminal ? RunStatus.FAILED : RunStatus.RUNNING, null, null, null,
                        EventPayloads.confirmResolved("reject", note, rejectCount));
                if (terminal) {
                    finisher.finishRejectedTwice(runId);
                    AgentRunEntity after = runRepo.findById(runId).orElse(fresh);
                    return new ConfirmResponse(runId, RunStatus.valueOf(after.getStatus()), rejectCount);
                }
                // 未达上限：把驳回说明注入下一轮 prompt，然后唤醒循环继续观察
                registry.setConfirmNote(runId, note);
                registry.wake(runId);
                return new ConfirmResponse(runId, RunStatus.RUNNING, rejectCount);
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private AgentRunEntity requireRun(String projectId, String runId) {
        if (runId == null || runId.isBlank()) {
            throw M3ApiException.notFound("run-not-found", "运行不存在");
        }
        return runRepo.findByIdAndProjectId(runId, projectId)
                .orElseThrow(() -> M3ApiException.notFound("run-not-found", "运行不存在或不属于当前项目"));
    }

    private String credential(String runId, String bearer) {
        String token = credentials == null ? null : credentials.get(runId);
        return token != null && !token.isBlank() ? token : bearer;
    }

    private void rollbackToRunning(String runId, int mirror) {
        try {
            runRepo.casControl(runId, RunStatus.WAITING_HUMAN.name(), RunStatus.RUNNING.name(), mirror, mirror);
        } catch (Exception ex) {
            log.warn("m3 takeover rollback failed runId={}: {}", runId, ex.toString());
        }
        registry.wake(runId);
    }

    private Object lockFor(String runId) {
        return locks.computeIfAbsent(runId == null ? "" : runId, k -> new Object());
    }

    private static int cv(AgentRunEntity run) {
        return run.getControlVersion() == null ? 0 : run.getControlVersion();
    }

    private static int nz(Integer v) {
        return v == null ? 0 : v;
    }
}
