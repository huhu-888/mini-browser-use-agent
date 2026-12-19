package com.minibrowser.server.m4.mock;

import com.minibrowser.server.contract.model.RunArtifact;
import com.minibrowser.server.contract.model.RunArtifactPage;
import com.minibrowser.server.contract.model.RunDetail;
import com.minibrowser.server.contract.model.TaskDetail;
import com.minibrowser.server.contract.model.TaskEvent;
import com.minibrowser.server.contract.model.TaskEventPage;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * M3 的只读契约 Mock。
 *
 * <p>只在 {@code app.m4.mock-c3.enabled=true} 时注册；默认关闭，真实 M3 上线后无需改
 * M4 页面。这里覆盖回放页需要的 Task、Run、Event、Artifact 四个读取接口。
 */
@RestController
@RequestMapping("/api")
@ConditionalOnProperty(prefix = "app.m4.mock-c3", name = "enabled", havingValue = "true")
public class M3MockController {

    private static final MediaType PROBLEM_JSON =
            MediaType.parseMediaType("application/problem+json");
    private static final byte[] MOCK_JPEG = createMockJpeg();

    @GetMapping("/tasks/{taskId}")
    public ResponseEntity<Object> getTask(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable UUID taskId,
            @RequestParam(required = false) UUID runId) {
        ResponseEntity<Object> problem = requireProject(projectId);
        if (problem != null) {
            return problem;
        }
        return M3MockFixtures.findTask(taskId, runId)
                .<ResponseEntity<Object>>map(ResponseEntity::ok)
                .orElseGet(() -> problem(404, "task-not-found",
                        "M3 Mock 中不存在该 Task，或其 runId 不属于该 Task"));
    }

    @GetMapping("/runs/{runId}")
    public ResponseEntity<Object> getRun(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable UUID runId) {
        ResponseEntity<Object> problem = requireProject(projectId);
        if (problem != null) {
            return problem;
        }
        return M3MockFixtures.findRun(runId)
                .<ResponseEntity<Object>>map(ResponseEntity::ok)
                .orElseGet(() -> runNotFound(runId));
    }

    @GetMapping("/runs/{runId}/events")
    public ResponseEntity<Object> listEvents(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable UUID runId,
            @RequestParam(defaultValue = "0") long afterSeq,
            @RequestParam(defaultValue = "200") int limit) {
        ResponseEntity<Object> problem = requireProject(projectId);
        if (problem != null) {
            return problem;
        }
        if (M3MockFixtures.findRun(runId).isEmpty()) {
            return runNotFound(runId);
        }
        ResponseEntity<Object> pagingProblem = validatePaging(afterSeq, limit);
        if (pagingProblem != null) {
            return pagingProblem;
        }

        Page<TaskEvent> page = page(
                M3MockFixtures.events(runId), TaskEvent::getSeq, afterSeq, limit);
        return ResponseEntity.ok(new TaskEventPage(
                runId, page.items(), page.nextAfterSeq(), page.hasMore()));
    }

    @GetMapping("/runs/{runId}/artifacts")
    public ResponseEntity<Object> listArtifacts(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable UUID runId,
            @RequestParam(required = false) String kind,
            @RequestParam(defaultValue = "0") long afterSeq,
            @RequestParam(defaultValue = "200") int limit) {
        ResponseEntity<Object> problem = requireProject(projectId);
        if (problem != null) {
            return problem;
        }
        if (M3MockFixtures.findRun(runId).isEmpty()) {
            return runNotFound(runId);
        }
        ResponseEntity<Object> pagingProblem = validatePaging(afterSeq, limit);
        if (pagingProblem != null) {
            return pagingProblem;
        }

        List<RunArtifact> source = M3MockFixtures.artifacts(runId);
        if ("VIDEO".equals(kind)) {
            source = List.of();
        } else if (kind != null && !"SCREENSHOT".equals(kind)) {
            return problem(400, "invalid-argument",
                    "kind 只能是 SCREENSHOT 或 VIDEO");
        }

        Page<RunArtifact> page = page(
                source, RunArtifact::getSeq, afterSeq, limit);
        return ResponseEntity.ok(new RunArtifactPage(
                runId, page.items(), page.nextAfterSeq(), page.hasMore()));
    }

    /**
     * Mock 产物内容。真实 M3 返回 302 到预签名地址；Mock 直接返回 JPEG，
     * 让浏览器能完整验证“带鉴权取 Blob”的客户端路径。
     */
    @GetMapping(value = "/runs/{runId}/artifacts/content", produces = "image/jpeg")
    public ResponseEntity<Object> getArtifactContent(
            @RequestHeader(value = "X-Project-Id", required = false) String projectId,
            @PathVariable UUID runId,
            @RequestParam long seq) {
        ResponseEntity<Object> problem = requireProject(projectId);
        if (problem != null) {
            return problem;
        }
        if (M3MockFixtures.findRun(runId).isEmpty()) {
            return runNotFound(runId);
        }
        boolean exists = M3MockFixtures.artifacts(runId).stream()
                .anyMatch(artifact -> artifact.getSeq() == seq);
        if (!exists) {
            return problem(404, "artifact-not-found",
                    "M3 Mock 中该 Run 的 seq=" + seq + " 没有证据产物");
        }
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .body(MOCK_JPEG);
    }

    private static ResponseEntity<Object> requireProject(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            return problem(403, "project-mismatch",
                    "缺少 X-Project-Id 请求头，无法判断 Mock 资源归属");
        }
        return null;
    }

    private static ResponseEntity<Object> validatePaging(long afterSeq, int limit) {
        if (afterSeq < 0) {
            return problem(400, "invalid-argument", "afterSeq 不能小于 0");
        }
        if (limit < 1 || limit > 500) {
            return problem(400, "invalid-argument", "limit 必须在 1~500 之间");
        }
        return null;
    }

    private static ResponseEntity<Object> runNotFound(UUID runId) {
        return problem(404, "run-not-found",
                "M3 Mock 中不存在该 Run：" + runId);
    }

    private static <T> Page<T> page(List<T> source,
                                    Function<T, Long> seqOf,
                                    long afterSeq,
                                    int limit) {
        List<T> remaining = source.stream()
                .filter(item -> seqOf.apply(item) > afterSeq)
                .toList();
        int to = Math.min(limit, remaining.size());
        List<T> items = remaining.subList(0, to);
        boolean hasMore = remaining.size() > limit;
        long nextAfterSeq = items.isEmpty()
                ? afterSeq
                : seqOf.apply(items.get(items.size() - 1));
        return new Page<>(List.copyOf(items), nextAfterSeq, hasMore);
    }

    private static ResponseEntity<Object> problem(int status, String code, String detail) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "urn:minibrowser:error:" + code);
        body.put("title", switch (code) {
            case "invalid-argument" -> "请求参数非法";
            case "project-mismatch" -> "资源不属于该项目";
            case "task-not-found" -> "Task 不存在";
            case "run-not-found" -> "Run 不存在";
            case "artifact-not-found" -> "证据产物不存在";
            default -> code;
        });
        body.put("status", status);
        body.put("detail", detail);
        body.put("code", code);
        return ResponseEntity.status(status).contentType(PROBLEM_JSON).body(body);
    }

    private record Page<T>(List<T> items, long nextAfterSeq, boolean hasMore) {
    }

    private static byte[] createMockJpeg() {
        BufferedImage image = new BufferedImage(640, 360, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setRenderingHint(
                    RenderingHints.KEY_TEXT_ANTIALIASING,
                    RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            graphics.setPaint(new GradientPaint(
                    0, 0, new Color(31, 41, 55),
                    640, 360, new Color(37, 99, 235)));
            graphics.fillRect(0, 0, 640, 360);
            graphics.setColor(Color.WHITE);
            graphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 34));
            graphics.drawString("M4 MOCK EVIDENCE", 132, 170);
            graphics.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 20));
            graphics.drawString("Authenticated artifact content", 160, 210);
        } finally {
            graphics.dispose();
        }
        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            if (!ImageIO.write(image, "jpg", output)) {
                throw new IllegalStateException("JDK 未提供 JPEG ImageWriter");
            }
            return output.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("生成 M3 Mock JPEG 失败", ex);
        }
    }
}
