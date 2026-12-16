package com.minibrowser.worker.service;

import com.minibrowser.worker.storage.ProfileCipher;
import com.minibrowser.worker.storage.RedeemedProfile;
import com.minibrowser.worker.storage.StorageRefClient;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.options.ScreenshotType;
import com.microsoft.playwright.options.ServiceWorkerPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 真正的浏览器会话管理：一个 sessionId 一个 Chromium 进程。
 *
 * <p>**为什么每个会话一个单线程 Executor，而不是直接调 Page 的方法**：
 * Playwright 的 Page 不是线程安全的，且它的所有调用都必须发生在创建它的那个线程上
 * （官方文档写得很清楚，但踩过的都知道报错信息很隐晦）。server 是并发的——
 * 观察、动作、截图可能同时打过来，直接调就会偶发 {@code Object doesn't exist}。
 * 用一个单线程池把该会话的所有操作串起来，是这个问题最省事的正解。
 *
 * <p>**生命周期与资源回收（H1/H2）**：
 * <ul>
 *   <li>注册用 {@link ConcurrentHashMap#compute} 原子完成，重复 start 拿到的是同一个会话
 *       和同一个 init Future；失败清理用 {@code remove(key, value)}，不会误删并发启动的新会话。</li>
 *   <li>所有 {@code Future.get} 超时都会 {@code cancel(true)}，不把排队/后台任务留在会话线程上。</li>
 *   <li>关闭时先标记 closing/open=false 拒绝新请求，再把关闭任务排进会话线程执行；
 *       等不到时中断卡住的任务并继续等，仍不行才做最后兜底释放，随后 shutdown/awaitTermination
 *       停掉执行器，不留下 Chromium 子进程。</li>
 *   <li>会话级导航白名单在 context 上安装通配路由（拦截全部请求），对每一跳请求（含重定向、
 *       子资源、iframe、popup）按 host 放行/abort；navigate 和动作结束后再校验最终落地 URL，
 *       越界就拉回 about:blank 并返回失败。</li>
 * </ul>
 *
 * <p>**已知边界（一期接受，Week2 再说）**：
 * <ul>
 *   <li>会话表在内存里，进程重启即丢。恢复靠 server 侧的 READY + worker 失联检测，
 *       不是靠本地持久化——本地持久化也救不回来，浏览器进程已经没了。</li>
 *   <li>一个 worker 进程只跑得动有限个 Chromium（实测 4 个 720p 大约吃 1.5GB）。
 *       并发不在这里做，靠容器横向扩，见 application.yml 的注释。</li>
 *   <li>控制权锁不在这里，在 server 侧的 Redis（M2 的 CAS）。worker 是无状态的执行手，
 *       不做权限判断——它收到什么就做什么，判断错了是 server 的 bug。</li>
 * </ul>
 */
@Service
public class BrowserSessionService {

    private static final Logger log = LoggerFactory.getLogger(BrowserSessionService.class);

    private static final long START_TIMEOUT_SECONDS = 20;
    private static final long SCREENSHOT_TIMEOUT_SECONDS = 10;
    private static final long OBSERVE_TIMEOUT_SECONDS = 30;
    private static final long ACT_TIMEOUT_SECONDS = 45;
    private static final long INPUT_TIMEOUT_SECONDS = 5;
    private static final long URL_TIMEOUT_SECONDS = 5;
    private static final long NAVIGATE_TIMEOUT_SECONDS = 30;
    private static final double NAVIGATE_TIMEOUT_MS = 15_000;
    private static final double BLANK_RESET_TIMEOUT_MS = 3_000;
    private static final long CLOSE_WAIT_SECONDS = 10;
    private static final long CLOSE_RETRY_SECONDS = 5;
    private static final long CLOSE_JOIN_SECONDS = 2;
    private static final int START_MAX_ATTEMPTS = 3;

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final boolean headless;
    private final StorageRefClient refClient;
    private final ProfileCipher cipher;

    public BrowserSessionService(@Value("${worker.chromium.headless:true}") boolean headless,
                                 StorageRefClient refClient,
                                 ProfileCipher cipher) {
        this.headless = headless;
        this.refClient = refClient;
        this.cipher = cipher;
    }

    /** 兼容旧调用点：不传白名单等同于不限（匿名/无限制会话行为保持不变）。 */
    public String start(String sessionId, int width, int height, String storageRef) {
        return start(sessionId, width, height, storageRef, null);
    }

    /**
     * 起一个会话的浏览器。
     *
     * @param storageRef     C5 签发的一次性登录态凭据；**为空表示匿名会话**，此时
     *                       既不兑换也不注入，行为与本参数上线前完全一致。
     *                       非空时兑换失败一律抛 {@link IllegalStateException}（→ 503），
     *                       **绝不降级成匿名浏览器**：降级会让调用方以为拿到了已登录会话，
     *                       实际跑起来是未登录，症状要等到目标站点把人踢出去才暴露。
     * @param allowedDomains 会话级导航白名单（域名后缀匹配，规则与 server 的 domainAllowed 一致）。
     *                       null 或空列表表示不限；非空但没有任何有效条目（如哨兵 [" "]）表示全部拒绝。
     *                       只在启动时确定，之后不可变更。
     */
    public String start(String sessionId, int width, int height, String storageRef,
                        List<String> allowedDomains) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId 不能为空");
        }
        NavigationPolicy policy = NavigationPolicy.from(allowedDomains);
        IllegalStateException lastFailure = null;
        for (int attempt = 0; attempt < START_MAX_ATTEMPTS; attempt++) {
            // compute 原子地完成"检查不存在 → 创建 Session → 提交 init 任务 → 发布到 map"，
            // 并发 start 同一 sessionId 时只有一个 Session 被创建，其余调用方拿到同一个实例并等待同一个 init Future。
            Session session = sessions.compute(sessionId, (id, current) -> {
                if (current != null) {
                    return current;
                }
                Session fresh = new Session(id, width, height, headless, storageRef, refClient, cipher, policy);
                fresh.initFuture = fresh.submit(() -> {
                    fresh.init();
                    return null;
                });
                return fresh;
            });
            try {
                awaitSessionInit(session);
            } catch (Exception e) {
                // 启动失败：只清理自己拿到的那一份，remove(key, value) 不会误删并发启动出来的新会话。
                sessions.remove(sessionId, session);
                session.closeQuietly();
                Throwable cause = unwrap(e);
                throw new IllegalStateException("启动 Chromium 失败: " + failureMessage(e), cause);
            }
            if (session.isOpen()) {
                log.info("worker 已启动会话 {} ({}x{}){}", sessionId, width, height,
                        storageRef == null || storageRef.isBlank() ? "（匿名）" : "（已注入登录态）");
                return sessionId;
            }
            // init 正常返回，但会话在启动完成的瞬间被并发 stop 关掉了：清掉这一份，重建一次。
            sessions.remove(sessionId, session);
            session.closeQuietly();
            lastFailure = new IllegalStateException("启动 Chromium 失败: 会话在启动完成前已被关闭");
        }
        throw lastFailure == null
                ? new IllegalStateException("启动 Chromium 失败: 重试多次仍未完成")
                : lastFailure;
    }

    private static void awaitSessionInit(Session session) throws Exception {
        awaitCancellingOnTimeout(session.initFuture, START_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * 等待一个 Future，超时或调用线程被中断时取消它（{@code mayInterruptIfRunning=true}）。
     *
     * <p>不 cancel 的话，超时只是"调用方不等了"，任务仍在会话线程上继续跑——既占着线程，
     * 又可能和下一次请求并发改页面；排队中的任务还会在之后悄悄执行。
     */
    static <T> T awaitCancellingOnTimeout(Future<T> future, long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        try {
            return future.get(timeout, unit);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw e;
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    public boolean exists(String sessionId) {
        Session s = sessions.get(sessionId);
        return s != null && s.isOpen();
    }

    public void stop(String sessionId) {
        Session s = sessions.remove(sessionId);
        if (s != null) {
            s.closeQuietly();
            log.info("worker 已关闭会话 {}", sessionId);
        }
    }

    /** 截一张 JPEG。给 C2 的 observation 用。 */
    public byte[] screenshot(String sessionId, int quality) {
        Session s = require(sessionId);
        try {
            return s.call(SCREENSHOT_TIMEOUT_SECONDS, TimeUnit.SECONDS, () -> s.page.screenshot(
                    new Page.ScreenshotOptions()
                            .setType(ScreenshotType.JPEG)
                            .setQuality(quality)
                            .setTimeout(SCREENSHOT_TIMEOUT_SECONDS * 1000)));
        } catch (Exception e) {
            throw new IllegalStateException("截图失败: " + failureMessage(e), unwrap(e));
        }
    }

    /**
     * 一次完整观察：节点表 + 截图，**在同一个任务里取**。
     *
     * <p>为什么不分两次调用（先取节点、再取截图）：两次之间页面可能已经变了，
     * 交出去的节点坐标和图对不上，M3 会照着图点错地方，而日志上一切正常。
     * 放同一个 submit 里，至少保证两者是"同一瞬间"的。
     *
     * <p>截图失败**不阻塞**观察：契约里 {@code screenshot} 本来就是可空字段
     * （页面 hidden、渲染超时）。返回空字节，服务端据此把 screenshot 置 null，
     * 调用方按无图继续——把"没法截图"升级成"观察失败"会让一个次要能力拖垮主链路。
     *
     * @param observationId 本次观察的 id。元素表按它留在页面上下文里，act 时凭它反查 ref。
     *                      为 null 表示不记（只看一眼的用途）。
     */
    public Snapshot observe(String sessionId, int quality, int maxNodes, String observationId) {
        Session s = require(sessionId);
        try {
            return s.call(OBSERVE_TIMEOUT_SECONDS, TimeUnit.SECONDS, () -> {
                PageProbe.Probe probe = PageProbe.probe(s.page, maxNodes, observationId);
                byte[] jpeg = null;
                try {
                    jpeg = s.page.screenshot(new Page.ScreenshotOptions()
                            .setType(ScreenshotType.JPEG)
                            .setQuality(quality)
                            .setTimeout(SCREENSHOT_TIMEOUT_SECONDS * 1000));
                } catch (RuntimeException e) {
                    log.debug("会话 {} 截图失败，按无图继续: {}", sessionId, e.toString());
                }
                // 和元素表同一个线程、同一帧：act 的"是不是最新一帧"必须在这里定，
                // 放到别的线程判断就会出现"probe 刚写完、act 读到旧 id"的窗口。
                s.lastObservationId = observationId;
                return new Snapshot(probe, jpeg);
            });
        } catch (Exception e) {
            throw new IllegalStateException("观察失败: " + failureMessage(e), unwrap(e));
        }
    }

    /**
     * 执行一个原子动作。
     *
     * <p><b>为什么 stale 检查放在会话线程里，而不是在入口处查一个 volatile 字段</b>：
     * observation 和 act 都排在同一条单线程上，谁先谁后由队列决定。放在入口查，
     * 会出现"入口判定 obsId 是新的、轮到 act 执行时页面已经被下一次观察换掉了"的窗口——
     * 而那正是 ref 指向另一个元素的最坏情况。
     */
    public PageAction.Outcome act(String sessionId, PageAction.Command cmd) {
        Session s = require(sessionId);
        try {
            return s.call(ACT_TIMEOUT_SECONDS, TimeUnit.SECONDS, () -> {
                if (s.lastObservationId == null || !s.lastObservationId.equals(cmd.observationId())) {
                    throw new StaleObservation(sessionId);
                }
                return PageAction.run(s.page, cmd, s.policy);
            });
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof StaleObservation stale) {
                throw stale;
            }
            throw new IllegalStateException("执行动作失败: " + failureMessage(cause), cause);
        } catch (Exception e) {
            throw new IllegalStateException("执行动作失败: " + failureMessage(e), unwrap(e));
        }
    }

    /** 存证截图：只要一张 JPEG，不要节点表。给 C4 的 {@code /snapshots} 用。 */
    public byte[] snapshot(String sessionId, int quality) {
        return screenshot(sessionId, quality);
    }

    /**
     * 执行一条人工键鼠。
     *
     * <p><b>排在会话线程上，且不等页面反应</b>：{@code Page} 不是线程安全的，所以只能排在
     * 和 act/observe 同一条单线程上；但它不像 {@code act} 那样等页面稳定——人的操作是连续的
     * （拖选、连击），每一步都等"网络空闲"会让整个交互变成幻灯片。
     * 所以这里只保证"事件发出去了"，页面变成什么样由随后的画面告诉人。
     *
     * <p>超时 5 秒：这条线程上可能正压着一次 act（最长几十秒）。真排到队尾时，
     * 与其让人攥着鼠标干等，不如明确失败——所以超时值给得比 act 短得多。
     * 超时会取消排队中的输入任务，不会在之后突然落到页面上。
     */
    public void input(String sessionId, PageInput.Command cmd) {
        Session s = require(sessionId);
        try {
            s.call(INPUT_TIMEOUT_SECONDS, TimeUnit.SECONDS, () -> {
                PageInput.apply(s.page, cmd);
                return null;
            });
        } catch (TimeoutException e) {
            // 会话线程被别的东西占着（多半是一次还没跑完的 act）。单独一类，因为
            // server 侧对它的处置不该是"重置输入状态"，而只是"这次没赶上"。
            throw new IllegalStateException("会话线程被占用，这条输入没能赶在 5s 内执行", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IllegalArgumentException invalid) {
                // 参数校验失败是客户端问题（400 invalid-argument），不能被吞成 503。
                throw invalid;
            }
            throw new IllegalStateException("执行人工输入失败: " + failureMessage(cause), cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("执行人工输入失败: 被中断", e);
        } catch (Exception e) {
            throw new IllegalStateException("执行人工输入失败: " + failureMessage(e), unwrap(e));
        }
    }

    /** 观察结果。jpeg 可能为 null（截图失败），节点表始终有值（可能为空）。 */
    public record Snapshot(PageProbe.Probe probe, byte[] jpeg) {
    }

    /** 内部导航的结果。policy 拦截时 ok=false + error/reason，页面已阻止/回到空白页。 */
    public record NavigateOutcome(boolean ok, String url, String error, String reason) {
        static NavigateOutcome success(String url) {
            return new NavigateOutcome(true, url, null, null);
        }

        static NavigateOutcome blocked(String url, String reason) {
            return new NavigateOutcome(false, url, PageAction.NAVIGATION_BLOCKED, reason);
        }
    }

    public String currentUrl(String sessionId) {
        Session s = require(sessionId);
        try {
            return s.call(URL_TIMEOUT_SECONDS, TimeUnit.SECONDS, () -> s.page.url());
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 内部导航（observation 之前先让页面到目标地址）。
     *
     * <p>白名单会话里：先预检目标，越界直接返回 ok=false；首跳合法但被重定向到未授权域名时，
     * context.route 会 abort 后续跳、Playwright 报 ERR_BLOCKED_BY_CLIENT，这里翻译成
     * ok=false + NAVIGATION_BLOCKED；最后对页面真实落地 URL 再做一次检查，越界就拉回 about:blank。
     * 不越界的导航行为与之前一致（返回 ok=true 与落地 URL）。
     */
    public NavigateOutcome navigate(String sessionId, String url) {
        Session s = require(sessionId);
        if (!s.policy.isAllowed(url)) {
            String host = NavigationPolicy.hostOf(url);
            String reason = "目标域名 " + String.valueOf(host)
                    + " 不在本会话的 allowedDomains 白名单里，导航被拒";
            return NavigateOutcome.blocked(safeUrl(s), reason);
        }
        try {
            return s.call(NAVIGATE_TIMEOUT_SECONDS, TimeUnit.SECONDS, () -> {
                try {
                    s.page.navigate(url, new Page.NavigateOptions().setTimeout(NAVIGATE_TIMEOUT_MS));
                } catch (PlaywrightException e) {
                    String msg = e.getMessage();
                    if (msg != null && (msg.contains("ERR_BLOCKED_BY_CLIENT")
                            || msg.contains("ERR_BLOCKED_BY_RESPONSE"))) {
                        if (!s.policy.isAllowedPageUrl(s.page.url())) {
                            quarantine(s);
                        }
                        return NavigateOutcome.blocked(safeUrl(s),
                                "导航被白名单策略拦截：目标或重定向地址不在本会话的 allowedDomains 白名单里");
                    }
                    throw e;
                }
                String landed = s.page.url();
                if (!s.policy.isAllowedPageUrl(landed)) {
                    // 纵深防御：route 理应已在网络层挡住；万一仍落地到越界地址，立即阻止并回到空白页。
                    log.warn("会话 {} 导航落地页越界（host={}），已阻止并重置为 about:blank",
                            sessionId, NavigationPolicy.hostOf(landed));
                    quarantine(s);
                    return NavigateOutcome.blocked(safeUrl(s),
                            "目标地址不在本会话的 allowedDomains 白名单里，导航被拒，页面已重置为空白页");
                }
                return NavigateOutcome.success(landed);
            });
        } catch (TimeoutException e) {
            throw new IllegalStateException("导航失败: 导航在 " + NAVIGATE_TIMEOUT_SECONDS
                    + "s 内未完成，已取消任务", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("导航失败: " + failureMessage(e.getCause()), e.getCause());
        } catch (Exception e) {
            throw new IllegalStateException("导航失败: " + failureMessage(e), unwrap(e));
        }
    }

    private static void quarantine(Session s) {
        s.lastObservationId = null;
        try {
            s.page.navigate("about:blank", new Page.NavigateOptions().setTimeout(BLANK_RESET_TIMEOUT_MS));
        } catch (RuntimeException e) {
            log.warn("会话 {} 的越界页面重置为 about:blank 失败: {}", s.sessionId, brief(e.getMessage()));
        }
    }

    private static String safeUrl(Session s) {
        try {
            return s.page == null ? null : s.page.url();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Session require(String sessionId) {
        Session s = sessions.get(sessionId);
        if (s == null || !s.isOpen()) {
            // 404 由 Controller 翻译成"会话不在本 worker 上"，不要在这里拼 HTTP 语义
            throw new SessionNotFound(sessionId);
        }
        return s;
    }

    private static Throwable unwrap(Throwable e) {
        if (e instanceof ExecutionException && e.getCause() != null) {
            return e.getCause();
        }
        return e;
    }

    private static String failureMessage(Throwable e) {
        Throwable t = unwrap(e);
        if (t instanceof TimeoutException) {
            return "执行超时，任务已取消";
        }
        if (t == null) {
            return "未知错误";
        }
        String msg = t.getMessage();
        return msg == null || msg.isBlank() ? t.getClass().getSimpleName() : msg;
    }

    private static String brief(String s) {
        if (s == null) return null;
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() <= 200 ? one : one.substring(0, 200);
    }

    public static class SessionNotFound extends RuntimeException {
        public SessionNotFound(String sessionId) {
            super("worker 上没有会话 " + sessionId);
        }
    }

    /**
     * 请求里的 observationId 不是这一帧。
     *
     * <p>worker 这一层也查一遍，不是不信任 server：server 查的是"内存登记表里的最新 id"，
     * 而元素表在**页面上下文**里，两者可能因为重启、并发观察而错位。真错位时，
     * 按旧 id 去反查会命中一个完全不同的元素——宁可 409 让调用方重新观察。
     */
    public static class StaleObservation extends RuntimeException {
        public StaleObservation(String sessionId) {
            super("会话 " + sessionId + " 的 observationId 不是最新一帧");
        }
    }

    /** 一个会话的全部 Playwright 对象 + 它专属的单线程。 */
    static final class Session {
        final String sessionId;
        final int width;
        final int height;
        final boolean headless;
        final ExecutorService exec;
        final NavigationPolicy policy;

        /**
         * 一次性登录态凭据，可能为 null（匿名会话）。**兑完即弃**：{@link #init()} 把它
         * 换成本地变量后不再持有，会话生命周期里也不许再读——它只能消费一次，
         * 留着只会让后来人以为"还能再用一次"。
         */
        final String storageRef;
        final StorageRefClient refClient;
        final ProfileCipher cipher;

        final AtomicBoolean closing = new AtomicBoolean(false);
        volatile Thread workerThread;
        volatile Future<Void> initFuture;

        Playwright playwright;
        Browser browser;
        BrowserContext context;
        Page page;
        volatile boolean open;
        /**
         * 资源关闭互斥。刻意不用 synchronized：关闭兜底路径可能来自 HTTP 线程，
         * 如果 worker 线程正卡在某个 close() 里不返回，兜底线程不能无限期阻塞在锁上。
         */
        private final ReentrantLock closeLock = new ReentrantLock();
        private boolean resourcesClosed;
        /**
         * 最近一次观察的 id。元素表在页面上下文里按这个 id 存着，act 凭它确认"你要的 ref
         * 属于这一帧"。跨观察即失效（契约写死），所以只需要留最新的一个。
         */
        volatile String lastObservationId;

        Session(String sessionId, int width, int height, boolean headless,
                String storageRef, StorageRefClient refClient, ProfileCipher cipher,
                NavigationPolicy policy) {
            this.sessionId = sessionId;
            this.width = width;
            this.height = height;
            this.headless = headless;
            this.storageRef = storageRef;
            this.refClient = refClient;
            this.cipher = cipher;
            this.policy = policy == null ? NavigationPolicy.unrestricted() : policy;
            // 线程池必须在构造器里建：放到字段初始化位会先于 sessionId 赋值执行，
            // 而线程名要用 sessionId，编译直接报"可能尚未初始化"。
            this.exec = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "pw-" + sessionId);
                t.setDaemon(true);
                workerThread = t;
                return t;
            });
        }

        void init() {
            // 兑换放在起浏览器**之前**：redeem 是网络调用（单次上限 5s），失败时连
            // Chromium 都不必起；反过来先起浏览器再兑换，失败要白关一个进程。
            // 注意这 5s 与启动共用 start() 那个 20s 预算，别把两层超时当成互不相干。
            String storageState = loadStorageState();

            playwright = Playwright.create();
            browser = playwright.chromium().launch(new BrowserType.LaunchOptions()
                    .setHeadless(headless)
                    // 容器里常见的两个坑：/dev/shm 太小会崩、root 下 sandbox 起不来。
                    // 这两个参数不是"优化"，是能不能跑起来的问题。
                    .setArgs(List.of("--disable-dev-shm-usage", "--no-sandbox")));
            Browser.NewContextOptions options = new Browser.NewContextOptions()
                    .setViewportSize(width, height);
            if (policy.isRestricted()) {
                // Service Worker 可以绕过网络层路由直接拿缓存/发请求，白名单会话直接禁用 SW；
                // 无限制会话保持原有行为不动。
                options.setServiceWorkers(ServiceWorkerPolicy.BLOCK);
            }
            if (storageState != null) {
                // storageState 的格式由 Playwright 定义，C5 全程只经手密文、不解析内容，
                // 所以这里**不做任何字段校验**——校验等于在 worker 里复制一份 Playwright
                // 的序列化格式，格式一变就要跟着改。
                options.setStorageState(storageState);
            }
            context = browser.newContext(options);
            if (policy.isRestricted()) {
                installNavigationGuard(context);
            }
            page = context.newPage();
            page.navigate("about:blank", new Page.NavigateOptions().setTimeout(NAVIGATE_TIMEOUT_MS));
            open = true;
        }

        /**
         * 在 context 级安装导航白名单：route 覆盖该 context 内所有页面（含之后打开的 popup）
         * 的每个请求，包括主文档、302 后续跳转、iframe 与所有子资源。
         *
         * <p>规则：只放行 http/https 且 host 命中白名单的请求；其余一律 abort("blockedbyclient")。
         * 无限制会话不会调用本方法（不装 route，零额外开销）。
         */
        private void installNavigationGuard(BrowserContext ctx) {
            ctx.route("**/*", route -> {
                String url;
                try {
                    url = route.request().url();
                } catch (RuntimeException e) {
                    abortQuietly(route);
                    return;
                }
                if (policy.isAllowed(url)) {
                    try {
                        route.resume();
                    } catch (RuntimeException e) {
                        log.debug("会话 {} 放行请求失败（忽略）: {}", sessionId, e.toString());
                    }
                } else {
                    log.info("会话 {} 的白名单拦截了请求 host={}", sessionId, NavigationPolicy.hostOf(url));
                    abortQuietly(route);
                }
            });
            // 纵深防御：即使某条路径绕过了 route，主框架/子框架的 http(s) 落地页只要 host 不在白名单，
            // 也立即把该页面拉回 about:blank。about:blank / srcdoc / data 等非网络页面不在此列。
            ctx.onPage(p -> p.onFrameNavigated(frame -> {
                try {
                    String u = frame.url();
                    if (NavigationPolicy.hostOf(u) != null && !policy.isAllowed(u)) {
                        log.warn("会话 {} 的页面框架越界（host={}），拉回 about:blank",
                                sessionId, NavigationPolicy.hostOf(u));
                        p.navigate("about:blank", new Page.NavigateOptions().setTimeout(BLANK_RESET_TIMEOUT_MS));
                        lastObservationId = null;
                    }
                } catch (RuntimeException e) {
                    log.debug("会话 {} 页面越界兜底检查失败（忽略）: {}", sessionId, e.toString());
                }
            }));
        }

        private void abortQuietly(Route route) {
            try {
                route.abort("blockedbyclient");
            } catch (RuntimeException e) {
                log.debug("会话 {} abort 请求失败（忽略）: {}", sessionId, e.toString());
            }
        }

        /**
         * 兑换 + 解密，得到 Playwright {@code storageState} 的 JSON 文本。
         *
         * @return 匿名会话返回 {@code null}；有 ref 时**必定**返回非空，失败即抛
         */
        private String loadStorageState() {
            if (storageRef == null || storageRef.isBlank()) {
                return null;
            }
            RedeemedProfile redeemed = refClient.redeem(storageRef);
            // AAD 绑定到档案 ID：把别的 profile 的密文搬过来解密会 GCM 认证失败。
            byte[] plain = cipher.open(redeemed);
            if (plain == null || plain.length == 0) {
                // 空明文是个合法的 AES-GCM 输出（认证通过但内容为空），但绝不可能是
                // 一份 storageState。到这一步说明 C5 存进去的就是空的，属于上游数据问题，
                // 报出来比让浏览器带着空 context 静默跑要省事得多。
                throw new IllegalStateException("会话 " + sessionId + " 的登录态密文解密后为空");
            }
            return new String(plain, StandardCharsets.UTF_8);
        }

        boolean isOpen() {
            return open && !closing.get();
        }

        Future<Void> submit(Callable<Void> task) {
            return exec.submit(task);
        }

        <T> T call(long timeout, TimeUnit unit, Callable<T> task)
                throws InterruptedException, ExecutionException, TimeoutException {
            return awaitCancellingOnTimeout(exec.submit(task), timeout, unit);
        }

        /**
         * 幂等关闭。先把状态置为 closing/open=false 拒绝新请求；再让会话线程执行关闭任务
         * （顺序关闭 page → context → browser → playwright）。如果队列前面卡着任务，
         * 先等一段，再中断工作线程并继续等关闭任务；始终轮不到时才在调用线程做最后兜底，
         * 最后 shutdown + awaitTermination 确保执行器线程退出、Chromium 子进程被回收。
         */
        void closeQuietly() {
            if (!closing.compareAndSet(false, true)) {
                return;
            }
            open = false;
            Future<?> closeFuture = null;
            try {
                closeFuture = exec.submit(this::closeOnOwnThread);
            } catch (RejectedExecutionException e) {
                log.debug("会话 {} 的执行器已关闭，直接回收资源", sessionId);
            }
            boolean closed = closeFuture == null;
            if (closeFuture != null) {
                try {
                    closeFuture.get(CLOSE_WAIT_SECONDS, TimeUnit.SECONDS);
                    closed = true;
                } catch (TimeoutException e) {
                    // 队首还有卡住/不响应中断的任务：中断当前任务，但**保留**队列里的关闭任务，
                    // 等它轮到后执行（不能 cancel closeFuture / shutdownNow，否则关闭任务被丢弃）。
                    Thread t = workerThread;
                    if (t != null) {
                        t.interrupt();
                    }
                    try {
                        closeFuture.get(CLOSE_RETRY_SECONDS, TimeUnit.SECONDS);
                        closed = true;
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } catch (Exception retryError) {
                        log.warn("会话 {} 关闭重试未完成: {}", sessionId, retryError.toString());
                    }
                } catch (InterruptedException e) {
                    boolean completed = false;
                    try {
                        closeFuture.get(CLOSE_RETRY_SECONDS, TimeUnit.SECONDS);
                        completed = true;
                    } catch (Exception ignored) {
                        // 走下面兜底
                    }
                    closed = completed;
                    Thread.currentThread().interrupt();
                } catch (ExecutionException | CancellationException e) {
                    // closeOnOwnThread 自己吞掉每个资源的异常；走到这里也说明关闭任务已经跑过。
                    log.debug("会话 {} 关闭任务异常（按已关闭处理）: {}", sessionId, e.toString());
                    closed = true;
                }
            }
            if (closed) {
                exec.shutdown();
                try {
                    if (!exec.awaitTermination(CLOSE_JOIN_SECONDS, TimeUnit.SECONDS)) {
                        exec.shutdownNow();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    exec.shutdownNow();
                }
            } else {
                // 关闭任务始终没轮到执行：停掉执行器并在调用线程上做最后一次资源回收，
                // 宁可多一次 best-effort 的 close，也不能把 Chromium 子进程留在机器上。
                log.warn("会话 {} 的关闭任务在等待期限内未执行，尝试直接释放浏览器资源", sessionId);
                exec.shutdownNow();
                closeOnOwnThread();
                try {
                    exec.awaitTermination(CLOSE_JOIN_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private void closeOnOwnThread() {
            if (!closeLock.tryLock()) {
                log.warn("会话 {} 的资源正由其它线程关闭，跳过并行的兜底关闭", sessionId);
                return;
            }
            try {
                closeResources();
            } finally {
                closeLock.unlock();
            }
        }

        private void closeResources() {
            if (resourcesClosed) {
                return;
            }
            resourcesClosed = true;
            open = false;
            close(page);
            page = null;
            close(context);
            context = null;
            close(browser);
            browser = null;
            close(playwright);
            playwright = null;
        }

        private void close(AutoCloseable c) {
            if (c == null) {
                return;
            }
            try {
                c.close();
            } catch (Exception e) {
                // 关闭阶段的异常只能记日志：进程可能已经没了、CDP 连接可能已断，
                // 这时候再把异常抛出去，会让"会话已停"这个事实变成一个 500。
                log.debug("关闭 {} 时出错（忽略）: {}", c.getClass().getSimpleName(), e.toString());
            }
        }
    }
}
