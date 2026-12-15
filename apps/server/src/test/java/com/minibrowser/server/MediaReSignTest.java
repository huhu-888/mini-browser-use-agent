package com.minibrowser.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.minibrowser.server.m2.api.ApiException;
import com.minibrowser.server.m2.api.MediaController;
import com.minibrowser.server.m2.api.MediaDtos;
import com.minibrowser.server.m2.domain.BrowserSessionEntity;
import com.minibrowser.server.m2.domain.BrowserSessionRepository;
import com.minibrowser.server.m2.service.MediaService;
import com.minibrowser.server.m2.storage.MediaOwnership;
import com.minibrowser.server.m2.storage.ObjectStore;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 守住换签的四道闸：形状、归属、项目、对象存在。
 *
 * <p>这四条全是"漏了也不会报错"的类型。少一道的后果分别：
 * <ul>
 *   <li>少形状校验 → 有人拿编出来的 key 试探，服务端每次都去查一遍库；</li>
 *   <li>少归属校验 → 只能靠切 key 字符串猜 sessionId，而 {@code s-1} 与 {@code s-1-x} 会串，
 *       等于把别人的证据图签给了外人；</li>
 *   <li>少项目校验 → 捡到一个 key 就能无限续命，"地址 300 秒过期"变成一句空话；</li>
 *   <li>少存在性校验 → 签出一条必然 404 的地址，调用方看到的是一张裂图，
 *       而不是"对象已被清理"。</li>
 * </ul>
 *
 * <p>不用 {@code @SpringBootTest}：这里验证的是判断顺序与错误码，起上下文只多两秒和一堆日志。
 */
class MediaReSignTest {

    private static final String PROJECT = "prj-1";
    private static final String OTHER_PROJECT = "prj-2";
    private static final String SESSION = "s-1";
    /** 契约要求的形状：单段、M2 签发的前缀。 */
    private static final String KEY = "snap-s-1-step-7-abc.jpg";

    private BrowserSessionRepository repo;
    private ObjectStore store;
    private MediaService service;

    @BeforeEach
    void setUp() {
        repo = mock(BrowserSessionRepository.class);
        store = mock(ObjectStore.class);
        // 24 / 30 是两个配置项的默认值：单测不启动 Spring，@Value 不会注入，
        // 这里显式传默认值，断言文案里的"24 小时""30 天"才有确定含义
        service = new MediaService(repo, store, new MediaOwnership(store), 24, 30);
    }

    private BrowserSessionEntity session(String id, String projectId) {
        BrowserSessionEntity e = BrowserSessionEntity.newSession();
        e.setId(id);
        e.setProjectId(projectId);
        e.setStatus("STOPPED");
        return e;
    }

    /** 归属登记命中 + 对象还在。 */
    private void ownedBy(String projectId) {
        when(store.read(KEY + MediaOwnership.SUFFIX))
                .thenReturn(SESSION.getBytes(StandardCharsets.UTF_8));
        when(repo.findById(SESSION)).thenReturn(Optional.of(session(SESSION, projectId)));
        when(store.read(KEY)).thenReturn(new byte[]{1, 2, 3});
        when(store.url(KEY)).thenReturn("http://localhost:8080/api/media/" + KEY + "?exp=9&sig=ab");
        when(store.urlTtlSeconds()).thenReturn(300);
    }

    @Test
    @DisplayName("本项目的存证帧：换出新地址，key 原样回显，expiresAt 是 Unix 秒")
    void reSignsOwnObject() {
        ownedBy(PROJECT);

        long before = Instant.now().getEpochSecond();
        MediaDtos.MediaUrl url = service.reSign(PROJECT, KEY);

        assertThat(url.key()).isEqualTo(KEY);
        assertThat(url.url()).contains("/media/" + KEY).contains("sig=");
        // 秒，不是毫秒：写成毫秒的话前端算出来是 1970 年，而 1970 年的地址永远"未过期"
        assertThat(url.expiresAt()).isBetween(before + 299, before + 302);
    }

    @Test
    @DisplayName("没有归属记录的 key 一律 404，且不返 403 —— 403 等于承认这个 key 存在")
    void missingOwnershipIsNotFound() {
        when(store.read(KEY + MediaOwnership.SUFFIX)).thenReturn(null);

        ApiException e = catchThrowableOfType(() -> service.reSign(PROJECT, KEY), ApiException.class);

        assertThat(e.getStatus()).isEqualTo(404);
        assertThat(e.getCode()).isEqualTo("media-not-found");
        // 连会话都不查：查了也没用，还会给"猜 key"的人留一条时间差
        verify(repo, never()).findById(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("别的项目的对象返 403 project-mismatch，且不去确认对象是否存在")
    void otherProjectIsForbidden() {
        ownedBy(OTHER_PROJECT);

        ApiException e = catchThrowableOfType(() -> service.reSign(PROJECT, KEY), ApiException.class);

        assertThat(e.getStatus()).isEqualTo(403);
        assertThat(e.getCode()).isEqualTo("project-mismatch");
    }

    @Test
    @DisplayName("登记过但文件已被保留期清掉：404，绝不签一条必然裂图的地址")
    void vanishedObjectIsNotFound() {
        ownedBy(PROJECT);
        when(store.read(KEY)).thenReturn(null);

        ApiException e = catchThrowableOfType(() -> service.reSign(PROJECT, KEY), ApiException.class);

        assertThat(e.getStatus()).isEqualTo(404);
        assertThat(e.getCode()).isEqualTo("media-not-found");
    }

    @Test
    @DisplayName("key 含斜杠返 400：这是调用方拼错了，不是对象丢了")
    void keyWithSlashIsInvalid() {
        ApiException e = catchThrowableOfType(
                () -> service.reSign(PROJECT, "snap/s-1/x.jpg"), ApiException.class);

        assertThat(e.getStatus()).isEqualTo(400);
        assertThat(e.getCode()).isEqualTo("invalid-argument");
        verifyNoInteractions(store);
    }

    @Test
    @DisplayName("前缀不是 M2 签发的形状返 400")
    void unknownPrefixIsInvalid() {
        ApiException e = catchThrowableOfType(
                () -> service.reSign(PROJECT, "user-upload-1.jpg"), ApiException.class);

        assertThat(e.getStatus()).isEqualTo(400);
        assertThat(e.getCode()).isEqualTo("invalid-argument");
        verifyNoInteractions(store);
    }

    @Test
    @DisplayName("伴生对象自己不能被换签")
    void ownershipSidecarIsNotReSignable() {
        ApiException e = catchThrowableOfType(
                () -> service.reSign(PROJECT, KEY + MediaOwnership.SUFFIX), ApiException.class);

        assertThat(e.getStatus()).isEqualTo(400);
        assertThat(e.getCode()).isEqualTo("invalid-argument");
        verifyNoInteractions(store);
    }

    @Test
    @DisplayName("缺 X-Project-Id 返 403，不是 400 —— 对客户端来说这和没资格是一回事")
    void missingProjectHeaderIsForbidden() {
        MediaController controller = new MediaController(store, service);

        ApiException e = catchThrowableOfType(() -> controller.reSign("   ", KEY), ApiException.class);

        assertThat(e.getStatus()).isEqualTo(403);
        assertThat(e.getCode()).isEqualTo("project-mismatch");
        verify(store, never()).url(KEY);
    }
}
