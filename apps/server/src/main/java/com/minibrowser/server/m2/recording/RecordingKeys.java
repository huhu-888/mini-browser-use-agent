package com.minibrowser.server.m2.recording;

import java.util.Locale;
import java.util.OptionalLong;

/**
 * 录像对象的 key 形状。**这是整条录像链路的骨架**，改它等于改数据格式。
 *
 * <pre>
 *   帧：  recf-&lt;sessionId&gt;-&lt;offsetMs 九位零填充&gt;.jpg
 *   清单：rec-&lt;sessionId&gt;-manifest.json
 * </pre>
 *
 * <h2>为什么 key 里要写 offsetMs</h2>
 * 契约里清单是 {@code {version, startedAt, durationMs, frames:[{offsetMs, frameKey}]}}——
 * 也就是说 "offsetMs → frameKey" 这层映射必须存在某处。放进进程内存最省事，
 * 但 server 一重启，那批帧就成了"文件在、时间轴没了"的孤儿：清单里没有它们，
 * 而谁也不知道它们对应第几毫秒。写进 key 之后，**对象列表本身就是时间轴**：
 * 列一遍 {@code recf-<sid>-} 前缀，把 key 反解成 offsetMs 排个序，清单随时能重算。
 * 代价只是 key 长一点。
 *
 * <h2>为什么零填充到九位</h2>
 * 为了让字典序 = 时间序。不填充的话 {@code 10000} 会排在 {@code 9000} 前面，
 * 列目录得到的顺序是乱的，每次重建都要先解析再排序（能写对，但多一处能写错的地方）。
 * 九位能表示到 999,999,999ms ≈ 277 小时，远超一期任何会话的长度（空闲 600s 回收）。
 *
 * <h2>为什么帧和清单的前缀都带短横线</h2>
 * 本地对象存储的 key 必须**单段**（{@code ^[A-Za-z0-9._-]+$}，不含斜杠），
 * 所以不能写 {@code rec/<sid>/frames/...}。前缀里的短横线同时让
 * {@code rec-} 与 {@code recf-} 能被 {@code startsWith} 精确区分，
 * 又能让清理器用一条规则同时认领两者（见 {@code ObjectStoreJanitor}）。
 */
public final class RecordingKeys {

    /** 帧 key 的前缀。清理器按它认领录像对象。 */
    public static final String FRAME_PREFIX = "recf-";

    /** 清单 key 的前缀。 */
    public static final String MANIFEST_PREFIX = "rec-";

    private static final int OFFSET_DIGITS = 9;
    private static final String FRAME_SUFFIX = ".jpg";
    private static final String MANIFEST_SUFFIX = "-manifest.json";

    private RecordingKeys() {
    }

    /** 某一会话全部帧的 key 前缀，给列目录用。 */
    public static String framePrefix(String sessionId) {
        return FRAME_PREFIX + sessionId + "-";
    }

    public static String frame(String sessionId, long offsetMs) {
        // Locale.ROOT 不能省：默认 locale 是阿拉伯语之类的环境会把数字格式化成
        // 非 ASCII 码位，key 就过不了形状校验（而报错信息只会说"key 非法"）。
        return framePrefix(sessionId) + String.format(Locale.ROOT, "%0" + OFFSET_DIGITS + "d", offsetMs)
                + FRAME_SUFFIX;
    }

    public static String manifest(String sessionId) {
        return MANIFEST_PREFIX + sessionId + MANIFEST_SUFFIX;
    }

    /**
     * 录制参数对象（目前只记 fps）：{@code rec-<sessionId>-meta.json}。
     *
     * <p>以 {@code rec-} 开头，跟清单、帧一样随录像留存期被清理器认领；不是帧前缀
     * {@code recf-<sid>-} 的成员，所以不会被 {@link #parseOffset} 误当成帧。
     * 进程重启后靠它把 fps 恢复到本次录制配置的值，而不是回落到默认值。
     */
    public static String meta(String sessionId) {
        return MANIFEST_PREFIX + sessionId + "-meta.json";
    }

    /**
     * 从帧 key 反解 offsetMs。**不是本会话的 key 一律返回 empty**，不猜。
     *
     * <p>宽容一点会埋雷：{@code recf-} 前缀是全局的，如果列目录时把别的会话的 key
     * 也解出来，两张录像的时间轴会混在一起，而症状是"回放时画面乱跳"，没人会想到是这里。
     */
    public static OptionalLong parseOffset(String sessionId, String key) {
        String prefix = framePrefix(sessionId);
        if (key == null || !key.startsWith(prefix) || !key.endsWith(FRAME_SUFFIX)) {
            return OptionalLong.empty();
        }
        String digits = key.substring(prefix.length(), key.length() - FRAME_SUFFIX.length());
        if (digits.length() != OFFSET_DIGITS) {
            return OptionalLong.empty();
        }
        try {
            long offset = Long.parseLong(digits);
            return offset < 0 ? OptionalLong.empty() : OptionalLong.of(offset);
        } catch (NumberFormatException e) {
            return OptionalLong.empty();
        }
    }

    /** key 是不是本会话的清单。恢复流程要跳过它。 */
    public static boolean isManifest(String sessionId, String key) {
        return manifest(sessionId).equals(key);
    }
}
