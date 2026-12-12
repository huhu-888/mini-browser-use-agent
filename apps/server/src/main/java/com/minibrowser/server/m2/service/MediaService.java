package com.minibrowser.server.m2.service;

import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.api.MediaDtos;
import com.minibrowser.server.m2.domain.BrowserSessionEntity;
import com.minibrowser.server.m2.domain.BrowserSessionRepository;
import com.minibrowser.server.m2.storage.MediaOwnership;
import com.minibrowser.server.m2.storage.ObjectStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 对象地址换签。**契约归属 C4 产物，实现归属 M2**——tag 表达的是"这块契约属于哪个契约块"，
 * 不是"谁写代码"；对象 key 与签名密钥都在 M2 手里，M4 拿不到，所以只能在这里实现。
 *
 * <p><b>为什么需要这个接口</b>：{@code GET /media/{key}} 的地址只有 300 秒且**不可续期**
 * （签名绑死 key + exp，改一个字符就 403）。临时截图过期重新观察一次就有了，
 * 但存证帧（{@code POST /snapshots}）是永久保留的证据图：几天后复盘时会话早就停了，
 * 重新观察拿不到同一张图，只能靠换签再要一条地址。
 *
 * <p><b>为什么不给 {@code GET /media/{key}} 加"自动续期"</b>：那等于把"地址即凭证"
 * 变成"地址可变相永久有效"，一次泄露就是永久泄露。换签是显式动作，调用方必须再要一次，
 * 服务端也就多了一次校验归属的机会。
 *
 * <p><b>本接口不限频、不消耗并发额度</b>（契约原文）：它只做一次签名，成本是一次
 * HMAC + 一条 select，比限流本身还便宜；而且过期了就得重调，限频只会把"地址过期"
 * 变成"页面报错"。
 */
@Service
public class MediaService {

    private static final Logger log = LoggerFactory.getLogger(MediaService.class);

    /**
     * key 的合法形状。和 {@code LocalFileObjectStore.KEY_SHAPE} 同一套字符集，
     * 但**含义不同**：那边防的是路径穿越，这边防的是"随便编一个 key 来试探"。
     */
    private static final Pattern KEY_SHAPE = Pattern.compile("^[A-Za-z0-9._-]+$");

    /**
     * M2 自己签发的 key 前缀。**白名单而不是黑名单**：新加一种对象时要来这里补一行，
     * 忘了补的表现是调用方换签拿 400——比"某种不该换签的 key 悄悄能换"好得多。
     *
     * <p>{@code rec-} / {@code recf-} 目前用不上（{@code /recording/frames} 每次都返新地址），
     * 但它们是同一批对象，写进来不额外花钱，省得 M4 哪天想换签一帧又要改代码。
     */
    private static final List<String> ISSUED_PREFIXES = List.of("snap-", "obs-", "rec-", "recf-");

    private final BrowserSessionRepository repo;
    private final ObjectStore store;
    private final MediaOwnership ownership;

    public MediaService(BrowserSessionRepository repo, ObjectStore store, MediaOwnership ownership) {
        this.repo = repo;
        this.store = store;
        this.ownership = ownership;
    }

    /**
     * 换一条新地址。校验顺序是**从便宜到贵**，且顺序本身有语义，不能随便调：
     *
     * <ol>
     *   <li><b>形状（400）</b>：空、含斜杠、前缀不认识、或是个伴生对象。不碰库也不碰存储。</li>
     *   <li><b>归属（404）</b>：没有登记过归属的 key，一律当作"不存在"。这里**不返 403**：
     *       403 等于承认"这个 key 存在，只是不属于你"，正好是契约警告过的那种泄露。</li>
     *   <li><b>项目（403）</b>：归属会话存在但 projectId 对不上 → {@code project-mismatch}。</li>
     *   <li><b>对象（404）</b>：登记过、也属于你，但文件已经被保留期清掉了 → {@code media-not-found}。
     *       这一条必须查：只凭归属记录就签地址，会签出一个必然 404 的 URL，
     *       调用方拿到的是一张裂图，而不是一个能看懂的"已清理"。</li>
     * </ol>
     */
    public MediaDtos.MediaUrl reSign(String projectId, String key) {
        requireIssuedKey(key);

        String ownerSessionId = ownership.ownerOf(key);
        if (ownerSessionId == null) {
            throw new ApiException(404, "media-not-found",
                    "这个 key 没有归属记录，无法换签。请用 /snapshots 或 /observation 响应里给的 key，不要自己拼");
        }
        BrowserSessionEntity owner = repo.findById(ownerSessionId).orElse(null);
        if (owner == null) {
            // 归属记录指向一个已经不存在的会话：说明库里被人工清过。同样按"不存在"处理。
            throw new ApiException(404, "media-not-found", "对象已不存在或已被清理");
        }
        if (!owner.getProjectId().equals(projectId)) {
            throw new ApiException(403, "project-mismatch", "这个对象属于别的项目，不能换签");
        }
        if (store.read(key) == null) {
            throw new ApiException(404, "media-not-found", "对象不存在或已被保留期清理");
        }

        long expiresAt = Instant.now().getEpochSecond() + store.urlTtlSeconds();
        String url = store.url(key);
        log.info("M2 对象换签 key={} 会话={} 项目={} 到期={}", key, ownerSessionId, projectId, expiresAt);
        return new MediaDtos.MediaUrl(key, url, expiresAt);
    }

    private static void requireIssuedKey(String key) {
        if (key == null || key.isBlank()) {
            throw new ApiException(400, "invalid-argument", "key 不能为空");
        }
        if (!KEY_SHAPE.matcher(key).matches()) {
            // 含斜杠的典型后果：Spring 会把 /media/a/b/re-sign 匹配到这个路径变量上，
            // 然后存储层 resolve 失败返回 null，最后变成 404 —— 一个"格式错"被报成"不存在"，
            // 调用方会以为图丢了，其实是他自己把 key 拼错了。
            throw new ApiException(400, "invalid-argument",
                    "key 必须是单段（不含斜杠），且只能包含字母数字与 . _ -");
        }
        if (key.endsWith(MediaOwnership.SUFFIX)) {
            // 伴生对象是内部记账用的，不是用户资源。放过去的话，有人能拿它换签出一个
            // 里面只有 sessionId 的文本地址。
            throw new ApiException(400, "invalid-argument", "这不是可访问的对象 key");
        }
        for (String prefix : ISSUED_PREFIXES) {
            if (key.startsWith(prefix)) {
                return;
            }
        }
        throw new ApiException(400, "invalid-argument",
                "key 不是服务端签发的形状（应以 " + String.join(" / ", ISSUED_PREFIXES) + " 开头）");
    }
}
