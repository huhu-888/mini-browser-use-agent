package com.minibrowser.server.m5.api;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/**
 * M5 对外 DTO，字段与 openapi v0.1.json 的 M5 schema 一一对应。
 *
 * <p>为什么用 record 而不是直接复用生成类：生成类只保证「类型约束在编译期生效」，
 * 而 Controller 直接吐 DTO 的写法与 M2 一致；两边的字段名靠这里的 @JsonProperty 对齐契约。
 */
public final class WorkflowDtos {

    private WorkflowDtos() {
    }

    /**
     * 模板里的单个参数定义。
     *
     * <p>{@code default} 是 Java 关键字，字段只能改名 + @JsonProperty 保住契约里的 JSON 名。
     */
    public record InputParam(
            String name,
            String type,
            @JsonProperty("default") String defaultValue,
            Boolean required) {
    }

    /** 创建 / 更新模板的请求体（PUT 整量替换）。projectId 走 X-Project-Id 头，不接受在 body 里。 */
    public record UpsertRequest(
            String name,
            String description,
            String goalTemplate,
            String startUrlTemplate,
            List<InputParam> inputParams,
            String profileId,
            Integer profileVersion,
            String outputFormat,
            Integer maxSteps,
            Integer deadlineSeconds,
            Integer budgetTokens) {
    }

    /** 模板详情（契约 Workflow）。 */
    public record WorkflowView(
            String id,
            String name,
            String description,
            String goalTemplate,
            String startUrlTemplate,
            List<InputParam> inputParams,
            String profileId,
            Integer profileVersion,
            String outputFormat,
            int maxSteps,
            int deadlineSeconds,
            int budgetTokens,
            long createdAt,
            Long updatedAt) {
    }

    /** 列表项（契约 WorkflowSummary）。 */
    public record Summary(
            String id,
            String name,
            String description,
            long createdAt,
            Long updatedAt) {
    }

    /** 分页列表（契约 WorkflowList）。 */
    public record ListPage(
            List<Summary> items,
            int page,
            int size,
            long total) {
    }

    /** 运行入参（契约 RunWorkflowRequest）：前端只传参数值，渲染在服务端做。 */
    public record RunRequest(Map<String, Object> params) {
    }

    /** 运行响应（契约 RunWorkflowResponse）。 */
    public record RunResponse(
            long workflowRunId,
            String taskId,
            String runId) {
    }

    /** 一次运行的历史留痕（契约 WorkflowRun）。 */
    public record RunView(
            long id,
            String workflowId,
            String taskId,
            String runId,
            String renderedGoal,
            String renderedStartUrl,
            Map<String, Object> paramsSnapshot,
            long createdAt) {
    }

    /** 运行历史分页（契约 WorkflowRunList）。 */
    public record RunListPage(
            List<RunView> items,
            int page,
            int size,
            long total) {
    }
}
