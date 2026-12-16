package com.minibrowser.server.m2.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 把对象落到本机磁盘的一期实现。
 *
 * <p>**签名自己签**，不是多此一举：契约里 {@code Screenshot.url} 写的是"预签名 URL，5 分钟有效"。
 * 如果本地实现直接给 {@code /api/objects/obs/s-1/x.jpg} 这种裸路径，任何人拿到 URL 都能永久读，
 * 就变成了"永久公开地址"——和契约承诺的语义相反，而且 Week2 换 MinIO 那天，调用方会发现
 * "怎么突然要过期了"，行为不一致比没有签名更糟。所以这里用 HMAC 复刻了预签名的行为：
 * 地址带 {@code exp} 与 {@code sig}，过期或改 key 都会 403。
 *
 * <p>**key 必须由 M2 生成，不能来自请求**。{@link #read} 会做一次形状校验挡掉 {@code ../}，
 * 但真正的防线是"调用方根本传不进 key"——key 是 {@link #put} 的返回值，只在服务端内部流转。
 *
 * <p><b>24h 生命周期的兑现方式</b>：契约里 {@code Screenshot.key} 写着「24h 生命周期」，
 * 由 {@link com.minibrowser.server.m2.storage.ObjectStoreJanitor} 定时调用
 * {@link #cleanupOlderThan} 真正删除。这件事不能只写在契约里不落地——M3 的事件轨迹里
 * 存的就是 key，他们会按「24 小时后查不到」来设计回查逻辑。
 *
 * <p>切 MinIO 之后这个实现类整个不用了，清理换成桶的 lifecycle rule，语义一样。
 */
@Component
public class LocalFileObjectStore implements ObjectStore {

    private static final Logger log = LoggerFactory.getLogger(LocalFileObjectStore.class);

    /**
     * key 的合法形状。只允许 {@code [A-Za-z0-9._-]}，**不含斜杠**。
     *
     * <p>把 key 拍平成单段（{@code obs-s-1-<uuid>.jpg}）是有意的：契约里这个对象的读取路径
     * 是 {@code /media/{key}}，一个 path 变量只能吃一段路径。要是 key 里带 {@code /}，
     * 要么把契约写成一个含糊的"后面整段都算 key"，要么让客户端自己对 {@code /} 做转义——
     * 前者生成器支持不好，后者每个客户端都要记得编码。拍平之后两边都省事。
     *
     * <p>同时这也顺手挡掉了路径穿越：{@code ../} 里必然有斜杠和点，正则第一条就过不去。
     * UUID 生成出来的 key 不可能不合法，但 {@link #read} 的入参来自 HTTP 路径，
     * "内部生成的 key 一定干净"这种假设，在有人把 key 拼进 URL 那天就破了。
     */
    private static final Pattern KEY_SHAPE = Pattern.compile("^[A-Za-z0-9._-]+$");

    private final Path root;
    private final String publicBaseUrl;
    private final long urlTtlSeconds;
    private final byte[] secret;

    public LocalFileObjectStore(
            @Value("${app.m2.objectstore.root:./data/objects}") String root,
            @Value("${app.m2.objectstore.public-base-url:http://localhost:8080/api}") String publicBaseUrl,
            @Value("${app.m2.objectstore.url-ttl-seconds:300}") long urlTtlSeconds,
            @Value("${app.m2.objectstore.secret:dev-only-not-for-production}") String secret) {
        this.root = Paths.get(root).toAbsolutePath().normalize();
        this.publicBaseUrl = publicBaseUrl.endsWith("/")
                ? publicBaseUrl.substring(0, publicBaseUrl.length() - 1) : publicBaseUrl;
        this.urlTtlSeconds = urlTtlSeconds;
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        try {
            Files.createDirectories(this.root);
        } catch (IOException e) {
            // 建不出目录就别装能用了：早点炸比等到第一次截图时炸好查。
            throw new IllegalStateException("对象存储根目录无法创建: " + this.root, e);
        }
        log.info("M2 对象存储使用本地目录 {}，公开前缀 {}", this.root, this.publicBaseUrl);
    }

    @Override
    public String put(String prefix, byte[] data, String contentType) {
        return putAt(normalizePrefix(prefix) + "-" + UUID.randomUUID() + ext(contentType), data, contentType);
    }

    /**
     * 精确 key 写入。{@code key} 必须已经是合法形状——**不做 normalize**，因为
     * 录像帧的 key 是由 offsetMs 拼出来的，被"顺手洗一遍"就等于把时间轴洗掉了。
     * 形状不合法直接抛：这是 M2 自己生成的 key，不合法说明是代码 bug，
     * 静默改成 {@code misc} 只会让问题延后到"清单里的 key 全都读不出来"。
     */
    @Override
    public String putAt(String key, byte[] data, String contentType) {
        Path target = resolve(key);
        if (target == null) {
            throw new IllegalArgumentException("对象 key 形状非法: " + key);
        }
        try {
            Files.write(target, data, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
            return key;
        } catch (IOException e) {
            throw new IllegalStateException("写入对象失败: " + key, e);
        }
    }

    @Override
    public String url(String key) {
        return url(key, urlTtlSeconds);
    }

    @Override
    public String url(String key, long ttlSeconds) {
        long exp = Instant.now().getEpochSecond() + ttlSeconds;
        return publicBaseUrl + "/media/" + key + "?exp=" + exp + "&sig=" + sign(key, exp);
    }

    @Override
    public byte[] read(String key) {
        Path target = resolve(key);
        if (target == null) {
            return null;
        }
        try {
            return Files.readAllBytes(target);
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public boolean verify(String key, long expiresAt, String signature) {
        if (key == null || signature == null || signature.isEmpty()) {
            return false;
        }
        if (expiresAt < Instant.now().getEpochSecond()) {
            return false;
        }
        byte[] expected = sign(key, expiresAt).getBytes(StandardCharsets.UTF_8);
        byte[] actual = signature.getBytes(StandardCharsets.UTF_8);
        // 定长比较，别用 equals：equals 会在第一个不同字节就返回，
        // 逐字节的耗时差足以让人把签名一位一位试出来。
        return MessageDigest.isEqual(expected, actual);
    }

    @Override
    public String contentType(String key) {
        if (key.endsWith(".jpg") || key.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (key.endsWith(".png")) {
            return "image/png";
        }
        if (key.endsWith(".webm")) {
            return "video/webm";
        }
        if (key.endsWith(".json")) {
            // 录像清单（rec-<sid>-manifest.json）走这条。漏了它的话 /media/{key} 会按
            // application/octet-stream 返回，浏览器直接下载而不是解析——而清单本来就是给
            // 前端 fetch 解析用的，那一步失败看起来像"录像坏了"。
            return "application/json";
        }
        return "application/octet-stream";
    }

    @Override
    public int urlTtlSeconds() {
        // 超过 int 上限也没意义：契约里的字段就是 integer，而且谁会要 68 年的有效期。
        return (int) Math.min(Integer.MAX_VALUE, urlTtlSeconds);
    }

    /**
     * 按 mtime 扫目录，删掉过期的对象。
     *
     * <p>**为什么用 mtime 而不是 key 里的时间戳**：key 里本来就没写时间（只有 uuid），
     * 硬塞进去就得担心"谁改了生成规则、老 key 解析不出来"。mtime 是文件系统给的，
     * 不用维护、不会因为代码改动而失效。代价是 `cp -p`、`rsync -t` 这种保留时间戳的
     * 搬迁会把它带歪——但本实现就是单机落盘，没有搬迁这回事。
     *
     * <p>**为什么先收集再删，不是边遍历边删**：{@code Files.walk} 是懒加载的，
     * 在遍历过程中删除当前目录下的条目，不同文件系统的行为不一致（Linux 上通常没事，
     * 但这是"通常"）。先把要删的路径收齐再动手，行为是确定的。
     *
     * <p>**不跟随符号链接**：{@code Files.walk} 默认就不跟随。这一点很重要——
     * 万一 root 被人做成一个指向 `/` 的链接，跟随的话这个 janitor 会变成一台
     * 定时删系统的机器。
     */
    @Override
    public int cleanupOlderThan(Duration maxAge, Set<String> keepKeyPrefixes) {
        long cutoffMillis = Instant.now().minus(maxAge).toEpochMilli();
        // Duration.ZERO 语义是「全删」；严格 < 在文件 mtime 与 now 同一毫秒时会漏删，
        // 这是清理任务唯一需要特判的边界。
        boolean deleteAll = maxAge.isZero();
        List<Path> victims = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> {
                        try {
                            return deleteAll || Files.getLastModifiedTime(p).toMillis() < cutoffMillis;
                        } catch (IOException e) {
                            // 读不到 mtime 就当它是新的：宁可多留一个文件，也不要误删活着的对象
                            return false;
                        }
                    })
                    // 存证帧豁免：契约对它的承诺是"永久保留"。这一句是整个方法里唯一
                    // 一条"不删"的规则，删掉它不会报错、不会报警，只会在若干天后
                    // 让一份历史运行的证据静默消失。
                    .filter(p -> !kept(p.getFileName().toString(), keepKeyPrefixes))
                    .forEach(victims::add);
        } catch (IOException e) {
            log.warn("扫描对象目录失败，本轮不清理: {}", e.toString());
            return 0;
        }

        int deleted = 0;
        for (Path p : victims) {
            try {
                if (Files.deleteIfExists(p)) {
                    deleted++;
                }
            } catch (IOException e) {
                // 单个文件删不掉（被占用、权限）不该中断整轮——下次还会扫到它
                log.warn("删除过期对象失败 {}: {}", p.getFileName(), e.toString());
            }
        }
        return deleted;
    }

    /**
     * 按精确 key 删除单个对象，返回是否真的删掉了一个已存在的对象。
     *
     * <p>key 先过与 {@link #read}/{@link #putAt} 相同的 {@link #resolve} 校验：形状非法、
     * 为空或解析后逃出 root 一律返回 {@code false} 且不碰文件系统。删除失败（被占用、权限）
     * 只记 warn 并返回 {@code false}，不中断调用方的批量清理——下一轮还会再试。
     *
     * <p>{@code deleteIfExists} 只删这一个路径，符号链接被删的是链接本身而不是它指向的目标；
     * 不跟随链接、不递归目录。
     */
    @Override
    public boolean delete(String key) {
        Path target = resolve(key);
        if (target == null) {
            return false;
        }
        try {
            return Files.deleteIfExists(target);
        } catch (IOException e) {
            log.warn("删除对象失败 {}: {}", key, e.toString());
            return false;
        }
    }

    /**
     * 列对象目录。root 下是平铺的单段 key（见 {@link #KEY_SHAPE}），所以只扫一层，
     * 不用 {@code Files.walk}——那是给"以后真弄成目录树"留的，现在用不上。
     *
     * <p>{@code Files.list} 必须 try-with-resources：它返回的流持有一个目录句柄，
     * 不关的话在 Windows 上会把这个目录锁住，后面的 rename/delete 会莫名其妙失败。
     */
    @Override
    public List<String> list(String prefix) {
        String p = prefix == null ? "" : prefix;
        try (Stream<Path> files = Files.list(root)) {
            return files.filter(Files::isRegularFile)
                    .map(f -> f.getFileName().toString())
                    .filter(name -> name.startsWith(p))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            // 列不出来不是"没有对象"，是存储坏了。旧实现吞掉 IOException 返回空列表，
            // 调用方（录像收尾）于是把"目录读不了"当成"一帧都没有"，写出一份 0 帧的 READY 清单。
            // 与 putAt 一致：以运行时异常向调用方传播（ObjectStore.list 的约定）。
            log.error("列出对象前缀 {} 失败: {}", p, e.toString());
            throw new IllegalStateException("列出对象前缀失败: " + p, e);
        }
    }

    /** key 是否命中某个"永不删除"的前缀。key 是单段的，所以等价于字符串 startsWith。 */
    private static boolean kept(String fileName, Set<String> keepKeyPrefixes) {
        if (keepKeyPrefixes == null || keepKeyPrefixes.isEmpty()) {
            return false;
        }
        for (String prefix : keepKeyPrefixes) {
            if (prefix != null && !prefix.isEmpty() && fileName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * key → 绝对路径。形状不合法或解析后逃出 root 时返回 {@code null}。
     *
     * <p>两次校验都要有：正则挡住 {@code ..} 这类明显的东西，{@code startsWith(root)} 挡住正则
     * 没想到的写法（比如将来有人放宽正则）。只剩一道防线的时候，它总会在某次改正则时失效。
     */
    private Path resolve(String key) {
        if (key == null || !KEY_SHAPE.matcher(key).matches()) {
            return null;
        }
        Path p = root.resolve(key).normalize();
        // 必须排除 p 恰好等于 root 的退化情形：KEY_SHAPE 允许 "."，root.resolve(".").normalize()
        // 就是 root 自己——delete(".") 会把根目录本身删掉（空目录时直接成功），put/read 也会打在目录上。
        return p.startsWith(root) && !p.equals(root) ? p : null;
    }

    /**
     * 前缀 → key 的安全前缀。斜杠一律换成短横：key 必须单段，理由见 {@link #KEY_SHAPE}。
     */
    private static String normalizePrefix(String prefix) {
        String p = prefix == null ? "misc" : prefix.trim();
        p = p.replaceAll("^/+", "").replaceAll("/+$", "").replace('/', '-');
        if (p.isEmpty()) {
            p = "misc";
        }
        // 前缀也是 M2 自己传的，但同样过一遍形状校验：宁可退化成 misc，
        // 也不要因为某天传进来一个带 .. 的前缀，把文件写到仓库外面去。
        return KEY_SHAPE.matcher(p).matches() ? p : "misc";
    }

    private static String ext(String contentType) {
        if (contentType == null) {
            return "";
        }
        return switch (contentType) {
            case "image/jpeg" -> ".jpg";
            case "image/png" -> ".png";
            case "video/webm" -> ".webm";
            case "application/json" -> ".json";
            default -> "";
        };
    }

    private String sign(String key, long exp) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            byte[] digest = mac.doFinal((key + "\n" + exp).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("签发对象地址失败", e);
        }
    }
}
