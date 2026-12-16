package com.minibrowser.server.m2.storage;

import org.springframework.stereotype.Component;

/**
 * C5 登录态密文在对象存储里的位置与 key 规则。
 *
 * <p><b>为什么密文进对象存储、而不是给 {@code profile} 表加列</b>：密文是几百 KB 级的
 * JSON（cookies + localStorage + IndexedDB 元信息），放进表里会让 {@code profile} 的
 * 每一行都被撑大，而这张表在 {@code /profiles} 列表里是按页读的——列表接口不该为了一份
 * 只在 worker 启动时才需要的东西付全量读的代价。加列还要改 schema、改契约、改 M6 的实体，
 * 而对象存储这条路一个列都不加。
 *
 * <p><b>key 必须是可推导的，不能存一份在表里</b>：{@code profile.profile_ref} 的契约形状是
 * {@code prf_<profileId>@v<version>}（{@code ProfileMeta.profileRef} 的 pattern 写死了这条），
 * 它是要回给 M3/M6 的不透明引用，不能被对象 key 顶掉。既然 profileId 与版本号本来就在行上，
 * key 就没必要再落一份——多存一份只会多一个"表和对象对不上"的故障模式。
 *
 * <p><b>key 为什么是单段、不带斜杠</b>：{@code LocalFileObjectStore.KEY_SHAPE} 只允许
 * {@code [A-Za-z0-9._-]}，这是有意的——对象读取路径是 {@code /media/{key}}，一个 path 变量
 * 只能吃一段，带 {@code /} 就得让每个客户端自己转义。所以这里跟 {@code obs-} / {@code snap-} /
 * {@code rec-} 保持同一形状，用 {@code profile-<profileId>-v<version>.enc}。
 *
 * <p><b>为什么这批对象不挂在 {@code /media} 下</b>：{@code MediaService} 的白名单是"能换签的
 * key"，密文绝不能进那个白名单——一张签出去的地址等于把别人的登录态拷走。{@code .enc} 只是
 * 给人和备份工具看的，不是加密的替代品（加密在 M6 侧做）。
 */
@Component
public class ProfileCipherStore {

    /**
     * key 前缀。{@code ObjectStoreJanitor} 按同一常量判断"这批不能当临时对象删"，
     * 所以两边必须引用同一个字面量，不能各写各的。
     */
    public static final String KEY_PREFIX = "profile-";

    /** 密文对象的 MIME。二进制、不可推断、下载即可用。 */
    public static final String CONTENT_TYPE = "application/octet-stream";

    private final ObjectStore store;

    public ProfileCipherStore(ObjectStore store) {
        this.store = store;
    }

    /** 由 profileId 与版本号推导 key。**同样的入参永远得到同样的 key**，这是覆盖写的前提。 */
    public String keyOf(String profileId, long version) {
        if (profileId == null || profileId.isBlank()) {
            throw new IllegalArgumentException("profileId 不能为空");
        }
        if (version < 1) {
            throw new IllegalArgumentException("版本号必须从 1 开始: " + version);
        }
        return KEY_PREFIX + profileId + "-v" + version + ".enc";
    }

    /**
     * 落一份密文，返回 key。同版本重复写等于覆盖——这是 {@code putAt} 的语义，也正是要的：
     * 写失败时重试不会产生两份互相对不上的密文。
     *
     * <p><b>调用顺序由调用方保证：先落对象、后更新行。</b>反过来会留下悬空引用——
     * 行上的 {@code currentVersion} 指向一份还不存在的密文，worker 兑换时才炸，
     * 而那时候会话已经建了一半。先落对象的最坏结果是"多了一个没人引用的对象"，
     * 下一版覆盖写就把同一个 key 顶掉了，不会累积。
     */
    public String write(String profileId, long version, byte[] cipher) {
        return store.putAt(keyOf(profileId, version), cipher, CONTENT_TYPE);
    }

    /** 读回密文。对象不存在返回 {@code null}，由调用方决定翻译成哪个错误码。 */
    public byte[] read(String profileId, long version) {
        return store.read(keyOf(profileId, version));
    }
}
