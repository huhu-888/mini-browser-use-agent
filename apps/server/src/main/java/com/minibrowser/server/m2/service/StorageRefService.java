package com.minibrowser.server.m2.service;

import com.minibrowser.server.contract.model.RedeemStorageRefResponse;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.storage.ProfileCipherStore;
import com.minibrowser.server.m2.storage.StorageRefStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 一次性 {@code storageRef} 的签发与兑换。
 *
 * <p><b>这个类解决的是什么问题</b>：worker 要拿用户登录态去起浏览器，但它不能直接读对象存储
 * （那等于把桶的凭据发给每个容器）。所以会话创建时 M2 给 worker 一张一次性的 ref，
 * worker 用它换一次密文。ref 泄漏的损失上限是"一次、600 秒内、一份密文"，
 * 而桶凭据泄漏的损失上限是"全部密文"。
 *
 * <p><b>契约里这个接口的鉴权是 {@code serviceAuth}，不是用户 JWT</b>：worker 手里没有用户
 * 的 token，也不该有。所以走 {@code X-Service-Token}，且**不读 {@code X-Project-Id}**——
 * 归属由 ref 自身绑定，令牌只回答"你是不是内部服务"。
 *
 * <p><b>sha256 为什么不落库</b>：写的时候落一个、读的时候再算一个，就成了两个来源，
 * 而它们只在"对象被替换过"时才会不一致——那时候正是最需要它可信的时候。所以只在兑换这一个
 * 时刻、对真正读出来的字节现算一次。worker 用它校验解密前的字节完整性，M6 的写入校验
 * 用的是请求里带的那份，两者天然对得上。
 */
@Service
public class StorageRefService {

    private static final Logger log = LoggerFactory.getLogger(StorageRefService.class);

    /**
     * ref 的合法形状。契约只约束了 {@code maxLength: 64}，没定格式，所以这里定死自己的：
     * {@code srf_} + 32 位小写 hex，共 36 字符。
     *
     * <p>为什么要校验形状而不是"查不到就当过期"：形状校验能在碰 Redis 之前就挡掉乱猜的请求。
     * 更实际的原因是——{@code storageRef} 是唯一能换出密文的凭据，让它可枚举、可暴力试，
     * 就是把 600 秒的窗口开放给所有人扫。
     */
    private static final Pattern REF_SHAPE = Pattern.compile("^srf_[0-9a-f]{32}$");

    /** 契约 {@code RedeemStorageRefRequest.storageRef.maxLength}。 */
    private static final int MAX_REF_LENGTH = 64;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final StorageRefStore store;
    private final ProfileCipherStore cipherStore;

    public StorageRefService(StorageRefStore store, ProfileCipherStore cipherStore) {
        this.store = store;
        this.cipherStore = cipherStore;
    }

    /**
     * 签发一条 ref，600 秒内可兑换一次。
     *
     * <p><b>当前生产代码零调用</b>——原来的注释说「调用方是会话创建与 {@code POST /profiles/load}」，
     * 这句是错的：{@code POST /sessions} 带 profileRef 时走的是 C5 的
     * {@code ProfileStorageService.load()}，ref 由 C5 自己的 {@code issueRef()} 签发；
     * {@code POST /profiles/load} 同样走 {@code issueRef()}。两套实现落在同一个 Redis 键空间
     * （{@code m2:ref:<ref>}）、同一份 JSON 结构（{@code profileId} / {@code profileVersion} /
     * {@code keyVersion}）、同一个 600s TTL 和 {@code :used} 消费标记上，所以 worker 兑换时
     * 不需要区分签发方。
     *
     * <p>本方法目前只被测试使用（{@code StorageRefRedeemTest}），保留它的意义是：M2 不接 C5
     * 也能自闭环跑通「签发 → 兑换」这条链路，不必为了跑测试去起一整套 C5。真要拿它替代 C5 的
     * {@code issueRef()} 之前，先确认两边的 TTL 与消费标记语义仍然一致。
     *
     * <p>签发不校验 profile 是否存在——那是调用方在写 ref 之前
     * 就该做完的事；这里再查一次库只会把"档案刚被删"和"ref 过期"混成同一个错误码。
     */
    public String issue(String profileId, long profileVersion, int keyVersion) {
        String ref = "srf_" + HexFormat.of().formatHex(randomBytes());
        store.put(ref, new StorageRefStore.Payload(profileId, profileVersion, keyVersion));
        log.debug("签发 storageRef {} -> {} v{}", ref, profileId, profileVersion);
        return ref;
    }

    /**
     * 兑换密文。**只能成功一次**，第二次无论并发与否都是 410 {@code storage-ref-consumed}。
     *
     * <p>四步的顺序是刻意的，每一步对应契约里一个不同的错误码：
     * <ol>
     *   <li>形状非法 → 400 {@code storage-ref-invalid}（不碰 Redis，挡乱猜）；</li>
     *   <li>内容没了 → 410 {@code storage-ref-expired}（600 秒到期或被清理）；**先读再抢占**：
     *       过期/不存在的 ref 根本不执行 claim，不白白消耗一次抢占位；</li>
     *   <li>抢占失败 → 410 {@code storage-ref-consumed}（读到内容后再原子 claim；
     *       {@code SET NX} 保证并发下只有一个请求能成功，其余一律 consumed）；</li>
     *   <li>密文对象没了 → 410 {@code storage-ref-invalid}（ref 有效但指向的东西不在了，
     *       这种只能是人删了对象或版本号对错了，给 expired 会把人引向错误方向）。</li>
     * </ol>
     *
     * <p>先把 payload 读出来再 claim，会不会让并发两个请求都读到密文？不会"都给"——
     * claim 是原子 {@code SET NX}，只有一个请求返回 true 并继续读密文/返回响应；
     * 另一个请求在 claim 处就抛 consumed。读 payload 本身只是取 profileId/version/keyVersion
     * （不含登录态明文），不构成一次性凭据的泄露。
     *
     * <p>不做"兑换成功就删对象"：密文是档案的当前版本，可能被多次会话使用；
     * 一次性的是 ref，不是密文本身。
     */
    public RedeemStorageRefResponse redeem(String rawRef) {
        String ref = normalize(rawRef);

        // 先读：过期或不存在时直接 410 expired，**不得 claim**（claim 会留下
        // SETNX 占位，把本就不存在的 ref 标成 "consumed"，语义上张冠李戴）。
        StorageRefStore.Payload payload = store.get(ref);
        if (payload == null) {
            throw new ApiException(410, "storage-ref-expired",
                    "storageRef 已超过 " + StorageRefStore.TTL_SECONDS + " 秒有效期，或已经被清理");
        }

        // 再原子抢占：SET NX 是唯一裁决点，并发兑换只有一个请求能继续往下走。
        if (!store.claim(ref)) {
            throw new ApiException(410, "storage-ref-consumed",
                    "这条 storageRef 已经被兑换过。一次性凭据不能重复兑换，需要新的请重新创建会话或重新加载档案");
        }

        byte[] cipher = cipherStore.read(payload.profileId(), payload.profileVersion());
        if (cipher == null) {
            log.warn("storageRef {} 指向的密文不存在: {} v{}",
                    ref, payload.profileId(), payload.profileVersion());
            throw new ApiException(410, "storage-ref-invalid",
                    "storageRef 指向的密文对象不存在，档案版本可能已被删除或替换");
        }

        // 明文永不出这个进程：这里只搬字节，不解密，不解析，不落日志
        RedeemStorageRefResponse response = new RedeemStorageRefResponse();
        response.setProfileId(payload.profileId());
        response.setProfileVersion(payload.profileVersion());
        response.setKeyVersion(payload.keyVersion());
        response.setStorageStateCipher(Base64.getEncoder().encodeToString(cipher));
        response.setSha256(sha256Hex(cipher));
        response.setRedeemedAt(System.currentTimeMillis());
        return response;
    }

    /** 校验形状并去掉首尾空白。契约要求 ref **只放 body**、不得进 URL/query，所以这里不做 URL 解码。 */
    private static String normalize(String rawRef) {
        if (rawRef == null || rawRef.isBlank()) {
            throw new ApiException(400, "storage-ref-invalid", "storageRef 不能为空，且只放在请求体里");
        }
        String ref = rawRef.trim();
        if (ref.length() > MAX_REF_LENGTH) {
            throw new ApiException(400, "storage-ref-invalid",
                    "storageRef 长度 " + ref.length() + " 超过契约上限 " + MAX_REF_LENGTH);
        }
        if (!REF_SHAPE.matcher(ref).matches()) {
            throw new ApiException(400, "storage-ref-invalid",
                    "storageRef 形状非法。本服务签发的 ref 形如 srf_ 加 32 位小写十六进制");
        }
        return ref;
    }

    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 必须提供的算法，走到这里说明 JRE 被裁剪过
            throw new IllegalStateException("JRE 缺少 SHA-256", e);
        }
    }

    private static byte[] randomBytes() {
        byte[] buf = new byte[16];
        RANDOM.nextBytes(buf);
        return buf;
    }
}
