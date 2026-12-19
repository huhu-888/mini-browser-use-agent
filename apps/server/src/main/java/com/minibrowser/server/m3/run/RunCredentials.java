package com.minibrowser.server.m3.run;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * runId → 调用方 bearer token 的进程内凭据表（仅内存，不落库、不打日志、不进 prompt）。
 *
 * <p>后台 worker 代表发起任务的用户调用 M2/M6（JWT 透传），但 run 实体不持久化 JWT。
 * TaskService 在创建 run 的同一事务内 put(runId, bearerToken)，回滚时 remove；RunExecutor 循环退出时 remove。
 * 有界（最多 {@value #MAX_ENTRIES} 条，最旧淘汰），只保存运行期需要的条目。
 */
@Component
public class RunCredentials {

    public static final int MAX_ENTRIES = 4096;

    private final Map<String, String> tokens = new LinkedHashMap<>(64, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX_ENTRIES;
        }
    };

    public synchronized void put(String runId, String bearerToken) {
        if (runId == null) return;
        if (bearerToken == null || bearerToken.isBlank()) {
            tokens.remove(runId);
            return;
        }
        tokens.remove(runId);
        tokens.put(runId, bearerToken);
    }

    public synchronized String get(String runId) {
        return runId == null ? null : tokens.get(runId);
    }

    public synchronized void remove(String runId) {
        if (runId != null) tokens.remove(runId);
    }

    public synchronized boolean contains(String runId) {
        return runId != null && tokens.containsKey(runId);
    }

    public synchronized int size() {
        return tokens.size();
    }
}
