package com.minibrowser.server.m2.storage;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * 对象 → 归属会话 的登记簿。**只服务一件事：{@code POST /media/{key}/re-sign} 的越权校验。**
 *
 * <p><b>为什么必须有它</b>：换签接口要求"key 必须是本项目会话产生的对象"（契约
 * {@code reSignMediaUrl} 的 403 原文）。可对象 key 本身是 {@code snap-s-1-x-<uuid>.jpg}
 * 这种平铺字符串，看起来能靠切字符串把 sessionId 切出来——**不能**：sessionId 自己含
 * {@code -}，{@code s-1} 与 {@code s-1-x} 会串，两个项目的 key 互相能"证明"归属。
 * 契约也明确写了「必须由写对象的一方同时登记归属」。
 *
 * <p><b>为什么用"伴生对象"而不是内存 Map 或数据库</b>：
 * <ul>
 *   <li>内存 Map：进程一重启，历史存证帧就再也换不了签——而存证帧恰恰是永久保留、
 *       专门为了"过几天回来复盘"的那一类，重启就失效等于这个接口没做。</li>
 *   <li>数据库：要加表或加列，DDL 是真源、已冻结，为一个归属记录改全员契约不划算
 *       （Week 2 改契约的代价是六个人重新确认一遍）。</li>
 *   <li>伴生对象：存储层本来就有的能力（{@code putAt} / {@code read}），落盘即生效，
 *       切到 MinIO 之后照样成立（就是桶里多一个小对象）。</li>
 * </ul>
 *
 * <p><b>为什么后缀是 {@code .own} 而不是 {@code -owner} 之类</b>：清理任务按**前缀**分档
 * （{@code snap-} 永久 / {@code obs-} 24h / {@code recf-} 30 天）。伴生对象继承了原 key
 * 的前缀，于是它的生命周期自动和对象本身一致——{@code snap-…jpg.own} 跟着存证帧永久保留，
 * {@code obs-…jpg.own} 跟着临时截图一起被清掉。换个后缀名字，就会出现"证据的归属记录
 * 第 24 小时被删、图还在但签不出来"这种只有几天后才会暴露的错。
 */
@Component
public class MediaOwnership {

    /** 伴生对象的 key 后缀。 */
    public static final String SUFFIX = ".own";

    private final ObjectStore store;

    public MediaOwnership(ObjectStore store) {
        this.store = store;
    }

    /**
     * 登记某个对象属于哪个会话。**必须在对象写入成功之后立刻调用**。
     *
     * <p>失败时**不吞异常**：写不进去就是磁盘/存储真出问题了（同一轮里图片大概率也写不进去），
     * 静默放过只会留下一个"图在、但永远换不了签"的对象，而这种对象要等到几周后
     * 有人点开回放才会被发现。
     */
    public void record(String key, String sessionId) {
        store.putAt(key + SUFFIX, sessionId.getBytes(StandardCharsets.UTF_8), "text/plain");
    }

    /**
     * 查归属。没有登记过返回 {@code null}（**不要**退回到"从 key 里切出 sessionId"，
     * 理由见类注释）。
     */
    public String ownerOf(String key) {
        byte[] raw = store.read(key + SUFFIX);
        return raw == null ? null : new String(raw, StandardCharsets.UTF_8);
    }
}
