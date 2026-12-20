package com.minibrowser.server.m3.run;

import com.minibrowser.server.m3.entity.AgentRunEntity;
import com.minibrowser.server.m3.model.Actor;
import com.minibrowser.server.m3.model.RunStatus;
import com.minibrowser.server.m3.repo.AgentRunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * M3 截止时间扫描（契约：超过 deadline_at 的运行由系统收口为 FAILED / LIMIT_TIME）。
 *
 * <p>每个 app.m3.deadline-scan-interval-ms（默认 5s）扫一次所有非终态且 deadline_at ≤ now 的 run，
 * 逐个调用 {@link RunFinisher#stopRun(String, String, Actor)}（reason=deadline，actor=SYSTEM），
 * 由收尾器保证终态有且只有一条 run.finished。CAS 失败（并发 stop/完成）静默跳过，不重复收尾。
 *
 * <p>调度方法内异常一律自行吞掉并记日志，避免中断后续节拍；单个 run 的失败不影响其它 run。
 */
@Component
public class DeadlineScanner {

    private static final Logger log = LoggerFactory.getLogger(DeadlineScanner.class);
    private static final Set<String> TERMINAL = EnumSet.allOf(RunStatus.class).stream()
            .filter(RunStatus::terminal).map(Enum::name).collect(Collectors.toUnmodifiableSet());

    private final AgentRunRepository runRepo;
    private final RunFinisher finisher;

    public DeadlineScanner(AgentRunRepository runRepo, RunFinisher finisher) {
        this.runRepo = runRepo;
        this.finisher = finisher;
    }

    @Scheduled(fixedDelayString = "${app.m3.deadline-scan-interval-ms:5000}",
            initialDelayString = "${app.m3.deadline-scan-initial-delay-ms:5000}")
    public void scanAndCloseExpired() {
        try {
            Instant now = Instant.now();
            List<AgentRunEntity> expired = runRepo.findByStatusNotInAndDeadlineAtLessThanEqual(TERMINAL, now);
            if (expired == null || expired.isEmpty()) {
                return;
            }
            for (AgentRunEntity run : expired) {
                if (run == null || run.getId() == null) {
                    continue;
                }
                try {
                    boolean closed = finisher.stopRun(run.getId(), "deadline", Actor.SYSTEM);
                    if (closed) {
                        log.info("m3 deadline scanner closed runId={} status={} deadlineAt={}",
                                run.getId(), run.getStatus(), run.getDeadlineAt());
                    }
                } catch (Exception ex) {
                    log.warn("m3 deadline scanner failed runId={}: {}", run.getId(), ex.toString());
                }
            }
        } catch (Exception ex) {
            log.warn("m3 deadline scan aborted: {}", ex.toString());
        }
    }
}
