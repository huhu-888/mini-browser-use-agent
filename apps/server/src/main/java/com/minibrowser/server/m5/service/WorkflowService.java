package com.minibrowser.server.m5.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m5.api.WorkflowDtos;
import com.minibrowser.server.m5.domain.WorkflowEntity;
import com.minibrowser.server.m5.domain.WorkflowRepository;
import com.minibrowser.server.m5.domain.WorkflowRunEntity;
import com.minibrowser.server.m5.domain.WorkflowRunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * M5 的全部业务规则：模板 CRUD、参数渲染、运行编排。
 *
 * <p>Controller 不判断任何业务：只取 X-Project-Id、转发、包装状态码。参数合法性、
 * 占位符渲染、调用 M3 的顺序都收在这里。
 *
 * <p>两条与 M3 的边界：
 * <ul>
 *   <li>渲染在 M5 做，M3 只收渲染后的成品字符串。这样 renderedGoal 的留痕是服务端
 *       算出来的字面值，前端改不了。</li>
 *   <li>每次运行 = 新建 task + 新建 run（M5-03 定稿）。POST /runs 没有 taskId 入参，
 *       复用 task 会让 TaskDetail 的创建快照失真，所以 M5 用自己的 workflow_run 追溯。</li>
 * </ul>
 */
@Service
public class WorkflowService {

    private static final Logger log = LoggerFactory.getLogger(WorkflowService.class);

    private static final int DEFAULT_MAX_STEPS = 30;
    private static final int DEFAULT_DEADLINE_SECONDS = 600;
    private static final int DEFAULT_BUDGET_TOKENS = 200_000;

    /** 契约里渲染后 goal 的上限（RunTaskRequest.goal maxLength）。 */
    private static final int MAX_RENDERED_GOAL = 2000;

    private final WorkflowRepository workflows;
    private final WorkflowRunRepository runs;
    private final RunTaskGateway runTaskGateway;
    private final ObjectMapper json;
    private final boolean seedStarter;

    public WorkflowService(WorkflowRepository workflows,
                           WorkflowRunRepository runs,
                           RunTaskGateway runTaskGateway,
                           ObjectMapper json,
                           @Value("${app.m5.seed-starter:true}") boolean seedStarter) {
        this.workflows = workflows;
        this.runs = runs;
        this.runTaskGateway = runTaskGateway;
        this.json = json;
        this.seedStarter = seedStarter;
    }

    public WorkflowDtos.WorkflowView create(String projectId, WorkflowDtos.UpsertRequest req) {
        WorkflowDtos.UpsertRequest valid = validate(req);

        WorkflowEntity e = new WorkflowEntity();
        e.setId(UUID.randomUUID().toString());
        e.setProjectId(projectId);
        apply(e, valid);
        e.setCreatedAt(Instant.now());
        workflows.save(e);

        return toView(e);
    }

    public WorkflowDtos.ListPage list(String projectId, int page, int size) {
        if (seedStarter) {
            ensureStarterTemplates(projectId);
        }
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), 100);
        Page<WorkflowEntity> result = workflows.findByProjectIdOrderByCreatedAtDesc(
                projectId, PageRequest.of(safePage, safeSize));

        List<WorkflowDtos.Summary> items = result.getContent().stream()
                .map(w -> new WorkflowDtos.Summary(
                        w.getId(), w.getName(), w.getDescription(),
                        w.getCreatedAt().toEpochMilli(), epochOrNull(w.getUpdatedAt())))
                .toList();
        return new WorkflowDtos.ListPage(items, safePage, safeSize, result.getTotalElements());
    }

    /**
     * 保证每个项目的列表里始终有这 3 个示例模板：按「名称」判重，缺哪条补哪条。
     *
     * <p>不再是「项目为空才补」：那样一旦用户建了自己的模板，示例就再也看不到了。
     * 现在的口径是——每位用户在自己的项目下都有一份独立的 3 条（id 各不相同），
     * 已有的模板不受影响，也不会被示例覆盖。
     *
     * <p>为什么放在读路径上：{@code workflow} 按 project_id 隔离，种子写不成静态 SQL
     * （项目 id 是运行时生成的），而「建项目」的钩子在 M1，M5 不该去改别人模块。
     * 判重 + synchronized 保证幂等，连点两次不会种出 6 条。
     *
     * <p>已知代价：把示例删掉后，下次打开列表会重新出现（这是「人人都有」的必然结果）。
     * 不想要这个行为就把 {@code M5_SEED_STARTER} 设成 false。
     */
    private synchronized void ensureStarterTemplates(String projectId) {
        Set<String> existing = new HashSet<>();
        workflows.findByProjectIdOrderByCreatedAtDesc(projectId, PageRequest.of(0, 100))
                .getContent()
                .forEach(e -> existing.add(e.getName()));

        List<StarterTemplate> starters = List.of(
                // 三个都刻意选静态页（example.com/.org/.net 同一套）：无登录墙、无弹窗、
                // 无搜索框，一步就能收；第三个用完整 URL 参数，演示「参数不一定非是域名」。
                new StarterTemplate("示例：打开站点并记录标题",
                        "最容易跑通的一个：静态页、无登录，一步就能拿到标题",
                        "打开 {site}，记录页面标题和正文第一句", "https://{site}",
                        "[{\"name\":\"site\",\"type\":\"string\",\"required\":true,\"default\":\"example.com\"}]"),
                new StarterTemplate("示例：只记录正文第一句",
                        "同一个站点换一种目标表述，用来看同一模板多次运行的历史",
                        "打开 {site}，只记录正文第一句", "https://{site}",
                        "[{\"name\":\"site\",\"type\":\"string\",\"required\":true,\"default\":\"example.org\"}]"),
                new StarterTemplate("示例：按完整网址打开",
                        "参数直接给完整 URL，起始网址不必是同一个站点",
                        "打开 {url}，记录页面标题", "{url}",
                        "[{\"name\":\"url\",\"type\":\"string\",\"required\":true,\"default\":\"https://example.net\"}]"));

        int added = 0;
        for (StarterTemplate starter : starters) {
            if (existing.contains(starter.name())) {
                continue;
            }
            seed(projectId, starter);
            added++;
        }
        if (added > 0) {
            log.info("M5 已为项目 {} 补齐 {} 个示例模板（M5_SEED_STARTER=false 可关闭）", projectId, added);
        }
    }

    /** 一个示例模板的定义，只在补齐时用一次。 */
    private record StarterTemplate(String name, String description,
                                   String goalTemplate, String startUrlTemplate, String inputParams) {
    }

    private void seed(String projectId, StarterTemplate starter) {
        WorkflowEntity e = new WorkflowEntity();
        e.setId(UUID.randomUUID().toString());
        e.setProjectId(projectId);
        e.setName(starter.name());
        e.setDescription(starter.description());
        e.setGoalTemplate(starter.goalTemplate());
        e.setStartUrlTemplate(starter.startUrlTemplate());
        e.setInputParams(starter.inputParams());
        e.setMaxSteps(DEFAULT_MAX_STEPS);
        e.setDeadlineSeconds(DEFAULT_DEADLINE_SECONDS);
        e.setBudgetTokens(DEFAULT_BUDGET_TOKENS);
        e.setCreatedAt(Instant.now());
        workflows.save(e);
    }

    public WorkflowDtos.WorkflowView get(String projectId, String workflowId) {
        return toView(require(projectId, workflowId));
    }

    public WorkflowDtos.WorkflowView update(String projectId, String workflowId,
                                            WorkflowDtos.UpsertRequest req) {
        WorkflowEntity e = require(projectId, workflowId);
        apply(e, validate(req));
        // 显式写一次 updatedAt：save 走 merge，@PreUpdate 作用在合并后的副本上，
        // 这里不写的话本次响应里的 updatedAt 会是 null（库里其实有值）。
        e.setUpdatedAt(Instant.now());
        workflows.save(e);
        return toView(e);
    }

    /**
     * 运行一次：读模板 → 渲染 → 调 M3 → 写留痕。
     *
     * <p><b>这个方法刻意不加 @Transactional</b>：中间要发一次 HTTP 给 M3，把网络 IO 包进
     * 数据库事务会一直占着连接，上游慢就把连接池拖死。模板读取和留痕写入各自是独立事务
     * （Repository 单次调用自带），失败了错的只是这一次运行，不会留下半条脏数据。
     */
    public WorkflowDtos.RunResponse run(String projectId, String workflowId,
                                        WorkflowDtos.RunRequest req, String authorization) {
        WorkflowEntity e = require(projectId, workflowId);

        Map<String, Object> values = req == null || req.params() == null
                ? Map.of()
                : req.params();
        List<WorkflowDtos.InputParam> defs = parseParams(e.getInputParams());

        String goal = render(e.getGoalTemplate(), defs, values, "goalTemplate");
        String startUrl = render(e.getStartUrlTemplate(), defs, values, "startUrlTemplate");

        if (goal.length() > MAX_RENDERED_GOAL) {
            throw new ApiException(400, "invalid-argument",
                    "渲染后的 goal 长度 " + goal.length() + " 超过契约上限 " + MAX_RENDERED_GOAL
                            + "，请缩短 goalTemplate 或参数值");
        }
        if (!startUrl.startsWith("http://") && !startUrl.startsWith("https://")) {
            throw new ApiException(400, "invalid-argument",
                    "渲染后的 startUrl 不是 http/https 地址：" + startUrl);
        }

        RunTaskGateway.CreatedRun created = runTaskGateway.submit(projectId, authorization,
                new RunTaskGateway.RunTaskCommand(
                        goal, startUrl,
                        e.getProfileId(), e.getProfileVersion(),
                        e.getMaxSteps(), e.getDeadlineSeconds(), e.getBudgetTokens(),
                        "WORKFLOW"));

        WorkflowRunEntity run = new WorkflowRunEntity();
        run.setProjectId(projectId);
        run.setWorkflowId(e.getId());
        run.setTaskId(created.taskId());
        run.setRunId(created.runId());
        run.setRenderedGoal(goal);
        run.setRenderedStartUrl(startUrl);
        run.setParamsSnapshot(writeJson(values));
        run.setCreatedAt(Instant.now());
        runs.save(run);

        log.info("M5 运行已提交: workflowId={} taskId={} runId={}", e.getId(), created.taskId(), created.runId());
        return new WorkflowDtos.RunResponse(run.getId(), created.taskId(), created.runId());
    }

    public WorkflowDtos.RunListPage listRuns(String projectId, String workflowId, int page, int size) {
        require(projectId, workflowId);
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), 100);
        Page<WorkflowRunEntity> result = runs.findByWorkflowIdAndProjectIdOrderByCreatedAtDesc(
                workflowId, projectId, PageRequest.of(safePage, safeSize));

        List<WorkflowDtos.RunView> items = result.getContent().stream()
                .map(r -> new WorkflowDtos.RunView(
                        r.getId(), r.getWorkflowId(), r.getTaskId(), r.getRunId(),
                        r.getRenderedGoal(), r.getRenderedStartUrl(),
                        readMap(r.getParamsSnapshot()), r.getCreatedAt().toEpochMilli()))
                .toList();
        return new WorkflowDtos.RunListPage(items, safePage, safeSize, result.getTotalElements());
    }

    // ------------------------------------------------------------------
    // 内部：校验 / 渲染 / 映射
    // ------------------------------------------------------------------

    private WorkflowEntity require(String projectId, String workflowId) {
        return workflows.findByIdAndProjectId(workflowId, projectId)
                .orElseThrow(() -> new ApiException(404, "workflow-not-found",
                        "工作流模板不存在或不属于当前项目：" + workflowId));
    }

    /**
     * 参数校验，返回补全默认值后的请求。
     *
     * <p>手写而不是 @Valid：@Valid 失败抛 MethodArgumentNotValidException，会落到全局兜底
     * 变成 500，而契约要求 400 invalid-argument。校验写在这里也能一次说完所有问题。
     */
    private WorkflowDtos.UpsertRequest validate(WorkflowDtos.UpsertRequest req) {
        if (req == null) {
            throw new ApiException(400, "invalid-argument", "请求体不能为空");
        }
        requireText(req.name(), "name", 128);
        requireText(req.goalTemplate(), "goalTemplate", 4000);
        requireText(req.startUrlTemplate(), "startUrlTemplate", 4000);
        checkOptionalLength(req.description(), "description", 512);
        checkOptionalLength(req.outputFormat(), "outputFormat", 2000);

        String profileId = blankToNull(req.profileId());
        Integer profileVersion = req.profileVersion();
        // 契约：profileId 与 profileVersion 成对出现，只给一个返 400（M3 侧同样强校验）
        if ((profileId == null) != (profileVersion == null)) {
            throw new ApiException(400, "invalid-argument",
                    "profileId 与 profileVersion 必须成对提供：只给一个时 M3 会直接拒收");
        }
        if (profileId != null && !profileId.matches("^prof_[A-Za-z0-9_]+$")) {
            throw new ApiException(400, "invalid-argument",
                    "profileId 必须形如 prof_xxx（与 C5 ProfileMeta.profileId 同一写法）：" + profileId);
        }

        List<WorkflowDtos.InputParam> params = req.inputParams() == null
                ? List.of()
                : req.inputParams();
        Set<String> seen = new HashSet<>();
        for (WorkflowDtos.InputParam p : params) {
            if (p == null) {
                throw new ApiException(400, "invalid-argument", "inputParams 里不允许出现空元素");
            }
            requireText(p.name(), "inputParams.name", 64);
            if (!seen.add(p.name())) {
                throw new ApiException(400, "invalid-argument", "参数名重复：" + p.name());
            }
            String type = p.type() == null ? "string" : p.type();
            if (!type.equals("string") && !type.equals("number") && !type.equals("boolean")) {
                throw new ApiException(400, "invalid-argument",
                        "参数 " + p.name() + " 的 type 只能是 string/number/boolean：" + type);
            }
        }

        return new WorkflowDtos.UpsertRequest(
                req.name().trim(),
                req.description(),
                req.goalTemplate(),
                req.startUrlTemplate(),
                params,
                profileId,
                profileVersion,
                req.outputFormat(),
                rangeOr(req.maxSteps(), DEFAULT_MAX_STEPS, 1, 60, "maxSteps"),
                rangeOr(req.deadlineSeconds(), DEFAULT_DEADLINE_SECONDS, 60, 3600, "deadlineSeconds"),
                rangeOr(req.budgetTokens(), DEFAULT_BUDGET_TOKENS, 10_000, 2_000_000, "budgetTokens"));
    }

    private void apply(WorkflowEntity e, WorkflowDtos.UpsertRequest req) {
        e.setName(req.name());
        e.setDescription(req.description());
        e.setGoalTemplate(req.goalTemplate());
        e.setStartUrlTemplate(req.startUrlTemplate());
        e.setInputParams(writeJson(req.inputParams()));
        e.setProfileId(req.profileId());
        e.setProfileVersion(req.profileVersion());
        e.setOutputFormat(req.outputFormat());
        e.setMaxSteps(req.maxSteps());
        e.setDeadlineSeconds(req.deadlineSeconds());
        e.setBudgetTokens(req.budgetTokens());
    }

    /**
     * 占位符渲染：把模板里的 {@code {参数名}} 换成本次的值。
     *
     * <p>取值顺序：本次显式传的值 → 参数定义里的 default → 缺失（required 则 400）。
     * 用字面替换而不是正则：参数值里出现 {@code $}、{@code \} 时正则替换会炸，
     * 而用户输入的 URL 里带这些字符很常见。
     */
    private String render(String template, List<WorkflowDtos.InputParam> defs,
                          Map<String, Object> values, String fieldName) {
        String out = template;
        for (WorkflowDtos.InputParam def : defs) {
            Object raw = values.get(def.name());
            String value = raw == null ? null : String.valueOf(raw);
            if (value == null || value.isBlank()) {
                value = def.defaultValue();
            }
            boolean required = Boolean.TRUE.equals(def.required());
            if (value == null || value.isBlank()) {
                if (required) {
                    throw new ApiException(400, "invalid-argument",
                            fieldName + " 缺少必填参数 " + def.name() + "，且该参数没有默认值");
                }
                value = "";
            }
            out = out.replace("{" + def.name() + "}", value);
        }
        return out;
    }

    private WorkflowDtos.WorkflowView toView(WorkflowEntity e) {
        return new WorkflowDtos.WorkflowView(
                e.getId(), e.getName(), e.getDescription(),
                e.getGoalTemplate(), e.getStartUrlTemplate(),
                parseParams(e.getInputParams()),
                e.getProfileId(), e.getProfileVersion(), e.getOutputFormat(),
                e.getMaxSteps(), e.getDeadlineSeconds(), e.getBudgetTokens(),
                e.getCreatedAt().toEpochMilli(), epochOrNull(e.getUpdatedAt()));
    }

    private List<WorkflowDtos.InputParam> parseParams(String jsonText) {
        if (jsonText == null || jsonText.isBlank()) {
            return List.of();
        }
        try {
            List<WorkflowDtos.InputParam> parsed = json.readValue(
                    jsonText, new TypeReference<List<WorkflowDtos.InputParam>>() {
                    });
            return parsed == null ? List.of() : new ArrayList<>(parsed);
        } catch (Exception ex) {
            // 库里的 JSON 只由本模块写入，读不出来说明数据被外部改坏了，属于服务端问题
            throw new ApiException(500, "internal", "模板的 inputParams 不是合法 JSON，请检查数据");
        }
    }

    private String writeJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return json.writeValueAsString(value);
        } catch (Exception ex) {
            throw new ApiException(500, "internal", "参数序列化失败");
        }
    }

    private Map<String, Object> readMap(String jsonText) {
        if (jsonText == null || jsonText.isBlank()) {
            return Map.of();
        }
        try {
            return json.readValue(jsonText, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private static void requireText(String value, String field, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new ApiException(400, "invalid-argument", field + " 不能为空");
        }
        if (value.length() > maxLength) {
            throw new ApiException(400, "invalid-argument",
                    field + " 长度 " + value.length() + " 超过上限 " + maxLength);
        }
    }

    private static void checkOptionalLength(String value, String field, int maxLength) {
        if (value != null && value.length() > maxLength) {
            throw new ApiException(400, "invalid-argument",
                    field + " 长度 " + value.length() + " 超过上限 " + maxLength);
        }
    }

    private static int rangeOr(Integer value, int fallback, int min, int max, String field) {
        if (value == null) {
            return fallback;
        }
        if (value < min || value > max) {
            throw new ApiException(400, "invalid-argument",
                    field + " 必须在 " + min + "~" + max + " 之间：" + value);
        }
        return value;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static Long epochOrNull(Instant instant) {
        return instant == null ? null : instant.toEpochMilli();
    }
}
