package com.minibrowser.server.m3.support;
import java.util.Arrays;
import java.util.Objects;

// 每一层各自持有固定数量的锁。
public final class RunLocks {
    private final Object[] monitors = new Object[1024];
    public RunLocks() { Arrays.setAll(monitors, i -> new Object()); }
    public Object forRun(String id) { int hash = Objects.hashCode(id); return monitors[(hash ^ (hash >>> 16)) & (monitors.length - 1)]; }
}
