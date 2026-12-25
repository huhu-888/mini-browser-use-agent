package com.minibrowser.server.m2.api;

import com.minibrowser.server.m2.service.RecordingService;
import com.minibrowser.server.m2.service.SessionService;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * C2 会话的 HTTP 面。已接上的操作：create / get / list / stop / observation /
 * control / act / snapshots / ws-ticket / recording / recording-frames。
 *
 * <p>帧通道本身不在这个类里——它是 WebSocket，挂在 {@code /ws/sessions/{id}/frames}
 * （见 {@code com.minibrowser.server.m2.ws.WsConfig}）。这里只签发握手用的一次性 ticket。
 *
 * <p>Controller 里**没有任何业务判断**：不校验状态、不算容量、不碰数据库。
 * 那些全在 {@link SessionService}。这里只做三件事：取 X-Project-Id、转发、包装状态码。
 */
@RestController
@RequestMapping("/api/sessions")
public class SessionController {

    private final SessionService sessions;
    private final RecordingService recordings;
    private final com.minibrowser.server.m2.ws.WsTicketService wsTickets;

    public SessionController(SessionService sessions,
                             RecordingService recordings,
                             com.minibrowser.server.m2.ws.WsTicketService wsTickets) {
        this.sessions = sessions;
        this.recordings = recordings;
        this.wsTickets = wsTickets;
    }

    /**
     * 创建会话。
     *
     * <p>{@code X-Project-Id} 缺失返回 403 而不是 400：契约的 {@code ProjectId} 参数
     * 注释写清了——缺头和越权在客户端看来是同一件事（"你没资格"),而 400 会让调用方
     * 去改请求体，改到天亮也没用。
     */
    @PostMapping
    public ResponseEntity<SessionDtos.SessionResponse> create(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @RequestBody(required = false) SessionDtos.CreateRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(sessions.create(requireProject(projectId), req));
    }

    @GetMapping
    public SessionDtos.SessionList list(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return sessions.list(requireProject(projectId), status, page, size);
    }

    @GetMapping("/{sessionId}")
    public SessionDtos.SessionResponse get(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String sessionId) {
        return sessions.get(requireProject(projectId), sessionId);
    }

    /**
     * 取一次观察。**不续期空闲计时**——轮询这个接口不等于会话活跃，
     * 详细原因写在 {@code SessionService.observe} 的注释里。
     */
    @GetMapping("/{sessionId}/observation")
    public ObservationDtos.Observation observe(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String sessionId) {
        return sessions.observe(requireProject(projectId), sessionId);
    }

    /** 幂等：重复调用返 202，已 STOPPED 也不报错（契约 stopSession 的 description 原文）。 */
    @PostMapping("/{sessionId}/stop")
    public ResponseEntity<Void> stop(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String sessionId) {
        sessions.stop(requireProject(projectId), sessionId);
        return ResponseEntity.status(HttpStatus.ACCEPTED).build();
    }

    /**
     * 转让控制权（CAS，冲突直接拒、不排队）。
     *
     * <p>响应体就是会话上的 {@code control} 字段本身：契约里 {@code ControlState} 和它同构，
     * 调用方拿到就能直接覆盖本地副本，不需要自己拼。
     */
    @PostMapping("/{sessionId}/control")
    public SessionDtos.Control control(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String sessionId,
            @RequestBody(required = false) ControlDtos.ControlRequest req) {
        return sessions.transferControl(requireProject(projectId), sessionId, req);
    }

    /**
     * 执行一个原子动作。**200 不代表成功**，要看 {@code ok}——
     * 业务失败（元素没了、点不动、导航越界）都走 200 + ok=false，只有
     * 控制权/状态/observationId 冲突才 409。为什么这么分，见 {@link ActDtos} 的类注释。
     */
    @PostMapping("/{sessionId}/act")
    public ActDtos.ActResult act(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String sessionId,
            @RequestBody(required = false) ActDtos.ActRequest req) {
        return sessions.act(requireProject(projectId), sessionId, req);
    }

    /**
     * 把当前帧永久存为证据。
     *
     * <p>**201 而不是 200**：这是一个创建资源的动作（新建了一个不会被 24h 清理的对象），
     * 契约写的就是 201。返 200 会让生成出来的客户端把返回类型当成"查询结果"。
     */
    @PostMapping("/{sessionId}/snapshots")
    public ResponseEntity<SnapshotDtos.SnapshotRef> createSnapshot(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String sessionId,
            @RequestBody(required = false) SnapshotDtos.SnapshotRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(sessions.createSnapshot(requireProject(projectId), sessionId, req));
    }

    /**
     * 换一张一次性 WS ticket（{@code ws/v0.1.md} §2.1）。
     *
     * <p><b>为什么 ticket 不在响应里再拼一次 wsUrl</b>：地址是地址、票是票。粘在一起返回会
     * 诱导调用方把带票的 URL 写进日志或转发出去，而票虽然一次性，在 300 秒内仍然有效。
     *
     * <p>{@code Authorization} 头在这里接住但**当前不校验**——原因写在
     * {@link com.minibrowser.server.m2.ws.WsTicketService} 的类注释里（M1 还没有 JWT 解析器）。
     * 接住它而不是干脆不声明，是为了让 M1 落地那天只改服务层，接口形状不用动。
     */
    @PostMapping("/{sessionId}/ws-ticket")
    public WsTicketDtos.WsTicket createWsTicket(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String sessionId) {
        return wsTickets.issue(requireProject(projectId), sessionId, authorization);
    }

    /**
     * C4：取录像状态与时间轴清单地址。
     *
     * <p><b>{@code Cache-Control: no-store} 是契约写死的响应头</b>，不是顺手加的：
     * 响应里带一个 1 小时有效的签名地址，一旦被浏览器或网关缓存，"重新请求拿一条新地址"
     * 这条恢复路径就失效了——调用方会一直拿到同一条已经过期的 URL，还以为 M2 在发坏地址。
     *
     * <p>本接口**不校验会话是否存在**，只认 recording 字段（会话回收后 30 天内仍可查），
     * 详细口径见 {@link SessionService} 之外那个 {@code RecordingService} 的类注释。
     */
    @GetMapping("/{sessionId}/recording")
    public ResponseEntity<SessionDtos.Recording> getRecording(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String sessionId) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(recordings.get(requireProject(projectId), sessionId));
    }

    /**
     * C4：分页取回放帧（预签名直链）。
     *
     * <p>{@code afterOffsetMs} 的默认值是 <b>-1</b>，不是 0：第一帧的 offsetMs 就是 0，
     * 默认 0 又要求"严格大于"，会永久丢掉第一帧——而丢的正是"页面刚打开"那一张。
     *
     * <p>参数刻意声明成基本类型 + 默认值，让越界（limit>500、afterOffsetMs<-1）由服务层
     * 抛 {@code invalid-argument} 的 400：契约要求显式拒绝，不许静默截断。
     */
    @GetMapping("/{sessionId}/recording/frames")
    public RecordingDtos.FramesPage listRecordingFrames(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String sessionId,
            @RequestParam(defaultValue = "-1") long afterOffsetMs,
            @RequestParam(defaultValue = "200") int limit) {
        return recordings.framesByPage(requireProject(projectId), sessionId, afterOffsetMs, limit);
    }

    /**
     * 导出会话登录态（**密文**）。给 M6 的"人登录完 → 存成 profile"那条路用。
     *
     * <p>{@code Cache-Control: no-store} 是必须的，不是顺手加的：响应体里是能解出真实
     * cookie 的密文，加上密钥版本，一旦被浏览器或网关缓存住，就等于在中间多存了一份。
     * 和 {@code /recording} 那条不同，那条防的是"拿到过期地址"，这条防的是"凭据被留存"。
     *
     * <p>三道业务校验（归属 / READY / 控制权在 HUMAN）全在 {@link SessionService}，
     * 这里依旧是"取头、转发、包状态码"三件事。
     */
    @GetMapping("/{sessionId}/storage-state")
    public ResponseEntity<SessionDtos.StorageStateResponse> storageState(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String sessionId) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(sessions.exportStorageState(requireProject(projectId), sessionId));
    }

    private static String requireProject(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            throw new ApiException(403, "project-mismatch",
                    "缺少 X-Project-Id 请求头。会话按项目隔离，没有这个头无法判断归属");
        }
        return projectId;
    }
}
