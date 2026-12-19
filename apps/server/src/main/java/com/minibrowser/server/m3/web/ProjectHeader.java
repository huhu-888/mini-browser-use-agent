package com.minibrowser.server.m3.web;

/** X-Project-Id 的强校验入口：缺头/空白一律 403 project-mismatch（不是 400）。 */
public final class ProjectHeader {
    private ProjectHeader() {}

    public static String require(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            throw new M3ApiException(403, "project-mismatch", "缺少 X-Project-Id 请求头");
        }
        return projectId.trim();
    }
}
