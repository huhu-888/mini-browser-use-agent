package com.minibrowser.server.m3.run;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RunSchedulerLoadTest {
    private static final int WORKERS = 4;
    private static final int CAPACITY = WORKERS + 12;

    // 默认在 CI 中短跑。-Dm3.load.seconds=120 可延长观察窗口，不依赖外部浏览器或模型。
    @Test
    void saturatedQueueRecoversAllSlotsAndHandlesAfterEveryWave() throws InterruptedException {
        int seconds = Integer.getInteger("m3.load.seconds", 0);
        long start = System.nanoTime();
        var registry = new RunRegistry();
        var credentials = new RunCredentials();
        var current = new AtomicReference<Wave>();
        var scheduler = new RunScheduler(WORKERS, CAPACITY - WORKERS,
                id -> current.get().execute(id, registry, credentials), null,
                id -> { throw new AssertionError("unexpected rejection " + id); }, registry);
        int waves = 0;
        try {
            do {
                var wave = new Wave();
                current.set(wave);
                String prefix = ++waves + "-";
                Set<String> expected = new HashSet<>();
                try {
                    for (int i = 0; i < CAPACITY; i++) {
                        expected.add(prefix + i);
                        assertThat(scheduler.submit(prefix + i)).isTrue();
                    }
                    assertThat(wave.started.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(credentials.size()).isEqualTo(WORKERS);
                    assertThat(scheduler.queuedCount()).isEqualTo(CAPACITY - WORKERS);
                    assertThrows(QueueFullException.class, () -> scheduler.submit(prefix + "overflow"));
                    String cancelled = prefix + WORKERS;
                    registry.cancel(cancelled);
                    expected.remove(cancelled);
                    assertThat(scheduler.remainingCapacity()).isOne();
                    expected.add(prefix + "replacement");
                    assertThat(scheduler.submit(prefix + "replacement")).isTrue();
                } finally {
                    wave.release.countDown();
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!scheduler.isIdle() && System.nanoTime() < deadline) LockSupport.parkNanos(500_000);
                assertThat(scheduler.isIdle()).isTrue();
                assertThat(scheduler.remainingCapacity()).isEqualTo(CAPACITY);
                assertThat(wave.failure.get()).isNull();
                assertThat(wave.completed).containsExactlyInAnyOrderElementsOf(expected);
                assertThat(credentials.size()).isZero();
                assertThat(expected).allMatch(registry::isIdle);
                if (seconds > 0) Thread.sleep(20);
            } while (waves < 30 || System.nanoTime() - start < TimeUnit.SECONDS.toNanos(seconds));
            System.out.printf("M3 scheduler waves=%d completed=%d cancelled=%d elapsedMs=%d%n",
                    waves, waves * CAPACITY, waves, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        } finally {
            scheduler.shutdown();
        }
    }

    private static final class Wave {
        final CountDownLatch started = new CountDownLatch(WORKERS);
        final CountDownLatch release = new CountDownLatch(1);
        final Set<String> completed = ConcurrentHashMap.newKeySet();
        final AtomicReference<String> failure = new AtomicReference<>();

        void execute(String id, RunRegistry registry, RunCredentials credentials) {
            registry.register(id);
            credentials.put(id, "test");
            try {
                started.countDown();
                if (!release.await(10, TimeUnit.SECONDS)) failure.set("timeout " + id);
                if (!completed.add(id)) failure.set("duplicate " + id);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                failure.set("interrupted " + id);
            } finally {
                credentials.remove(id);
                registry.unregister(id);
            }
        }
    }
}
