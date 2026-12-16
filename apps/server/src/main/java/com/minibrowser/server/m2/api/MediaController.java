package com.minibrowser.server.m2.api;

import com.minibrowser.server.m2.service.MediaService;
import com.minibrowser.server.m2.storage.ObjectStore;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 本地对象存储的读取口子。**只在用本地实现时有人访问**：切到 MinIO 后
 * {@code Screenshot.url} 变成桶的预签名直连，这个路径就没人调了（留着不碍事）。
 *
 * <p>**为什么这个接口不需要 X-Project-Id**：预签名 URL 的本质就是"地址本身即凭证"，
 * 拿到地址的人不需要再证明自己是谁——MinIO 的预签名也是这样，浏览器 {@code <img src>}
 * 直接就能加载。要是这里再要求一个请求头，前端就得为每张图拼一次 fetch + blob，
 * 而契约里明明写的是一句 {@code url}。
 *
 * <p>**没有签名就没有授权，且不可续**：签名里绑定了 key 和过期时刻，改 key、改时间都会 403。
 * 过期了怎么办？契约已经写好了——重新观察，或调 {@code /snapshots}，拿一条新地址。
 *
 * <p><b>本类里唯一需要 {@code X-Project-Id} 的是 {@code /re-sign}</b>，这个不对称是刻意的：
 * 读对象时"地址本身即凭证"（有签名就说明是服务端签出去的），而换签是**再签一次**，
 * 服务端必须重新确认"你有资格要这个对象的地址"。不判项目的话，任何人捡到一个别人的 key
 * 就能无限续命——那和"地址永不过期"没有区别。
 */
@RestController
@RequestMapping("/api/media")
public class MediaController {

    private final ObjectStore store;
    private final MediaService media;

    public MediaController(ObjectStore store, MediaService media) {
        this.store = store;
        this.media = media;
    }

    /**
     * key 是**单段**的（如 {@code obs-s-1-<uuid>.jpg}），所以这里用普通 {@code @PathVariable} 就够。
     * 对象存储的 key 特意不含 {@code /}，就是为了让这个路径在契约里能写成规规矩矩的
     * {@code /media/{key}}，而不是一个含糊的"后面整段都算 key"——后者各家的客户端生成器
     * 支持程度不一样，M3 用错了只会看到 404，还以为是文件丢了。
     *
     * <p>**两个查询参数刻意声明成非必填**，然后在方法体里自己抛 403。
     * 写成 {@code @RequestParam long exp}（必填）看着更"严谨"，实际是个坑：
     * 缺参数会抛 {@code MissingServletRequestParameterException}，而
     * {@link ApiExceptionHandler} 有个 {@code @ExceptionHandler(Exception.class)} 兜底，
     * 于是"有人手敲了一个不带签名的地址"会变成 **500 internal + 一条 ERROR 堆栈**。
     * 那是调用方拼错 URL，不是服务坏了——500 会让监控报警，还会把真正的 500 淹掉。
     * 这类地址本来就该按"无效"处理：403 {@code media-url-invalid}，和签名错、过期同一个口径。
     */
    @GetMapping("/{key}")
    public ResponseEntity<byte[]> get(@PathVariable String key,
                                      @RequestParam(required = false) Long exp,
                                      @RequestParam(required = false) String sig) {
        if (exp == null || sig == null || sig.isEmpty()) {
            throw new ApiException(403, "media-url-invalid",
                    "对象地址缺少 exp / sig。它不是给人手敲的，请直接用响应里的 url 字段");
        }
        if (!store.verify(key, exp, sig)) {
            // 403 而不是 401：这不是"你没登录"，是"这个地址无效或已过期"。
            // 客户端看到 401 会去刷新 token 重试，而这里重试多少次都一样，必须重新观察。
            throw new ApiException(403, "media-url-invalid",
                    "对象地址无效或已过期。重新观察会话即可拿到新地址");
        }
        byte[] body = store.read(key);
        if (body == null) {
            // 成因（临时截图超期 / 录像超期 / 存证帧丢失 / key 形状不对）由 MediaService 判：
            // 前缀白名单和保留期配置都在那边，放这里会出现两份会各自漂移的口径。
            // 错误码仍是 media-not-found，变的只是给调用方的"下一步该做什么"。
            throw media.missingObject(key);
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(store.contentType(key)))
                // private：这是会话截图，不许任何中间缓存留存。
                // no-transform：别让代理"顺手"转码或压缩，字节必须原样。
                .header("Cache-Control", "private, max-age=" + store.urlTtlSeconds() + ", no-transform")
                .header("Content-Disposition", "inline")
                .body(body);
    }

    /**
     * 换签：给一个**已经存在**的对象再要一条 300 秒有效的新地址。
     *
     * <p>契约：{@code POST /media/{key}/re-sign}，tag 是 C4 产物，<b>实现归 M2</b>——
     * 签名密钥与对象 key 都在 M2 手里。
     *
     * <p>为什么这个接口返回 200 而不是 201：它没有创建任何东西，只是重算了一次签名。
     * 用 201 会让人以为多了一个对象，"过期了重调就行"这句话也就变得可疑了。
     *
     * <p>业务判断全在 {@link MediaService}，这里只做"取头 + 转发"，和 SessionController 一个规矩。
     */
    @PostMapping("/{key}/re-sign")
    public MediaDtos.MediaUrl reSign(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable String key) {
        return media.reSign(requireProject(projectId), key);
    }

    /**
     * 缺头返 403 而不是 400，与 SessionController 的口径一致：对客户端来说
     * "没资格"和"没带资格"是同一件事，而 400 会把他引去改请求体。
     */
    private static String requireProject(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            throw new ApiException(403, "project-mismatch",
                    "缺少 X-Project-Id 请求头。换签要判断对象归属，没有这个头无法判断");
        }
        return projectId;
    }
}
