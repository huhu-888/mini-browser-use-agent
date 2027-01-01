package com.minibrowser.server.m3.run;
import com.minibrowser.server.m3.entity.AgentRunEntity;
import com.minibrowser.server.m3.model.Actor;
import com.minibrowser.server.m3.model.RunStatus;
import com.minibrowser.server.m3.repo.AgentRunRepository;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

// M3 截止时间扫描（契约：超过 deadline_at 的运行由系统收口为 FAILED / LIMIT_TIME）。
@Component @lombok.RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class DeadlineScanner {
    private static final Set<String> TERMINAL = EnumSet.allOf(RunStatus.class).stream()
            .filter(RunStatus::terminal).map(Enum::name).collect(Collectors.toUnmodifiableSet());
    private final AgentRunRepository runRepo;
    private final RunFinisher finisher;
    @Scheduled(fixedDelayString = "${app.m3.deadline-scan-interval-ms:5000}",
            initialDelayString = "${app.m3.deadline-scan-initial-delay-ms:5000}")
    public void scanAndCloseExpired() {
        try {
            Instant now = Instant.now();
            List<AgentRunEntity> expired = runRepo.findByStatusNotInAndDeadlineAtLessThanEqual(TERMINAL, now);
            if (expired == null || expired.isEmpty()) return;
            for (AgentRunEntity run : expired) {
                if (run == null || run.getId() == null) continue;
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
