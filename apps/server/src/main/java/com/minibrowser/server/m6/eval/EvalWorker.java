package com.minibrowser.server.m6.eval;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Week2 的 mock 评测执行器。
 *
 * <p>不调用 M3、不创建 session：按批次逐任务落一条确定性的 mock result，
 * 让列表、详情、报告、取消和成本口径可以完整联调。真实 M3 接入后替换
 * {@link #mockOutcome(String)} 与结果写入路径，状态机保持不变。
 */
@Service
public class EvalWorker {

    private static final Logger log = LoggerFactory.getLogger(EvalWorker.class);
    private static final BigDecimal PRICE_INPUT = new BigDecimal("2");
    private static final BigDecimal PRICE_CACHED = new BigDecimal("0.04");
    private static final BigDecimal PRICE_OUTPUT = new BigDecimal("8");
    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000L);

    private final EvalRunRepository runs;
    private final EvalTaskRepository tasks;
    private final EvalResultRepository results;
    private final TransactionTemplate tx;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "m6-eval-mock-worker");
        thread.setDaemon(true);
        return thread;
    });

    public EvalWorker(EvalRunRepository runs,
                      EvalTaskRepository tasks,
                      EvalResultRepository results,
                      PlatformTransactionManager txManager) {
        this.runs = runs;
        this.tasks = tasks;
        this.results = results;
        this.tx = new TransactionTemplate(txManager);
    }

    public void dispatch(String runId) {
        executor.execute(() -> execute(runId));
    }

    private void execute(String runId) {
        try {
            if (!Boolean.TRUE.equals(tx.execute(status -> beginRun(runId)))) {
                return;
            }
            List<String> taskIds = tx.execute(status -> tasks.findByRunIdOrderByTaskIdAsc(runId)
                    .stream().map(EvalTaskEntity::getTaskId).toList());
            if (taskIds == null) {
                return;
            }
            for (String taskId : taskIds) {
                tx.executeWithoutResult(status -> processTask(runId, taskId));
            }
            tx.executeWithoutResult(status -> finishRun(runId));
        } catch (Exception ex) {
            log.error("M6 eval mock worker failed for run {}", runId, ex);
            try {
                tx.executeWithoutResult(status -> failRun(runId));
            } catch (Exception markEx) {
                log.error("M6 eval mock worker could not mark run {} FAILED", runId, markEx);
            }
        }
    }

    private Boolean beginRun(String runId) {
        EvalRunEntity run = runs.findByIdForUpdate(runId).orElse(null);
        if (run == null || !"QUEUED".equals(run.getStatus())) {
            return false;
        }
        run.setStatus("RUNNING");
        if (run.getStartedAt() == null) {
            run.setStartedAt(Instant.now());
        }
        runs.save(run);
        return true;
    }

    private void processTask(String runId, String taskId) {
        // 先锁 run，再检查状态：cancel 也会锁同一行，保证 CANCELLED 不会被结果覆盖。
        EvalRunEntity run = runs.findByIdForUpdate(runId).orElse(null);
        if (run == null || !"RUNNING".equals(run.getStatus())) {
            return;
        }
        EvalTaskEntity task = tasks.findByRunIdAndTaskId(runId, taskId).orElse(null);
        if (task == null || !"QUEUED".equals(task.getStatus())) {
            return;
        }

        task.setStatus("RUNNING");
        task.setAttempt(task.getAttempt() + 1);
        task.setStartedAt(Instant.now());
        task.setM3RunId(UUID.randomUUID().toString());
        tasks.save(task);

        MockOutcome mock = mockOutcome(taskId);
        EvalResultEntity result = new EvalResultEntity();
        result.setId("res_" + compactUuid());
        result.setTaskPk(task.getId());
        result.setRunId(runId);
        result.setOutcome(mock.outcome());
        result.setFailureCategory(mock.failureCategory());
        result.setJudgeSource("OFFICIAL");
        result.setSteps(mock.steps());
        result.setLatencyMs(mock.latencyMs());
        result.setTokenIn(mock.tokenIn());
        result.setTokenOut(mock.tokenOut());
        result.setCachedTokens(mock.cachedTokens());
        result.setCost(calculateCost(mock.tokenIn(), mock.cachedTokens(), mock.tokenOut()));
        result.setCreatedAt(Instant.now());
        results.save(result);

        task.setStatus(switch (mock.outcome()) {
            case "SUCCESS" -> "SUCCEEDED";
            case "FAILED" -> "FAILED";
            default -> "ERROR";
        });
        task.setFinishedAt(Instant.now());
        tasks.save(task);

        run.setFinishedTasks((int) results.countByRunId(runId));
        runs.save(run);
    }

    private void finishRun(String runId) {
        EvalRunEntity run = runs.findByIdForUpdate(runId).orElse(null);
        if (run == null || !"RUNNING".equals(run.getStatus())) {
            return;
        }
        run.setStatus("SUCCEEDED");
        run.setFinishedTasks((int) results.countByRunId(runId));
        run.setFinishedAt(Instant.now());
        runs.save(run);
    }

    private void failRun(String runId) {
        EvalRunEntity run = runs.findByIdForUpdate(runId).orElse(null);
        if (run == null || (!"QUEUED".equals(run.getStatus()) && !"RUNNING".equals(run.getStatus()))) {
            return;
        }
        run.setStatus("FAILED");
        run.setFinishedTasks((int) results.countByRunId(runId));
        run.setFinishedAt(Instant.now());
        runs.save(run);
    }

    private static MockOutcome mockOutcome(String taskId) {
        int bucket = Math.floorMod(taskId.hashCode(), 10);
        int steps = 2 + (bucket % 4);
        int latencyMs = 600 + bucket * 250;
        int tokenIn = 1200 + bucket * 100;
        int cachedTokens = 200;
        int tokenOut = 180 + bucket * 20;
        if (bucket == 0) {
            return new MockOutcome("FAILED", "LOGIN_REQUIRED", steps, latencyMs, tokenIn, cachedTokens, tokenOut);
        }
        if (bucket == 1) {
            return new MockOutcome("FAILED", "TIMEOUT", steps, latencyMs, tokenIn, cachedTokens, tokenOut);
        }
        if (bucket == 2) {
            return new MockOutcome("FAILED", "MODEL_ACTION_ERROR", steps, latencyMs, tokenIn, cachedTokens, tokenOut);
        }
        return new MockOutcome("SUCCESS", "NONE", steps, latencyMs, tokenIn, cachedTokens, tokenOut);
    }

    static BigDecimal calculateCost(int tokenIn, int cachedTokens, int tokenOut) {
        BigDecimal nonCached = BigDecimal.valueOf((long) tokenIn - cachedTokens);
        BigDecimal cached = BigDecimal.valueOf(cachedTokens);
        BigDecimal output = BigDecimal.valueOf(tokenOut);
        BigDecimal raw = nonCached.multiply(PRICE_INPUT)
                .add(cached.multiply(PRICE_CACHED))
                .add(output.multiply(PRICE_OUTPUT));
        return raw.divide(MILLION, 6, RoundingMode.HALF_UP);
    }

    private static String compactUuid() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private record MockOutcome(String outcome, String failureCategory, int steps, int latencyMs,
                               int tokenIn, int cachedTokens, int tokenOut) {
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
