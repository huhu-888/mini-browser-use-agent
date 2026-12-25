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
import com.microsoft.playwright.options.ScreenshotType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 真正的浏览器会话管理：一个 sessionId 一个 Chromium 进程。
 *
 * <p>**为什么每个会话一个单线程 Executor，而不是直接调 Page 的方法**：
 * Playwright 的 Page 不是线程安全的，且它的所有调用都必须发生在创建它的那个线程上
 * （官方文档写得很清楚，但踩过的都知道报错信息很隐晦）。server 是并发的——
 * 观察、动作、截图可能同时打过来，直接调就会偶发 {@code Object doesn't exist}。
 * 用一个单线程池把该会话的所有操作串起来，是这个问题最省事的正解。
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

    /**
     * 起一个会话的浏览器。
     *
     * @param storageRef C5 签发的一次性登录态凭据；**为空表示匿名会话**，此时
     *                   既不兑换也不注入，行为与本参数上线前完全一致。
     *                   非空时兑换失败一律抛 {@link IllegalStateException}（→ 503），
     *                   **绝不降级成匿名浏览器**：降级会让调用方以为拿到了已登录会话，
     *                   实际跑起来是未登录，症状要等到目标站点把人踢出去才暴露。
     */
    public String start(String sessionId, int width, int height, String storageRef) {
        if (sessions.containsKey(sessionId)) {
            // 幂等：同一个 sessionId 重复 start 直接返回，不新开一个浏览器。
            // 不这么做的话，server 侧一次重试就会漏一个无人回收的 Chromium。
            return sessionId;
        }
        Session session = new Session(sessionId, width, height, headless, storageRef, refClient, cipher);
        sessions.put(sessionId, session);
        try {
            session.submit(() -> {
                session.init();
                return null;
            }).get(20, TimeUnit.SECONDS);
        } catch (Exception e) {
            sessions.remove(sessionId);
            session.closeQuietly();
            throw new IllegalStateException("启动 Chromium 失败: " + e.getMessage(), e);
        }
        log.info("worker 已启动会话 {} ({}x{}){}", sessionId, width, height,
                storageRef == null || storageRef.isBlank() ? "（匿名）" : "（已注入登录态）");
        return sessionId;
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
            return s.submit(() -> s.page.screenshot(new Page.ScreenshotOptions()
                    .setType(ScreenshotType.JPEG)
                    .setQuality(quality))).get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("截图失败: " + e.getMessage(), e);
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
            return s.submit(() -> {
                PageProbe.Probe probe = PageProbe.probe(s.page, maxNodes, observationId);
                byte[] jpeg = null;
                try {
                    jpeg = s.page.screenshot(new Page.ScreenshotOptions()
                            .setType(ScreenshotType.JPEG)
                            .setQuality(quality));
                } catch (RuntimeException e) {
                    log.debug("会话 {} 截图失败，按无图继续: {}", sessionId, e.toString());
                }
                // 和元素表同一个线程、同一帧：act 的"是不是最新一帧"必须在这里定，
                // 放到别的线程判断就会出现"probe 刚写完、act 读到旧 id"的窗口。
                s.lastObservationId = observationId;
                return new Snapshot(probe, jpeg);
            }).get(30, TimeUnit.SECONDS);
        } catch (SessionNotFound e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("观察失败: " + e.getMessage(), e);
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
            return s.submit(() -> {
                if (s.lastObservationId == null || !s.lastObservationId.equals(cmd.observationId())) {
                    throw new StaleObservation(sessionId);
                }
                return PageAction.run(s.page, cmd);
            }).get(45, TimeUnit.SECONDS);
        } catch (SessionNotFound e) {
            throw e;
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof StaleObservation stale) {
                throw stale;
            }
            throw new IllegalStateException("执行动作失败: " + (cause == null ? e : cause.getMessage()), cause);
        } catch (Exception e) {
            throw new IllegalStateException("执行动作失败: " + e.getMessage(), e);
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
     */
    public void input(String sessionId, PageInput.Command cmd) {
        Session s = require(sessionId);
        try {
            s.submit(() -> {
                PageInput.apply(s.page, cmd);
                return null;
            }).get(5, TimeUnit.SECONDS);
        } catch (SessionNotFound e) {
            throw e;
        } catch (java.util.concurrent.TimeoutException e) {
            // 会话线程被别的东西占着（多半是一次还没跑完的 act）。单独一类，因为
            // server 侧对它的处置不该是"重置输入状态"，而只是"这次没赶上"。
            throw new IllegalStateException("会话线程被占用，这条输入没能赶在 5s 内执行", e);
        } catch (Exception e) {
            throw new IllegalStateException("执行人工输入失败: " + e.getMessage(), e);
        }
    }

    /** 观察结果。jpeg 可能为 null（截图失败），节点表始终有值（可能为空）。 */
    public record Snapshot(PageProbe.Probe probe, byte[] jpeg) {
    }

    public String currentUrl(String sessionId) {
        Session s = require(sessionId);
        try {
            return s.submit(() -> s.page.url()).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            return null;
        }
    }

    public void navigate(String sessionId, String url) {
        Session s = require(sessionId);
        try {
            s.submit(() -> {
                s.page.navigate(url);
                return null;
            }).get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("导航失败: " + e.getMessage(), e);
        }
    }

    /**
     * 导出当前会话的登录态，**返回的是密文**。
     *
     * <p>为什么密文而不是明文：契约 {@code UpdateStorageRefRequest.storageStateCipher}
     * 要求「AES-GCM 密文（base64）；明文永不出服务边界」，而密钥 {@code PROFILE_KEY_V1}
     * 只注入 worker（见 deploy/docker-compose.yml），server 与 C5 都没有。
     * 所以「读明文 → 立刻加密 → 只交出密文」这一整段必须发生在同一个进程里，
     * 明文连方法栈都不出这个类。
     *
     * <p>为什么必须在会话线程里做：{@code storageState()} 会读遍 context 里所有 cookie
     * 与 localStorage，Playwright 对象不允许跨线程调用（与 screenshot 同一条理由）。
     *
     * @return 三样东西与 {@code UpdateStorageRefRequest} 的必填项一一对应：
     *         {@code cipher}（base64）、{@code keyVersion}、{@code sha256}（密文 hex）
     * @throws SessionNotFound      会话不在本 worker 上（→404）
     * @throws IllegalStateException 页面已关、Playwright 报错、或读出来的 state 是空（→503）
     */
    public ProfileCipher.Sealed exportStorageState(String sessionId) {
        Session s = require(sessionId);
        try {
            return s.submit(() -> {
                String json = s.context.storageState();
                if (json == null || json.isBlank()) {
                    // 空 state 在语法上是合法的（就是一个空 cookies/origins 的对象），但绝不
                    // 是一份能用的登录态。存下去只会让下次"加载成功、实际没登录"，把问题
                    // 推迟到目标站点把人踢出去时才暴露——宁可在导出的这一刻就报错。
                    throw new IllegalStateException("会话 " + sessionId + " 的 storageState 为空");
                }
                return s.cipher.seal(json.getBytes(StandardCharsets.UTF_8));
            }).get(10, TimeUnit.SECONDS);
        } catch (SessionNotFound e) {
            throw e;
        } catch (Exception e) {
            // 不把密文或明文拼进异常消息：这条链路上任何一处把内容带进日志，
            // 等于把登录态写进日志文件。
            throw new IllegalStateException("导出登录态失败: " + e.getMessage(), e);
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
    private static final class Session {
        final String sessionId;
        final int width;
        final int height;
        final boolean headless;
        final ExecutorService exec;

        /**
         * 一次性登录态凭据，可能为 null（匿名会话）。**兑完即弃**：{@link #init()} 把它
         * 换成本地变量后不再持有，会话生命周期里也不许再读——它只能消费一次，
         * 留着只会让后来人以为"还能再用一次"。
         */
        final String storageRef;
        final StorageRefClient refClient;
        final ProfileCipher cipher;

        Playwright playwright;
        Browser browser;
        BrowserContext context;
        Page page;
        volatile boolean open;
        /**
         * 最近一次观察的 id。元素表在页面上下文里按这个 id 存着，act 凭它确认"你要的 ref
         * 属于这一帧"。跨观察即失效（契约写死），所以只需要留最新的一个。
         */
        volatile String lastObservationId;

        Session(String sessionId, int width, int height, boolean headless,
                String storageRef, StorageRefClient refClient, ProfileCipher cipher) {
            this.sessionId = sessionId;
            this.width = width;
            this.height = height;
            this.headless = headless;
            this.storageRef = storageRef;
            this.refClient = refClient;
            this.cipher = cipher;
            // 线程池必须在构造器里建：放到字段初始化位会先于 sessionId 赋值执行，
            // 而线程名要用 sessionId，编译直接报"可能尚未初始化"。
            this.exec = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "pw-" + sessionId);
                t.setDaemon(true);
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
                    .setArgs(java.util.List.of("--disable-dev-shm-usage", "--no-sandbox")));
            Browser.NewContextOptions options = new Browser.NewContextOptions()
                    .setViewportSize(width, height);
            if (storageState != null) {
                // storageState 的格式由 Playwright 定义，C5 全程只经手密文、不解析内容，
                // 所以这里**不做任何字段校验**——校验等于在 worker 里复制一份 Playwright
                // 的序列化格式，格式一变就要跟着改。
                options.setStorageState(storageState);
            }
            context = browser.newContext(options);
            page = context.newPage();
            page.navigate("about:blank");
            open = true;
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
            return open;
        }

        <T> java.util.concurrent.Future<T> submit(java.util.concurrent.Callable<T> task) {
            return exec.submit(task);
        }

        void closeQuietly() {
            open = false;
            try {
                exec.submit(() -> {
                    closeQuietlyOnOwnThread();
                    return null;
                }).get(10, TimeUnit.SECONDS);
            } catch (InterruptedException | ExecutionException | TimeoutException | RuntimeException e) {
                log.warn("关闭会话 {} 时出错（忽略）: {}", sessionId, e.toString());
            } finally {
                exec.shutdownNow();
            }
        }

        private void closeQuietlyOnOwnThread() {
            close(page);
            close(context);
            close(browser);
            close(playwright);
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
