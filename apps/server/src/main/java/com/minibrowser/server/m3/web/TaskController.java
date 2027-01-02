package com.minibrowser.server.m3.web;
import com.minibrowser.server.m3.service.QueryService;
import com.minibrowser.server.m3.web.dto.M3Dtos.TaskDetail;
import com.minibrowser.server.m3.web.dto.M3Dtos.TaskList;
import org.springframework.web.bind.annotation.*;

// Controller 只接参数与透传 Authorization，业务与校验全在 QueryService。
@RestController @RequestMapping("/api/tasks") @lombok.RequiredArgsConstructor
public class TaskController {
    private final QueryService queryService;
    @GetMapping public TaskList listTasks(@RequestHeader(value = "X-Project-Id", required = false) String projectId,
                              @RequestParam(value = "page", required = false) Integer page,
                              @RequestParam(value = "size", required = false) Integer size,
                              @RequestParam(value = "status", required = false) String status,
                              @RequestParam(value = "keyword", required = false) String keyword) {
        return queryService.listTasks(ProjectHeader.require(projectId), page, size, status, keyword);
    }
    @GetMapping("/{taskId}") public TaskDetail getTask(@RequestHeader(value = "X-Project-Id", required = false) String projectId,
                              @RequestHeader(value = "Authorization", required = false) String authorization,
                              @PathVariable("taskId") String taskId, @RequestParam(value = "runId", required = false) String runId) {
        return queryService.getTask(ProjectHeader.require(projectId), bearer(authorization), taskId, runId);
    }
    static String bearer(String authorization) {
        if (authorization == null) return null;
        String v = authorization.trim();
        if (v.regionMatches(true, 0, "Bearer ", 0, 7)) return v.substring(7).trim();
        return v;
    }
}
