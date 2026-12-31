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

    /**
     * 一次观察最多交回多少字符的页面可见文本。
     *
     * <p>**为什么要这个字段**：节点表只描述"能点什么"，不描述"页面上写着什么"。
     * 2026-12-24 实测：让 agent 抄一句 example.com 的正文，它八步里拿到的 prompt 稳定在
     * 700~930 token、一步没长，最后 LIMIT_STEPS——因为答案根本不在任何节点上。
     * 没有这段文本，一切"读取/抽取/汇总"类任务都不可能完成，与站点无关。
     *
     * <p>**为什么是 10000**：M3 侧 {@code ObservationFormatter.MAX_CHARS} 是 12000，
     * 整条 user 消息上限 24000。给 10000 是为了让"文本 + 节点表"能同时进一条 prompt
     * 而不挤掉节点——节点决定"怎么动"，文本决定"读到了什么"，两边都不能饿死。
     *
     * <p>**为什么必须截断**：{@code innerText} 在长列表页可以到几百 KB（一页 200 条商品评论），
     * 原样塞进 JSON 会把 observation 响应撑到几 MB，先拖慢 worker→server 的 HTTP，
     * 再由 M3 在序列化时爆内存。截断按字符数硬切，不做"取前 N 个段落"这类聪明事——
     * 一旦开始挑内容，就成了在替模型判断"哪段重要"。
     */
    public static final int MAX_TEXT_CHARS = 10000;

    /** 一个节点。ref 就是它在本次观察数组里的下标，跨观察即失效。 */
    public record Node(int ref, String role, String name, String value, String htmlTag,
                       int x, int y, int w, int h,
                       boolean enabled, boolean focused, boolean inViewport) {
    }

    /**
     * 一次探测的结果，不含截图字节（截图由调用方在同一线程上另拍）。
     *
     * @param nodes         可交互节点表
     * @param visibleText   页面**渲染出来的可见文本**（{@code innerText}），已按行压缩空行；
     *                      取不到时为 null，不是空串——"这页没字"和"这一刻读不到"要能区分
     * @param textTruncated true 表示超过 {@link #MAX_TEXT_CHARS} 被硬截断
     * @param textLength    截断**前**的完整长度，用于判断"还差多少字没给我"
     * @param mainHeading   可见一级标题，空串表示未找到，null 表示无法观测
     */
    public record Probe(String url, String title, int viewportWidth, int viewportHeight,
                        List<Node> nodes, int nodeTotal, boolean truncated,
                        String visibleText, boolean textTruncated, int textLength, String mainHeading) {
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

        List<?> rawNodes;
        String visibleText = null;
        String mainHeading = null;
        boolean textTruncated = false;
        int textLength = 0;
        try {
            // 把 obsId 传进 JS：元素表必须和"交付给调用方的那一份"是同一次遍历的产物，
            // 否则拿 ref 反查出来的可能是另一个元素——比取不到更危险。
            //
            // 2026-12-24：返回值从"一个数组"改成"一个对象 {nodes, visibleText, ...}"。
            // 节点和正文必须是**同一次遍历**的结果，分两次 evaluate 会出现在两次调用之间
            // 页面已重排、文本与坐标对不上的情况；那正是最难查的一类错。
            Object raw = page.evaluate(JS, Map.of(
                    "obsId", observationId == null ? "" : observationId,
                    "maxNodes", maxNodes,
                    "maxTextChars", MAX_TEXT_CHARS));
            if (raw instanceof Map<?, ?> m) {
                rawNodes = m.get("nodes") instanceof List<?> l ? l : List.of();
                visibleText = m.get("visibleText") == null ? null : m.get("visibleText").toString();
                if (m.get("mainHeading") instanceof String heading) mainHeading = heading;
                textTruncated = bool(m.get("textTruncated"));
                textLength = num(m.get("textLength"));
            } else {
                rawNodes = List.of();
            }
        } catch (RuntimeException e) {
            // 页面正在导航时 evaluate 会抛 "Execution context was destroyed"。
            // 这不是"页面坏了"，是"这一刻读不到"——交回空表比抛 500 更有用，
            // 调用方重新观察一次就好。
            return new Probe(url, title, vw, vh, List.of(), 0, false, null, false, 0, null);
        }

        List<Node> all = new ArrayList<>(rawNodes == null ? 0 : rawNodes.size());
        if (rawNodes != null) {
            for (Object o : rawNodes) {
                if (!(o instanceof Map<?, ?> m)) {
                    continue;
                }
                all.add(new Node(
                        all.size(),
                        str(m.get("role")),
                        str(m.get("name")),
                        m.get("value") == null ? null : str(m.get("value")),
                        str(m.get("htmlTag")),
                        num(m.get("x")), num(m.get("y")), num(m.get("w")), num(m.get("h")),
                        bool(m.get("enabled")), bool(m.get("focused")), bool(m.get("inViewport"))));
            }
        }

        int total = all.size();
        boolean truncated = total > maxNodes;
        List<Node> nodes = truncated ? all.subList(0, maxNodes) : all;
        return new Probe(url, title, vw, vh, nodes, total, truncated,
                visibleText, textTruncated, textLength, mainHeading);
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
     *
     * <p>**div/span 里的字不是不要了**——它们由 {@code collectText()} 单独整段交回
     * （见 {@link #MAX_TEXT_CHARS}）。两件事分开做：节点表回答"能点什么"，
     * 正文回答"页面上写着什么"。混在一张表里，两边都会被对方挤变形。
     */
    private static final String JS = """
            (cfg) => {
              const SEL = 'a[href],button,input,select,textarea,[role],[contenteditable],[tabindex],[onclick]';

              // 页面可见文本：用 innerText 而不是 textContent。
              // textContent 会把 display:none 的隐藏文案、<script> 里的字符串字面量一起捞出来，
              // 那些字用户在屏幕上一个都看不见；模型据此作答就是"读到了不存在的字"。
              // innerText 走的是渲染结果，与用户所见一致——这正是一个 agent 该读的东西。
              const collectText = () => {
                const maxChars = (cfg && cfg.maxTextChars) > 0 ? cfg.maxTextChars : 10000;
                if (!document.body) return { visibleText: null, textTruncated: false, textLength: 0 };
                let raw;
                try {
                  raw = document.body.innerText || '';
                } catch (e) {
                  return { visibleText: null, textTruncated: false, textLength: 0 };
                }
                // 按行拆、逐行压空白、丢空行，再用单换行拼回去。
                // 不压成一行：分段边界本身就是信息（"公司名"和"薪资"是两行，粘一起就分不开）。
                const lines = raw.split(/\\r?\\n/)
                  .map((s) => s.replace(/[ \\t\\u00a0]+/g, ' ').trim())
                  .filter((s) => s.length > 0);
                const joined = lines.join('\\n');
                if (joined.length <= maxChars) {
                  return { visibleText: joined, textTruncated: false, textLength: joined.length };
                }
                return { visibleText: joined.slice(0, maxChars), textTruncated: true, textLength: joined.length };
              };

              const roleOf = (el) => {
                if (el.type === 'password') return 'password';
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
                // textarea 的初始 textContent 就是表单值，不能把它当成可访问名称。
                if (el.tagName === 'TEXTAREA') return el.getAttribute('title') || '';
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

                // 在页面内截断敏感值，避免连同观测返回给 Worker。
                const name = nameOf(el);
                const hints = [role, name, el.autocomplete, el.id, el.getAttribute('name')].join(' ');
                const sensitive = el.type === 'password' ||
                  /password|passcode|one-time|(?:verification|security)[ _-]?code|cc-(number|csc)|credit.card|验证码|密码|口令|银行卡|信用卡|安全码|(?:^|[^a-z])(otp|cvv|cvc|pin)(?:[^a-z]|$)/i.test(hints);
                // 普通空输入保留空串。敏感字段不返回 value，供视觉模型在只有 autocomplete 等提示时避开此帧。
                const value = sensitive ? null : (typeof el.value === 'string' ? el.value : '');

                els.push(el);
                out.push({
                  role: role,
                  name: name,
                  value: value,
                  htmlTag: el.tagName.toLowerCase(),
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
              // 文本采集放在节点遍历之后：innerText 会强制一次重排，先拿到坐标再触发重排，
              // 顺序反了的话节点 bounds 可能落在重排前后两个不同状态上。
              // 与正文在同一次 evaluate 中读取，独立于交互节点表，不为标题分配动作 ref。
              const collectHeading = () => {
                if (!document.body) return null;
                let fallback = '';
                for (const el of document.body.querySelectorAll('h1, [role="heading"][aria-level="1"]')) {
                  if (el.closest('[hidden], [aria-hidden="true"]') ||
                      !el.checkVisibility({checkOpacity: true, checkVisibilityCSS: true})) continue;
                  const text = (el.innerText || '').replace(/\\s+/g, ' ').trim();
                  if (!text) continue;
                  if (el.closest('main, [role="main"]')) return text;
                  if (!fallback) fallback = text;
                }
                return fallback;
              };
              const t = collectText();
              let mainHeading = null;
              try {
                const heading = collectHeading();
                if (heading != null && heading.length <= 500) mainHeading = heading;
              } catch (e) { /* 标题不可用时仍保留正文和节点 */ }
              return {
                nodes: out,
                mainHeading,
                visibleText: t.visibleText,
                textTruncated: t.textTruncated,
                textLength: t.textLength
              };
            }
            """;
}
