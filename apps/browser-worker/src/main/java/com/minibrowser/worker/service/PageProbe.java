package com.minibrowser.worker.service;

import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.ViewportSize;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 把"页面上真实存在什么东西"抠成一张节点表。
 *
 * <p>**这段 JS 里没有任何业务判断**，只有三件事：找出可能是可交互的元素、读它的可访问角色与名字、
 * 量它的位置。不排序、不按重要度裁剪、不猜"这个按钮用户想点吗"——那是 M3 的模型该干的活。
 * 这里一旦开始"帮忙筛一筛"，M3 就会拿到一份被人为缩小的世界，然后在一堆本来可达的步骤上失败，
 * 而且失败原因看起来像"页面变了"。
 *
 * <p>**为什么要用 JS 而不是 Playwright 的 accessibility snapshot**：Playwright Java 一期没有暴露
 * 稳定的 AXNode 树接口（Node 是 JS 侧的概念），硬套只能拿到一份扁平的 role/name 字符串，
 * 拿不到 bounds——而点哪个坐标必须有 bounds。用 DOM 自己量，反而更直接。
 *
 * <p>**为什么坐标要加 scrollX/scrollY**：{@code getBoundingClientRect()} 给的是视口坐标，
 * 页面滚动后同一个元素会给出不同值，M3 缓存下来的坐标就全错了。这里统一转成**页面绝对坐标**，
 * 这样一次观察里给出的位置在页面不重排的前提下一直有效。
 */
public final class PageProbe {

    private PageProbe() {
    }

    /**
     * 一次观察最多交回多少节点。
     *
     * <p>300 这个数的来历：实测一个信息密集的列表页约 120~180 个可交互元素，
     * 300 足够覆盖正常页面的两倍；再往上单次 observation 的 JSON 会超过 100KB，
     * 而 M3 真正会看的通常是前几十个。截断只用 {@code truncated} 标记，**不改变顺序**。
     */
    public static final int MAX_NODES = 300;

    /** 一个节点。ref 就是它在本次观察数组里的下标，跨观察即失效。 */
    public record Node(int ref, String role, String name, String value, String htmlTag,
                       int x, int y, int w, int h,
                       boolean enabled, boolean focused, boolean inViewport) {
    }

    /** 一次探测的结果，不含截图字节（截图由调用方在同一线程上另拍）。 */
    public record Probe(String url, String title, int viewportWidth, int viewportHeight,
                        List<Node> nodes, int nodeTotal, boolean truncated) {
    }

    /**
     * 在**创建该 Page 的线程上**调用。Playwright 的 Page 不是线程安全的，
     * 跨线程调用通常不报错，只是偶发拿到上一帧的数据——这种 bug 最难查，所以不要图省事。
     *
     * @param observationId 本次观察的 id，元素表按它存进页面上下文，供 act 解析 ref 用。
     *                      传 {@code null} 表示不留元素表（纯展示用途的探测）。
     */
    public static Probe probe(Page page, int maxNodes, String observationId) {
        String url = page.url();
        String title = safeTitle(page);

        // 注意包名：Playwright 1.48 把 ViewportSize 挪到了 options 包下，
        // Page 接口里已经不再有嵌套的 ViewportSize。写成 Page.ViewportSize 编译不过。
        ViewportSize vp = page.viewportSize();
        int vw = vp == null ? 0 : vp.width;
        int vh = vp == null ? 0 : vp.height;

        List<?> raw;
        try {
            // 把 obsId 传进 JS：元素表必须和"交付给调用方的那一份"是同一次遍历的产物，
            // 否则拿 ref 反查出来的可能是另一个元素——比取不到更危险。
            raw = (List<?>) page.evaluate(JS, Map.of(
                    "obsId", observationId == null ? "" : observationId,
                    "maxNodes", maxNodes));
        } catch (RuntimeException e) {
            // 页面正在导航时 evaluate 会抛 "Execution context was destroyed"。
            // 这不是"页面坏了"，是"这一刻读不到"——交回空表比抛 500 更有用，
            // 调用方重新观察一次就好。
            return new Probe(url, title, vw, vh, List.of(), 0, false);
        }

        List<Node> all = new ArrayList<>(raw == null ? 0 : raw.size());
        if (raw != null) {
            for (Object o : raw) {
                if (!(o instanceof Map<?, ?> m)) {
                    continue;
                }
                all.add(mapNode(all.size(), m));
            }
        }

        int total = all.size();
        boolean truncated = total > maxNodes;
        List<Node> nodes = truncated ? all.subList(0, maxNodes) : all;
        return new Probe(url, title, vw, vh, nodes, total, truncated);
    }

    /**
     * 页面脚本交回的单个节点 → Java 节点。
     *
     * <p><b>密码脱敏在这里再做一遍（纵深防御）</b>：页面脚本已经按 input.type 把口令框的
     * value 置为 null 并打上 {@code secret} 标记，这里仍按标记与 role=password 双重判断，
     * 保证即使脚本只改了标记或 role 被 aria role 覆盖，明文口令也不会进入节点表、
     * 更不会回传给 server / 前端。密码节点的 value 是 {@code null}（不是空串），
     * 以区分"没有值"和"有值但被脱敏"。hidden 输入在脚本里本来就不收集，不在此列。
     */
    static Node mapNode(int ref, Map<?, ?> m) {
        String role = str(m.get("role"));
        boolean secret = bool(m.get("secret")) || "password".equalsIgnoreCase(role);
        String rawValue = m.get("value") == null ? null : m.get("value").toString();
        String value = secret ? null : rawValue;
        return new Node(
                ref,
                role,
                str(m.get("name")),
                value,
                str(m.get("htmlTag")),
                num(m.get("x")), num(m.get("y")), num(m.get("w")), num(m.get("h")),
                bool(m.get("enabled")), bool(m.get("focused")), bool(m.get("inViewport")));
    }

    private static String safeTitle(Page page) {
        try {
            return page.title();
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }

    private static int num(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    private static boolean bool(Object o) {
        return o instanceof Boolean b && b;
    }

    /**
     * 选择器覆盖的是"常见可交互元素"，不是"全部元素"。刻意不选 div/span：
     * 现代站点每个 div 都挂了 click handler，全选的话节点表会变成一堵墙，
     * 而且那些节点的 role 全是 generic、name 全是整段文本，对决策没有增量信息。
     */
    private static final String JS = """
            (cfg) => {
              const SEL = 'a[href],button,input,select,textarea,[role],[contenteditable],[tabindex],[onclick]';

              const roleOf = (el) => {
                const r = el.getAttribute('role');
                if (r) return r;
                const t = el.tagName.toLowerCase();
                if (t === 'a') return 'link';
                if (t === 'button') return 'button';
                if (t === 'select') return 'combobox';
                if (t === 'textarea') return 'textbox';
                if (t === 'input') {
                  const ty = (el.getAttribute('type') || 'text').toLowerCase();
                  if (ty === 'submit' || ty === 'button' || ty === 'reset' || ty === 'image') return 'button';
                  if (ty === 'checkbox') return 'checkbox';
                  if (ty === 'radio') return 'radio';
                  if (ty === 'password') return 'password';
                  if (ty === 'hidden') return 'hidden';
                  return 'textbox';
                }
                return 'generic';
              };

              const nameOf = (el) => {
                const aria = el.getAttribute('aria-label');
                if (aria && aria.trim()) return aria.trim();
                const lb = el.getAttribute('aria-labelledby');
                if (lb) {
                  const txt = lb.split(/\\s+/).map((id) => {
                    const n = document.getElementById(id);
                    return n ? (n.innerText || n.textContent || '') : '';
                  }).filter(Boolean).join(' ').replace(/\\s+/g, ' ').trim();
                  if (txt) return txt;
                }
                const tag = el.tagName.toLowerCase();
                if (tag === 'input') {
                  const ty = (el.getAttribute('type') || 'text').toLowerCase();
                  if (ty === 'submit' || ty === 'button' || ty === 'reset') {
                    const v = (el.value || '').trim();
                    if (v) return v;
                  }
                }
                const ph = el.getAttribute('placeholder');
                if (ph && ph.trim()) return ph.trim();
                const alt = el.getAttribute('alt');
                if (alt && alt.trim()) return alt.trim();
                const txt = (el.innerText || el.textContent || '').replace(/\\s+/g, ' ').trim();
                if (txt) return txt.length > 200 ? txt.slice(0, 200) : txt;
                const ttl = el.getAttribute('title');
                return ttl ? ttl.trim() : '';
              };

              const out = [];
              // 与 out 一一对应的"活元素"数组。out 是交给 Java 的纯数据（过一遍 JSON），
              // 元素本身留在页面上下文里——act 拿 ref 反查时，必须命中同一次遍历的那个元素。
              // 不留这一份的话，act 只能靠 role+name 重新找，DOM 一变就会点到邻居，
              // 而日志上看到的是"成功的点击"。
              const els = [];
              const seen = new Set();
              for (const el of document.querySelectorAll(SEL)) {
                if (seen.has(el)) continue;
                seen.add(el);
                const role = roleOf(el);
                if (role === 'hidden') continue;

                const style = window.getComputedStyle(el);
                if (style.display === 'none' || style.visibility === 'hidden') continue;

                const rect = el.getBoundingClientRect();
                const w = Math.round(rect.width);
                const h = Math.round(rect.height);
                if (w <= 0 || h <= 0) continue;

                const inVp = rect.bottom > 0 && rect.right > 0
                          && rect.top < window.innerHeight && rect.left < window.innerWidth;

                // 密码框按**真实 input type** 判定，而不是按 role：aria role 可能把
                // <input type="password"> 标成 textbox，按 role 判会漏掉它。
                const tagLower = el.tagName.toLowerCase();
                const inputType = tagLower === 'input' ? String(el.type || '').toLowerCase() : '';
                const isSecret = inputType === 'password';
                let value = '';
                if (!isSecret && typeof el.value === 'string') value = el.value;

                els.push(el);
                out.push({
                  role: role,
                  name: nameOf(el),
                  // 口令明文不发出去，连空串都不发：null 表示"不提供该值"。
                  value: isSecret ? null : value,
                  secret: isSecret,
                  htmlTag: tagLower,
                  x: Math.round(rect.left + window.scrollX),
                  y: Math.round(rect.top + window.scrollY),
                  w: w,
                  h: h,
                  enabled: !el.disabled && el.getAttribute('aria-disabled') !== 'true',
                  focused: document.activeElement === el,
                  inViewport: inVp
                });
              }
              // 截断的语义要和 Java 侧一致：调用方只拿到前 maxNodes 个，元素表也就只留这些。
              // 不裁的话，一个超出范围的 ref 反而能命中一个"调用方看不见的元素"。
              if (cfg && cfg.maxNodes > 0 && els.length > cfg.maxNodes) {
                els.length = cfg.maxNodes;
              }
              // 只留最新一份：旧元素表留着没有用（ref 跨观察即失效，契约写死的），
              // 反而会把已经脱离文档的 DOM 子树吊在内存里。id 用于 act 时对账。
              if (cfg && cfg.obsId) {
                try {
                  window.__m2_refs = { id: cfg.obsId, els: els, meta: out };
                } catch (e) {
                  // 页面可能冻结了 window（罕见），这时 act 会拿不到元素并返回
                  // TARGET_NOT_FOUND —— 调用方重新观察即可，不该让观察本身失败
                }
              }
              return out;
            }
            """;
}
