package com.minibrowser.server.m5.service;

/**
 * 提交一个任务给 M3 的出口。
 *
 * <p>抽成接口而不是直接在 Service 里写 HTTP：M3 的服务端实现尚未落地（m3 包目前只有
 * package-info），一期联调和演示要能跑通，所以本地先挂一个 Mock 实现；M3 上库后
 * 把 {@code app.m5.m3.mode} 切成 http 即可，Service 不用改一行。
 *
 * <p>只暴露 M5 真正需要的一个动作：提交任务、拿回 taskId/runId。M5 不关心 M3 的
 * 内部状态机，也不复制它的状态。
 */
public interface RunTaskGateway {

    /**
     * 提交一次运行。
     *
     * @param projectId     用户所属项目，转成 X-Project-Id 头透传
     * @param authorization 前端带进来的 JWT 原样透传；为空则不带头（M1 鉴权尚未接入）
     */
    CreatedRun submit(String projectId, String authorization, RunTaskCommand command);

    /**
     * 组装给 M3 {@code POST /runs} 的入参。
     *
     * <p>{@code source} 固定 WORKFLOW：契约写明由调用方声明、M3 不推断，
     * 不传会被记成 MANUAL，任务列表里就分不出工作流任务。
     */
    record RunTaskCommand(
            String goal,
            String startUrl,
            String profileId,
            Integer profileVersion,
            int maxSteps,
            int deadlineSeconds,
            int budgetTokens,
            String source) {
    }

    /** M3 202 响应里 M5 关心的三个值。 */
    record CreatedRun(String taskId, String runId, String status) {
    }
}
