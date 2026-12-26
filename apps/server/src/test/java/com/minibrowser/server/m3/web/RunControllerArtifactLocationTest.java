package com.minibrowser.server.m3.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.minibrowser.server.m3.service.ControlService;
import com.minibrowser.server.m3.service.QueryService;
import com.minibrowser.server.m3.service.TaskService;
import java.net.URI;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * 证据帧 302 Location 的浏览器可达性：M2 本地媒体地址必须收敛为同源相对路径，
 * 否则前端带 Authorization 跟随跨源重定向会被预检/CORS 拦截。
 */
class RunControllerArtifactLocationTest {

    private static final String PROJECT = "prj-1";
    private static final String TOKEN = "jwt-token";
    private static final String RUN = "run-1";

    private QueryService queryService;
    private RunController controller;

    @BeforeEach
    void setUp() {
        queryService = mock(QueryService.class);
        controller = new RunController(mock(TaskService.class), queryService, mock(ControlService.class));
    }

    private URI locationFor(String mediaUrl) {
        when(queryService.resolveArtifactLocation(PROJECT, TOKEN, RUN, 5)).thenReturn(mediaUrl);
        ResponseEntity<Void> response = controller.resolveArtifactContent(
                PROJECT, "Bearer " + TOKEN, RUN, 5);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FOUND);
        return response.getHeaders().getLocation();
    }

    @Test
    @DisplayName("M2 本地媒体绝对地址 -> 同源相对路径，保留 path 与签名查询串")
    void localMediaAbsoluteUrlBecomesRelative() {
        String signed = "http://localhost:8080/api/media/snap-s1.jpg?exp=1798278142&sig=f570ee9a";
        URI location = locationFor(signed);
        assertThat(location).isEqualTo(URI.create("/api/media/snap-s1.jpg?exp=1798278142&sig=f570ee9a"));
        assertThat(location.isAbsolute()).isFalse();
        assertThat(location.getRawQuery()).isEqualTo("exp=1798278142&sig=f570ee9a");
    }

    @Test
    @DisplayName("外部对象存储（如 MinIO）的绝对预签名地址保持原样")
    void externalPresignedUrlStaysAbsolute() {
        String signed = "https://storage.example.com/bucket/snap-s1.jpg?X-Amz-Signature=abc";
        assertThat(locationFor(signed)).isEqualTo(URI.create(signed));
    }

    @Test
    @DisplayName("已经相对/非 http 的地址按原样透传")
    void relativeOrNonHttpLocationPassesThrough() {
        assertThat(locationFor("/fresh")).isEqualTo(URI.create("/fresh"));
        assertThat(locationFor("m3://local/media/snap-s1.jpg")).isEqualTo(URI.create("m3://local/media/snap-s1.jpg"));
    }
}
