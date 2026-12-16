package com.minibrowser.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.minibrowser.server.m2.storage.LocalFileObjectStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 守住对象存储的"地址即凭证"这一条。
 *
 * <p>为什么这几个用例值钱：这些行为在浏览器里**看不出来**——签名错了、过期了、
 * key 带 {@code ../} 了，页面上都只是一张裂图或一个 403，没人会去翻日志。
 * 而这几个判断是本项目唯一一处"不靠 JWT、不靠 X-Project-Id"的授权，
 * 写松了一行正则就等于把所有人的截图挂在公网上。
 *
 * <p>不用 {@code @SpringBootTest}：这里没有容器、没有数据库，纯对象行为，
 * 起整个上下文只会把一个 5 毫秒的用例拖成 5 秒。
 */
class ObjectStoreTest {

    private static LocalFileObjectStore store(Path root) {
        return new LocalFileObjectStore(root.toString(), "http://localhost:8080/api", 300, "test-secret");
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("存进去能读回来，key 是单段且不含斜杠")
    void putThenRead(@TempDir Path root) {
        LocalFileObjectStore s = store(root);
        String key = s.put("obs/s-1", bytes("jpeg-bytes"), "image/jpeg");

        assertThat(key).startsWith("obs-s-1-").endsWith(".jpg");
        // 这条断言是契约级的：路径写成 /media/{key}，一个 path 变量只吃一段，
        // key 里一旦出现斜杠，MediaController 那边就永远 404。
        assertThat(key).doesNotContain("/");
        assertThat(s.read(key)).isEqualTo(bytes("jpeg-bytes"));
        assertThat(s.contentType(key)).isEqualTo("image/jpeg");
    }

    @Test
    @DisplayName("签名正确且未过期时放行")
    void verifyOk(@TempDir Path root) {
        LocalFileObjectStore s = store(root);
        String key = s.put("obs", bytes("x"), "image/jpeg");
        String url = s.url(key);

        long exp = Long.parseLong(url.substring(url.indexOf("exp=") + 4, url.indexOf("&sig=")));
        String sig = url.substring(url.indexOf("sig=") + 4);
        assertThat(s.verify(key, exp, sig)).isTrue();
    }

    @Test
    @DisplayName("改 key / 改 exp / 改 sig 都验不过")
    void verifyRejectsTamper(@TempDir Path root) {
        LocalFileObjectStore s = store(root);
        String key = s.put("obs", bytes("x"), "image/jpeg");
        String url = s.url(key);
        long exp = Long.parseLong(url.substring(url.indexOf("exp=") + 4, url.indexOf("&sig=")));
        String sig = url.substring(url.indexOf("sig=") + 4);

        assertThat(s.verify(key + "x", exp, sig)).as("换 key 必须失效").isFalse();
        assertThat(s.verify(key, exp + 1, sig)).as("改过期时间必须失效").isFalse();
        assertThat(s.verify(key, exp, sig.substring(0, sig.length() - 1)))
                .as("签名少一位必须失效").isFalse();
        assertThat(s.verify(key, exp, "")).isFalse();
    }

    @Test
    @DisplayName("签名对但时间已过的地址也要拒绝")
    void verifyRejectsExpired(@TempDir Path root) {
        String key = "obs-x.jpg";

        // 用 TTL = -1 造一条"签名完全正确、但 exp 已经过去"的地址。
        // 这是最容易漏的一种：只校验签名不校验时间，图就变成永久可读，
        // 而任何测试都不会报错——因为签名确实是好的。
        LocalFileObjectStore expiredStore =
                new LocalFileObjectStore(root.toString(), "http://localhost:8080/api", -1, "test-secret");
        String url = expiredStore.url(key);
        long exp = Long.parseLong(url.substring(url.indexOf("exp=") + 4, url.indexOf("&sig=")));
        String sig = url.substring(url.indexOf("sig=") + 4);

        assertThat(exp).isLessThan(Instant.now().getEpochSecond());

        // 换一个 TTL 正常的 store（同一个 secret）来验：签名公式与 TTL 无关，
        // 它照样返回 false，说明拦下它的是时间，不是签名。
        assertThat(store(root).verify(key, exp, sig)).isFalse();
    }

    @Test
    @DisplayName("路径穿越的 key 读不出来")
    void readRejectsTraversal(@TempDir Path root) {
        LocalFileObjectStore s = store(root);
        assertThat(s.read("../../etc/passwd")).isNull();
        assertThat(s.read("obs/../../x.jpg")).isNull();
        assertThat(s.read("a/../../b")).isNull();
    }

    @Test
    @DisplayName("清理只删超期的，活着的对象一个不动")
    void cleanupOnlyDeletesExpired(@TempDir Path root) throws Exception {
        LocalFileObjectStore s = store(root);
        String oldKey = s.put("obs", bytes("old"), "image/jpeg");
        String freshKey = s.put("obs", bytes("fresh"), "image/jpeg");

        // 把其中一个的 mtime 拨到 25 小时前。直接改 mtime 而不是等——真实时间没法在
        // 单元测试里快进，而"删除是否严格按时间边界"正是这条逻辑唯一值得测的地方。
        Path oldFile = root.resolve(oldKey);
        Files.setLastModifiedTime(oldFile,
                FileTime.from(Instant.now().minus(Duration.ofHours(25))));

        int deleted = s.cleanupOlderThan(Duration.ofHours(24));

        assertThat(deleted).isEqualTo(1);
        assertThat(s.read(oldKey)).as("超过 24h 的必须删掉").isNull();
        assertThat(s.read(freshKey)).as("没超期的绝不能动").isEqualTo(bytes("fresh"));
    }

    @Test
    @DisplayName("存证帧永不被清理：snap- 前缀的对象哪怕放一年也要留着")
    void cleanupKeepsPermanentPrefix(@TempDir Path root) throws Exception {
        LocalFileObjectStore s = store(root);
        String tempKey = s.put("obs/s-1", bytes("temp"), "image/jpeg");
        String snapKey = s.put("snap/s-1/step-7", bytes("evidence"), "image/jpeg");

        Instant longAgo = Instant.now().minus(Duration.ofDays(365));
        Files.setLastModifiedTime(root.resolve(tempKey), FileTime.from(longAgo));
        Files.setLastModifiedTime(root.resolve(snapKey), FileTime.from(longAgo));

        // 不传豁免前缀时两个都删 —— 这是"便捷重载"的真实语义，也是为什么生产路径
        // 必须传豁免：契约对 Screenshot.key 承诺 24h，对存证帧承诺的是永久。
        assertThat(s.cleanupOlderThan(Duration.ofHours(24), java.util.Set.of())).isEqualTo(2);

        String temp2 = s.put("obs/s-1", bytes("temp2"), "image/jpeg");
        String snap2 = s.put("snap/s-1/step-8", bytes("evidence2"), "image/jpeg");
        Files.setLastModifiedTime(root.resolve(temp2), FileTime.from(longAgo));
        Files.setLastModifiedTime(root.resolve(snap2), FileTime.from(longAgo));

        assertThat(snap2).startsWith("snap-");
        assertThat(s.cleanupOlderThan(Duration.ofHours(24), java.util.Set.of("snap-")))
                .as("只该删掉临时那张")
                .isEqualTo(1);
        assertThat(s.read(snap2)).as("存证帧不能被清理掉").isEqualTo(bytes("evidence2"));
        assertThat(s.read(temp2)).isNull();
    }

    @Test
    @DisplayName("清理是幂等的：没东西可删时返回 0，不抛异常")
    void cleanupIsIdempotent(@TempDir Path root) {
        LocalFileObjectStore s = store(root);
        s.put("obs", bytes("x"), "image/jpeg");

        assertThat(s.cleanupOlderThan(Duration.ofHours(24))).isZero();
        // 连跑两次，第二次同样安静——定时任务里任何一次抛异常都会变成一条噪音日志
        assertThat(s.cleanupOlderThan(Duration.ofHours(24))).isZero();
        // 边界：0 秒保留期等于"全删"，语义要成立
        assertThat(s.cleanupOlderThan(Duration.ZERO)).isEqualTo(1);
    }

    @Test
    @DisplayName("录像对象活过 24h 那一档，但要死在 30 天那一档")
    void janitorKeepsRecordingForThirtyDays(@TempDir Path root) throws Exception {
        LocalFileObjectStore s = store(root);
        com.minibrowser.server.m2.storage.ObjectStoreJanitor janitor =
                new com.minibrowser.server.m2.storage.ObjectStoreJanitor(s, 24, 30);

        String screenshot = s.put("obs/s-1", bytes("tmp"), "image/jpeg");
        String frame = s.putAt("recf-s-1-000000500.jpg", bytes("frame"), "image/jpeg");
        String manifest = s.putAt("rec-s-1-manifest.json", bytes("{}"), "application/json");
        String evidence = s.put("snap/s-1/step-1", bytes("proof"), "image/jpeg");

        // 25 小时前：临时截图该没了，录像和存证必须还在
        Instant yesterdayAndHour = Instant.now().minus(Duration.ofHours(25));
        for (String key : new String[]{screenshot, frame, manifest, evidence}) {
            Files.setLastModifiedTime(root.resolve(key), FileTime.from(yesterdayAndHour));
        }
        janitor.purgeExpired();

        assertThat(s.read(screenshot)).as("临时截图超过 24h 该被清掉").isNull();
        assertThat(s.read(frame)).as("录像帧必须活过 24h——契约承诺的是 30 天").isEqualTo(bytes("frame"));
        assertThat(s.read(manifest)).as("清单同理，少一份清单整条录像就读不出来").isEqualTo(bytes("{}"));
        assertThat(s.read(evidence)).as("存证帧永久保留").isEqualTo(bytes("proof"));

        // 31 天前：录像也要清掉，存证仍然在
        Instant overAMonth = Instant.now().minus(Duration.ofDays(31));
        for (String key : new String[]{frame, manifest, evidence}) {
            Files.setLastModifiedTime(root.resolve(key), FileTime.from(overAMonth));
        }
        janitor.purgeExpired();

        assertThat(s.read(frame)).as("过了 30 天留存期该被清掉").isNull();
        assertThat(s.read(manifest)).isNull();
        assertThat(s.read(evidence)).as("存证帧放多久都不能删").isEqualTo(bytes("proof"));
    }

    @Test
    @DisplayName("list 按前缀列对象，且只列自己前缀下的")
    void listFiltersByPrefix(@TempDir Path root) {
        LocalFileObjectStore s = store(root);
        s.putAt("recf-s-1-000000500.jpg", bytes("a"), "image/jpeg");
        s.putAt("recf-s-1-000001000.jpg", bytes("b"), "image/jpeg");
        s.putAt("recf-s-2-000000000.jpg", bytes("c"), "image/jpeg");
        s.putAt("rec-s-1-manifest.json", bytes("{}"), "application/json");

        assertThat(s.list("recf-s-1-"))
                .containsExactly("recf-s-1-000000500.jpg", "recf-s-1-000001000.jpg");
        assertThat(s.list("recf-s-1-")).as("字典序必须等于时间序，否则重建清单要额外排序")
                .isSorted();
        assertThat(s.list("nothing-here-")).isEmpty();
    }

    @Test
    @DisplayName("存储不可读时 list 抛运行时异常，不能吞掉 IOException 返回空列表")
    void listPropagatesWhenRootIsUnreadable(@TempDir Path root) throws Exception {
        LocalFileObjectStore s = store(root);
        // 根目录被删（空目录可直接删）：前缀下"没有对象"和"目录根本读不了"是两回事。
        // 旧实现吞掉 IOException 返回空列表，录像收尾会把 0 帧固化成 READY 清单。
        Files.delete(root);

        org.assertj.core.api.ThrowableAssert.ThrowingCallable call = () -> s.list("recf-s-1-");
        org.assertj.core.api.Assertions.assertThatThrownBy(call)
                .as("list 失败必须是运行时存储异常，且带上可排查的前缀信息")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("recf-s-1-")
                .hasCauseInstanceOf(java.io.IOException.class);
    }

    @Test
    @DisplayName("清单地址可以指定有效期，且验签不受 TTL 影响")
    void urlWithExplicitTtl(@TempDir Path root) {
        LocalFileObjectStore s = store(root);
        String key = s.putAt("rec-s-1-manifest.json", bytes("{}"), "application/json");

        String url = s.url(key, 3600);
        long exp = Long.parseLong(url.substring(url.indexOf("exp=") + 4, url.indexOf("&sig=")));
        String sig = url.substring(url.indexOf("sig=") + 4);

        assertThat(exp - Instant.now().getEpochSecond()).isBetween(3590L, 3610L);
        assertThat(s.verify(key, exp, sig)).isTrue();
        assertThat(s.contentType(key)).as("清单必须是 application/json，否则浏览器只会下载不会解析")
                .isEqualTo("application/json");
    }

    @Test
    @DisplayName("delete 按精确 key 只删一个对象，重复删返回 false")
    void deleteRemovesOnlyExactKey(@TempDir Path root) throws Exception {
        LocalFileObjectStore s = store(root);
        String keep = s.put("obs/s-1", bytes("keep"), "image/jpeg");
        String gone = s.putAt("profile-p1-v1.enc", bytes("cipher"), "application/octet-stream");

        assertThat(s.delete(gone)).as("首次删除必须真的删掉对象").isTrue();
        assertThat(s.read(gone)).isNull();
        assertThat(Files.exists(root.resolve(gone))).as("磁盘上的文件也必须真的没了").isFalse();
        assertThat(s.read(keep)).as("只删指定 key，邻近对象一个不动").isEqualTo(bytes("keep"));
        assertThat(s.delete(gone)).as("幂等：已删除/不存在的 key 返回 false 而不是抛异常").isFalse();
        assertThat(s.delete("never-existed.enc")).isFalse();
    }

    @Test
    @DisplayName("delete 拒绝空 key、非法形状与路径穿越，也不碰根目录本身")
    void deleteRejectsInvalidKeysAndTraversal(@TempDir Path root) throws Exception {
        LocalFileObjectStore s = store(root);
        Path outside = root.getParent().resolve("outside-" + System.nanoTime() + ".txt");
        Files.write(outside, bytes("outside"));
        Path nested = Files.createDirectories(root.resolve("sub"));
        String inside = s.put("obs", bytes("inside"), "image/jpeg");
        try {
            for (String bad : new String[]{null, "", ".", "..", "../outside.txt", "obs/../../x.jpg",
                    "a/../../b", "sub/x", "sub\\x", "bad key", "bad:key"}) {
                assertThat(s.delete(bad)).as("非法 key 必须拒绝且返回 false: " + bad).isFalse();
            }
            assertThat(Files.isDirectory(root)).as("delete(\".\") 绝不能把根目录本身删掉").isTrue();
            assertThat(Files.exists(outside)).as("绝不能越界删掉 root 之外的文件").isTrue();
            assertThat(Files.isDirectory(nested)).as("带斜杠的 key 不得落到子目录").isTrue();
            assertThat(s.read(inside)).isEqualTo(bytes("inside"));
            assertThat(s.list("obs-")).as("拒绝之后目录里还是只有原来那个对象").containsExactly(inside);
        } finally {
            Files.deleteIfExists(outside);
        }
    }
}
