package com.minibrowser.server.m3.run;
import org.springframework.stereotype.Component;
import java.util.LinkedHashMap;
import java.util.Map;

// runId → 调用方 bearer token 的进程内凭据表（仅内存，不落库、不打日志、不进 prompt）。
@Component
public class RunCredentials {
    public static final int MAX_ENTRIES = 4096;
    private final Map<String, String> tokens = new LinkedHashMap<>(64, 0.75f, false) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > MAX_ENTRIES; }
    };
    public synchronized void put(String runId, String bearerToken) {
        if (runId == null) return;
        if (bearerToken == null || bearerToken.isBlank()) { tokens.remove(runId); return; }
        tokens.remove(runId);
        tokens.put(runId, bearerToken);
    }

    public synchronized String get(String runId) { return runId == null ? null : tokens.get(runId); }
    public synchronized void remove(String runId) { if (runId != null) tokens.remove(runId); }
    public synchronized boolean contains(String runId) { return runId != null && tokens.containsKey(runId); }
    public synchronized int size() { return tokens.size(); }
}
