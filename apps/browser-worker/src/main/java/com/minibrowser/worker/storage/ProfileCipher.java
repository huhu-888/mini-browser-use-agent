package com.minibrowser.worker.storage;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 登录态密文的 AES-GCM 加解密。<b>加密和解密都在 worker 这一侧。</b>
 *
 * <p><b>为什么密钥归 worker、而不是 C5</b>：整条链上只有 worker 手里有明文——它就是那个
 * 浏览器，{@code storageState} 是它从 Playwright 里读出来的。C5 收到的是密文、存的是密文、
 * 换签吐出来的还是密文，它<b>从来不需要明文，也从不产生明文</b>。所以契约那句
 * "明文永不出服务边界"描述的是事实，而不是一条需要靠"把解密放在 worker"去规避的禁令：
 * 明文本来就没进过 C5。
 *
 * <p>反过来把解密放到 server 才是真的破坏边界：要往契约里加一个明文字段、要让明文在
 * Spring 进程的堆里待一会儿、还要让它多过一次 HTTP。三条都是净损失。
 *
 * <p><b>落库格式（本类自己定的，契约只承诺"是 AES-GCM 密文（base64）"）</b>：
 * <pre>
 *   bytes = nonce(12) || ciphertext || tag(16)
 * </pre>
 * 契约没规定 nonce 放哪，所以这里定死自己的形状：前置 12 字节 nonce，其余是
 * {@code Cipher.doFinal} 的原样输出（Java 的 GCM 会把 16 字节认证标签附在密文尾部）。
 * 读取时先按前 12 字节取 nonce，剩下的整块交给 GCM——不需要额外的长度字段，
 * 因为标签长度固定是 128 位。
 *
 * <p><b>AAD 绑定 profileId（安全修复）</b>：加密/解密时把
 * {@code "minibrowser-profile-v1:" + profileId} 的 UTF-8 字节作为 GCM 关联数据
 * （{@code Cipher.updateAAD}）。密文因此被绑死到具体档案：把 profile A 的密文搬到
 * profile B 下面解密会认证失败（{@code TAG_MISMATCH}），而不会悄悄恢复出 A 的登录态。
 * 这是有意为之的格式变更：<b>旧格式（无 AAD）的密文不再兼容</b>，需要按新格式重新写入。
 */
@Component
public class ProfileCipher {

    private static final Logger log = LoggerFactory.getLogger(ProfileCipher.class);

    /**
     * GCM 的 nonce 长度。12 字节是 NIST SP 800-38D 推荐的尺寸：既够短（密文只多 12 字节），
     * 又落在 GCM 不额外做 GHASH 派生、性能最好的那一档。
     */
    private static final int NONCE_BYTES = 12;

    /** GCM 认证标签位数。契约的密文形状由本类定义，所以这里改了等于换格式，必须同步改注释。 */
    private static final int TAG_BITS = 128;

    /** AES-256 的密钥长度。短于 32 字节的密钥在 AES-256 下根本不被接受。 */
    private static final int KEY_BYTES = 32;

    /** AAD 的域分离前缀；后接 profileId 原文，不做 trim/大小写折叠，保证绑定精确。 */
    private static final String AAD_PREFIX = "minibrowser-profile-v1:";

    /** 环境变量名形如 {@code PROFILE_KEY_V1}、{@code PROFILE_KEY_V2}，数字就是 keyVersion。 */
    private static final Pattern KEY_ENV_NAME = Pattern.compile("^PROFILE_KEY_V(\\d+)$");

    private static final SecureRandom RANDOM = new SecureRandom();

    /** keyVersion -> 密钥。TreeMap 是为了让 {@link #writeVersion()} 取到"最大的那一版"。 */
    private final Map<Integer, SecretKeySpec> keys;

    /** 新密文用哪个版本写。取已配置的最大版本号，理由见 {@link #writeVersion()}。 */
    private final int writeVersion;

    @Autowired
    public ProfileCipher() {
        this(readKeys(System.getenv()));
    }

    /**
     * 直接给"版本号 -> base64 密钥"的构造器，测试用。
     *
     * <p>与上面的 {@link Environment} 版本走同一段解析逻辑，不另写一份——否则
     * "测试里全绿、线上配错"这种事就是从这里开始的。
     */
    ProfileCipher(Map<Integer, String> base64Keys) {
        Map<Integer, SecretKeySpec> parsed = new TreeMap<>();
        base64Keys.forEach((version, encoded) -> parsed.put(version, parseKey(version, encoded)));
        this.keys = Map.copyOf(parsed);
        this.writeVersion = parsed.isEmpty()
                ? 0
                : parsed.keySet().stream().mapToInt(Integer::intValue).max().orElse(0);

        if (parsed.isEmpty()) {
            // 不崩。没有 profile 的 worker 是完全合法的（匿名会话、本机调试都不需要登录态），
            // 强迫每个人配一把密钥只会让所有人在开发时先卡一步。
            // 代价是"真要用的时候才发现没配"，所以这条 warn 写清楚它会怎么炸。
            log.warn("未配置任何 PROFILE_KEY_V*，worker 无法加解密登录态：带 profileRef 的会话会在"
                    + "恢复登录态时失败。这是本机开发可以接受的，部署环境必须配");
            return;
        }
        log.info("已加载 {} 个登录态密钥版本，当前写入版本 V{}", parsed.size(), writeVersion);
        warnAboutGaps(parsed);
    }

    /**
     * 从环境变量里扫出所有 {@code PROFILE_KEY_V<n>}。
     *
     * <p>用扫而不是逐个 {@code @Value} 注入，是因为版本号的数量本来就是可变的——
     * 轮换时加一个 {@code PROFILE_KEY_V3} 就该生效，不该再改一次代码或 yml。
     *
     * <p><b>为什么读的是 {@link System#getenv()} 而不是 Spring 的 {@code Environment}</b>：
     * 密钥只该来自部署期注入的环境变量，不该出现在 {@code application.yml} 里——
     * yml 是进仓库的，密钥进仓库就是泄漏。读进程环境让这条边界变成结构性约束，
     * 而不是靠"大家记得别往 yml 里写"。
     */
    static Map<Integer, String> readKeys(Map<String, String> env) {
        Map<Integer, String> found = new TreeMap<>();
        for (Map.Entry<String, String> entry : env.entrySet()) {
            Matcher m = KEY_ENV_NAME.matcher(entry.getKey());
            if (m.matches() && entry.getValue() != null && !entry.getValue().isBlank()) {
                found.put(Integer.parseInt(m.group(1)), entry.getValue());
            }
        }
        return found;
    }

    private static SecretKeySpec parseKey(int version, String encoded) {
        if (encoded == null || encoded.isBlank()) {
            throw new ProfileCipherException(ProfileCipherException.Reason.KEY_INVALID,
                    "PROFILE_KEY_V" + version + " 为空");
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(encoded.trim());
        } catch (IllegalArgumentException e) {
            throw new ProfileCipherException(ProfileCipherException.Reason.KEY_INVALID,
                    "PROFILE_KEY_V" + version + " 不是合法的 base64", e);
        }
        if (raw.length != KEY_BYTES) {
            // 只说长度不说内容：把密钥字节打进日志等于把密钥打进日志
            throw new ProfileCipherException(ProfileCipherException.Reason.KEY_INVALID,
                    "PROFILE_KEY_V" + version + " 解码后是 " + raw.length + " 字节，AES-256 要求 "
                            + KEY_BYTES + " 字节");
        }
        return new SecretKeySpec(raw, "AES");
    }

    /**
     * 版本号不连续时提醒一声。
     *
     * <p>比如只配了 V1 和 V3：老密文里标着 V2 的那些会解不开，而失败现场报的是
     * {@code KEY_VERSION_UNKNOWN}，看起来像"密文里的版本号写错了"。这条 warn 是给
     * 部署的人看的——让他确认自己是<b>故意</b>没配 V2（那把密钥作废了），还是漏了。
     */
    private static void warnAboutGaps(Map<Integer, SecretKeySpec> parsed) {
        int max = parsed.keySet().stream().mapToInt(Integer::intValue).max().orElse(0);
        for (int v = 1; v <= max; v++) {
            if (!parsed.containsKey(v)) {
                log.warn("密钥版本 V{} 未配置，但更高版本存在：所有用 V{} 加密的档案都将无法解密", v, v);
            }
        }
    }

    /**
     * 新密文用哪个版本写：<b>已配置的最大版本</b>。
     *
     * <p>轮换就是这么工作的：加一个 {@code PROFILE_KEY_V3} 环境变量并重启，新的写入自动用 V3，
     * 而库里标着 V1/V2 的旧密文仍然解得开。不需要再单独配一个"当前版本"——
     * 多一个配置项就多一处忘了改的地方，而"最大值"这个规则不会忘记更新。
     */
    public int writeVersion() {
        if (writeVersion == 0) {
            throw new ProfileCipherException(ProfileCipherException.Reason.KEY_VERSION_UNKNOWN,
                    "本 worker 没有配置任何 PROFILE_KEY_V*，无法确定写入用的密钥版本");
        }
        return writeVersion;
    }

    /** 这台 worker 有没有某个版本的密钥。C5 判断"认不认这个版本"时也能用。 */
    public boolean supports(int keyVersion) {
        return keys.containsKey(keyVersion);
    }

    /** 已加载的版本号，升序。给健康检查/日志用。 */
    public Set<Integer> supportedVersions() {
        return keys.keySet();
    }

    /**
     * 加密。返回可直接填进 {@code UpdateStorageRefRequest} 的三样东西。
     *
     * <p><b>每次都用新的随机 nonce</b>：同一个密钥下 nonce 重用是 GCM 最致命的误用，
     * 会让攻击者恢复出明文异或值。随机 12 字节在 2^32 次加密内碰撞概率可忽略，
     * 而一份档案的版本号远到不了那个量级。
     *
     * @param profileId 档案 ID（{@code prof_xxx}），用于 AAD 绑定，不能为空
     * @param plaintext Playwright {@code storageState()} 序列化后的 UTF-8 字节
     */
    public Sealed seal(String profileId, byte[] plaintext) {
        if (plaintext == null || plaintext.length == 0) {
            throw new IllegalArgumentException("登录态明文不能为空：空档案应当删除，而不是加密一个空对象");
        }
        byte[] aad = aad(profileId);
        int version = writeVersion();
        SecretKeySpec key = keys.get(version);

        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(aad);
            byte[] sealed = cipher.doFinal(plaintext);

            byte[] out = new byte[NONCE_BYTES + sealed.length];
            System.arraycopy(nonce, 0, out, 0, NONCE_BYTES);
            System.arraycopy(sealed, 0, out, NONCE_BYTES, sealed.length);
            return new Sealed(out, version, sha256Hex(out));
        } catch (GeneralSecurityException e) {
            // AES/GCM 是 JRE 必须提供的算法，走到这里说明 JRE 被裁剪过
            throw new IllegalStateException("JRE 不支持 AES/GCM", e);
        }
    }

    /**
     * 解密。用 {@code keyVersion} 指定的那一版密钥。
     *
     * @param profileId     该密文所属档案 ID；用于 AAD 绑定，不能为空
     * @param sealed        {@code nonce || ciphertext || tag}
     * @param keyVersion    密文是用哪一版密钥加的；来源是 {@code RedeemStorageRefResponse.keyVersion}
     * @throws ProfileCipherException 版本不认识、密文长度不对、或认证标签校验失败
     */
    public byte[] open(String profileId, byte[] sealed, int keyVersion) {
        byte[] aad = aad(profileId);
        SecretKeySpec key = keys.get(keyVersion);
        if (key == null) {
            throw new ProfileCipherException(ProfileCipherException.Reason.KEY_VERSION_UNKNOWN,
                    "本 worker 没有 V" + keyVersion + " 的密钥（已配置 " + keys.keySet()
                            + "）。这是部署问题：需要把 V" + keyVersion + " 的密钥配上，重试不会好");
        }
        if (sealed == null || sealed.length <= NONCE_BYTES) {
            throw new ProfileCipherException(ProfileCipherException.Reason.MALFORMED_CIPHER,
                    "密文长度 " + (sealed == null ? 0 : sealed.length) + " 字节，连 "
                            + NONCE_BYTES + " 字节的 nonce 都凑不齐");
        }

        byte[] nonce = Arrays.copyOfRange(sealed, 0, NONCE_BYTES);
        byte[] body = Arrays.copyOfRange(sealed, NONCE_BYTES, sealed.length);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(aad);
            return cipher.doFinal(body);
        } catch (javax.crypto.AEADBadTagException e) {
            // 认证失败常见成因：密文被改、密钥版本记错、或者密文被搬到了别的 profileId 下面
            throw new ProfileCipherException(ProfileCipherException.Reason.TAG_MISMATCH,
                    "V" + keyVersion + " 密钥下 GCM 认证失败：密文被改动过、与当前 profileId 不匹配，"
                            + "或者这份密文其实不是用 V" + keyVersion + " 加密的（版本号记错）", e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("JRE 不支持 AES/GCM", e);
        }
    }

    /**
     * 直接解开一次兑换的结果。
     *
     * <p>版本号从 {@code RedeemedProfile.keyVersion()} 拿——也就是从 redeem 响应里拿，
     * 而不是由调用方另外传一个。两个来源必然有一天对不上，而那时解不开的密文
     * 会被误判成"密文坏了"。
     */
    public byte[] open(RedeemedProfile profile) {
        if (profile == null) {
            throw new IllegalArgumentException("RedeemedProfile 为空");
        }
        return open(profile.profileId(), profile.cipher(), profile.keyVersion());
    }

    /** AAD = UTF-8("minibrowser-profile-v1:" + profileId)；profileId 缺失直接拒绝，绝不退化成固定值。 */
    private static byte[] aad(String profileId) {
        if (profileId == null || profileId.isBlank()) {
            throw new IllegalArgumentException("profileId 不能为空：登录态密文必须通过 AAD 绑定到具体档案");
        }
        return (AAD_PREFIX + profileId).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** 加密结果：可直接用于 {@code PUT /profiles/{profileId}/storage-ref} 的请求体。 */
    public record Sealed(byte[] cipher, int keyVersion, String sha256Hex) {

        /** 契约要求 {@code storageStateCipher} 是 base64 串。 */
        public String cipherBase64() {
            return Base64.getEncoder().encodeToString(cipher);
        }

        @Override
        public String toString() {
            return "Sealed[keyVersion=" + keyVersion + ", bytes=" + (cipher == null ? 0 : cipher.length)
                    + ", sha256=" + (sha256Hex == null ? "null" : sha256Hex.substring(0, 8)) + "]";
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Sealed that
                    && keyVersion == that.keyVersion
                    && Arrays.equals(cipher, that.cipher)
                    && java.util.Objects.equals(sha256Hex, that.sha256Hex);
        }

        @Override
        public int hashCode() {
            return 31 * java.util.Objects.hash(keyVersion, sha256Hex) + Arrays.hashCode(cipher);
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException("JRE 缺少 SHA-256", e);
        }
    }
}
