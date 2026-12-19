package com.minibrowser.server.m5.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * M3 未落地时的本地替身：直接返回一对假的 taskId / runId。
 *
 * <p>存在的理由很具体：M3 的服务端实现还没写（m3 包只有 package-info），但 M5 的
 * 验收链路「建模板 → 换参数运行 → 历史完整」必须能演示。所以一期默认用 Mock，
 * 让 M5 的渲染、留痕、历史查询这些**属于 M5 的逻辑**真的跑起来；只有最后那一跳是假的。
 *
 * <p><b>硬提醒</b>：Mock 产出的 taskId/runId 在 M3 里并不存在，点「去 M3 看执行过程」
 * 会 404。M3 上库后必须把 {@code app.m5.m3.mode} 切成 http。
 */
@Component
@ConditionalOnProperty(name = "app.m5.m3.mode", havingValue = "mock", matchIfMissing = true)
public class MockRunTaskGateway implements RunTaskGateway {

    private static final Logger log = LoggerFactory.getLogger(MockRunTaskGateway.class);

    public MockRunTaskGateway() {
        log.warn("M5 当前使用 Mock M3 客户端（app.m5.m3.mode=mock）：taskId/runId 是假的，"
                + "M3 的 POST /runs 落地后必须切到 http");
    }

    @Override
    public CreatedRun submit(String projectId, String authorization, RunTaskCommand command) {
        String taskId = UUID.randomUUID().toString();
        String runId = UUID.randomUUID().toString();
        log.info("M5(Mock M3) 受理运行: projectId={} source={} goal={}", projectId,
                command.source(), command.goal());
        return new CreatedRun(taskId, runId, "QUEUED");
    }
}
