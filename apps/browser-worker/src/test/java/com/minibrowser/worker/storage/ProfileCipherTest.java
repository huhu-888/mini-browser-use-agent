package com.minibrowser.worker.storage;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ProfileCipher} 的加解密与密钥版本选择。
 *
 * <p>这里不用桩、不用 mock，全部是纯计算——加解密本来就是确定性的，
 * 真跑一遍比断言"调用了谁"有用得多。
 */
class ProfileCipherTest {

    private static final String PLAINTEXT = """
            {"cookies":[{"name":"sid","value":"abc","domain":".example.com"}],"origins":[]}
            """;

    /** 测试档案 ID：AAD 绑定值，必须和 seal/open 时一致。 */
    private static final String PROFILE = "prof_01HX";

    /** 造一把形状合法（32 字节）的测试密钥。<b>只用于测试</b>，不是任何环境的真密钥。 */
    private static String key(int seed) {
        byte[] raw = new byte[32];
        for (int i = 0; i < raw.length; i++) {
            raw[i] = (byte) (seed * 31 + i);
        }
        return Base64.getEncoder().encodeToString(raw);
    }

    private static ProfileCipher cipherTwoVersions() {
        return new ProfileCipher(Map.of(1, key(1), 2, key(2)));
    }

    @Test
    @DisplayName("往返：seal 之后用同一版本 open 拿回原文")
    void roundTrip() {
        ProfileCipher cipher = cipherTwoVersions();
        byte[] plain = PLAINTEXT.getBytes(StandardCharsets.UTF_8);

        ProfileCipher.Sealed sealed = cipher.seal(PROFILE, plain);
        byte[] restored = cipher.open(PROFILE, sealed.cipher(), sealed.keyVersion());

        assertThat(restored).isEqualTo(plain);
        assertThat(new String(restored, StandardCharsets.UTF_8)).isEqualTo(PLAINTEXT);
    }

    @Test
    @DisplayName("密文形状是 nonce(12) + 密文 + tag(16)，且 sha256 对整段字节计算")
    void cipherLayoutAndDigest() throws Exception {
        ProfileCipher cipher = cipherTwoVersions();
        byte[] plain = PLAINTEXT.getBytes(StandardCharsets.UTF_8);

        ProfileCipher.Sealed sealed = cipher.seal(PROFILE, plain);

        assertThat(sealed.cipher()).hasSize(12 + plain.length + 16);
        assertThat(sealed.sha256Hex())
                .isEqualTo(HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(sealed.cipher())));
        // 契约要求 storageStateCipher 是 base64，且能原样解回同一段字节
        assertThat(Base64.getDecoder().decode(sealed.cipherBase64())).isEqualTo(sealed.cipher());
    }

    @Test
    @DisplayName("同一份明文两次加密结果不同：nonce 每次都要换")
    void nonceIsFreshEveryTime() {
        ProfileCipher cipher = cipherTwoVersions();
        byte[] plain = PLAINTEXT.getBytes(StandardCharsets.UTF_8);

        ProfileCipher.Sealed first = cipher.seal(PROFILE, plain);
        ProfileCipher.Sealed second = cipher.seal(PROFILE, plain);

        // nonce 重用是 GCM 最致命的误用，这一条就是防它
        assertThat(first.cipher()).isNotEqualTo(second.cipher());
        // 但两段都能解开
        assertThat(cipher.open(PROFILE, first.cipher(), first.keyVersion())).isEqualTo(plain);
        assertThat(cipher.open(PROFILE, second.cipher(), second.keyVersion())).isEqualTo(plain);
    }

    @Test
    @DisplayName("写入用已配置的最大版本，轮换靠加环境变量完成")
    void writesWithHighestConfiguredVersion() {
        assertThat(cipherTwoVersions().writeVersion()).isEqualTo(2);
        assertThat(new ProfileCipher(Map.of(1, key(1), 3, key(3))).writeVersion()).isEqualTo(3);
        assertThat(cipherTwoVersions().supportedVersions()).containsExactlyInAnyOrder(1, 2);
    }

    @Test
    @DisplayName("旧版本密钥仍然解得开老密文，轮换不会把存量档案打死")
    void oldVersionStillDecrypts() {
        ProfileCipher onlyV1 = new ProfileCipher(Map.of(1, key(1)));
        byte[] plain = PLAINTEXT.getBytes(StandardCharsets.UTF_8);
        ProfileCipher.Sealed old = onlyV1.seal(PROFILE, plain);

        // 换成已经轮换到 V2 的进程，V1 仍在
        ProfileCipher rotated = cipherTwoVersions();

        assertThat(old.keyVersion()).isEqualTo(1);
        assertThat(rotated.open(PROFILE, old.cipher(), 1)).isEqualTo(plain);
    }

    @Test
    @DisplayName("用错版本解密判 TAG_MISMATCH，并指出可能是版本号记错")
    void wrongVersionIsTagMismatch() {
        ProfileCipher cipher = cipherTwoVersions();
        byte[] plain = PLAINTEXT.getBytes(StandardCharsets.UTF_8);
        ProfileCipher.Sealed sealedWithV1 = new ProfileCipher(Map.of(1, key(1))).seal(PROFILE, plain);

        assertThatThrownBy(() -> cipher.open(PROFILE, sealedWithV1.cipher(), 2))
                .isInstanceOf(ProfileCipherException.class)
                .satisfies(e -> {
                    ProfileCipherException ex = (ProfileCipherException) e;
                    assertThat(ex.reason()).isEqualTo(ProfileCipherException.Reason.TAG_MISMATCH);
                    // 这是数据/版本问题，不是"这台机器少配了密钥"
                    assertThat(ex.isDeploymentProblem()).isFalse();
                });
    }

    @Test
    @DisplayName("密文被改动一个字节就解开失败，GCM 的认证标签要挡住")
    void tamperedCipherIsRejected() {
        ProfileCipher cipher = cipherTwoVersions();
        byte[] plain = PLAINTEXT.getBytes(StandardCharsets.UTF_8);
        ProfileCipher.Sealed sealed = cipher.seal(PROFILE, plain);

        byte[] tampered = sealed.cipher().clone();
        // 改最后一个字节（落在认证标签里）
        tampered[tampered.length - 1] ^= 0x01;

        assertThatThrownBy(() -> cipher.open(PROFILE, tampered, sealed.keyVersion()))
                .isInstanceOf(ProfileCipherException.class)
                .satisfies(e -> assertThat(((ProfileCipherException) e).reason())
                        .isEqualTo(ProfileCipherException.Reason.TAG_MISMATCH));
    }

    @Test
    @DisplayName("版本不认识判 KEY_VERSION_UNKNOWN，且标记为部署问题")
    void unknownVersionIsDeploymentProblem() {
        ProfileCipher cipher = cipherTwoVersions();
        byte[] plain = PLAINTEXT.getBytes(StandardCharsets.UTF_8);
        ProfileCipher.Sealed sealed = cipher.seal(PROFILE, plain);

        // 模拟：档案是用 V7 加密的，这台 worker 只有 V1/V2
        assertThatThrownBy(() -> cipher.open(PROFILE, sealed.cipher(), 7))
                .isInstanceOf(ProfileCipherException.class)
                .satisfies(e -> {
                    ProfileCipherException ex = (ProfileCipherException) e;
                    assertThat(ex.reason()).isEqualTo(ProfileCipherException.Reason.KEY_VERSION_UNKNOWN);
                    assertThat(ex.isDeploymentProblem()).isTrue();
                    // 错误消息要让运维一眼知道缺哪一版
                    assertThat(ex.getMessage()).contains("V7");
                });
    }

    @Test
    @DisplayName("密文短于 nonce 判 MALFORMED，不进入 GCM 计算")
    void truncatedCipherIsMalformed() {
        ProfileCipher cipher = cipherTwoVersions();

        assertThatThrownBy(() -> cipher.open(PROFILE, new byte[8], 1))
                .isInstanceOf(ProfileCipherException.class)
                .satisfies(e -> assertThat(((ProfileCipherException) e).reason())
                        .isEqualTo(ProfileCipherException.Reason.MALFORMED_CIPHER));
        assertThatThrownBy(() -> cipher.open(PROFILE, null, 1))
                .isInstanceOf(ProfileCipherException.class)
                .satisfies(e -> assertThat(((ProfileCipherException) e).reason())
                        .isEqualTo(ProfileCipherException.Reason.MALFORMED_CIPHER));
    }

    @Test
    @DisplayName("密钥长度不是 32 字节就在构造期失败，不等到第一次用才炸")
    void wrongKeyLengthFailsAtStartup() {
        String shortKey = Base64.getEncoder().encodeToString(new byte[16]);

        assertThatThrownBy(() -> new ProfileCipher(Map.of(1, shortKey)))
                .isInstanceOf(ProfileCipherException.class)
                .satisfies(e -> assertThat(((ProfileCipherException) e).reason())
                        .isEqualTo(ProfileCipherException.Reason.KEY_INVALID));
    }

    @Test
    @DisplayName("密钥不是 base64 也在构造期失败")
    void nonBase64KeyFailsAtStartup() {
        assertThatThrownBy(() -> new ProfileCipher(Map.of(1, "这不是-base64-!!")))
                .isInstanceOf(ProfileCipherException.class)
                .satisfies(e -> assertThat(((ProfileCipherException) e).reason())
                        .isEqualTo(ProfileCipherException.Reason.KEY_INVALID));
    }

    @Test
    @DisplayName("一个密钥都没配时构造不崩（匿名会话合法），只在真正要加密时报错")
    void noKeysIsToleratedUntilUsed() {
        ProfileCipher none = new ProfileCipher(Map.of());

        assertThat(none.supportedVersions()).isEmpty();
        assertThat(none.supports(1)).isFalse();
        // 本机开发跑匿名会话不该因为没配密钥就起不来
        assertThatThrownBy(none::writeVersion)
                .isInstanceOf(ProfileCipherException.class)
                .satisfies(e -> assertThat(((ProfileCipherException) e).reason())
                        .isEqualTo(ProfileCipherException.Reason.KEY_VERSION_UNKNOWN));
        assertThatThrownBy(() -> none.seal(PROFILE, "x".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(ProfileCipherException.class);
    }

    @Test
    @DisplayName("open(RedeemedProfile) 用响应里的 keyVersion，不接受调用方另传一个")
    void opensRedeemedProfileUsingItsOwnVersion() {
        ProfileCipher cipher = cipherTwoVersions();
        byte[] plain = PLAINTEXT.getBytes(StandardCharsets.UTF_8);
        ProfileCipher.Sealed sealed = cipher.seal(PROFILE, plain);

        RedeemedProfile profile = new RedeemedProfile(
                "prof_01HX", 3, sealed.cipher(), sealed.keyVersion(), sealed.sha256Hex(), 1765770000000L);

        assertThat(cipher.open(profile)).isEqualTo(plain);
        // 版本从响应里拿：同一个对象换了版本号就该解不开，说明没有第二个来源
        RedeemedProfile wrongVersion = new RedeemedProfile(
                "prof_01HX", 3, sealed.cipher(), 99, sealed.sha256Hex(), 1765770000000L);
        assertThatThrownBy(() -> cipher.open(wrongVersion))
                .isInstanceOf(ProfileCipherException.class)
                .satisfies(e -> assertThat(((ProfileCipherException) e).reason())
                        .isEqualTo(ProfileCipherException.Reason.KEY_VERSION_UNKNOWN));
    }

    @Test
    @DisplayName("空明文直接拒绝，不产生一个没有任何意义的空密文")
    void emptyPlaintextIsRejected() {
        ProfileCipher cipher = cipherTwoVersions();

        assertThatThrownBy(() -> cipher.seal(PROFILE, new byte[0]))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.seal(PROFILE, (byte[]) null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("密文里不含任何明文片段")
    void cipherDoesNotLeakPlaintext() {
        ProfileCipher cipher = cipherTwoVersions();
        byte[] plain = PLAINTEXT.getBytes(StandardCharsets.UTF_8);
        byte[] sealed = cipher.seal(PROFILE, plain).cipher();

        // 取明文里一段有辨识度的串，确认它没有以原样出现在密文里
        byte[] needle = "\"value\":\"abc\"".getBytes(StandardCharsets.UTF_8);
        assertThat(indexOf(sealed, needle)).isEqualTo(-1);
        assertThat(Arrays.equals(sealed, plain)).isFalse();
    }

    @Test
    @DisplayName("AAD 绑定 profileId：同一密文换到另一个 profileId 下解密必须 TAG_MISMATCH")
    void ciphertextBoundToProfileIdViaAad() {
        ProfileCipher cipher = cipherTwoVersions();
        byte[] plain = PLAINTEXT.getBytes(StandardCharsets.UTF_8);
        ProfileCipher.Sealed sealed = cipher.seal("prof_A", plain);

        // 同一密钥版本、同一段密文字节，只换 profileId：GCM 必须拒绝
        assertThatThrownBy(() -> cipher.open("prof_B", sealed.cipher(), sealed.keyVersion()))
                .isInstanceOf(ProfileCipherException.class)
                .satisfies(e -> {
                    ProfileCipherException ex = (ProfileCipherException) e;
                    assertThat(ex.reason()).isEqualTo(ProfileCipherException.Reason.TAG_MISMATCH);
                    assertThat(ex.isDeploymentProblem()).isFalse();
                });

        // 原 profileId 仍然解得开
        assertThat(cipher.open("prof_A", sealed.cipher(), sealed.keyVersion())).isEqualTo(plain);
    }

    @Test
    @DisplayName("open(RedeemedProfile) 取响应里的 profileId 做 AAD：档案身份被替换就解不开")
    void redeemedProfileIdentityIsBoundByAad() {
        ProfileCipher cipher = cipherTwoVersions();
        byte[] plain = PLAINTEXT.getBytes(StandardCharsets.UTF_8);
        ProfileCipher.Sealed sealed = cipher.seal("prof_A", plain);

        RedeemedProfile copied = new RedeemedProfile(
                "prof_B", 3, sealed.cipher(), sealed.keyVersion(), sealed.sha256Hex(), 1765770000000L);

        assertThatThrownBy(() -> cipher.open(copied))
                .isInstanceOf(ProfileCipherException.class)
                .satisfies(e -> assertThat(((ProfileCipherException) e).reason())
                        .isEqualTo(ProfileCipherException.Reason.TAG_MISMATCH));
    }

    @Test
    @DisplayName("profileId 为空或空白时直接拒绝，不允许退化成无绑定的固定 AAD")
    void blankProfileIdIsRejected() {
        ProfileCipher cipher = cipherTwoVersions();
        byte[] plain = PLAINTEXT.getBytes(StandardCharsets.UTF_8);
        ProfileCipher.Sealed sealed = cipher.seal(PROFILE, plain);

        assertThatThrownBy(() -> cipher.seal(null, plain))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.seal("   ", plain))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.open(null, sealed.cipher(), sealed.keyVersion()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.open("", sealed.cipher(), sealed.keyVersion()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
