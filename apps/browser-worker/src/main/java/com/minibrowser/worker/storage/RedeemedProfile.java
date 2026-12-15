package com.minibrowser.worker.storage;

import java.util.Arrays;
import java.util.Objects;

/**
 * 一次成功兑换的结果：登录态密文 + 它的身份与完整性凭据。
 *
 * <p><b>密文是"密文"，不是明文</b>：契约 {@code RedeemStorageRefResponse.storageStateCipher}
 * 只承诺"加密后的字节原样返回"，解密所需的密钥不在这个响应里，也不在 worker 的环境变量里
 * （契约口径：明文永不出 C5 边界）。所以本对象在解密方案落地之前，
 * <b>只能用来验证"拿得到、拿得对"，不能直接喂给 Playwright 的 {@code setStorageState}</b>。
 *
 * <p><b>为什么把 sha256 一并留在对象上，而不是校验完就丢</b>：这个值来自服务端对
 * 真正读出来的字节现算的一次摘要（{@code StorageRefService.redeem} 里刻意没有落库，
 * 因为"写时落一份、读时算一份"会成为两个只在对不上时才暴露的来源）。
 * 保留它，后续若把密文缓存到磁盘，就能在下次读取时判断缓存有没有被外力改过。
 *
 * @param profileId     档案 ID，形如 {@code prof_xxx}
 * @param profileVersion 档案版本，从 1 开始
 * @param cipher        密文字节（已从响应里的 Base64 解码，尚未解密）
 * @param keyVersion    密钥版本号，决定将来用哪把密钥解密
 * @param sha256Hex     对 {@code cipher} 现算的 SHA-256 十六进制，已与服务端响应比对通过
 * @param redeemedAt    服务端完成兑换的毫秒时间戳（不是 worker 收到响应的时间）
 */
public record RedeemedProfile(
        String profileId,
        long profileVersion,
        byte[] cipher,
        int keyVersion,
        String sha256Hex,
        long redeemedAt) {

    /**
     * 不输出密文本身。
     *
     * <p>record 默认的 {@code toString} 会把 {@code byte[]} 打成 {@code [B@1a2b3c}——
     * 那个东西对排查毫无用处，但哪天有人把它换成 {@code Arrays.toString} 或直接
     * {@code new String(cipher)}，密文就进了日志。<b>这里先堵死这条路</b>：
     * 只给长度和摘要前 8 位，够定位是哪一份，不够还原任何东西。
     */
    @Override
    public String toString() {
        return "RedeemedProfile[profileId=" + profileId
                + ", profileVersion=" + profileVersion
                + ", cipherBytes=" + (cipher == null ? 0 : cipher.length)
                + ", keyVersion=" + keyVersion
                + ", sha256=" + (sha256Hex == null ? "null" : sha256Hex.substring(0, Math.min(8, sha256Hex.length())))
                + ", redeemedAt=" + redeemedAt + "]";
    }

    /**
     * 密文按内容比较，而不是按引用。
     *
     * <p>record 自动生成的 {@code equals} 对数组用的是引用比较，两个字节完全相同但
     * 不是同一个对象的实例会被判为不等——这在测试里会变成非常难查的假阴性。
     */
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof RedeemedProfile that)) {
            return false;
        }
        return profileVersion == that.profileVersion
                && keyVersion == that.keyVersion
                && redeemedAt == that.redeemedAt
                && Objects.equals(profileId, that.profileId)
                && Objects.equals(sha256Hex, that.sha256Hex)
                && Arrays.equals(cipher, that.cipher);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(profileId, profileVersion, keyVersion, sha256Hex, redeemedAt);
        return 31 * result + Arrays.hashCode(cipher);
    }
}
