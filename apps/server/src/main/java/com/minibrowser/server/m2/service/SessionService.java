package com.minibrowser.server.m2.service;

import com.minibrowser.server.m2.domain.BrowserSessionEntity;
import com.minibrowser.server.m2.domain.BrowserSessionRepository;
import com.minibrowser.server.m2.api.ActDtos;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.api.ControlDtos;
import com.minibrowser.server.m2.api.ObservationDtos;
import com.minibrowser.server.m2.api.SessionDtos;
import com.minibrowser.server.m2.api.SnapshotDtos;
import com.minibrowser.server.m2.storage.MediaOwnership;
import com.minibrowser.server.m2.storage.ObjectStore;
import com.minibrowser.server.m2.worker.WorkerGateway;
import com.minibrowser.server.m2.ws.WsCloseCode;
import com.minibrowser.server.m2.ws.WsConnectionRegistry;
import com.minibrowser.server.m2.ws.WsDownlinkFrames;
import com.minibrowser.server.m6.profile.ProfileStorageService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * C2 会话状态机。整个 M2 的规则都收在这里，Controller 不许自己判断状态。
 *
 * <p>状态机（一期）：
 * <pre>
 *   CREATING --(worker 起来了)--> READY --(收到 stop / 空闲到期)--> STOPPING --> STOPPED
 *       \--(worker 起不来)--> FAILED
 * </pre>
 * 两条边界要记住：
 * <ul>
 *   <li>**没有 SKIPPED、没有 WAITING_HUMAN**。控制方在 control 字段里，不是状态。
 *       把"人正在操作"写成状态，会让状态机变成 5×2 的笛卡尔积，每个接口都要判断两组条件。</li>
 *   <li>**STOPPED / FAILED 是终态**，不可逆。重启一个会话等于重建一个会话，
 *       不是把状态改回去——那会把 worker 上并不存在的浏览器说成活着。</li>
 * </ul>
 */
@Service
public class SessionService {

    private static final Logger log = LoggerFactory.getLogger(SessionService.class);

    /** 占着 worker 的状态。容量判断只看这几个，终态不占资源。 */
    private static final List<String> OCCUPYING = List.of("CREATING", "READY", "STOPPING");

    /**
     * 空闲回收写进 {@code stop_reason} 的值。
     *
     * <p>契约里 {@code stop_reason} 没有枚举约束（DDL 是 {@code VARCHAR(24)}），
     * 所以这是 M2 自己的内部约定，**不进 openapi**。值取 {@code IDLE_TIMEOUT}
     * 而不是 {@code idle}：以后要按它做统计（"每天有多少会话是空闲掉的"）时，
     * 全大写常量比小写枚举更容易被 grep 到，也不容易和日志里的自然语言混在一起。
     */
    public static final String STOP_REASON_IDLE = "IDLE_TIMEOUT";

    /** 契约 createSession 对 profileRef / correlationId 的 maxLength（落在 VARCHAR 之前先校验，返回 400）。 */
    private static final int MAX_PROFILE_REF_LENGTH = 96;
    private static final int MAX_CORRELATION_ID_LENGTH = 64;

    private final BrowserSessionRepository repo;
    private final WorkerGateway worker;
    private final ObjectStore store;
    private final MediaOwnership ownership;
    private final ObservationRegistry observations;
    private final RecordingService recordings;
    private final WsConnectionRegistry viewers;
    /**
     * C5 的 load，**直接调 bean 而不是自打 HTTP**。
     *
     * <p>理由：两者在同一个进程、同一个事务里。自打 HTTP 会（1）绕过事务边界，让
     * "会话建失败但 binding 留下了"变成可能；（2）多一次网络往返，把 create 的 P95
     * 往上推；（3）需要自己伪造 {@code X-Project-Id} 头，等于在自己家里做一次身份校验。
     * 代价是 M2 对 M6 产生了编译期依赖——但这条依赖本来就存在（M6 的
     * {@code ProfileStorageService} 注入的 {@code ProfileCipherStore} 是 M2 的类），
     * 单向装作没有反而更容易误导人。
     */
    private final ProfileStorageService profileStorage;
    private final ObjectMapper json;
    private final int maxSessions;
    private final int screenshotQuality;
    private final int snapshotQuality;
    private final int maxNodes;

    public SessionService(BrowserSessionRepository repo,
                          WorkerGateway worker,
                          ObjectStore store,
                          MediaOwnership ownership,
                          ObservationRegistry observations,
                          RecordingService recordings,
                          WsConnectionRegistry viewers,
                          ProfileStorageService profileStorage,
                          ObjectMapper json,
                          @Value("${app.m2.max-sessions:4}") int maxSessions,
                          @Value("${app.m2.screenshot-quality:70}") int screenshotQuality,
                          @Value("${app.m2.snapshot-quality:85}") int snapshotQuality,
                          @Value("${app.m2.observation-max-nodes:300}") int maxNodes) {
        this.repo = repo;
        this.worker = worker;
        this.store = store;
        this.ownership = ownership;
        this.observations = observations;
        this.recordings = recordings;
        this.viewers = viewers;
        this.profileStorage = profileStorage;
        this.json = json;
        this.maxSessions = maxSessions;
        this.screenshotQuality = screenshotQuality;
        this.snapshotQuality = snapshotQuality;
        this.maxNodes = maxNodes;
    }

    @Transactional
    public SessionDtos.SessionResponse create(String projectId, SessionDtos.CreateRequest req) {
        validate(req);
        checkCapacity(projectId);

        Instant now = Instant.now();
        BrowserSessionEntity e = newEntity(projectId, req, now);
        repo.save(e);

        // 契约 POST /sessions 的 404 / 409 / 410：带 profileRef 时必须先向 C5 取一次性
        // storageRef，取不到这条会话就建不起来，错误码原样透传（M2 不得为了"让会话开起来"
        // 静默新建 Profile 或回退匿名）。不带 profileRef 时这里拿到 null，行为与本功能
        // 上线前完全一致——匿名会话仍是合法用法。
        //
        // 为什么放在 repo.save 之后而不是之前：load 会往 C5 的 binding 表插一条记录，
        // 那张表可能对 browser_session 有外键，先插 binding 会撞约束。而事务提交前
        // 外部本来就看不到这条 CREATING 会话，契约那句"收到 409 前尚未落会话"说的是
        // 对外可见性，不是事务内的写入顺序。
        //
        // 副作用（已知，可接受）：load 一旦签发成功，ref 就落在 Redis 里（600s TTL），
        // 而 Redis 不参与下面的回滚。若 worker 随后起不来，会留下一条没人知道 ref 值的
        // 孤儿记录，到期自清。它无法被兑换——ref 值只存在于本方法的局部变量里。
        String storageRef = issueStorageRef(projectId, e.getId(), req);

        // 起浏览器是唯一会失败的外部调用，且慢。放在保存之后、标 READY 之前：
        // 反过来先起浏览器再落库，进程起来了但库没写进去，那个浏览器就没人能回收。
        //
        // 注意：启动失败时**不会**留下 FAILED 记录，别指望在库里查到它。本方法带
        // @Transactional，而 ApiException 是 RuntimeException，一抛整个事务回滚，
        // 连上面刚 save 的那条 CREATING 行一起消失。这正是契约要的——create 的
        // 404 / 409 / 410 / 503 都写着"未创建可执行会话、不占用并发额度、响应体不含
        // sessionId、调用方不需要调 stop"。硬留一条调用方拿不到 id 的 FAILED 行，
        // 只会变成只有翻库才能发现的幽灵行。
        // 所以 catch 里也不写 setStatus("FAILED")：那几行赋值同样会回滚，写着反而
        // 让后来人以为落了库（2026-12-10 之前就是这么写的，注释在撒谎）。
        // 真要让启动失败可查，只有两条路：503 带上 sessionId（现在 message 里带了），
        // 或者另开一张启动失败表。**不是**给本方法加 noRollbackFor —— 那等于把
        // create 的语义从"要么成功、要么没有"改成"半成功"，之后每个 catch 都会照抄。
        WorkerGateway.WorkerHandle handle;
        try {
            handle = worker.start(
                    e.getId(), e.getViewportWidth(), e.getViewportHeight(), storageRef,
                    parseDomains(e.getAllowedDomains()));
        } catch (WorkerGateway.WorkerUnavailableException ex) {
            // 只记日志 + 抛错。这里**故意不**把 e 标成 FAILED 再 save：事务马上回滚，
            // 那几步等于没执行，写出来只是给读代码的人一个错误印象。
            log.error("M2 会话 {} 启动失败（事务将回滚，库里不会留下这条会话）", e.getId(), ex);
            throw new ApiException(503, "worker-unavailable",
                    "浏览器 worker 不可用，会话 " + e.getId() + " 未创建成功。可稍后重建会话；"
                            + "排查时用这个 id 去对 M2 日志");
        }

        try {
            e.setWorkerId(handle.workerId());
            e.setStatus("READY");
            e.setReadyAt(Instant.now());
            e.setIdleSince(Instant.now());
            e.setLastActiveAt(Instant.now());
            repo.save(e);
            // 录像从"会话可用"这一刻开始，时间轴零点就是 readyAt（见 RecordingService 的类注释）。
            // 放在 save 之后：万一落库失败，不要让一个正在采帧的 recorder 指向一条不存在的会话。
            recordings.begin(e, req.recording() == null ? null : req.recording().fps());
            return SessionDtos.SessionResponse.from(e, recordings.recordingOf(e));
        } catch (RuntimeException ex) {
            // worker.start 已经真实启动了 Chromium，而这里任何 RuntimeException（save 失败、
            // 录像启动失败……）都会让 @Transactional 回滚 DB 行——回滚不会杀进程。
            // 所以必须 best-effort 通知 worker 关掉它，否则留下孤儿 Chromium 白占容量。
            // 回收再失败只记日志并吞掉，不能把原始异常顶掉（调用方要看到真正的原因）。
            try {
                worker.stop(e.getId());
            } catch (RuntimeException stopEx) {
                log.warn("M2 会话 {} 启动后续失败后回收 worker 也失败（可能留下孤儿浏览器）: {}",
                        e.getId(), stopEx.toString());
            }
            log.error("M2 会话 {} 启动后续处理失败（已尝试回收 worker，事务将回滚）", e.getId(), ex);
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public SessionDtos.SessionResponse get(String projectId, String sessionId) {
        BrowserSessionEntity e = load(projectId, sessionId);
        return SessionDtos.SessionResponse.from(e, recordings.recordingOf(e));
    }

    @Transactional(readOnly = true)
    public SessionDtos.SessionList list(String projectId, String status, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(100, Math.max(1, size));
        PageRequest pr = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<BrowserSessionEntity> result = (status == null || status.isBlank())
                ? repo.findByProjectId(projectId, pr)
                : repo.findByProjectIdAndStatus(projectId, status, pr);
        Instant now = Instant.now();
        List<SessionDtos.SessionListItem> items = result.getContent().stream()
                .map(e -> SessionDtos.SessionListItem.from(e, now))
                .toList();
        return new SessionDtos.SessionList(items, safePage, safeSize, result.getTotalElements());
    }

    /**
     * 停止会话。契约明确要求幂等：重复调用返 202，已 STOPPED 也不报错。
     * 所以这里**不做状态冲突检查**——那是对 {@code /act} 的要求，不是对 stop 的。
     *
     * <p><b>并发仲裁与 reaper 共用同一个 CAS 点</b>（{@link BrowserSessionRepository#casClaimStop}）：
     * 只有把 READY 改成 STOPPING 的那一个调用方（手动 stop 或 reaper）执行 {@link #completeStop}，
     * 关浏览器、写终态、广播、关连接各只发生一次。输家不重复任何副作用：
     * <ul>
     *   <li>抢不到且状态已是 STOPPING：另一个调用方正在收尾，直接返回（幂等 202）；</li>
     *   <li>抢不到且已是 STOPPED / FAILED：走下面的幂等收尾（关连接、补写录像清单，不再动 worker）；</li>
     *   <li>抢不到且状态不是这几类（例如 CREATING 尚未对外可见）：不碰 worker，只记日志。</li>
     * </ul>
     */
    @Transactional
    public void stop(String projectId, String sessionId) {
        // 先做归属校验：不是本项目的会话按 404/403 处理，不能因为"别人已经抢到 CAS"就跳过越权检查。
        load(projectId, sessionId);

        if (repo.casClaimStop(sessionId, "api") == 1) {
            BrowserSessionEntity claimed = repo.findById(sessionId).orElse(null);
            if (claimed == null) {
                log.warn("M2 会话 {} 已置 STOPPING（api）但查不到记录，跳过收尾", sessionId);
                return;
            }
            completeStop(claimed);
            return;
        }

        // 抢占失败后重新读最新状态（CAS 是 bulk update + clearAutomatically，必须重查不能信旧快照）。
        BrowserSessionEntity e = load(projectId, sessionId);
        String status = e.getStatus();
        if ("STOPPING".equals(status)) {
            // 另一个并发 stop / reaper 已经抢到执行权并正在（或即将）执行 completeStop。
            // 这里绝不能重跑 completeStop：否则 worker.stop 会被调两次、终态会广播两次。
            return;
        }
        if ("STOPPED".equals(status) || "FAILED".equals(status)) {
            // 幂等路径上也要清连接：上一次 stop 可能在"广播了 status、还没关连接"之间被打断
            // （进程重启、事务回滚）。留着的那条连接会让前端一直画一张永不更新的图，
            // 而它自己没有任何办法知道会话已经没了——画面不更新和"页面是静态的"长得一样。
            viewers.closeSession(sessionId, WsCloseCode.NORMAL, "会话已结束");
            // 幂等路径也要收尾录像：上一次可能死在"关了浏览器、还没写清单"之间。
            // 那时候 recording_status 会永远停在 RECORDING，/recording 就永远说"正在录"。
            Instant at = e.getStoppedAt() == null ? Instant.now() : e.getStoppedAt();
            recordings.finish(e, at).ifPresent(finished -> {
                recordings.applyTo(e, finished);
                repo.save(e);
            });
            return;
        }
        log.warn("M2 会话 {} stop 抢占失败且当前状态为 {}，不做处理", sessionId, status);
    }

    /**
     * 空闲回收的入口。**只有 {@code SessionReaper} 调它**，Controller 不许调。
     *
     * <p><b>为什么不能直接复用 {@link #stop}</b>：那个方法要 projectId 去做归属校验，
     * 而 reaper 是跨项目扫库的，手里只有 sessionId；更要紧的是 {@code stop_reason}
     * 必须是 {@code IDLE_TIMEOUT}——这是运维唯一能区分"用户关的"和"系统收的"的字段。
     * 如果回收也写 {@code api}，出问题时翻库看到一片 api，会以为是有人在批量调停止接口。
     *
     * <p><b>为什么先 CAS 而不是先读状态</b>：读出来的 READY 在下一行就可能不是了。
     * 抢占必须是一条带 {@code status='READY'} 条件的 update（见
     * {@link BrowserSessionRepository#casClaimStop}），否则和用户手动 stop 撞车时
     * 会关两次浏览器、广播两次终态。
     *
     * @return true = 这一次确实由本方法回收；false = 状态已被别人改走（用户抢先 stop、
     *         另一个实例先扫到、或行已被删），调用方当作无事发生，不重试
     */
    @Transactional
    public boolean reapIdle(String sessionId) {
        if (repo.casClaimStop(sessionId, STOP_REASON_IDLE) == 0) {
            return false;
        }
        BrowserSessionEntity e = repo.findById(sessionId).orElse(null);
        if (e == null) {
            // 抢到状态却查不到行：只可能是这一秒里有人手工删了库。记一行、跳过，
            // 不要让一个脏行把整轮回收卡死（reaper 是循环调用，抛异常就整批停）。
            log.warn("M2 会话 {} 已置 STOPPING 但查不到记录，跳过收尾", sessionId);
            return false;
        }
        log.info("M2 会话 {} 空闲超过 {}s（stop_reason={}），开始回收",
                sessionId, e.getIdleTimeoutSeconds(), STOP_REASON_IDLE);
        return completeStop(e);
    }

    /**
     * reaper 对停留在 STOPPING 的会话重试收尾。上一次 {@link #completeStop} 可能因为 worker
     * 未确认关闭（连接失败/5xx，{@code worker.stop} 抛 {@link WorkerGateway.WorkerUnavailableException}）
     * 而提前返回——此时状态已被 CAS 置为 STOPPING 并提交，且 {@code findIdleCandidates} 只扫 READY，
     * 不会再把它当空闲候选。没有这个入口，它会永久卡在 STOPPING 占着容量（幽灵占位）。
     *
     * <p>只有 reaper 调它。进入时状态必须仍是 STOPPING：如果期间已被别人写成 STOPPED，直接跳过。
     *
     * @return true = 本次推进到了 STOPPED 并完成广播；false = 非 STOPPING 或 worker 仍未确认
     */
    @Transactional
    public boolean retryStop(String sessionId) {
        BrowserSessionEntity e = repo.findById(sessionId).orElse(null);
        if (e == null || !"STOPPING".equals(e.getStatus())) {
            return false;
        }
        log.info("M2 会话 {} 停留在 STOPPING（stop_reason={}），重试收尾", sessionId, e.getStopReason());
        return completeStop(e);
    }

    /**
     * 从 STOPPING 走到 STOPPED 的那一段。{@link #stop}、{@link #reapIdle} 与 {@link #retryStop} 共用。
     *
     * <p>**抽出来是因为回收必须和手动停止走同一条收尾路径**。复制一份到 reaper 里，
     * 两周后一定会出现"手动停止会写清单、空闲回收不写"这种分叉，而分叉只在
     * 某次演示前一天才被发现。
     *
     * <p>方法内每一步的顺序都不能改，理由逐条写在下面（原本就在 {@code stop} 里）。
     *
     * @return true = worker 已确认关闭（或幂等 404），会话已写 STOPPED、广播并关连接；
     *         false = worker 未确认关闭，**没有**写 STOPPED、没有广播、没有作废观察凭据，
     *         状态保持 STOPPING 等 reaper 下一轮 {@link #retryStop}。
     */
    private boolean completeStop(BrowserSessionEntity e) {
        String sessionId = e.getId();

        // 录像先断流、再关浏览器。顺序反了的话，关进程那一两秒里还会冒出新帧，
        // 它们既不在清单里、又会让 frameCount 和 frames.length 对不上。
        recordings.freeze(sessionId);

        // 同步关浏览器：一期只有一个 worker、会话量小，异步化带来的"STOPPING 卡住"
        // 比省下的那几百毫秒更麻烦。等 Week2 上多 worker 再说。
        //
        // worker 未确认关闭（连接失败、超时、5xx、非 404 的 4xx）时**不能**写 STOPPED：
        // 那会广播一个假终态并释放状态，而 Chromium 可能还在 worker 上占着容量。
        // 这里吞掉 WorkerUnavailableException 而不是往外抛：调用方的 @Transactional
        // 会把抛出当成回滚信号，连 CAS 写入的 STOPPING 一起撤销成 READY——那比停在
        // STOPPING 更糟（浏览器可能还在，库却说过它能用）。所以保持 STOPPING 提交，
        // 由 reaper 的 retryStop 下一轮重试（幂等 404 视为成功，重试不会重复副作用）。
        try {
            worker.stop(sessionId);
        } catch (WorkerGateway.WorkerUnavailableException ex) {
            log.warn("M2 会话 {} 关闭 worker 未确认，状态保持 STOPPING 等待重试: {}",
                    sessionId, ex.getMessage());
            return false;
        }

        Instant stoppedAt = Instant.now();
        e.setStatus("STOPPED");
        e.setStoppedAt(stoppedAt);
        // 清单在关浏览器**之后**写：durationMs 要算到真正的停止时刻，而不是关进程之前那一刻。
        // 帧早就冻结了，所以这里不存在"清单里少了几帧"的问题。
        recordings.finish(e, stoppedAt).ifPresent(finished -> recordings.applyTo(e, finished));
        repo.save(e);

        // 会话没了，最近一次观察的凭据必须一起废掉。留着它不会造成安全问题
        // （worker 那边浏览器已经关了，任何 act 都会 503），但会让一个本该 409 的
        // 旧 observationId 走进 worker 再炸一次，错误码和错误原因都对不上。
        observations.invalidate(sessionId);

        // 先广播 status、再关连接。顺序反过来的话，前端只会看到一次莫名断线，
        // 拿不到"这是正常结束"这个信息，于是按网络问题去重连——重连又立刻被 1000 拒掉。
        // 契约 §2.4 第一行要求的是"按终态处理，不要重连"，那必须先把终态送达。
        viewers.broadcast(sessionId, new WsDownlinkFrames.Status("STOPPED", e.getFailCode(), null));
        viewers.closeSession(sessionId, WsCloseCode.NORMAL, "会话已停止");
        return true;
    }

    /**
     * 取一次观察：节点表 + 截图。
     *
     * <p>**不续期空闲计时**。这是契约里写死的一条，也是最容易被"顺手优化"掉的一条：
     * 调用方一旦开始轮询 observation 等页面加载完，如果这个接口续期，会话就永远回收不掉，
     * 空闲阈值形同虚设，最后是 worker 上堆满没人管的 Chromium。
     * 判据在 {@code lastActiveAt}，这里连碰都不碰。
     *
     * <p>**不加 {@code @Transactional}**：这个方法中间要调 worker（一次 evaluate + 一次截图，
     * 慢的时候几百毫秒到几秒）。包在事务里等于把一条数据库连接摁在那儿陪着等 HTTP，
     * 并发一上来连接池先耗尽。所以拆成"读会话 → 调 worker → 存对象 → 顺手更新 currentUrl"，
     * 每次落库各自短事务。
     */
    public ObservationDtos.Observation observe(String projectId, String sessionId) {
        BrowserSessionEntity e = load(projectId, sessionId);
        if (!"READY".equals(e.getStatus())) {
            // 409 而不是 400：请求本身没毛病，是当前状态不允许。调用方该做的是
            // "别急，等会儿再来 / 去把会话停掉重开"，不是一个字段一个字段地改请求。
            // 用 session-state-conflict 而不是自造 session-not-ready：ErrorCode 是封闭枚举，
            // 现编的码在 types.ts 里落不成字面量，前端 switch 只会掉进 default。
            throw new ApiException(409, "session-state-conflict",
                    "会话当前状态是 " + e.getStatus() + "，只有 READY 才能观察");
        }

        // observationId 必须在调 worker **之前**生成并一起送下去：worker 要用它做元素表的 key，
        // 之后 act 的 ref 就凭这个 id 反查同一个元素。让 worker 自己编一个再回传，
        // 等于多一次"传丢了就对不上"的机会。
        long capturedAt = System.currentTimeMillis();
        String observationId = UUID.randomUUID().toString();
        // 记下会话级作废代数：capture 期间若 stop/收尾调用了 observations.invalidate(sessionId)，
        // 稍后 putIfEpoch 会失败，本次观察不会落进已结束会话的注册表。
        long observationEpoch = observations.epoch(sessionId);

        WorkerGateway.Capture cap;
        try {
            cap = worker.capture(sessionId, observationId, screenshotQuality, maxNodes);
        } catch (WorkerGateway.WorkerUnavailableException ex) {
            log.error("M2 会话 {} 观察失败", sessionId, ex);
            throw new ApiException(503, "worker-unavailable",
                    "浏览器 worker 暂时取不到这一帧，可稍后重试");
        }

        ObservationDtos.Screenshot shot = null;
        if (cap.jpeg() != null && cap.jpeg().length > 0) {
            try {
                String key = store.put("obs/" + sessionId, cap.jpeg(), "image/jpeg");
                // 登记归属：换签时靠它判"这个 key 是不是本项目会话产生的"。
                // 不能靠切 key 里的 sessionId —— 那串自己含 '-'，s-1 与 s-1-x 会串（见 MediaOwnership）。
                ownership.record(key, sessionId);
                shot = new ObservationDtos.Screenshot(key, store.url(key), store.urlTtlSeconds(),
                        cap.shotWidth() > 0 ? cap.shotWidth() : cap.viewportWidth(),
                        cap.shotHeight() > 0 ? cap.shotHeight() : cap.viewportHeight(),
                        "jpeg", capturedAt);
            } catch (RuntimeException ex) {
                // 存不下图不等于观察失败。图是附件，节点表才是主体——
                // 因为磁盘满了就返回 500，会让 M3 连"页面现在长什么样"都拿不到。
                log.warn("M2 会话 {} 截图落盘失败，本次按无图返回: {}", sessionId, ex.toString());
            }
        }

        // currentUrl 顺手更新：会话列表要显示"这个会话停在哪一页"。注意这只写 current_url，
        // **不写 last_active_at** —— 更新展示信息和"续期"是两件事，混在一起就守不住上面的承诺。
        //
        // **必须是带 status='READY' 条件的定向 UPDATE，不能 repo.save(e)**：本方法没有
        // @Transactional，e 是加载时的游离快照。worker.capture 期间会话可能已被 stop/reaper
        // 置成 STOPPING/STOPPED；整实体 merge 会把它冲回 READY（幽灵会话），并覆盖并发写入的
        // control 字段。受影响行数为 0 说明会话已不再 READY——本次观察结果直接丢弃，
        // 不放进注册表（否则一个已停止会话的 observationId 还能通过 act 的前置校验）。
        String observedUrl = cap.url();
        String urlToWrite = (observedUrl != null && !observedUrl.isBlank())
                ? observedUrl : e.getCurrentUrl();
        if (repo.updateCurrentUrl(sessionId, urlToWrite) == 0) {
            log.warn("M2 会话 {} 观察完成但会话已非 READY（可能正被停止/回收），丢弃本次观察结果", sessionId);
            throw new ApiException(409, "session-state-conflict",
                    "会话当前状态已不是 READY（可能正被停止或回收），本次观察结果已丢弃");
        }

        // 仅在观察期间没有发生会话级作废时才写入注册表（关闭 invalidate → put 的竞态窗口）。
        if (!observations.putIfEpoch(sessionId, observationId, capturedAt, observationEpoch)) {
            log.warn("M2 会话 {} 观察完成但会话已结束（观察期间被作废），丢弃本次观察结果", sessionId);
            throw new ApiException(409, "session-state-conflict",
                    "会话在观察期间已停止或回收，本次观察结果已丢弃；请勿再使用该会话");
        }

        // 写后重读最新行：control 可能刚被并发 transferControl 改过（Low-1：不能返回
        // worker.capture 之前的旧快照）；状态若已非 READY，则条件撤回刚写入的这一帧
        // （不影响别的更新的 observationId）并拒绝对外返回。
        BrowserSessionEntity fresh = repo.findById(sessionId).orElse(e);
        if (!"READY".equals(fresh.getStatus())) {
            observations.invalidate(sessionId, observationId);
            log.warn("M2 会话 {} 观察完成但会话已非 READY（{}），已撤回本次观察", sessionId, fresh.getStatus());
            throw new ApiException(409, "session-state-conflict",
                    "会话当前状态已不是 READY（可能正被停止或回收），本次观察结果已丢弃");
        }

        List<ObservationDtos.Node> nodes = cap.nodes().stream()
                .map(n -> new ObservationDtos.Node(n.ref(), n.role(), n.name(), n.value(), n.htmlTag(),
                        new ObservationDtos.Bounds(n.bounds().x(), n.bounds().y(),
                                n.bounds().width(), n.bounds().height()),
                        n.enabled(), n.focused(), n.inViewport()))
                .toList();

        return new ObservationDtos.Observation(
                observationId,
                sessionId,
                fresh.getStatus(),
                controlOf(fresh),
                cap.url(),
                cap.title(),
                new SessionDtos.Viewport(cap.viewportWidth(), cap.viewportHeight()),
                shot,
                nodes,
                cap.nodeTotal(),
                cap.truncated(),
                null,   // dialog：一期不接，见 ObservationDtos.DialogInfo 的注释
                capturedAt);
    }

    /**
     * 转让控制权。take 与 release 是同一个操作的两个方向，用 CAS + 版本号区分谁先到。
     *
     * <p>**版本不符直接 409，不排队、不自动重试**（契约原文）。排队是个很诱人的写法：
     * 两个人同时抢控制权，让后到的等一下前一个做完——结果就是两个客户端都"成功"了，
     * 而浏览器上只有一个人在动，日志上却写着两次转让。CAS 会明确地让一个人失败，
     * 失败的那方知道"我该重新看一遍现在是谁在控制"。
     *
     * <p><b>同一持有者的重复请求是 no-op</b>，不递增版本：M3 一次网络抖动重发
     * {@code AGENT→AGENT}，如果版本被推走，所有在途的 act 会一起 409——
     * 一次重试毁掉一整个步骤窗口，这个代价比"少递增一次"大得多。这条路径也不校验
     * {@code expectedVersion}：请求的目标状态已经成立，把真实版本如实告诉对方，
     * 比回一个它无法自行解决的 409 有用。
     */
    @Transactional
    public SessionDtos.Control transferControl(String projectId, String sessionId,
                                               ControlDtos.ControlRequest req) {
        if (req == null) {
            throw new ApiException(400, "invalid-argument", "请求体不能为空");
        }
        if (req.holder() == null || !ControlDtos.HOLDERS.contains(req.holder())) {
            throw new ApiException(400, "invalid-argument", "holder 只能是 AGENT 或 HUMAN");
        }
        if (req.expectedVersion() == null) {
            throw new ApiException(400, "invalid-argument",
                    "expectedVersion 必填。没有它就无法判断你看到的是不是最新状态");
        }
        if (req.reason() != null && !ControlDtos.REASONS.contains(req.reason())) {
            throw new ApiException(400, "invalid-argument",
                    "reason 只能是 " + String.join(" / ", ControlDtos.REASONS));
        }

        BrowserSessionEntity e = load(projectId, sessionId);
        requireReady(e, "转让控制权");

        if (req.holder().equals(e.getControlHolder())) {
            return controlOf(e);
        }

        int updated = repo.casControl(sessionId, req.expectedVersion(), req.holder(), Instant.now());
        if (updated == 0) {
            // 走到这里说明"读到的版本"和"写的时候的版本"之间有人插了一脚。
            // 不重试、不补救：调用方必须重新 getSession 看现在是谁、版本几。
            BrowserSessionEntity now = load(projectId, sessionId);
            throw new ApiException(409, "session-version-conflict",
                    "控制权版本已变化：你带的 expectedVersion=" + req.expectedVersion()
                            + "，服务端现在是 " + now.getControlVersion()
                            + "（holder=" + now.getControlHolder() + "）。"
                            + "重新 getSession 拿最新版本再来，服务端不排队");
        }

        BrowserSessionEntity fresh = load(projectId, sessionId);

        // 契约 ws/v0.1.md §6 第 3 行：POST /control 是续期点之一。
        // **只在 CAS 真的改动时续期**，同 holder 的重复请求在上面就 return 了——那不算
        // "控制方动了"。否则一个「网络抖动 → 重发 control」的循环，就能把会话永久续命，
        // 正好绕过契约 §6 那句"我 WS 一直连着不是保活理由"。
        Instant renewedAt = Instant.now();
        fresh.setLastActiveAt(renewedAt);
        fresh.setIdleSince(renewedAt);
        repo.save(fresh);

        log.info("M2 会话 {} 控制权 {} -> {}，version={}，reason={}",
                sessionId, e.getControlHolder(), fresh.getControlHolder(),
                fresh.getControlVersion(), req.reason());
        // 广播给所有在看的人（M4 的前端、M6 的评测面板、另一个 tab）。
        // 不广播的后果不是"少一条通知"：前端手里那个 version 已经过期，它下一条 input
        // 必然被 session-version-conflict 拒掉，然后要等服务端回 error 再补一条 control
        // 才能恢复——一次多两个往返，而且中间那次输入是丢的。
        viewers.broadcast(sessionId, new WsDownlinkFrames.Control(
                fresh.getControlHolder(), fresh.getControlVersion(),
                fresh.getControlChangedAt() == null ? null : fresh.getControlChangedAt().toEpochMilli(),
                req.reason()));
        return controlOf(fresh);
    }

    /**
     * 执行一个原子动作。
     *
     * <p><b>不加 {@code @Transactional}</b>，理由和 {@link #observe} 一样：中间要调 worker，
     * 一次点击可能几百毫秒到十几秒（页面在加载）。包在事务里就是把一条数据库连接按在那儿
     * 陪等 HTTP，并发一上来连接池先耗尽。
     *
     * <p><b>三道路闸的顺序是有讲究的</b>：先校验请求（400，不碰库）、再校验状态与版本（409，
     * 不碰页面）、最后才碰页面。任何一道在"已经点到页面上"之后才拦，都会留下一半执行、
     * 一半报错的局面——那种局面调用方无法从错误码推断自己该做什么。
     */
    public ActDtos.ActResult act(String projectId, String sessionId, ActDtos.ActRequest req) {
        validateAct(req);

        BrowserSessionEntity e = load(projectId, sessionId);
        requireReady(e, "执行动作");

        if (!"AGENT".equals(e.getControlHolder())) {
            // 为什么必须是 AGENT：控制权在 HUMAN 手里的意思是"有人正在手动操作这个页面"，
            // 这时候还让 agent 点鼠标，就是两个人抢一个鼠标。这不是权限问题（同一个项目
            // 的调用方有权调这个接口），是状态问题，所以用 session-state-conflict。
            throw new ApiException(409, "session-state-conflict",
                    "控制权当前在 " + e.getControlHolder() + " 手里，M2 不会替你操作页面。"
                            + "先用 POST /sessions/" + sessionId + "/control 把控制权要回来");
        }
        if (req.expectedVersion() != e.getControlVersion()) {
            throw new ApiException(409, "session-version-conflict",
                    "expectedVersion=" + req.expectedVersion() + "，服务端是 " + e.getControlVersion()
                            + "。控制权已经转过手，重新 getSession 拿最新版本再来");
        }

        // observationId 前置校验：**在碰页面之前**。契约的原话是"不是最新一帧一律 409 且不执行"。
        // 这一条拦的是"拿旧 ref 点到一个已经变成别的东西的元素"——那种点错了的点击，
        // 事后从日志上完全看不出来，只会表现为"agent 莫名其妙点进了别的页面"。
        ObservationRegistry.Latest latest = observations.get(sessionId).orElse(null);
        if (latest == null || !latest.observationId().equals(req.observationId())) {
            throw new ApiException(409, "observation-stale",
                    latest == null
                            // 两种"没有最新帧"要分开说：从没观察过，和刚被上一次 act 作废过。
                            // 混成一句"请重新观察"会让 M3 以为自己的时序逻辑没问题，
                            // 而真相是它拿的是自己上一步用完的那个 id。
                            ? "本会话当前没有有效的观察帧（还没 observe 过，或上一帧已被 act 作废）。"
                              + "请重新 observation 后再操作"
                            : "observationId=" + req.observationId() + " 不是最近一帧（最近一次是 "
                              + latest.observationId() + "）。ref 只在那一帧内有效，请重新 observation");
        }

        if ("navigate".equals(req.action())) {
            String host = hostOf(req.url());
            if (host == null) {
                throw new ApiException(400, "invalid-argument",
                        "navigate 的 url 必须是 http/https 绝对地址");
            }
            if (!domainAllowed(e.getAllowedDomains(), host)) {
                // 200 + ok=false 而不是 403：allowedDomains 是**这个会话**的约束，
                // 不是调用方缺权限。返回 403 会让调用方以为整个客户端都不该用 M2，
                // 而事实只是"这一步越界了"——它该换地址、或者换一个放开白名单的会话。
                return new ActDtos.ActResult(false, req.action(), 0, false, false,
                        e.getCurrentUrl(), controlOf(e),
                        new ActDtos.ActError(ActDtos.ActError.NAVIGATION_BLOCKED,
                                "目标域名 " + host + " 不在本会话的 allowedDomains 白名单里，导航被拒"));
            }
        }

        long startedAt = System.nanoTime();
        WorkerGateway.ActOutcome out;
        try {
            out = worker.act(sessionId, toCommand(req));
        } catch (WorkerGateway.StaleObservationException ex) {
            // worker 那边的元素表和 observationId 对不上（server 重启、并发观察、
            // 页面导航过后的上下文重建都可能）。页面没被碰过，但这一帧确实作废了。
            // 条件作废：绝不能用全局 invalidate 误删并发写入的新一帧；只撤掉自己这一帧。
            observations.invalidate(sessionId, req.observationId());
            throw new ApiException(409, "observation-stale",
                    "worker 上的元素表已经不是这一帧了（页面可能刚导航过或被重新观察过），请重新 observation");
        } catch (WorkerGateway.WorkerUnavailableException ex) {
            log.error("M2 会话 {} 执行动作失败", sessionId, ex);
            throw new ApiException(503, "worker-unavailable",
                    "浏览器 worker 暂时执行不了这个动作，可稍后重试；若持续如此请重建会话");
        }
        int durationMs = (int) ((System.nanoTime() - startedAt) / 1_000_000);

        // 契约（ObservationRegistry 的原文）："act 执行后该 ID 即失效，下一步必须重新观察"。
        // 失败也要作废——元素没找到、点不动，说明这一帧已经不可信了，
        // 再拿同一个 observationId 重试只会得到同样的失败。
        //
        // **必须是条件作废（按 observationId 匹配），不能无条件 remove(sessionId)**：
        // 在等 worker 返回的窗口里可能已有新的 observation 写入注册表（无条件 remove 会把新帧
        // 误删），也可能另一个并发 act 用同一个 observationId 先一步作废。只有把"当前 latest
        // 仍是我的 id 并移除"做成原子操作，胜出的那一个 act 才继续执行后续写回与返回；
        // 被抢先的按 stale-observation 处理，不把自己的结果当成有效动作交付。
        if (!observations.invalidate(sessionId, req.observationId())) {
            log.warn("M2 会话 {} act 返回时 observationId={} 已不是当前帧（被并发 act 抢先或已被新观察替换），按 stale 处理",
                    sessionId, req.observationId());
            throw new ApiException(409, "observation-stale",
                    "observationId=" + req.observationId()
                            + " 在本次动作返回前已失效（被并发动作使用或已被新观察替换），请重新 observation 后再操作");
        }

        // act 是"人/agent 在动这个页面"，算活跃，续期空闲计时。
        // 这跟 observe 不续期不矛盾：看一眼不等于在用，动一下才算。
        //
        // **必须用定向 UPDATE，不能 repo.save(e)**：本方法没有 @Transactional，e 是游离实体，
        // save 走 merge → 全字段 UPDATE。而上面那次 worker.act 花了多久是不确定的（几百毫秒到
        // 十几秒），这段时间里 reaper 完全可能已经把 status 写成 STOPPING 并关掉了浏览器。
        // 全字段 UPDATE 会把它冲回 READY、清掉 stop_reason —— 库里多一条幽灵会话，
        // 浏览器却已经没了。理由的完整版在 BrowserSessionRepository#touchActivity 上。
        Instant now = Instant.now();
        if (repo.touchActivity(sessionId, now) == 0) {
            // 动作确实在页面上执行过（结果照实返回，调用方需要知道这一步点没点上），
            // 只是不该再把会话写回 READY —— 它正在被回收，或者已经终态了。
            log.warn("M2 会话 {} 动作已执行，但续期时状态已非 READY（可能正被回收），跳过续期", sessionId);
        }
        if (out.url() != null && !out.url().isBlank()) {
            // current_url 也单独一条定向 UPDATE，同样带 status='READY'，不混回整实体。
            repo.updateCurrentUrl(sessionId, out.url());
        }

        // 写后重读最新行再取 control 快照（Low-1）：worker.act 耗时期间 control 可能已被
        // 并发 transferControl 改过，不能把 act 开始前加载的 e 的旧 holder/version 返回给调用方。
        BrowserSessionEntity fresh = repo.findById(sessionId).orElse(e);
        return new ActDtos.ActResult(out.ok(), req.action(), durationMs,
                out.pageChanged(), out.staleRef(), out.url(), controlOf(fresh), errorOf(out));
    }

    /**
     * 把当前帧永久存为证据，返回对象 key。**这是唯一一个"不清理"的对象**。
     *
     * <p>和观察时的临时截图分开，是因为两者的生命周期差两个数量级：临时截图 24 小时回收，
     * 证据帧要留到验收结束（甚至更久）。混在一起的后果只有一个——要么存储被灌满，
     * 要么该留的证据被清理掉，而清理掉之后没人会发现，直到答辩那天要点开录像。
     *
     * <p><b>续期空闲计时</b>（契约 {@code ws/v0.1.md} §6 第 4 行把 snapshots 列为续期点）。
     * 这一条容易写反：存证看起来像"顺手存一张"，但它要求调用方主动决定"这一帧值钱"，
     * 是操作行为而不是旁观。写错成不续期不会让任何流程报错，只会让一个正在
     * "每步存一张证据"的 agent 在第 600 秒被回收，然后报一个谁都看不懂的 SESSION_EXPIRED。
     *
     * <p>不改 control、不动 observationId：那两条是别的语义，不该被"存了张图"带偏。
     */
    public SnapshotDtos.SnapshotRef createSnapshot(String projectId, String sessionId,
                                                  SnapshotDtos.SnapshotRequest req) {
        BrowserSessionEntity e = load(projectId, sessionId);
        // 409 而不是 503：会话不在 READY 就没有"当前帧"可取，这是状态问题。
        // 契约对这条 409 的原文就是"会话非 READY（无帧可取）"。
        requireReady(e, "存证");

        byte[] jpeg;
        try {
            jpeg = worker.snapshot(sessionId, snapshotQuality);
        } catch (WorkerGateway.WorkerUnavailableException ex) {
            log.error("M2 会话 {} 取存证帧失败", sessionId, ex);
            throw new ApiException(503, "worker-unavailable",
                    "浏览器 worker 暂时取不到这一帧，可稍后重试");
        }
        if (jpeg == null || jpeg.length == 0) {
            // 没有图就等于没有证据。这里**不能**返回一个 key 指向空文件：
            // M3 会把 key 写进事件轨迹，之后所有人点开都是裂图，而没人知道是存的时候就空的。
            throw new ApiException(503, "worker-unavailable",
                    "这一刻没截到图（页面可能正在导航），可稍后重试");
        }

        long capturedAt = System.currentTimeMillis();
        // label/step 只参与命名，M2 不解释它们的含义（契约原文"仅用于命名"）。
        String prefix = "snap/" + sessionId + "/" + objectLabel(req);
        String key = store.put(prefix, jpeg, "image/jpeg");
        // 存证帧是换签的主要用户（永久保留、几天后复盘时地址早过期了），归属必须先登记。
        ownership.record(key, sessionId);
        log.info("M2 会话 {} 存证帧 {}（{} 字节，label={}）", sessionId, key, jpeg.length, objectLabel(req));

        // 契约 §6 第 4 行：snapshots 续期。放在成功拿到图之后——截不到图已经抛 503 了，
        // 那种情况调用方什么也没得到，不该算"操作过"。
        //
        // 同 act：定向 UPDATE，不 save 整个实体。本方法没有 @Transactional，e 是游离实体，
        // save 是 merge → 全字段 UPDATE，会把这段窗口里 reaper 写下的 STOPPING 冲回 READY。
        Instant now = Instant.now();
        if (repo.touchActivity(sessionId, now) == 0) {
            log.warn("M2 会话 {} 存证帧已落盘，但续期时状态已非 READY（可能正被回收），跳过续期", sessionId);
        }

        return new SnapshotDtos.SnapshotRef(key, store.url(key), capturedAt);
    }

    /**
     * WS 上行的 {@code input}：人工键鼠。契约 {@code ws/v0.1.md} §7.2 / §7.3。
     *
     * <p>为什么它和 {@code /act} 是两条路而不是合成一条：{@code /act} 是**可审计、可重放**的
     * 结构化动作（"点这个 ref"），走 HTTP 是为了能落进事件轨迹；WS 承载的是**人的键鼠**，
     * 它的价值就在"实时"和"原样"，重放它没有意义。两者混成一条，要么 act 变慢，
     * 要么人的操作变得可审计——两边都不对。
     *
     * <p><b>不排队、不自动重试</b>（契约 §7.3 末句）：版本不符直接拒，由前端拿新 version 重发。
     * 排队会让「我以为点了这里」和「实际点了那里」错位——这种错位从日志上完全看不出来，
     * 因为坐标和时间都是对的，只是页面已经翻过去了。
     *
     * @throws ApiException code 只会是 {@code session-version-conflict}（版本不符 / 控制权不在人手）、
     *                      {@code invalid-argument}（event 非法）、{@code session-not-found}、
     *                      {@code session-state-conflict}（会话不在 READY，通常是正在停止）
     */
    public void applyInput(String projectId, String sessionId, int version,
                           WorkerGateway.InputCommand cmd) {
        BrowserSessionEntity e = load(projectId, sessionId);
        requireReady(e, "接收人工输入");

        if (!"HUMAN".equals(e.getControlHolder())) {
            // 注意这里用的码：契约 §7.3 把"holder != HUMAN"和"version 不符"归成同一个码
            // session-version-conflict，因为对客户端来说动作是一样的（拿新的 control 重发）。
            // 自造一个 control-not-human 会让前端的 switch 掉进 default 然后放弃。
            throw new ApiException(409, "session-version-conflict",
                    "控制权在 " + e.getControlHolder() + " 手里，人工输入只允许在 HUMAN 持有期间。"
                            + "先 POST /sessions/" + sessionId + "/control 接管");
        }
        if (version != e.getControlVersion()) {
            throw new ApiException(409, "session-version-conflict",
                    "input.version=" + version + "，服务端是 " + e.getControlVersion()
                            + "。按新版本重发，服务端不排队");
        }

        validateInput(e, cmd);

        try {
            worker.input(sessionId, cmd);
        } catch (WorkerGateway.WorkerUnavailableException ex) {
            log.error("M2 会话 {} 人工输入执行失败", sessionId, ex);
            throw new ApiException(503, "worker-unavailable", "浏览器 worker 暂时执行不了这条输入");
        }

        // 人的一次输入**必然**改变页面（哪怕只是把光标挪了一格），所以 agent 手里那个
        // observationId 立刻作废。不作废的后果和 act 之后不作废完全一样：agent 拿旧 ref
        // 点到一个已经变成别的东西的元素上，而日志上是一次"成功的点击"。
        observations.invalidate(sessionId);

        // 人是真的在操作——续期空闲计时（契约 §6 表格第一行）。
        // 这一条是"挂着 WS 不算活跃"的另一半：不发输入，600 秒后照样回收。
        //
        // **不能用 repo.save(e)**：本方法无 @Transactional，e 是游离快照，全字段 merge 会把
        // 并发 stop/reaper 写入的 STOPPING/STOPPED 冲回 READY（复活幽灵会话），也会覆盖并发
        // control 字段。改用与 act 相同的定向 UPDATE（WHERE status='READY'），只碰
        // last_active_at / idle_since；影响 0 行说明会话已非 READY，不复活它。
        Instant now = Instant.now();
        if (repo.touchActivity(sessionId, now) == 0) {
            log.warn("M2 会话 {} 人工输入已执行，但续期时状态已非 READY（可能正被回收），跳过续期", sessionId);
        }
    }

    /**
     * 人掉线后把控制权交还 AGENT（契约 §5.4 的 30 秒自动交还）。
     *
     * <p>为什么返回 boolean 而不是抛异常：这个方法的调用方是 WS 的定时器，**那边没有人可以
     * 回答**。三十秒里用户刷新了页面、会话被回收了、控制权已经被别人拿走了，都是正常结果，
     * 不该变成异常；而调用方唯一要判断的是"我到底改没改，改了我才需要广播"。
     *
     * <p>为什么还要再判一次 {@code holder == HUMAN}：这 30 秒里人可能自己点了"交还"，
     * 也可能 agent 通过 {@code /control} 要回去了。无条件写 AGENT 会把一次已经发生的
     * 正常交接改回去，而那次交接可能是有人正在操作的。
     */
    @Transactional
    public boolean releaseControlIfHuman(String sessionId, String projectId, String reason) {
        BrowserSessionEntity e = repo.findById(sessionId).orElse(null);
        if (e == null || !projectId.equals(e.getProjectId())) {
            return false;
        }
        if (!"HUMAN".equals(e.getControlHolder()) || !"READY".equals(e.getStatus())) {
            return false;
        }
        int updated = repo.casControl(sessionId, e.getControlVersion(), "AGENT", Instant.now());
        if (updated == 0) {
            return false;
        }
        log.info("M2 会话 {} 控制权自动交还 AGENT，reason={}", sessionId, reason);
        return true;
    }

    /**
     * {@code InputEventPayload} 的结构校验。契约 §7.3 里"坐标越界、{@code kind} 不认识"
     * 明确归到 {@code invalid-argument}，且**不要重试**——所以这些必须在碰页面之前拦下来。
     *
     * <p>坐标一律按**视口 CSS 像素**判（契约 §7.4：canvas 被缩放或 {@code devicePixelRatio != 1}
     * 时由前端换算，服务端不做缩放）。用会话的 viewport 而不是写死 1280×720：
     * 会话可以自建 1024×768，写死的边界会让那种会话的右下角变成"非法坐标"。
     */
    private void validateInput(BrowserSessionEntity e, WorkerGateway.InputCommand cmd) {
        if (cmd == null || cmd.kind() == null) {
            throw new ApiException(400, "invalid-argument",
                    "event.kind 必填，只能是 mouse / key / wheel / text");
        }
        if (cmd.modifiers() != null) {
            for (String m : cmd.modifiers()) {
                if (!List.of("Alt", "Control", "Meta", "Shift").contains(m)) {
                    throw new ApiException(400, "invalid-argument",
                            "modifiers 只能是 Alt / Control / Meta / Shift");
                }
            }
        }
        switch (cmd.kind()) {
            case "mouse" -> {
                if (!List.of("move", "down", "up", "click", "double").contains(cmd.action())) {
                    throw new ApiException(400, "invalid-argument",
                            "kind=mouse 的 action 只能是 move / down / up / click / double");
                }
                if (cmd.button() != null && !List.of("left", "right", "middle").contains(cmd.button())) {
                    throw new ApiException(400, "invalid-argument", "button 只能是 left / right / middle");
                }
                requirePoint(e, cmd);
            }
            case "key" -> {
                if (!List.of("press", "type").contains(cmd.action())) {
                    throw new ApiException(400, "invalid-argument",
                            "kind=key 的 action 只能是 press / type");
                }
                if ("press".equals(cmd.action()) && isBlank(cmd.key())) {
                    throw new ApiException(400, "invalid-argument",
                            "action=press 必须给 key，如 Enter / Tab / Backspace");
                }
                if ("type".equals(cmd.action()) && cmd.text() == null) {
                    throw new ApiException(400, "invalid-argument",
                            "action=type 必须给 text；中文等无法用键码表达的文本请用 kind=text + insert");
                }
            }
            case "wheel" -> {
                if (!"scroll".equals(cmd.action())) {
                    throw new ApiException(400, "invalid-argument", "kind=wheel 只支持 action=scroll");
                }
                if (cmd.deltaX() == null && cmd.deltaY() == null) {
                    throw new ApiException(400, "invalid-argument", "kind=wheel 至少要给 deltaX 或 deltaY");
                }
            }
            case "text" -> {
                if (!"insert".equals(cmd.action())) {
                    throw new ApiException(400, "invalid-argument", "kind=text 只支持 action=insert");
                }
                if (cmd.text() == null) {
                    throw new ApiException(400, "invalid-argument", "action=insert 必须给 text");
                }
            }
            default -> throw new ApiException(400, "invalid-argument",
                    "kind 只能是 mouse / key / wheel / text，收到 " + cmd.kind());
        }
    }

    private void requirePoint(BrowserSessionEntity e, WorkerGateway.InputCommand cmd) {
        if (cmd.x() == null || cmd.y() == null) {
            throw new ApiException(400, "invalid-argument", "kind=mouse 必须给 x 与 y（视口 CSS 像素）");
        }
        int w = e.getViewportWidth();
        int h = e.getViewportHeight();
        if (cmd.x() < 0 || cmd.x() > w || cmd.y() < 0 || cmd.y() > h) {
            throw new ApiException(400, "invalid-argument",
                    "坐标 (" + cmd.x() + "," + cmd.y() + ") 超出视口 " + w + "x" + h
                            + "。坐标是视口 CSS 像素，不是 canvas 像素，缩放请在前端换算");
        }
    }

    /**
     * 取会话，并把"不存在"和"不是你的"分开。
     *
     * <p>这里刻意**不**用 {@code findByIdAndProjectId} 一条 SQL 查完。那条路更"安全"
     * （压根查不出来），但它会让越权返回 404，而契约写的是 403 {@code project-mismatch}。
     * 调用方拿 403 知道"别重试，这是权限问题"，拿 404 会去重建会话——重建出来的
     * 还是别人的，白折腾一轮。契约是承诺，不是建议。
     *
     * <p>代价是会泄漏"这个 id 存在"这一比特。会话 id 是 UUID，猜到没有意义；
     * 而错误码用错会让前端写出错误的恢复逻辑，那个代价更大。
     */
    private BrowserSessionEntity load(String projectId, String sessionId) {
        BrowserSessionEntity e = repo.findById(sessionId)
                .orElseThrow(() -> new ApiException(404, "session-not-found",
                        "会话不存在或已被回收。请重新创建会话"));
        if (!projectId.equals(e.getProjectId())) {
            throw new ApiException(403, "project-mismatch",
                    "该会话不属于项目 " + projectId + "。这是越权，不要重试");
        }
        return e;
    }

    /** 需要"页面上某个具体元素"的动作。其余（key / scroll / navigate / wait）不需要定位。 */
    private static final List<String> NEEDS_ELEMENT = List.of("click", "type", "select", "hover");

    private void requireReady(BrowserSessionEntity e, String what) {
        if (!"READY".equals(e.getStatus())) {
            throw new ApiException(409, "session-state-conflict",
                    "会话当前状态是 " + e.getStatus() + "，只有 READY 才能" + what);
        }
    }

    private static SessionDtos.Control controlOf(BrowserSessionEntity e) {
        return new SessionDtos.Control(e.getControlHolder(), e.getControlVersion(),
                e.getControlChangedAt() == null ? null : e.getControlChangedAt().toEpochMilli());
    }

    /**
     * 动作请求的**结构**校验，只管"这个请求自己说不说得通"，不看会话状态。
     *
     * <p>放在碰数据库之前：一个 {@code action=type} 却没带 {@code text} 的请求，
     * 不该先花一次数据库查询、再花一次 409 判断，最后才告诉它"你少了个字段"。
     * 而且 400 和 409 混杂着返回，会让调用方以为"多试几次就能过"。
     */
    private void validateAct(ActDtos.ActRequest req) {
        if (req == null) {
            throw new ApiException(400, "invalid-argument", "请求体不能为空");
        }
        String action = req.action();
        if (action == null || !ActDtos.ACTIONS.contains(action)) {
            throw new ApiException(400, "invalid-argument",
                    "action 只能是 " + String.join(" / ", ActDtos.ACTIONS));
        }
        if (req.expectedVersion() == null) {
            throw new ApiException(400, "invalid-argument",
                    "expectedVersion 必填（取自最近一次 observation 的 control.version）");
        }
        if (req.observationId() == null || req.observationId().isBlank()) {
            throw new ApiException(400, "invalid-argument",
                    "observationId 必填。ref 只在它所属的那一帧里有效");
        }
        if (req.ref() != null && req.ref() < 0) {
            throw new ApiException(400, "invalid-argument",
                    "ref 是元素在 observation.nodes 里的下标，不能为负");
        }
        switch (action) {
            case "type" -> {
                if (req.text() == null) {
                    throw new ApiException(400, "invalid-argument",
                            "action=type 必须给 text（空串表示清空输入框）");
                }
            }
            case "key" -> {
                if (isBlank(req.key())) {
                    throw new ApiException(400, "invalid-argument",
                            "action=key 必须给 key，如 Enter / Tab / Escape");
                }
            }
            case "select" -> {
                if (isBlank(req.optionValue())) {
                    throw new ApiException(400, "invalid-argument",
                            "action=select 必须给 optionValue");
                }
            }
            case "navigate" -> {
                if (isBlank(req.url())) {
                    throw new ApiException(400, "invalid-argument",
                            "action=navigate 必须给 url");
                }
            }
            case "wait" -> {
                Integer ms = req.ms();
                if (ms == null) {
                    throw new ApiException(400, "invalid-argument", "action=wait 必须给 ms");
                }
                // 上限 10000 是契约写死的（maximum: 10000）。M2 不做隐式等待，
                // 所以这里的 ms 是唯一的等待来源，超过 10s 的等待应该由调用方拆成多次。
                if (ms < 0 || ms > 10_000) {
                    throw new ApiException(400, "invalid-argument",
                            "ms 必须在 0~10000 之间，M2 不做隐式等待");
                }
            }
            default -> {
                // click / scroll / hover：没有额外必填项
            }
        }

        if (NEEDS_ELEMENT.contains(action)) {
            ActDtos.Target t = req.target();
            boolean hasRoleOrSelector = t != null && (!isBlank(t.role()) || !isBlank(t.selector()));
            boolean coordsOnly = t != null && t.x() != null && t.y() != null && !hasRoleOrSelector;
            if (req.ref() == null && !hasRoleOrSelector && !coordsOnly) {
                throw new ApiException(400, "invalid-argument",
                        "action=" + action + " 需要 ref，或 target 里的 role+name / selector / 坐标");
            }
            if (coordsOnly && !"click".equals(action)) {
                throw new ApiException(400, "invalid-argument",
                        "坐标定位只支持 click；action=" + action + " 请给 ref 或 selector");
            }
        }
    }

    private static WorkerGateway.ActCommand toCommand(ActDtos.ActRequest req) {
        ActDtos.Target t = req.target();
        return new WorkerGateway.ActCommand(
                req.action(), req.observationId(), req.ref(),
                t == null ? null
                        : new WorkerGateway.TargetSpec(t.role(), t.name(), t.nth(), t.selector(), t.x(), t.y()),
                req.text(), req.key(), req.optionValue(),
                req.deltaX(), req.deltaY(), req.ms(), req.url());
    }

    /**
     * worker 的执行结果 → 契约的 {@code ActError}。
     *
     * <p>成功的分支返回 null，靠 {@code @JsonInclude(NON_NULL)} 让 {@code error} 整个字段消失。
     * 契约里这个字段是可空对象，不是"值为 null 的字符串"——两者的区别在生成出来的 TS 类型上
     * 是 {@code error?: ActError} 和 {@code error: ActError | null}，调用方写起来完全不一样。
     */
    private static ActDtos.ActError errorOf(WorkerGateway.ActOutcome out) {
        if (out.ok()) {
            return null;
        }
        String code = ActDtos.ActError.CODES.contains(out.errorCode())
                ? out.errorCode()
                // worker 回来的码不在封闭枚举里 = worker 与契约不同步的 bug。
                // 把那串现编的码原样丢给调用方，它的 switch 只会掉进 default，
                // 还会以为我们偷偷加了新能力；归一成 EVALUATION_ERROR 至少是诚实的。
                : ActDtos.ActError.EVALUATION_ERROR;
        return new ActDtos.ActError(code, out.errorMessage());
    }

    /** 取 URL 的 host（小写）。非 http/https 或解析不出 host 时返回 null。 */
    private static String hostOf(String url) {
        try {
            URI u = new URI(url);
            String scheme = u.getScheme();
            if (scheme == null
                    || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                return null;
            }
            String host = u.getHost();
            return isBlank(host) ? null : host.toLowerCase(Locale.ROOT);
        } catch (URISyntaxException e) {
            return null;
        }
    }

    /**
     * 域名后缀匹配（契约原文"导航白名单（域名后缀匹配）"）。
     *
     * <p>{@code endsWith("." + d)} 里的那个点是全部安全性所在：少了它，
     * 白名单里的 {@code example.com} 会放过 {@code evilexample.com}——
     * 一个专门注册来钓这种写法的域名。
     */
    private boolean domainAllowed(String allowedDomainsJson, String host) {
        List<String> allowed = parseDomains(allowedDomainsJson);
        if (allowed.isEmpty()) {
            return true;    // 契约：为空表示不限
        }
        String h = host.toLowerCase(Locale.ROOT);
        for (String raw : allowed) {
            if (raw == null) {
                continue;
            }
            String d = raw.trim().toLowerCase(Locale.ROOT);
            if (d.startsWith("*.")) {
                d = d.substring(2);
            } else if (d.startsWith(".")) {
                d = d.substring(1);
            }
            if (d.isEmpty()) {
                continue;
            }
            if (h.equals(d) || h.endsWith("." + d)) {
                return true;
            }
        }
        return false;
    }

    /** 解析不出时**按全部拒绝**处理，见返回值处的原因。 */
    private static final List<String> DENY_ALL = List.of(" ");

    private List<String> parseDomains(String jsonText) {
        if (isBlank(jsonText)) {
            return List.of();
        }
        try {
            String[] arr = json.readValue(jsonText, String[].class);
            return List.of(arr);
        } catch (Exception e) {
            // 白名单是安全边界，边界读坏时默认"不限"等于没有白名单。
            // 所以这里给一个永远匹配不上的哨兵值，让所有导航都被拒，
            // 而不是让这个会话突然可以访问任何域名。
            log.warn("M2 allowedDomains 解析失败，本会话按全部拒绝处理: {}", jsonText);
            return DENY_ALL;
        }
    }

    /**
     * label/step → 对象 key 里的一段安全文本。
     *
     * <p>必须自己洗一遍：本地对象存储对 key 的形状要求是 {@code [A-Za-z0-9._-]}，
     * 前缀不合法时它会把整个前缀退化成 {@code misc}——那样所有会话的存证帧都挤到一个
     * 前缀里，按会话排查/清理就没了抓手，而且这个退化是静默的（只在日志里）。
     * 非 ASCII 字符（中文标签）同样按不合法处理：契约允许传，但不代表要出现在 key 里。
     */
    private static String objectLabel(SnapshotDtos.SnapshotRequest req) {
        if (req == null) {
            return "frame";
        }
        StringBuilder sb = new StringBuilder();
        String label = req.label();
        if (label != null) {
            for (int i = 0; i < label.length() && sb.length() < 24; i++) {
                char c = label.charAt(i);
                boolean safe = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9') || c == '_' || c == '-';
                sb.append(safe ? c : '-');
            }
        }
        if (req.step() != null) {
            if (!sb.isEmpty()) {
                sb.append('-');
            }
            sb.append('s').append(req.step());
        }
        return sb.isEmpty() ? "frame" : sb.toString();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private void checkCapacity(String projectId) {
        // 先对项目行加数据库悲观锁（SELECT ... FOR UPDATE），锁持有到 create 的事务提交/回滚。
        // 同一项目的并发 create 因此串行通过"计数 + 插入"窗口：后到者在前者提交后才能读到它
        // 写的 CREATING 行，不会两个请求都看到"还剩一个名额"而一起插入突破上限。
        // 不能用 JVM synchronized：方法返回时锁就放了，而事务还没提交，别的线程照样读不到新行。
        repo.lockProjectForCapacity(projectId);
        long occupying = repo.countByStatusIn(OCCUPYING);
        if (occupying >= maxSessions) {
            // 429 而不是 503：这是"资源满了，等一等再来"，不是"服务坏了"。
            // 两者的客户端动作不同——前者退避重试有意义，后者重试只会更糟。
            throw new ApiException(429, "worker-capacity-exhausted",
                    "当前占用的浏览器已达上限 " + maxSessions + " 个，请退避后重试");
        }
    }

    private void validate(SessionDtos.CreateRequest req) {
        if (req == null) {
            throw new ApiException(400, "invalid-argument", "请求体不能为空");
        }
        if (req.purpose() != null && !List.of("run", "verify").contains(req.purpose())) {
            throw new ApiException(400, "invalid-argument", "purpose 只能是 run 或 verify");
        }
        // 契约 CreateSessionRequest 的 maxLength 在落库前先校验：超长直接 400 invalid-argument，
        // 不能等 DB 的 VARCHAR 约束抛 DataIntegrityViolationException 变成 500。
        // profileRef 只校验长度，不解析 @vN 结构（归档格式归 C5 管，M2 不替它判）。
        if (req.profileRef() != null && req.profileRef().length() > MAX_PROFILE_REF_LENGTH) {
            throw new ApiException(400, "invalid-argument",
                    "profileRef 长度 " + req.profileRef().length() + " 超过契约上限 " + MAX_PROFILE_REF_LENGTH);
        }
        if (req.correlationId() != null && req.correlationId().length() > MAX_CORRELATION_ID_LENGTH) {
            throw new ApiException(400, "invalid-argument",
                    "correlationId 长度 " + req.correlationId().length()
                            + " 超过契约上限 " + MAX_CORRELATION_ID_LENGTH);
        }
        if (req.viewport() != null) {
            Integer w = req.viewport().width();
            Integer h = req.viewport().height();
            if (w != null && (w < 320 || w > 1920)) {
                throw new ApiException(400, "invalid-argument", "viewport.width 必须在 320~1920 之间");
            }
            if (h != null && (h < 240 || h > 1080)) {
                throw new ApiException(400, "invalid-argument", "viewport.height 必须在 240~1080 之间");
            }
        }
        if (req.idleTimeoutSeconds() != null
                && (req.idleTimeoutSeconds() < 60 || req.idleTimeoutSeconds() > 3600)) {
            throw new ApiException(400, "invalid-argument", "idleTimeoutSeconds 必须在 60~3600 之间");
        }
        if (req.recording() != null && req.recording().mode() != null
                && !"KEYFRAMES".equals(req.recording().mode())) {
            // VIDEO 是 Week4 的预留。这里必须显式拒，不能"先按 KEYFRAMES 处理"——
            // 那会让调用方以为自己拿到了视频，等到验收才发现没有。
            throw new ApiException(400, "invalid-argument",
                    "recording.mode 一期只支持 KEYFRAMES；VIDEO 是 Week4 的预留能力");
        }
        if (req.recording() != null && req.recording().fps() != null
                && (req.recording().fps() < 2 || req.recording().fps() > 10)) {
            // 契约把 fps 框在 2~10 并写了下界理由（1fps 满足不了"按步骤定位"的回放精度）。
            // 这里显式拒而不是夹到边界：夹了之后调用方以为拿到了自己要的帧率，
            // 回放时才发现关键帧比预期少一半，而这种偏差没人会去查参数。
            throw new ApiException(400, "invalid-argument",
                    "recording.fps 必须在 2~10 之间（1fps 达不到按步骤定位的精度）");
        }
    }

    /**
     * 向 C5 要一条一次性 storageRef。匿名会话（没有 profileRef）直接返回 {@code null}，
     * 一次 C5 都不调。
     *
     * <p>为什么自己拼 {@code ObjectNode} 而不复用 C5 的 DTO：{@code load} 的入参本来就是
     * {@code JsonNode}（它同时是 HTTP 接口和 bean 方法），跨模块直调没有序列化环节，
     * 再套一层 DTO 只会多出一个必须跟契约同步的类。
     *
     * <p>purpose 只在调用方显式给了才往上带：C5 不传时默认 run，M2 自己补一个 "run"
     * 等于把"没表态"写成"明确要求"，而它会进 C5 那条 binding 的幂等键。
     */
    private String issueStorageRef(String projectId, String sessionId, SessionDtos.CreateRequest req) {
        String profileRef = req.profileRef();
        if (profileRef == null || profileRef.isBlank()) {
            return null;
        }
        ObjectNode body = json.createObjectNode();
        body.put("profileRef", profileRef);
        body.put("sessionId", sessionId);
        if (req.purpose() != null && !req.purpose().isBlank()) {
            body.put("purpose", req.purpose());
        }
        // 只取 storageRef。status / expiresAt 刻意不落 M2 的库：ref 是交给 worker 的，
        // 是否过期由 C5 在兑换那一刻判定，M2 提前存一份只会多一个会跟人打架的副本。
        return profileStorage.load(projectId, body).storageRef();
    }

    private BrowserSessionEntity newEntity(String projectId, SessionDtos.CreateRequest req, Instant now) {
        BrowserSessionEntity e = BrowserSessionEntity.newSession();
        e.setId(UUID.randomUUID().toString());
        e.setProjectId(projectId);
        e.setProfileRef(req.profileRef());
        e.setCorrelationId(req.correlationId());
        e.setStatus("CREATING");
        e.setControlHolder("AGENT");
        e.setControlVersion(0);
        e.setControlChangedAt(now);
        e.setViewportWidth(req.viewport() == null || req.viewport().width() == null
                ? 1280 : req.viewport().width());
        e.setViewportHeight(req.viewport() == null || req.viewport().height() == null
                ? 720 : req.viewport().height());
        e.setAllowedDomains(req.allowedDomains() == null ? null : toJsonArray(req.allowedDomains()));
        boolean recEnabled = req.recording() == null || req.recording().enabled() == null
                || req.recording().enabled();
        e.setRecordingEnabled(recEnabled);
        e.setRecordingMode("KEYFRAMES");
        e.setRecordingStatus(recEnabled ? "RECORDING" : "DISABLED");
        e.setRecordingFrameCount(0);
        e.setScreenshotCount(0);
        e.setIdleTimeoutSeconds(req.idleTimeoutSeconds() == null ? 600 : req.idleTimeoutSeconds());
        e.setCreatedAt(now);
        e.setIdleSince(now);
        e.setLastActiveAt(now);
        return e;
    }

    /**
     * 用最小 JSON 拼装而不是引 Jackson：这里只有一层字符串数组，引 ObjectMapper
     * 反而要在 entity 里多一个非持久化依赖。域名里的引号与反斜杠必须转义，
     * 否则存进去的就不是合法 JSON，M3 读出来解析直接崩。
     */
    private static String toJsonArray(List<String> values) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String v = values.get(i) == null ? "" : values.get(i);
            sb.append('"').append(v.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return sb.append(']').toString();
    }
}
