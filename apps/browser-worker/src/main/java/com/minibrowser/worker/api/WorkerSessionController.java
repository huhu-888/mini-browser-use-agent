package com.minibrowser.worker.api;

import com.minibrowser.worker.service.BrowserSessionService;
import com.minibrowser.worker.service.PageAction;
import com.minibrowser.worker.service.PageProbe;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * worker 的内部接口，只给 server 调，不对外暴露。
 *
 * <p>为什么路径带 {@code /internal}：这组接口没有鉴权也没有项目隔离——它们假设调用方
 * 是可信的 server。放成 {@code /sessions} 这种对外像样子的路径，早晚有人从公网打到它，
 * 然后发现可以随便起浏览器。/internal 是给人看的警示牌，真正的隔离靠网络策略（只允许
 * server 容器访问 worker 端口），两者都要有。
 *
 * <p>这组接口**不复用 C2 契约**：契约是给 M3/M4/M5/M6 看的对外承诺，内部怎么传是
 * M2 自己的事。把内部接口也塞进真源，等于让别人的客户端生成器生成一堆他们永远不该调的方法。
 */
@RestController
@RequestMapping("/internal/sessions")
public class WorkerSessionController {

    private final BrowserSessionService sessions;

    public WorkerSessionController(BrowserSessionService sessions) {
        this.sessions = sessions;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> start(@RequestBody StartRequest req) {
        int w = req.viewport() == null || req.viewport().width() == null ? 1280 : req.viewport().width();
        int h = req.viewport() == null || req.viewport().height() == null ? 720 : req.viewport().height();
        try {
            String workerId = sessions.start(req.sessionId(), w, h, req.storageRef(),
                    req.allowedDomains());
            return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
                    "workerId", workerId,
                    "sessionId", req.sessionId(),
                    "viewport", Map.of("width", w, "height", h)));
        } catch (IllegalArgumentException e) {
            // 请求参数非法是客户端问题（400 invalid-argument），不是 worker 起不来（503）。
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of(
                    "code", "invalid-argument",
                    "message", e.getMessage() == null ? "请求参数非法" : e.getMessage()));
        } catch (IllegalStateException e) {
            // 起不来就明确说 503：server 侧据此把会话标 FAILED 并返回 worker-unavailable。
            // 这里返 500 的话，server 分不清"浏览器起不来"和"worker 代码有 bug"。
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", e.getMessage() == null ? "启动浏览器失败" : e.getMessage()));
        }
    }

    @GetMapping("/{sessionId}")
    public ResponseEntity<Void> exists(@PathVariable String sessionId) {
        return sessions.exists(sessionId)
                ? ResponseEntity.noContent().build()
                : ResponseEntity.notFound().build();
    }

    /** 幂等：会话不在也返 204，server 侧的 stop 不该因为"已经没了"而失败。 */
    @DeleteMapping("/{sessionId}")
    public ResponseEntity<Void> stop(@PathVariable String sessionId) {
        sessions.stop(sessionId);
        return ResponseEntity.noContent().build();
    }

    /**
     * 内部截图，给 server 的 observation 用。
     *
     * <p>直接返 {@code image/jpeg} 字节，不返 base64：base64 会把 80KB 的图变成 107KB，
     * 而且服务端多一次编码、客户端多一次解码，两头都白花 CPU。对外契约里截图走
     * 对象存储的 key + 预签名 URL，那是给 M3/M4 的；这里只是 server 与 worker 之间的搬运。
     */
    @GetMapping("/{sessionId}/screenshot")
    public ResponseEntity<byte[]> screenshot(
            @PathVariable String sessionId,
            @RequestParam(defaultValue = "70") int quality) {
        try {
            byte[] jpeg = sessions.screenshot(sessionId, quality);
            return ResponseEntity.ok()
                    .contentType(MediaType.IMAGE_JPEG)
                    .header("Cache-Control", "no-store")
                    .body(jpeg);
        } catch (BrowserSessionService.SessionNotFound e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
    }

    /**
     * 一次观察：节点表 + 截图，同一帧。
     *
     * <p>和 {@code /screenshot} 的区别：那个只给图，给"我就要看一眼"的场景；
     * 这个给 server 的 C2 observation 用，图是附件、节点表才是主体。
     * 两个都留着是有意的——只截图的路径更短（无 evaluate 开销），
     * 用在后续 snapshot/录像关键帧上。
     *
     * <p>{@code observationId} 由 server 生成后带下来：worker 用它把这次的元素表
     * 存进页面上下文，后续 {@code /act} 里的 ref 就是对着这张表反查的。
     * 不带也能跑（只是 act 会一直报 stale），这样纯抓图/调试调用不受影响。
     */
    @GetMapping("/{sessionId}/observation")
    public ResponseEntity<WorkerObservation> observation(
            @PathVariable String sessionId,
            @RequestParam(defaultValue = "70") int quality,
            @RequestParam(required = false) String observationId) {
        try {
            return ResponseEntity.ok(WorkerObservation.from(
                    sessions.observe(sessionId, quality, PageProbe.MAX_NODES, observationId)));
        } catch (BrowserSessionService.SessionNotFound e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            // 500 与 503 的分界：页面读不到（导航中、脚本崩）是 503，可重试；
            // worker 代码 bug 是 500。这里只有前者会走到，所以统一 503。
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
    }

    /**
     * 执行一个原子动作。**这是 worker 唯一一条会"改动页面"的接口。**
     *
     * <p>返回三种状态，语义分得很开，不要合并：
     * <ul>
     *   <li>200 + {@code ok=false}：动作确实执行了，但没命中（元素没了、点不动、超时）。
     *       这是**业务失败**，调用方该重新观察，而不是重试同一个请求。</li>
     *   <li>409 + {@code observation-stale}：连执行都没执行——你手里的 observationId
     *       不是这一帧。两者的区别是"页面可能已经变了"和"页面肯定没被碰过"。</li>
     *   <li>503：worker 这边坏了/会话不在了。</li>
     * </ul>
     */
    @PostMapping("/{sessionId}/act")
    public ResponseEntity<Object> act(@PathVariable String sessionId, @RequestBody ActRequest req) {
        try {
            return ResponseEntity.status(HttpStatus.OK).body((Object) sessions.act(sessionId, req.toCommand()));
        } catch (BrowserSessionService.SessionNotFound e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("code", "session-not-found"));
        } catch (BrowserSessionService.StaleObservation e) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("code", "observation-stale"));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", e.getMessage() == null ? "执行动作失败" : e.getMessage()));
        }
    }

    /** 内部导航。observation 之前先让页面到目标地址。 */
    @PostMapping("/{sessionId}/navigate")
    public ResponseEntity<Map<String, Object>> navigate(
            @PathVariable String sessionId, @RequestBody NavigateRequest req) {
        if (req == null || req.url() == null || req.url().isBlank()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("code", "invalid-argument", "message", "url 不能为空"));
        }
        try {
            BrowserSessionService.NavigateOutcome outcome = sessions.navigate(sessionId, req.url());
            // 用 LinkedHashMap 而不是 Map.of：页面 URL 在极端情况下可能为 null，Map.of 不接受 null。
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", outcome.ok());
            body.put("url", outcome.url());
            if (!outcome.ok()) {
                // 白名单拦截属于会话级业务失败：200 + ok=false + error/reason，
                // 与 act 的 ok=false 语义一致，server 不需要把它当 worker 故障重试。
                body.put("error", outcome.error());
                body.put("reason", outcome.reason());
            }
            return ResponseEntity.ok(body);
        } catch (BrowserSessionService.SessionNotFound e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", e.getMessage() == null ? "导航失败" : e.getMessage()));
        }
    }

    /**
     * 人工键鼠。给 server 的 WS 上行 {@code input} 用。
     *
     * <p>返回 204 而不是 200+body：这条调用**没有任何可回报的结果**——人的眼睛就是判据，
     * 页面变成什么样由下一帧画面告诉人。返一个 {@code {ok:true}} 只会让调用方以为
     * "这一步成功了"，而实际上它只是"事件发出去了"。
     *
     * <p>失败只有两种：404（会话不在本 worker 上）和 503（会话线程被占着，或 Playwright 报错）。
     * 没有 400——参数校验在 server 侧就做完了（它才知道会话的 viewport，坐标越界要在那里拦）。
     */
    @PostMapping("/{sessionId}/input")
    public ResponseEntity<Object> input(@PathVariable String sessionId, @RequestBody InputRequest req) {
        try {
            sessions.input(sessionId, req.toCommand());
            return ResponseEntity.noContent().build();
        } catch (BrowserSessionService.SessionNotFound e) {
            return ResponseEntity.notFound().build();
        } catch (IllegalArgumentException e) {
            // 参数非法（如 clickCount 越界、button 不认识）：400 + invalid-argument，
            // 与契约的输入校验错误语义一致；不要混进 503 "worker 暂时不可用"。
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("code", "invalid-argument",
                            "message", e.getMessage() == null ? "请求参数非法" : e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
    }

    /** 一条人工输入。字段与契约 {@code InputEventPayload} 同形，但这是内部结构。 */
    public record InputRequest(String kind, String action, Integer x, Integer y, String button,
                               Integer clickCount, String key, String text,
                               java.util.List<String> modifiers,
                               Integer deltaX, Integer deltaY) {

        com.minibrowser.worker.service.PageInput.Command toCommand() {
            return new com.minibrowser.worker.service.PageInput.Command(
                    kind, action, x, y, button, clickCount, key, text, modifiers, deltaX, deltaY);
        }
    }

    /**
     * 内部启动请求。
     *
     * <p>{@code storageRef} 是 C5 签发的**一次性**登录态凭据，可能为空——会话没绑定
     * Profile 时就是匿名浏览器，这条路径与本字段上线前完全一样。字段放在末尾而不是
     * sessionId 后面，是为了让老调用方按位置构造时不受影响。
     *
     * <p><b>这里不许把 storageRef 回显进响应或写日志</b>：契约
     * {@code StorageRefResponse.storageRef} 的 description 明确要求"只给 worker，
     * 不得进 URL/query/日志/事件/前端"。它在 body 里传一次、兑一次就结束。
     */
    public record StartRequest(String sessionId, Viewport viewport, String storageRef,
                               List<String> allowedDomains) {
        /** 兼容不传白名单的老调用方：allowedDomains 缺省为 null，表示不限。 */
        public StartRequest(String sessionId, Viewport viewport, String storageRef) {
            this(sessionId, viewport, storageRef, null);
        }

        public record Viewport(Integer width, Integer height) {
        }
    }

    public record NavigateRequest(String url) {
    }

    /**
     * 动作请求。字段和契约 {@code ActRequest} 同形，但**这是内部结构**：
     * 契约改了这边不一定跟着改，中间那层映射在 server 的 {@code HttpWorkerGateway} 里。
     */
    public record ActRequest(String action, String observationId, Integer ref, Target target,
                             String text, String key, String optionValue,
                             Integer deltaX, Integer deltaY, Integer ms, String url) {

        public record Target(String role, String name, Integer nth, String selector, Integer x, Integer y) {
        }

        PageAction.Command toCommand() {
            return new PageAction.Command(action, observationId, ref,
                    target == null ? null
                            : new PageAction.Target(target.role(), target.name(), target.nth(),
                                    target.selector(), target.x(), target.y()),
                    text, key, optionValue, deltaX, deltaY, ms, url);
        }
    }
}
