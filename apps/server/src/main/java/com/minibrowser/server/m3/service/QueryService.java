package com.minibrowser.server.m3.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m3.client.M3ClientException;
import com.minibrowser.server.m3.client.MediaClient;
import com.minibrowser.server.m3.client.SessionClient;
import com.minibrowser.server.m3.client.SessionStatusInfo;
import com.minibrowser.server.m3.entity.AgentRunArtifactEntity;
import com.minibrowser.server.m3.entity.AgentRunEntity;
import com.minibrowser.server.m3.entity.AgentRunEventEntity;
import com.minibrowser.server.m3.entity.AgentTaskEntity;
import com.minibrowser.server.m3.model.ArtifactKind;
import com.minibrowser.server.m3.model.RunEventType;
import com.minibrowser.server.m3.model.RunStatus;
import com.minibrowser.server.m3.model.TaskSource;
import com.minibrowser.server.m3.repo.AgentRunArtifactRepository;
import com.minibrowser.server.m3.repo.AgentRunEventRepository;
import com.minibrowser.server.m3.repo.AgentRunRepository;
import com.minibrowser.server.m3.repo.AgentTaskRepository;
import com.minibrowser.server.m3.web.M3ApiException;
import com.minibrowser.server.m3.web.dto.M3Dtos;
import com.minibrowser.server.m3.web.dto.M3Dtos.CaseItem;
import com.minibrowser.server.m3.web.dto.M3Dtos.EvidenceShot;
import com.minibrowser.server.m3.web.dto.M3Dtos.RunArtifact;
import com.minibrowser.server.m3.web.dto.M3Dtos.RunArtifactPage;
import com.minibrowser.server.m3.web.dto.M3Dtos.RunDetail;
import com.minibrowser.server.m3.web.dto.M3Dtos.TaskDetail;
import com.minibrowser.server.m3.web.dto.M3Dtos.TaskEvent;
import com.minibrowser.server.m3.web.dto.M3Dtos.TaskEventPage;
import com.minibrowser.server.m3.web.dto.M3Dtos.TaskHistoryItem;
import com.minibrowser.server.m3.web.dto.M3Dtos.TaskList;
import com.minibrowser.server.m3.web.dto.M3Dtos.TaskSummary;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * M3 只读查询：run 详情 / 事件 / 产物 / 任务列表与详情。
 *
 * <p>只依赖 M3 自己的表与 m3.client 的跨模块 HTTP 客户端（不 import 其它模块实现）。
 * 事件与产物分页口径：升序、只返回 seq &gt; afterSeq、多取一条判断 hasMore、
 * 空页 nextAfterSeq 回显请求 afterSeq；每个 item 与外层都带 runId。
 */
@Service
public class QueryService {

    private static final Logger log = LoggerFactory.getLogger(QueryService.class);
    private static final int DEFAULT_LIMIT = 200;
    private static final int MAX_LIMIT = 500;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int TASK_HISTORY_LIMIT = 20;

    private final AgentRunRepository runRepository;
    private final AgentRunEventRepository eventRepository;
    private final AgentRunArtifactRepository artifactRepository;
    private final AgentTaskRepository taskRepository;
    private final SessionClient sessionClient;
    private final MediaClient mediaClient;
    private final ObjectMapper objectMapper;

    public QueryService(AgentRunRepository runRepository,
                        AgentRunEventRepository eventRepository,
                        AgentRunArtifactRepository artifactRepository,
                        AgentTaskRepository taskRepository,
                        SessionClient sessionClient,
                        MediaClient mediaClient,
                        ObjectMapper objectMapper) {
        this.runRepository = runRepository;
        this.eventRepository = eventRepository;
        this.artifactRepository = artifactRepository;
        this.taskRepository = taskRepository;
        this.sessionClient = sessionClient;
        this.mediaClient = mediaClient;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------ runs

    public RunDetail getRun(String projectId, String bearerToken, String runId) {
        return toRunDetail(requireRun(projectId, runId), projectId, bearerToken);
    }

    private RunDetail toRunDetail(AgentRunEntity r, String projectId, String bearerToken) {
        String sessionStatus = null;
        if (r.getSessionId() != null && !r.getSessionId().isBlank()) {
            try {
                SessionStatusInfo info = sessionClient.getSession(r.getSessionId(), projectId, bearerToken);
                if (info != null) {
                    sessionStatus = info.status();
                }
            } catch (M3ClientException ex) {
                // 404/409 表示会话已回收/已停：不返回该字段即可，绝不因此让 run 查询失败。
                if (ex.status() != 404 && ex.status() != 409) {
                    log.warn("现查 sessionStatus 失败 runId={} status={} code={}", r.getId(), ex.status(), ex.code());
                }
            } catch (RuntimeException ex) {
                log.warn("现查 sessionStatus 异常 runId={} error={}", r.getId(), ex.getClass().getSimpleName());
            }
        }

        List<EvidenceShot> evidence = new ArrayList<>();
        for (AgentRunArtifactEntity a : artifactRepository.findByRunIdAndIsEvidenceTrueOrderBySeqAsc(r.getId())) {
            evidence.add(new EvidenceShot(a.getStep(), a.getArtifactKey()));
        }

        return new RunDetail(
                r.getId(),
                r.getTaskId(),
                parseStatus(r.getStatus()),
                r.getSessionId(),
                sessionStatus,
                intVal(r.getControlVersion()),
                intVal(r.getStepsUsed()),
                intVal(r.getMaxSteps()),
                intVal(r.getBudgetTokens()),
                intVal(r.getTokensUsed()),
                intVal(r.getInputTokens()),
                intVal(r.getCachedTokens()),
                intVal(r.getOutputTokens()),
                r.getDurationMs(),
                parseResult(r.getResult()),
                r.getErrorCode(),
                r.getErrorMessage(),
                r.getFailureSeq(),
                evidence,
                epoch(r.getStartedAt()),
                epoch(r.getDeadlineAt()),
                epoch(r.getFinishedAt()),
                epoch(r.getEvidenceRetentionUntil()),
                epochOrZero(r.getCreatedAt()));
    }

    public TaskEventPage listRunEvents(String projectId, String runId, int afterSeq, Integer limitParam) {
        requireRun(projectId, runId);
        if (afterSeq < 0) {
            throw M3ApiException.invalidArgument("afterSeq 不能为负数");
        }
        int limit = normalizeLimit(limitParam);
        Pageable pageable = PageRequest.of(0, limit + 1);
        List<AgentRunEventEntity> rows = eventRepository
                .findByRunIdAndSeqGreaterThanOrderBySeqAsc(runId, afterSeq, pageable);
        boolean hasMore = rows.size() > limit;
        List<AgentRunEventEntity> page = hasMore ? rows.subList(0, limit) : rows;
        List<TaskEvent> items = new ArrayList<>(page.size());
        for (AgentRunEventEntity e : page) {
            items.add(toTaskEvent(runId, e));
        }
        int nextAfterSeq = items.isEmpty() ? afterSeq : items.get(items.size() - 1).seq();
        return new TaskEventPage(runId, items, nextAfterSeq, hasMore);
    }

    private TaskEvent toTaskEvent(String runId, AgentRunEventEntity e) {
        RunEventType type;
        try {
            type = RunEventType.fromWire(e.getType());
        } catch (RuntimeException ex) {
            log.warn("事件类型无法识别 runId={} seq={} type={}", runId, e.getSeq(), e.getType());
            type = null;
        }
        RunStatus status = e.getStatus() == null ? null : parseStatus(e.getStatus());
        return new TaskEvent(
                runId,
                intVal(e.getSeq()),
                e.getTsUtcMs() == null ? 0L : e.getTsUtcMs(),
                type,
                e.getActor(),
                e.getStep(),
                e.getAction(),
                status,
                e.getErrorCode(),
                e.getErrorMessage(),
                e.getScreenshotKey(),
                parsePayload(e.getPayload()));
    }

    public RunArtifactPage listRunArtifacts(String projectId, String runId, String kindParam,
                                            int afterSeq, Integer limitParam) {
        requireRun(projectId, runId);
        if (afterSeq < 0) {
            throw M3ApiException.invalidArgument("afterSeq 不能为负数");
        }
        ArtifactKind kind = parseArtifactKind(kindParam);
        int limit = normalizeLimit(limitParam);
        if (kind == ArtifactKind.VIDEO) {
            // 一期不产生录像产物：按契约恒返空数组，不触库。
            return new RunArtifactPage(runId, List.of(), afterSeq, false);
        }
        Pageable pageable = PageRequest.of(0, limit + 1);
        List<AgentRunArtifactEntity> rows = kind == null
                ? artifactRepository.findByRunIdAndSeqGreaterThanOrderBySeqAsc(runId, afterSeq, pageable)
                : artifactRepository.findByRunIdAndKindAndSeqGreaterThanOrderBySeqAsc(
                        runId, kind.name(), afterSeq, pageable);
        boolean hasMore = rows.size() > limit;
        List<AgentRunArtifactEntity> page = hasMore ? rows.subList(0, limit) : rows;
        List<RunArtifact> items = new ArrayList<>(page.size());
        for (AgentRunArtifactEntity a : page) {
            items.add(toRunArtifact(runId, a));
        }
        int nextAfterSeq = items.isEmpty() ? afterSeq : items.get(items.size() - 1).seq();
        return new RunArtifactPage(runId, items, nextAfterSeq, hasMore);
    }

    private RunArtifact toRunArtifact(String runId, AgentRunArtifactEntity a) {
        ArtifactKind kind = null;
        try {
            kind = a.getKind() == null ? null : ArtifactKind.valueOf(a.getKind());
        } catch (IllegalArgumentException ex) {
            log.warn("产物 kind 无法识别 runId={} seq={} kind={}", runId, a.getSeq(), a.getKind());
        }
        String contentPath = a.getContentPath();
        if (contentPath == null || contentPath.isBlank()) {
            contentPath = "/api/runs/" + runId + "/artifacts/content?seq=" + a.getSeq();
        }
        return new RunArtifact(
                a.getArtifactKey(),
                kind,
                a.getStep(),
                intVal(a.getSeq()),
                a.getTsUtcMs() == null ? 0L : a.getTsUtcMs(),
                a.getFileName(),
                a.getMimeType(),
                a.getSizeBytes() == null ? 0L : a.getSizeBytes(),
                a.getWidth(),
                a.getHeight(),
                contentPath,
                epoch(a.getRetentionUntil()));
    }

    /**
     * 解析 artifact 的短期可读地址。M3 只存永久相对路径，302 的 Location 每次现换签，
     * 因此不把任何预签名直链写进事件、产物表或响应体。
     */
    public String resolveArtifactLocation(String projectId, String bearerToken, String runId, Integer seq) {
        requireRun(projectId, runId);
        if (seq == null || seq < 1) {
            throw M3ApiException.invalidArgument("seq 必填且必须为正整数");
        }
        AgentRunArtifactEntity artifact = artifactRepository.findByRunIdAndSeq(runId, seq)
                .orElseThrow(() -> M3ApiException.notFound("artifact-not-found",
                        "该 run 在 seq=" + seq + " 处没有产物"));
        String key = artifact.getArtifactKey();
        try {
            String url = mediaClient.reSign(projectId, bearerToken, key);
            if (url == null || url.isBlank()) {
                throw new M3ClientException(502, "invalid-response", "媒体换签未返回 url");
            }
            return url;
        } catch (M3ClientException ex) {
            if (ex.status() == 404) {
                // 产物登记存在但对象已被清理/丢失：对客户端就是「这张图拿不到」。
                throw M3ApiException.notFound("artifact-not-found", "产物对象已不存在或已被清理");
            }
            log.warn("产物换签失败 runId={} seq={} status={} code={}", runId, seq, ex.status(), ex.code());
            throw new M3ApiException(500, "internal", "产物地址生成失败");
        }
    }

    // ------------------------------------------------------------------ tasks

    public TaskList listTasks(String projectId, Integer pageParam, Integer sizeParam,
                              String statusParam, String keywordParam) {
        int page = pageParam == null ? 0 : pageParam;
        int size = sizeParam == null ? 20 : sizeParam;
        if (page < 0) {
            throw M3ApiException.invalidArgument("page 不能为负数");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw M3ApiException.invalidArgument("size 必须在 1.." + MAX_PAGE_SIZE + " 之间");
        }
        List<RunStatus> statuses = parseStatusFilter(statusParam);
        String keyword = keywordParam == null ? null : keywordParam.trim();
        if (keyword != null && keyword.isEmpty()) {
            keyword = null;
        }
        if (keyword != null && keyword.length() > 100) {
            throw M3ApiException.invalidArgument("keyword 不能超过 100 个字符");
        }
        final String kw = keyword;
        final List<RunStatus> sts = statuses;
        Specification<AgentTaskEntity> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("projectId"), projectId));
            if (kw != null) {
                predicates.add(cb.like(cb.lower(root.get("title")),
                        "%" + kw.toLowerCase(Locale.ROOT) + "%"));
            }
            if (sts != null && !sts.isEmpty()) {
                Subquery<String> sq = query.subquery(String.class);
                Root<AgentRunEntity> r = sq.from(AgentRunEntity.class);
                sq.select(r.get("status"));
                List<String> names = new ArrayList<>(sts.size());
                for (RunStatus s : sts) names.add(s.name());
                sq.where(cb.equal(r.get("id"), root.get("currentRunId")),
                        r.get("status").in(names));
                predicates.add(root.get("currentRunId").in(sq));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
        Page<AgentTaskEntity> result = taskRepository.findAll(spec,
                PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt")));
        List<TaskSummary> items = new ArrayList<>(result.getNumberOfElements());
        for (AgentTaskEntity t : result.getContent()) {
            AgentRunEntity r = t.getCurrentRunId() == null ? null
                    : runRepository.findById(t.getCurrentRunId()).orElse(null);
            items.add(new TaskSummary(
                    t.getId(),
                    t.getTitle(),
                    t.getCurrentRunId(),
                    r == null || r.getStatus() == null ? null : parseStatus(r.getStatus()),
                    r == null ? null : r.getStepsUsed(),
                    r == null ? null : r.getMaxSteps(),
                    r == null ? null : r.getTokensUsed(),
                    r == null ? null : r.getDurationMs(),
                    r == null ? null : r.getResultSummary(),
                    epochOrZero(t.getCreatedAt()),
                    parseSource(t.getSource())));
        }
        return new TaskList(items, result.getTotalElements(), page, size);
    }

    public TaskDetail getTask(String projectId, String bearerToken, String taskId, String runIdParam) {
        AgentTaskEntity t = taskRepository.findByIdAndProjectId(taskId, projectId)
                .orElseThrow(() -> M3ApiException.notFound("task-not-found", "任务不存在或不属于当前项目"));
        String requestedRunId = runIdParam == null || runIdParam.isBlank() ? null : runIdParam.trim();
        AgentRunEntity selected = null;
        if (requestedRunId != null) {
            AgentRunEntity candidate = runRepository.findByIdAndProjectId(requestedRunId, projectId)
                    .orElseThrow(() -> M3ApiException.notFound("run-not-found", "指定的 run 不存在或不属于当前项目"));
            if (!taskId.equals(candidate.getTaskId())) {
                throw M3ApiException.notFound("run-not-found", "指定的 run 不属于该任务");
            }
            selected = candidate;
        } else if (t.getCurrentRunId() != null) {
            selected = runRepository.findByIdAndProjectId(t.getCurrentRunId(), projectId).orElse(null);
        }
        RunDetail currentRun = selected == null ? null : toRunDetail(selected, projectId, bearerToken);
        List<AgentRunEntity> runs = runRepository.findByTaskIdOrderByCreatedAtDesc(
                taskId, PageRequest.of(0, TASK_HISTORY_LIMIT));
        List<TaskHistoryItem> history = new ArrayList<>(runs.size());
        for (AgentRunEntity r : runs) {
            history.add(new TaskHistoryItem(r.getId(), parseStatus(r.getStatus()), r.getErrorCode(),
                    epochOrZero(r.getCreatedAt())));
        }
        return new TaskDetail(
                t.getId(),
                t.getTitle(),
                t.getGoal(),
                t.getStartUrl(),
                t.getCaseId(),
                t.getProfileId(),
                t.getProfileVersion(),
                epochOrZero(t.getCreatedAt()),
                currentRun,
                history,
                parseSource(t.getSource()));
    }

    // ---------------------------------------------------------------- helpers

    private AgentRunEntity requireRun(String projectId, String runId) {
        if (runId == null || runId.isBlank()) {
            throw M3ApiException.notFound("run-not-found", "run 不存在或不属于当前项目");
        }
        return runRepository.findByIdAndProjectId(runId, projectId)
                .orElseThrow(() -> M3ApiException.notFound("run-not-found", "run 不存在或不属于当前项目"));
    }

    private static int normalizeLimit(Integer limitParam) {
        int limit = limitParam == null ? DEFAULT_LIMIT : limitParam;
        if (limit < 1 || limit > MAX_LIMIT) {
            throw M3ApiException.invalidArgument("limit 必须在 1.." + MAX_LIMIT + " 之间");
        }
        return limit;
    }

    private static ArtifactKind parseArtifactKind(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return ArtifactKind.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw M3ApiException.invalidArgument("kind 只能是 SCREENSHOT 或 VIDEO");
        }
    }

    private static List<RunStatus> parseStatusFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        List<RunStatus> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            try {
                RunStatus s = RunStatus.valueOf(p.toUpperCase(Locale.ROOT));
                if (!out.contains(s)) out.add(s);
            } catch (IllegalArgumentException ex) {
                throw M3ApiException.invalidArgument("status 含非法值：" + p);
            }
        }
        return out.isEmpty() ? null : out;
    }

    private static TaskSource parseSource(String raw) {
        if (raw == null || raw.isBlank()) {
            return TaskSource.MANUAL;
        }
        try {
            return TaskSource.valueOf(raw);
        } catch (IllegalArgumentException ex) {
            return TaskSource.MANUAL;
        }
    }

    private static RunStatus parseStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return RunStatus.valueOf(raw);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private Map<String, Object> parseResult(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(raw);
            if (node == null || node.isNull()) return null;
            if (node.isObject()) {
                return objectMapper.convertValue(node,
                        objectMapper.getTypeFactory().constructMapType(java.util.LinkedHashMap.class,
                                String.class, Object.class));
            }
            return Map.of("value", objectMapper.convertValue(node, Object.class));
        } catch (Exception ex) {
            log.warn("run.result 不是合法 JSON，按原始文本包装返回：{}", ex.getMessage());
            return Map.of("raw", raw);
        }
    }

    private Map<String, Object> parsePayload(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(raw,
                    objectMapper.getTypeFactory().constructMapType(java.util.LinkedHashMap.class,
                            String.class, Object.class));
        } catch (Exception ex) {
            log.warn("事件 payload 不是合法 JSON 对象：{}", ex.getMessage());
            return Map.of("raw", raw);
        }
    }

    private static int intVal(Integer v) {
        return v == null ? 0 : v;
    }

    private static Long epoch(Instant t) {
        return t == null ? null : t.toEpochMilli();
    }

    private static long epochOrZero(Instant t) {
        return t == null ? 0L : t.toEpochMilli();
    }
}
