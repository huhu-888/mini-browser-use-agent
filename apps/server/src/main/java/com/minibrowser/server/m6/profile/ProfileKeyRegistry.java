package com.minibrowser.server.m6.profile;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 本机已登记的 Profile 加密密钥版本。
 *
 * <p>密文加密在 M2/worker，C5 只校验 keyVersion 是否可接受，不接触密钥本身。
 * 生产环境通过 {@code PROFILE_KEY_V<n>} 声明可用版本；本地/测试未配置时只默认
 * 接受 v1，避免连最基本的临时环境都无法写入。显式配置
 * {@code app.m6.profile.key-versions=1,2} 可覆盖默认列表。
 */
@Component
public class ProfileKeyRegistry {

    private final Environment env;

    public ProfileKeyRegistry(Environment env) {
        this.env = env;
    }

    public boolean isRegistered(int keyVersion) {
        if (keyVersion < 1) {
            return false;
        }
        String direct = env.getProperty("PROFILE_KEY_V" + keyVersion);
        if (direct != null && !direct.isBlank()) {
            return true;
        }
        String configured = env.getProperty("app.m6.profile.key-versions");
        if (configured != null && !configured.isBlank()) {
            for (String item : configured.split(",")) {
                if (item.trim().equals(String.valueOf(keyVersion))) {
                    return true;
                }
            }
            return false;
        }
        return keyVersion == 1;
    }
}
