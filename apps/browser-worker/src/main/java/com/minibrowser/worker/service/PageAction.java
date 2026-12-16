package com.minibrowser.worker.service;

import com.microsoft.playwright.ElementHandle;
import com.microsoft.playwright.JSHandle;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.TimeoutError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;

/**
 * 在页面上执行**一个**原子动作。
 *
 * <p>这个类只认识"点击/输入/按键/滚动/选择/悬停/导航/等待"这八个动词，不认识任何业务语义。
 * 它不知道"点了这个按钮就该进下一步"，也不知道"这个元素长这样说明登录成功了"——
 * 那是 M3 的判断。这里一旦开始"帮忙确认一下"，M3 的失败原因就会变成"页面没变化"，
 * 而真正的原因（它点错了元素）被藏起来了。
 *
 * <p><b>为什么 ref 要在页面上下文里反查，而不是重新用 role+name 找一遍</b>：
 * observation 交出去的是"这一刻的第 3 个可交互元素"，DOM 一变，重新找出来的第 3 个
 * 可能就是另一个东西。反查同一份元素表，最多是"这个元素已经不在了"——
 * 那是个诚实的失败（{@code TARGET_NOT_FOUND} + {@code staleRef=true}），
 * 而点错元素是"成功的失败"，两者排查成本差一个数量级。
 *
 * <p><b>为什么不带隐式等待</b>：契约写死「M2 不做隐式等待」。等页面渲染是 M3 的事
 * （它可以用 {@code wait} 动作显式等，或者重新观察）。这里给的超时只是"别把 HTTP
 * 请求挂死"的保险，不是一个"等到你准备好"的承诺——两者的区别在于：
 * 超时返回的是失败，而调用方能据此决定重试还是放弃。
 */
public final class PageAction {

    private static final Logger log = LoggerFactory.getLogger(PageAction.class);

    /**
     * 单个动作的超时。
     *
     * <p>8 秒的来历：Playwright 默认 30 秒，对一个同步 HTTP 接口太长——调用方那边
     * 早就断开了，我们还在等一个注定没人收的结果。而正常页面上的点击/输入通常
     * 在 100ms 内完成，8 秒足够覆盖"元素在视口外要滚动"这类慢路径。
     */
    private static final double ACTION_TIMEOUT_MS = 8_000;

    /** 导航单独给长一点：整页加载 + 重定向链，8 秒不够，但也不该无限等。 */
    private static final double NAV_TIMEOUT_MS = 15_000;

    /** 导航被会话白名单拦截时的业务错误码（与契约 ActError.NAVIGATION_BLOCKED 对齐）。 */
    public static final String NAVIGATION_BLOCKED = "NAVIGATION_BLOCKED";

    private PageAction() {
    }

    /** 一个动作请求。字段与契约 {@code ActRequest} 一一对应，缺省值由调用方补。 */
    public record Command(String action,
                          String observationId,
                          Integer ref,
                          Target target,
                          String text,
                          String key,
                          String optionValue,
                          Integer deltaX,
                          Integer deltaY,
                          Integer ms,
                          String url) {
    }

    /** 契约 {@code Target}：三种定位方式，优先级 role+name > selector > 坐标。 */
    public record Target(String role, String name, Integer nth, String selector, Integer x, Integer y) {
    }

    /**
     * 执行结果。
     *
     * @param pageChanged URL 或 DOM 在动作前后发生了变化，供 M3 决定要不要重新观察
     * @param staleRef    指定了元素却没命中（元素已脱离文档）。与 409 的 observationId
     *                    前置校验是两回事：那是"你拿的是旧帧"，这是"这一帧里它刚好没了"
     */
    public record Outcome(boolean ok, boolean pageChanged, boolean staleRef, String url,
                          String errorCode, String errorMessage) {
    }

    /**
     * 在**创建该 Page 的线程上**调用（由 {@link BrowserSessionService} 的会话线程池保证）。
     *
     * <p>不往外抛异常：业务失败要变成 200 + ok=false，只有"worker 自己坏了"才该是 5xx。
     * 所以这里把 Playwright 的异常翻译成契约里的 {@code ActError.code}，
     * 一个都不许漏成 500——500 会让 M3 以为 M2 挂了，而事实是"这个按钮点不动"。
     */
    public static Outcome run(Page page, Command cmd) {
        return run(page, cmd, NavigationPolicy.unrestricted());
    }

    /**
     * 带会话导航白名单的版本。{@code policy} 必须是该会话启动时确定的那份策略：
     * route 已经在网络层拦截每一跳，这里额外做两件事：
     * <ul>
     *   <li>navigate 前预检，越界直接返回 {@code NAVIGATION_BLOCKED}，不发请求；</li>
     *   <li>动作结束后检查页面最终落地 URL，发现越界（理论上 route 已挡住，属于纵深防御）
     *       就把页面重置为 about:blank 并返回失败，绝不让越界页面继续留在会话里。</li>
     * </ul>
     */
    public static Outcome run(Page page, Command cmd, NavigationPolicy policy) {
        NavigationPolicy nav = policy == null ? NavigationPolicy.unrestricted() : policy;
        String before = fingerprint(page);
        Outcome outcome;
        try {
            outcome = perform(page, cmd, nav);
        } catch (TimeoutError e) {
            // 元素存在但一直不可操作（被遮挡、动画中、不可见）都会被归到这里。
            // staleRef 置 true：站在调用方视角，"超时"和"它就没了"要做的事是同一件——
            // 重新观察一帧再决定，而不是拿同一个 ref 反复重试。
            outcome = new Outcome(false, false, true, safeUrl(page), "TIMEOUT", brief(e.getMessage()));
        } catch (PlaywrightException e) {
            // 元素在执行瞬间被移除时，Playwright 抛的是普通 PlaywrightException
            // （"Element is not attached to the DOM" 这类）。这属于 stale，不是 bug。
            String msg = brief(e.getMessage());
            boolean detached = msg != null && (msg.contains("not attached") || msg.contains("Element is not"));
            outcome = detached
                    ? new Outcome(false, false, true, safeUrl(page), "TARGET_NOT_FOUND", msg)
                    : new Outcome(false, false, false, safeUrl(page), "EVALUATION_ERROR", msg);
            if (!detached) {
                log.warn("M2 worker 执行动作 {} 出错: {}", cmd.action(), msg);
            }
        } catch (RuntimeException e) {
            log.warn("M2 worker 执行动作 {} 异常", cmd.action(), e);
            outcome = new Outcome(false, false, false, safeUrl(page), "EVALUATION_ERROR", brief(e.toString()));
        }

        boolean changed = !before.equals(fingerprint(page));
        String url = safeUrl(page);
        if (!nav.isAllowedPageUrl(url)) {
            // 最终落地页越界：先阻止它继续留在会话里，再如实报失败。
            quarantineToBlank(page);
            String quarantinedUrl = safeUrl(page);
            log.warn("M2 worker 动作 {} 后检测到越界页面（{}），已阻止并重置为空白页",
                    cmd.action(), NavigationPolicy.hostOf(url));
            return new Outcome(false, changed, outcome.staleRef(), quarantinedUrl,
                    NAVIGATION_BLOCKED,
                    "目标地址不在本会话的 allowedDomains 白名单里，导航被拒，页面已重置为空白页");
        }
        // url 一律取"动作之后"的真实地址，不用导航入参回填：页面可能重定向，
        // 回填入参会让调用方以为自己在 A 页，实际已经在 B 页。
        return new Outcome(outcome.ok(), changed, outcome.staleRef(),
                url, outcome.errorCode(), outcome.errorMessage());
    }

    private static Outcome perform(Page page, Command cmd, NavigationPolicy policy) {
        String action = cmd.action();
        if (action == null) {
            return error("EVALUATION_ERROR", "action 为空");
        }
        switch (action) {
            case "navigate" -> {
                String target = cmd.url();
                if (!policy.isAllowed(target)) {
                    return new Outcome(false, false, false, safeUrl(page), NAVIGATION_BLOCKED,
                            "目标域名 " + String.valueOf(NavigationPolicy.hostOf(target))
                                    + " 不在本会话的 allowedDomains 白名单里，导航被拒");
                }
                try {
                    page.navigate(target, new Page.NavigateOptions().setTimeout(NAV_TIMEOUT_MS));
                } catch (PlaywrightException e) {
                    String msg = brief(e.getMessage());
                    if (msg != null && (msg.contains("ERR_BLOCKED_BY_CLIENT")
                            || msg.contains("ERR_BLOCKED_BY_RESPONSE"))) {
                        // 首跳合法但重定向到未授权域名时，context.route 会 abort 后续跳；
                        // Chromium 把这次导航报成 ERR_BLOCKED_BY_CLIENT。这是策略拒绝，不是页面故障。
                        return new Outcome(false, false, false, safeUrl(page), NAVIGATION_BLOCKED,
                                "导航被白名单策略拦截：目标或重定向地址不在本会话的 allowedDomains 白名单里");
                    }
                    throw e;
                }
                return ok(page);
            }
            case "wait" -> {
                // 唯一的"不作用于元素"的动作。上限由 server 侧校验（契约：maximum 10000）。
                long ms = cmd.ms() == null ? 0 : Math.max(0, Math.min(10_000, cmd.ms()));
                try {
                    Thread.sleep(ms);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return error("EVALUATION_ERROR", "等待被中断");
                }
                return ok(page);
            }
            case "key" -> {
                page.keyboard().press(cmd.key());
                return ok(page);
            }
            case "scroll" -> {
                page.mouse().wheel(
                        cmd.deltaX() == null ? 0 : cmd.deltaX(),
                        cmd.deltaY() == null ? 0 : cmd.deltaY());
                return ok(page);
            }
            default -> {
                // 剩下的动作都作用于一个元素：click / type / select / hover
                return actOnElement(page, cmd);
            }
        }
    }

    private static Outcome actOnElement(Page page, Command cmd) {
        // 只有坐标、没有 ref/role/selector 的点击：直接点视口坐标。
        // 注意坐标系：Target.x/y 是**视口坐标**（契约原文），而 observation 里 Bounds 给的是
        // **页面绝对坐标**（滚动后仍有效）。两套坐标不能混用，混了就会点在页面别处。
        if ("coordinates".equals(strategy(cmd))) {
            if (!"click".equals(cmd.action())) {
                // 坐标定位只对点击有意义：输入需要焦点，而"点一下再打字"是两步语义，
                // 不该被塞进一个 type 动作里悄悄完成。
                return error("TARGET_NOT_INTERACTABLE", "坐标定位只支持 click，其它动作请给 ref 或 selector");
            }
            // 鼠标点击是"发一个事件就返回"，没有可等待的条件，所以也没有超时参数——
            // 命中与否由随后的观察去判断，这里不猜。
            page.mouse().click(cmd.target().x(), cmd.target().y());
            return ok(page);
        }

        ElementHandle el = find(page, cmd);
        if (el == null) {
            // 给了定位条件却什么都没找到。staleRef=true 表示"我们确实去找了"，
            // 和"你请求本身就写错了"（那是 400）区分开。
            return new Outcome(false, false, true, safeUrl(page), "TARGET_NOT_FOUND",
                    "指定位置上的元素已不存在，请重新观察后再操作");
        }

        try {
            // 先给一个比 TimeoutError 更准的码：禁用/不可见的元素，等再久也不会变成可点，
            // 归到 TIMEOUT 会让调用方以为"再等等就好了"。
            try {
                if (el.isDisabled()) {
                    return new Outcome(false, false, false, safeUrl(page), "TARGET_NOT_INTERACTABLE",
                            "目标元素处于 disabled 状态");
                }
            } catch (RuntimeException ignored) {
                // 读不到状态就继续往下试：状态查询失败不代表动作一定失败
            }

            switch (cmd.action()) {
                case "click" -> el.click(new ElementHandle.ClickOptions().setTimeout(ACTION_TIMEOUT_MS));
                case "type" -> el.fill(cmd.text() == null ? "" : cmd.text(),
                        new ElementHandle.FillOptions().setTimeout(ACTION_TIMEOUT_MS));
                case "select" -> el.selectOption(cmd.optionValue(),
                        new ElementHandle.SelectOptionOptions().setTimeout(ACTION_TIMEOUT_MS));
                case "hover" -> el.hover(new ElementHandle.HoverOptions().setTimeout(ACTION_TIMEOUT_MS));
                default -> {
                    return error("EVALUATION_ERROR", "不支持的动作: " + cmd.action());
                }
            }
            return ok(page);
        } finally {
            // ElementHandle 是远端对象，不 dispose 会在页面生命周期内一直占着 JS 句柄，
            // 长时间会话持续 act 会把页面/驱动的句柄表撑大。
            disposeQuietly(el);
        }
    }

    /**
     * 按 ref → role+name → selector 的优先级取元素（坐标仅作 click 的最后兜底）。
     *
     * <p>顺序是契约写的（{@code ref} 优先于 {@code target}；{@code target} 内部
     * role+name 优先于 selector，selector 优先于坐标）。**三个都给时必须按 ref 来**：
     * ref 是"这一帧的这一个"，另外两个是"按条件再找一遍"，前者更可信。
     */
    private static ElementHandle find(Page page, Command cmd) {
        Target t = cmd.target();
        Map<String, Object> arg = new HashMap<>();
        arg.put("obsId", cmd.observationId());
        arg.put("ref", cmd.ref());
        arg.put("selector", t == null ? null : t.selector());
        arg.put("role", t == null ? null : t.role());
        arg.put("name", t == null ? null : t.name());
        arg.put("nth", t == null ? null : t.nth());
        JSHandle handle = page.evaluateHandle(JS_FIND, arg);
        if (handle == null) {
            return null;
        }
        ElementHandle el = handle.asElement();
        if (el == null) {
            // 没找到元素时 evaluateHandle 返回的是 null 值的 JSHandle，同样要释放。
            disposeQuietly(handle);
        }
        return el;
    }

    private static void disposeQuietly(JSHandle handle) {
        try {
            handle.dispose();
        } catch (RuntimeException e) {
            log.debug("释放 JS 句柄失败（忽略）: {}", e.toString());
        }
    }

    /**
     * 定位策略的单一判定入口，顺序与 {@link #JS_FIND} 保持一致：
     * ref → role+name → selector → coordinates → none。
     */
    static String strategy(Command cmd) {
        if (cmd.ref() != null) {
            return "ref";
        }
        Target t = cmd.target();
        if (t != null) {
            if (t.role() != null && !t.role().isBlank()) {
                return "role";
            }
            if (t.selector() != null && !t.selector().isBlank()) {
                return "selector";
            }
            if (t.x() != null && t.y() != null) {
                return "coordinates";
            }
        }
        return "none";
    }

    /** 仅用于测试断言脚本里 role 分支在 selector 分支之前。 */
    static String findScript() {
        return JS_FIND;
    }

    private static void quarantineToBlank(Page page) {
        try {
            page.navigate("about:blank", new Page.NavigateOptions().setTimeout(3_000));
        } catch (RuntimeException e) {
            log.warn("越界页面重置为 about:blank 失败: {}", brief(e.getMessage()));
        }
    }

    private static String safeUrl(Page page) {
        try {
            return page.url();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 动作前后的"页面指纹"，用来判 {@code pageChanged}。
     *
     * <p>**它不求精确，只求不撒谎**：URL + 元素个数 + body 的 HTML 长度，三个都是 O(1)
     * 量级（querySelectorAll 要遍历一遍 DOM，但这一步相对一次点击可以忽略）。
     * 它抓不到"同一位置换了文案、长度恰好一样"这种变化——所以契约里这个字段的语义是
     * "供 M3 决定要不要重新观察"，是个**提示**，不是判据。M3 真要知道页面变没变，
     * 应该重新 observation 比对节点表。
     */
    private static String fingerprint(Page page) {
        try {
            Object v = page.evaluate("""
                    () => {
                      try {
                        const n = document.querySelectorAll('*').length;
                        const len = document.body ? (document.body.innerHTML || '').length : 0;
                        return location.href + '|' + n + '|' + len;
                      } catch (e) {
                        return 'unknown';
                      }
                    }
                    """);
            return String.valueOf(v);
        } catch (RuntimeException e) {
            // 页面正在导航时 evaluate 会被销毁上下文，返回一个固定串，
            // 相当于"这次比不出来" —— 不要因此把 pageChanged 说成 true
            return "unknown";
        }
    }

    private static Outcome ok(Page page) {
        return new Outcome(true, false, false, safeUrl(page), null, null);
    }

    private static Outcome error(String code, String message) {
        return new Outcome(false, false, false, null, code, message);
    }

    private static String brief(String s) {
        if (s == null) {
            return null;
        }
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() <= 300 ? one : one.substring(0, 300);
    }

    /**
     * 在页面上下文里把 ref/selector/role+name 翻译成一个真元素。
     *
     * <p>{@code isConnected} 是关键：元素可能还在内存里（比如 React 把它从树上摘了），
     * 但已经不在文档里，点它什么也不会发生。这种情况要按"没找到"处理，
     * 否则我们会返回一个"成功"，而 M3 会接着往下走一步，直到三步之后才发现全错。
     */
    private static final String JS_FIND = """
            (a) => {
              const store = window.__m2_refs;
              const alive = (el) => (el && el.isConnected) ? el : null;

              if (a.ref !== null && a.ref !== undefined) {
                if (!store || store.id !== a.obsId) return null;
                return alive(store.els[a.ref]);
              }
              // 契约优先级：ref > role+name > selector > 坐标。
              // role 给了就只按 role+name 找，不因为没命中而悄悄退回 selector 去点别的元素。
              if (a.role) {
                if (!store || store.id !== a.obsId) return null;
                const i = (a.nth === null || a.nth === undefined) ? 0 : a.nth;
                let seen = 0;
                for (let k = 0; k < store.meta.length; k++) {
                  const m = store.meta[k];
                  if (m.role !== a.role) continue;
                  if (a.name !== null && a.name !== undefined && m.name !== a.name) continue;
                  if (seen === i) return alive(store.els[k]);
                  seen++;
                }
                return null;
              }
              if (a.selector) {
                try {
                  const list = document.querySelectorAll(a.selector);
                  const i = (a.nth === null || a.nth === undefined) ? 0 : a.nth;
                  return (i >= 0 && i < list.length) ? alive(list[i]) : null;
                } catch (e) {
                  return null;
                }
              }
              return null;
            }
            """;
}
