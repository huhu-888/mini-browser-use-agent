package com.minibrowser.server.m3.web;
import com.minibrowser.server.m3.service.*;
import com.minibrowser.server.m3.web.dto.M3Dtos.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import java.net.URI;

// 校验项目头，创建和控制请求返回 202。控制结果是 CAS 后的快照。
@RestController @RequestMapping("/api/runs") @lombok.RequiredArgsConstructor
public class RunController {
    private final TaskService taskService;
    private final QueryService queryService;
    private final ControlService controlService;
    @PostMapping
    public ResponseEntity<RunTaskResponse> createRun(@RequestHeader(value = "X-Project-Id", required = false) String projectId,
                                                     @RequestHeader(value = "Authorization", required = false) String authorization,
                                                     @AuthenticationPrincipal Jwt jwt,
                                                     @RequestBody(required = false) RunTaskRequest request) {
        String userId = jwt == null ? null : jwt.getSubject();
        RunTaskResponse response = taskService.create(ProjectHeader.require(projectId), TaskController.bearer(authorization),
                userId, request);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
    }
    @GetMapping("/{runId}") public RunDetail getRun(@RequestHeader(value = "X-Project-Id", required = false) String projectId,
                            @RequestHeader(value = "Authorization", required = false) String authorization,
                            @PathVariable("runId") String runId) {
        return queryService.getRun(ProjectHeader.require(projectId), TaskController.bearer(authorization), runId);
    }
    @GetMapping("/{runId}/events")
    public TaskEventPage listRunEvents(@RequestHeader(value = "X-Project-Id", required = false) String projectId,
                                       @PathVariable("runId") String runId,
                                       @RequestParam(value = "afterSeq", defaultValue = "0") int afterSeq,
                                       @RequestParam(value = "limit", required = false) Integer limit) {
        return queryService.listRunEvents(ProjectHeader.require(projectId), runId, afterSeq, limit);
    }
    @GetMapping("/{runId}/artifacts")
    public RunArtifactPage listRunArtifacts(@RequestHeader(value = "X-Project-Id", required = false) String projectId,
                                            @PathVariable("runId") String runId,
                                            @RequestParam(value = "kind", required = false) String kind,
                                            @RequestParam(value = "afterSeq", defaultValue = "0") int afterSeq,
                                            @RequestParam(value = "limit", required = false) Integer limit) {
        return queryService.listRunArtifacts(ProjectHeader.require(projectId), runId, kind, afterSeq, limit);
    }
    // 仅改写同源 /api/media/ 地址以避免跨源预检。
    @GetMapping("/{runId}/artifacts/content")
    public ResponseEntity<Void> resolveArtifactContent(@RequestHeader(value = "X-Project-Id", required = false) String projectId,
                                                       @RequestHeader(value = "Authorization", required = false) String authorization,
                                                       @PathVariable("runId") String runId,
                                                       @RequestParam(value = "seq", required = false) Integer seq,
                                                       HttpServletRequest request) {
        if (seq == null) throw M3ApiException.invalidArgument("seq 必填");
        String location = queryService.resolveArtifactLocation(ProjectHeader.require(projectId),
                TaskController.bearer(authorization), runId, seq);
        if (location == null || location.isBlank()) throw new M3ApiException(404, "artifact-not-found", "产物不存在或预签名地址不可用");
        return ResponseEntity.status(HttpStatus.FOUND).location(browserReachableLocation(location, selfOrigin(request))).build();
    }
    // 为空或不可解析时不改写（保守处理，绝不把外域地址误收敛到本服务）
    static URI browserReachableLocation(String location, String selfOrigin) {
        URI uri = URI.create(location);
        if (!uri.isAbsolute() || uri.isOpaque() || uri.getRawAuthority() == null || uri.getRawUserInfo() != null
                || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getRawPath() == null || !uri.getRawPath().startsWith("/api/media/") || selfOrigin == null
                || selfOrigin.isBlank()) { return uri; }
        URI expected;
        try { expected = URI.create(selfOrigin.trim()); } catch (IllegalArgumentException ex) { return uri; }
        if (!sameOrigin(uri, expected)) return uri;
        String query = uri.getRawQuery();
        return URI.create(uri.getRawPath() + (query == null || query.isEmpty() ? "" : "?" + query));
    }
    private static boolean sameOrigin(URI a, URI b) {
        if (a.getScheme() == null || b.getScheme() == null || !a.getScheme().equalsIgnoreCase(b.getScheme())) return false;
        String hostA = a.getHost(), hostB = b.getHost();
        if (hostA == null || hostB == null || hostA.isEmpty() || hostB.isEmpty()) return false;
        return hostA.equalsIgnoreCase(hostB) && effectivePort(a) == effectivePort(b);
    }
    private static int effectivePort(URI uri) {
        int port = uri.getPort();
        if (port != -1) return port;
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }
    // 仅改写同源 /api/media/ 地址以避免跨源预检。
    private static String selfOrigin(HttpServletRequest request) {
        if (request == null) return null;
        String scheme = request.getScheme(), host = request.getServerName();
        if (scheme == null || scheme.isBlank() || host == null || host.isBlank()) return null;
        String hostPart = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        int port = request.getServerPort();
        boolean defaultPort = ("http".equalsIgnoreCase(scheme) && port == 80) || ("https".equalsIgnoreCase(scheme) && port == 443);
        return scheme + "://" + hostPart + (port <= 0 || defaultPort ? "" : ":" + port);
    }
    @PostMapping("/{runId}/stop")
    public ResponseEntity<RunStatusResponse> stopRun(@RequestHeader(value = "X-Project-Id", required = false) String projectId,
                                                     @PathVariable("runId") String runId,
                                                     @RequestBody(required = false) StopRunRequest request) {
        RunStatusResponse response = controlService.stop(ProjectHeader.require(projectId), runId,
                request == null ? new StopRunRequest("user") : request);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
    }
    @PostMapping("/{runId}/takeover")
    public ResponseEntity<TakeoverResponse> takeoverRun(@RequestHeader(value = "X-Project-Id", required = false) String projectId,
                                                        @RequestHeader(value = "Authorization", required = false) String authorization,
                                                        @PathVariable("runId") String runId) {
        TakeoverResponse response = controlService.takeover(ProjectHeader.require(projectId), TaskController.bearer(authorization), runId);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
    }
    @PostMapping("/{runId}/return")
    public ResponseEntity<RunStatusResponse> returnControl(@RequestHeader(value = "X-Project-Id", required = false) String projectId,
                                                           @RequestHeader(value = "Authorization", required = false) String authorization,
                                                           @PathVariable("runId") String runId) {
        RunStatusResponse response = controlService.returnControl(ProjectHeader.require(projectId),
                TaskController.bearer(authorization), runId);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
    }
    @PostMapping("/{runId}/confirm")
    public ResponseEntity<ConfirmResponse> confirmRun(@RequestHeader(value = "X-Project-Id", required = false) String projectId,
                                                      @RequestHeader(value = "Authorization", required = false) String authorization,
                                                      @PathVariable("runId") String runId,
                                                      @RequestBody(required = false) ConfirmRequest request) {
        ConfirmResponse response = controlService.confirm(ProjectHeader.require(projectId),
                TaskController.bearer(authorization), runId, request);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
    }
}
