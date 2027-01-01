package com.minibrowser.server.m3.run;
// 调度器队列/并发全满（任务书 T3-01：入队失败错误码 queue-full）。
public class QueueFullException extends RuntimeException {
    private final int capacity, retryAfterSeconds;
    public QueueFullException(int capacity, int retryAfterSeconds) {
        super("queue-full: capacity=" + capacity);
        this.capacity = capacity;
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    public int capacity() { return capacity; }
    public int retryAfterSeconds() { return retryAfterSeconds; }
    public int remaining() { return 0; }
}
