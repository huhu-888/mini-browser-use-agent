package com.minibrowser.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.minibrowser.server.contract.model.RedeemStorageRefResponse;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.api.ServiceTokenVerifier;
import com.minibrowser.server.m2.service.StorageRefService;
import com.minibrowser.server.m2.storage.LocalFileObjectStore;
import com.minibrowser.server.m2.storage.ObjectStoreJanitor;
import com.minibrowser.server.m2.storage.ProfileCipherStore;
import com.minibrowser.server.m2.storage.StorageRefStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 守住「一次性 ref 换密文」这条链上的六个判断。
 *
 * <p>为什么值得单写一个类：这个接口的产出是**用户的登录态**。它出错的方式都很安静——
 * 重复兑换多返了一次密文、过期了还照发、形状校验松一点让人拿 ref 去猜，
 * 页面上全都看不出来，只有等到有人发现别人的淘宝购物车被动过才知道。
 *
 * <p>不用 {@code @SpringBootTest}：这里验的是判断顺序和错误码，起上下文只多两秒和一堆日志。
 * 对象存储用真的 {@link LocalFileObjectStore} 而不是 mock——key 形状那一条只有真写盘
 * 才会暴露（带斜杠的 key 在 mock 里永远"成功"）。
 */
class StorageRefRedeemTest {

    /** 服务令牌字面：契约定稿是 32 字节随机串的 base64url（43 字符）+ mbs_ 前缀，共 47 字符。 */
    private static final String SERVICE_TOKEN = "mbs_" + "a".repeat(43);

    private static final String PROFILE_ID = "prof_01HABC";
    private static final byte[] CIPHER = "aes-gcm-cipher-bytes".getBytes(StandardCharsets.UTF_8);

    /** 内存版 ref 存储。语义必须与 Redis 版逐条对齐：put 覆盖、claim 只能成功一次、get 拿内容。 */
    private static final class InMemoryRefStore implements StorageRefStore {

        private final Map<String, Payload> payloads = new HashMap<>();
        private final Set<String> claimed = new HashSet<>();

        @Override
        public void put(String ref, Payload payload) {
            payloads.put(ref, payload);
        }

        @Override
        public boolean claim(String ref) {
            return claimed.add(ref);
        }

        @Override
        public Payload get(String ref) {
            return payloads.get(ref);
        }

        void forget(String ref) {
            payloads.remove(ref);
        }
    }

    private static LocalFileObjectStore objectStore(Path root) {
        return new LocalFileObjectStore(root.toString(), "http://localhost:8080/api", 300, "test-secret");
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    // ---------------------------------------------------------------- 兑换主路径

    @Test
    @DisplayName("兑换成功：密文原样返回、sha256 现算、三个身份字段都对得上")
    void redeemReturnsCipher(@TempDir Path root) throws Exception {
        InMemoryRefStore refs = new InMemoryRefStore();
        ProfileCipherStore ciphers = new ProfileCipherStore(objectStore(root));
        StorageRefService service = new StorageRefService(refs, ciphers);

        ciphers.write(PROFILE_ID, 3, CIPHER);
        String ref = service.issue(PROFILE_ID, 3, 7);

        RedeemStorageRefResponse res = service.redeem(ref);

        assertThat(res.getProfileId()).isEqualTo(PROFILE_ID);
        assertThat(res.getProfileVersion()).isEqualTo(3L);
        assertThat(res.getKeyVersion()).isEqualTo(7);
        // base64 解回来必须逐字节等于落盘的那份：中途任何一次重新编码都会在这里红
        assertThat(Base64.getDecoder().decode(res.getStorageStateCipher())).isEqualTo(CIPHER);
        assertThat(res.getSha256()).isEqualTo(sha256(CIPHER));
        assertThat(res.getRedeemedAt()).isPositive();
    }

    @Test
    @DisplayName("第二次兑换一律 410 storage-ref-consumed，且不带任何密文字段")
    void secondRedeemIsRejected(@TempDir Path root) {
        InMemoryRefStore refs = new InMemoryRefStore();
        ProfileCipherStore ciphers = new ProfileCipherStore(objectStore(root));
        StorageRefService service = new StorageRefService(refs, ciphers);
        ciphers.write(PROFILE_ID, 1, CIPHER);
        String ref = service.issue(PROFILE_ID, 1, 1);

        service.redeem(ref);

        ApiException second = catchThrowableOfType(() -> service.redeem(ref), ApiException.class);
        assertThat(second.getStatus()).isEqualTo(410);
        assertThat(second.getCode()).isEqualTo("storage-ref-consumed");
        // 错误体里不能夹带密文——否则"拒绝"变成"换了个字段发给你"
        assertThat(second.toProblemBody().toString()).doesNotContain("cipher");
    }

    @Test
    @DisplayName("抢占是排他的：第一个 claim 拿到，后面的一律 false，且兑换只能成功一次")
    void claimIsExclusive(@TempDir Path root) {
        InMemoryRefStore refs = new InMemoryRefStore();
        StorageRefService service = new StorageRefService(refs, new ProfileCipherStore(objectStore(root)));
        String ref = service.issue(PROFILE_ID, 1, 1);

        // 模拟两个 worker 同时到达：抢占发生在读内容之前，所以第二个连密文都读不到
        assertThat(refs.claim(ref)).isTrue();
        assertThat(refs.claim(ref)).isFalse();

        // 已经被别人抢走的那条 ref，service 这一层也必须拒绝
        ApiException ex = catchThrowableOfType(() -> service.redeem(ref), ApiException.class);
        assertThat(ex.getCode()).isEqualTo("storage-ref-consumed");
    }

    // ---------------------------------------------------------------- 四种失败

    @Test
    @DisplayName("ref 内容过期（600s 到了或被清理）→ 410 storage-ref-expired")
    void expiredRef(@TempDir Path root) {
        InMemoryRefStore refs = new InMemoryRefStore();
        StorageRefService service = new StorageRefService(refs, new ProfileCipherStore(objectStore(root)));
        String ref = service.issue(PROFILE_ID, 1, 1);
        refs.forget(ref);

        ApiException ex = catchThrowableOfType(() -> service.redeem(ref), ApiException.class);
        assertThat(ex.getStatus()).isEqualTo(410);
        assertThat(ex.getCode()).isEqualTo("storage-ref-expired");
        // 过期 ref 必须**先读后抢占**：失败路径根本不能执行 claim，否则 Redis 里会留下
        // :used 占位，把一条从未被兑换过的 ref 标成 consumed（并发下还会误伤重新签发的同值 ref）。
        // 手工 claim 仍返回 true，说明 redeem 没有动过消费标记。
        assertThat(refs.claim(ref)).as("过期 ref 被 redeem 执行了 claim").isTrue();
    }

    @Test
    @DisplayName("从未签发过的 ref（形状合法但内容不存在）→ 410 storage-ref-expired，且不留下消费占位")
    void unknownRefIsNotClaimed(@TempDir Path root) {
        InMemoryRefStore refs = new InMemoryRefStore();
        StorageRefService service = new StorageRefService(refs, new ProfileCipherStore(objectStore(root)));
        String neverIssued = "srf_" + "0".repeat(32);

        ApiException ex = catchThrowableOfType(() -> service.redeem(neverIssued), ApiException.class);
        assertThat(ex.getStatus()).isEqualTo(410);
        assertThat(ex.getCode()).isEqualTo("storage-ref-expired");
        assertThat(refs.claim(neverIssued)).as("不存在的 ref 被 redeem 执行了 claim").isTrue();
    }

    @Test
    @DisplayName("ref 有效但密文对象没了 → 410 storage-ref-invalid，不是 expired")
    void cipherGone(@TempDir Path root) {
        InMemoryRefStore refs = new InMemoryRefStore();
        StorageRefService service = new StorageRefService(refs, new ProfileCipherStore(objectStore(root)));
        // 只签发不落盘：模拟"行上的版本指向一份不存在的密文"
        String ref = service.issue(PROFILE_ID, 9, 1);

        ApiException ex = catchThrowableOfType(() -> service.redeem(ref), ApiException.class);
        assertThat(ex.getStatus()).isEqualTo(410);
        assertThat(ex.getCode())
                .as("给 expired 会把人引向'ref 过期'，而真因是版本对错了或对象被删了")
                .isEqualTo("storage-ref-invalid");
    }

    @Test
    @DisplayName("ref 缺失或形状非法 → 400 storage-ref-invalid，且不碰 Redis")
    void badShape(@TempDir Path root) {
        InMemoryRefStore refs = new InMemoryRefStore();
        StorageRefService service = new StorageRefService(refs, new ProfileCipherStore(objectStore(root)));

        for (String bad : new String[]{null, "", "   ", "abc", "srf_XYZ", "srf_" + "f".repeat(31),
                "srf_" + "f".repeat(33), "prof_01HABC"}) {
            ApiException ex = catchThrowableOfType(() -> service.redeem(bad), ApiException.class);
            assertThat(ex.getStatus()).as("入参 [%s]", bad).isEqualTo(400);
            assertThat(ex.getCode()).as("入参 [%s]", bad).isEqualTo("storage-ref-invalid");
        }
    }

    @Test
    @DisplayName("签发出来的 ref 长度不超过契约的 64")
    void refFitsContractLimit(@TempDir Path root) {
        StorageRefService service =
                new StorageRefService(new InMemoryRefStore(), new ProfileCipherStore(objectStore(root)));
        // 契约 RedeemStorageRefRequest.storageRef 是 maxLength: 64；超了就是客户端按契约发不回来
        assertThat(service.issue(PROFILE_ID, 1, 1)).hasSizeLessThanOrEqualTo(64);
    }

    // ---------------------------------------------------------------- 落盘位置

    @Test
    @DisplayName("密文 key 是单段、不含斜杠、以 .enc 结尾，且只由 profileId 与版本号决定")
    void cipherKeyShape(@TempDir Path root) {
        ProfileCipherStore ciphers = new ProfileCipherStore(objectStore(root));
        String key = ciphers.keyOf(PROFILE_ID, 2);

        // 不带斜杠不是风格问题：LocalFileObjectStore.KEY_SHAPE 只允许 [A-Za-z0-9._-]，
        // 带斜杠的 key 会在 putAt 里直接抛 IllegalArgumentException
        assertThat(key).doesNotContain("/");
        assertThat(key).matches("^[A-Za-z0-9._-]+$");
        assertThat(key).startsWith(ProfileCipherStore.KEY_PREFIX).endsWith(".enc");
        // 同入参必得同 key——这是"重试不会产生两份对不上的密文"的前提
        assertThat(ciphers.keyOf(PROFILE_ID, 2)).isEqualTo(key);
        assertThat(ciphers.keyOf(PROFILE_ID, 3)).isNotEqualTo(key);
    }

    @Test
    @DisplayName("24h 临时档不误删 profile 密文：放 25 小时仍然读得出来")
    void janitorKeepsProfileCipherAtTempAge(@TempDir Path root) throws Exception {
        LocalFileObjectStore store = objectStore(root);
        ProfileCipherStore ciphers = new ProfileCipherStore(store);
        ObjectStoreJanitor janitor = new ObjectStoreJanitor(store, 24, 30);

        String key = ciphers.write(PROFILE_ID, 1, CIPHER);

        // 密文的寿命由 profile.retention_until 决定，不是临时截图的 24h：超过 24h 仍须可兑换。
        Files.setLastModifiedTime(root.resolve(key), FileTime.from(Instant.now().minus(Duration.ofHours(25))));
        janitor.purgeExpired();

        assertThat(ciphers.read(PROFILE_ID, 1))
                .as("登录态密文被当临时截图在 24h 档删掉了")
                .isEqualTo(CIPHER);
    }

    @Test
    @DisplayName("没有档案记录可查的孤儿 profile 密文，超过 30 天兜底期由清理器回收")
    void janitorPurgesOrphanProfileCipherAfterRetention(@TempDir Path root) throws Exception {
        LocalFileObjectStore store = objectStore(root);
        ProfileCipherStore ciphers = new ProfileCipherStore(store);
        ObjectStoreJanitor janitor = new ObjectStoreJanitor(store, 24, 30);

        String key = ciphers.write(PROFILE_ID, 1, CIPHER);

        // 旧实现把 profile- 当永久前缀，这里放 31 天也删不掉，retention_until 形同虚设。
        // 新策略：没有档案行可查的孤儿对象至少保留 30 天兜底期，到期由 janitor 回收。
        Files.setLastModifiedTime(root.resolve(key), FileTime.from(Instant.now().minus(Duration.ofDays(31))));
        janitor.purgeExpired();

        assertThat(store.read(key)).as("无主且超过 30 天兜底期的 profile 密文必须被回收").isNull();
        assertThat(ciphers.read(PROFILE_ID, 1)).isNull();
    }

    // ---------------------------------------------------------------- 服务令牌

    @Test
    @DisplayName("X-Service-Token：缺失、错误、用户 JWT 形状的串一律 401")
    void tokenRejects() {
        ServiceTokenVerifier verifier = new ServiceTokenVerifier(SERVICE_TOKEN);

        for (String bad : new String[]{null, "", "   ", "mbs_wrong", "Bearer " + SERVICE_TOKEN}) {
            ApiException ex = catchThrowableOfType(() -> verifier.verify(bad), ApiException.class);
            assertThat(ex.getStatus()).as("令牌 [%s]", bad).isEqualTo(401);
            assertThat(ex.getCode()).as("令牌 [%s]", bad).isEqualTo("unauthenticated");
        }
    }

    @Test
    @DisplayName("令牌正确时放行；首尾空白不敏感")
    void tokenAccepts() {
        ServiceTokenVerifier verifier = new ServiceTokenVerifier(SERVICE_TOKEN);
        verifier.verify(SERVICE_TOKEN);
        verifier.verify("  " + SERVICE_TOKEN + "\n");
    }

    @Test
    @DisplayName("SERVICE_TOKEN 没配 → 500 internal，不是 401")
    void tokenUnconfiguredIsDeploymentError() {
        ServiceTokenVerifier verifier = new ServiceTokenVerifier("");

        ApiException ex = catchThrowableOfType(() -> verifier.verify(SERVICE_TOKEN), ApiException.class);
        assertThat(ex.getStatus())
                .as("返 401 会让运维去查 worker 的令牌，而漏配环境变量的是 server 这一侧")
                .isEqualTo(500);
        assertThat(ex.getCode()).isEqualTo("internal");
    }
}
