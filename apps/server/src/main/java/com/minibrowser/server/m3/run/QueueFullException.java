package com.minibrowser.server.m3.run;

/**
 * 调度器队列/并发全满（任务书 T3-01：入队失败错误码 queue-full）。API 层映射为 HTTP 429/503 由 TaskService 处理。
 */
public class QueueFullException extends RuntimeException {

    private final int capacity;
    private final int retryAfterSeconds;

    public QueueFullException(int capacity, int retryAfterSeconds) {
        super("queue-full: capacity=" + capacity);
        this.capacity = capacity;
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    public int capacity() {
        return capacity;
    }

    public int retryAfterSeconds() {
        return retryAfterSeconds;
    }

    public int remaining() {
        return 0;
    }
}
