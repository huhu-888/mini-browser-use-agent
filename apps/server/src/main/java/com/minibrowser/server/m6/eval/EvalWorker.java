package com.minibrowser.server.m6.eval;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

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
        if (runId == null || runId.isBlank()) {
            return;
        }
        try {
            executor.execute(() -> execute(runId));
        } catch (RuntimeException ex) {
            // 执行器已关闭（应用正在停机）时不能把异常抛给调用方事务；run 仍为 QUEUED，重启后由 recoverOnStartup 接管。
            log.error("M6 eval worker could not dispatch run {}; it will be recovered on restart", runId, ex);
        }
    }

    /**
     * 启动恢复：单实例进程上次退出时可能遗留未完成批次。
     *
     * <ul>
     *   <li>QUEUED：事务已提交但 worker 未来得及执行（或执行器拒绝），重新跑一遍；</li>
     *   <li>RUNNING：断点续跑；已终态的任务跳过，停在 RUNNING 的孤儿任务记为 ENV_ERROR，其余 QUEUED 继续。</li>
     * </ul>
     */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverOnStartup() {
        List<String> unfinished;
        try {
            unfinished = runs.findByStatusInOrderByCreatedAtAsc(List.of("QUEUED", "RUNNING")).stream()
                    .map(EvalRunEntity::getId)
                    .toList();
        } catch (Exception ex) {
            log.error("M6 eval worker could not scan unfinished runs on startup", ex);
            return;
        }
        if (unfinished.isEmpty()) {
            return;
        }
        log.info("M6 eval worker recovering {} unfinished run(s) on startup", unfinished.size());
        for (String runId : unfinished) {
            dispatch(runId);
        }
    }

    private void execute(String runId) {
        try {
            if (!Boolean.TRUE.equals(tx.execute(status -> beginOrResumeRun(runId)))) {
                return;
            }
            List<String> taskIds = tx.execute(status -> {
                EvalRunEntity run = runs.findById(runId).orElse(null);
                if (run == null) {
                    throw new IllegalStateException("eval run disappeared before execution: " + runId);
                }
                List<EvalTaskEntity> rows = tasks.findByRunIdOrderByTaskIdAsc(runId);
                if (rows.isEmpty() || rows.size() != run.getTotalTasks()) {
                    throw new IllegalStateException("eval task snapshot mismatch for run " + runId
                            + ": totalTasks=" + run.getTotalTasks() + ", rows=" + rows.size());
                }
                return rows.stream().map(EvalTaskEntity::getTaskId).toList();
            });
            if (taskIds == null) {
                throw new IllegalStateException("eval task snapshot unavailable for run " + runId);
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

    private Boolean beginOrResumeRun(String runId) {
        EvalRunEntity run = runs.findByIdForUpdate(runId).orElse(null);
        if (run == null) {
            log.warn("M6 eval worker skipped missing run {}", runId);
            return false;
        }
        if ("QUEUED".equals(run.getStatus())) {
            run.setStatus("RUNNING");
            if (run.getStartedAt() == null) {
                run.setStartedAt(Instant.now());
            }
            runs.save(run);
            return true;
        }
        if ("RUNNING".equals(run.getStatus())) {
            // 只有残留的 RUNNING 批次会走到这里（启动恢复）；终态批次永远不重跑。
            log.info("M6 eval worker resuming unfinished run {}", runId);
            return true;
        }
        return false;
    }

    private void processTask(String runId, String taskId) {
        // 先锁 run，再检查状态：cancel 也会锁同一行，保证 CANCELLED 不会被结果覆盖。
        EvalRunEntity run = runs.findByIdForUpdate(runId).orElse(null);
        if (run == null || !"RUNNING".equals(run.getStatus())) {
            return;
        }
        EvalTaskEntity task = tasks.findByRunIdAndTaskId(runId, taskId).orElse(null);
        if (task == null) {
            throw new IllegalStateException("eval task row missing: run=" + runId + ", taskId=" + taskId);
        }
        if ("RUNNING".equals(task.getStatus())) {
            // 上一进程在该任务执行中途退出：标记为环境错误并保留 attempt，不重试、不伪装成模型失败。
            recordEnvironmentError(run, task, taskId);
            return;
        }
        if (!"QUEUED".equals(task.getStatus())) {
            // 断点续跑时已终态的任务直接跳过（结果已落库）；CANCELLED 由 cancel 负责。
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

    private void recordEnvironmentError(EvalRunEntity run, EvalTaskEntity task, String taskId) {
        Instant now = Instant.now();
        if (!hasResult(run.getId(), task.getId())) {
            EvalResultEntity result = new EvalResultEntity();
            result.setId("res_" + compactUuid());
            result.setTaskPk(task.getId());
            result.setRunId(run.getId());
            result.setOutcome("ERROR");
            result.setFailureCategory("ENV_ERROR");
            result.setSteps(0);
            Instant startedAt = task.getStartedAt();
            long elapsed = startedAt == null ? 0L : Math.max(0L, now.toEpochMilli() - startedAt.toEpochMilli());
            result.setLatencyMs((int) Math.min(Integer.MAX_VALUE, elapsed));
            result.setTokenIn(0);
            result.setTokenOut(0);
            result.setCachedTokens(0);
            result.setCost(BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP));
            result.setCreatedAt(now);
            results.save(result);
        }
        task.setStatus("ERROR");
        task.setFinishedAt(now);
        tasks.save(task);
        run.setFinishedTasks((int) results.countByRunId(run.getId()));
        runs.save(run);
        log.warn("M6 eval task {} in run {} was interrupted in a previous process; recorded ENV_ERROR", taskId, run.getId());
    }

    private boolean hasResult(String runId, String taskPk) {
        return results.findByRunId(runId).stream().anyMatch(r -> taskPk.equals(r.getTaskPk()));
    }

    private void finishRun(String runId) {
        EvalRunEntity run = runs.findByIdForUpdate(runId).orElse(null);
        if (run == null || !"RUNNING".equals(run.getStatus())) {
            return;
        }
        List<EvalTaskEntity> rows = tasks.findByRunIdOrderByTaskIdAsc(runId);
        long resultCount = results.countByRunId(runId);
        boolean allTerminal = rows.stream().allMatch(task -> isTerminalTaskStatus(task.getStatus()));
        boolean complete = allTerminal
                && rows.size() == run.getTotalTasks()
                && resultCount == run.getTotalTasks();
        if (!complete) {
            log.warn("M6 eval run {} did not complete cleanly: tasks={}, totalTasks={}, results={}, allTerminal={}",
                    runId, rows.size(), run.getTotalTasks(), resultCount, allTerminal);
        }
        run.setStatus(complete ? "SUCCEEDED" : "FAILED");
        run.setFinishedTasks((int) resultCount);
        run.setFinishedAt(Instant.now());
        runs.save(run);
    }

    private void failRun(String runId) {
        EvalRunEntity run = runs.findByIdForUpdate(runId).orElse(null);
        if (run == null || (!"QUEUED".equals(run.getStatus()) && !"RUNNING".equals(run.getStatus()))) {
            return;
        }
        Instant now = Instant.now();
        Map<String, EvalResultEntity> existing = results.findByRunId(runId).stream()
                .collect(Collectors.toMap(EvalResultEntity::getTaskPk, r -> r, (a, b) -> a));
        for (EvalTaskEntity task : tasks.findByRunIdOrderByTaskIdAsc(runId)) {
            if (isTerminalTaskStatus(task.getStatus())) {
                continue;
            }
            if (!existing.containsKey(task.getId())) {
                EvalResultEntity result = new EvalResultEntity();
                result.setId("res_" + compactUuid());
                result.setTaskPk(task.getId());
                result.setRunId(runId);
                result.setOutcome("ERROR");
                result.setFailureCategory("ENV_ERROR");
                result.setSteps(0);
                result.setLatencyMs(0);
                result.setTokenIn(0);
                result.setTokenOut(0);
                result.setCachedTokens(0);
                result.setCost(BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP));
                result.setCreatedAt(now);
                results.save(result);
            }
            task.setStatus("ERROR");
            task.setFinishedAt(now);
            tasks.save(task);
        }
        run.setStatus("FAILED");
        run.setFinishedTasks((int) results.countByRunId(runId));
        run.setFinishedAt(now);
        runs.save(run);
    }

    private static boolean isTerminalTaskStatus(String status) {
        return "SUCCEEDED".equals(status) || "FAILED".equals(status)
                || "ERROR".equals(status) || "CANCELLED".equals(status);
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
