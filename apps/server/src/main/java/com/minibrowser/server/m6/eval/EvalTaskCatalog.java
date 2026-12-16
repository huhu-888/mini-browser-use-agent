package com.minibrowser.server.m6.eval;

import java.util.List;

/**
 * Week2 mock 阶段的默认评测子集。
 *
 * <p>contracts 当前没有定义 MiniWoB++ 子集目录；未传/传空 taskIds 时使用这份固定
 * 列表（20 个任务，设计口径为 20 任务 × 20 步）。后续接入真实任务集后，由上游
 * 目录替换这里，而不是让前端自己编 taskId。
 */
final class EvalTaskCatalog {

    private static final List<String> DEFAULT_TASKS = List.of(
            "miniwob.click-button",
            "miniwob.click-checkboxes",
            "miniwob.click-dialog",
            "miniwob.click-link",
            "miniwob.click-option",
            "miniwob.click-tab",
            "miniwob.click-test",
            "miniwob.click-widget",
            "miniwob.copy-paste",
            "miniwob.enter-text",
            "miniwob.focus-text",
            "miniwob.login-user",
            "miniwob.navigate-tree",
            "miniwob.choose-date",
            "miniwob.choose-list",
            "miniwob.scroll-bottom",
            "miniwob.scroll-top",
            "miniwob.simple-algebra",
            "miniwob.use-autocomplete",
            "miniwob.use-spinner"
    );

    private EvalTaskCatalog() {
    }

    static List<String> defaultTasks() {
        return DEFAULT_TASKS;
    }

    /** 显式传入的 taskIds 必须来自当前固定子集目录，未知任务直接走请求校验错误。 */
    static boolean contains(String taskId) {
        return taskId != null && DEFAULT_TASKS.contains(taskId);
    }
}
