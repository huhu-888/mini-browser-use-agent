package com.minibrowser.server.m3.agent;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

final class ModelRequestWindow {
    private final ArrayDeque<Long> starts = new ArrayDeque<>();
    private final int limit;
    private final LongSupplier clock;
    ModelRequestWindow(int limit) { this(limit, System::nanoTime); }
    ModelRequestWindow(int limit, LongSupplier clock) {
        if (limit < 1) throw new IllegalArgumentException("模型每分钟请求上限必须为正数");
        this.limit = limit;
        this.clock = clock;
    }
    synchronized boolean tryAcquire() {
        long now = clock.getAsLong();
        while (!starts.isEmpty() && now - starts.getFirst() >= TimeUnit.MINUTES.toNanos(1)) starts.removeFirst();
        if (starts.size() >= limit) return false;
        starts.addLast(now);
        return true;
    }
}
