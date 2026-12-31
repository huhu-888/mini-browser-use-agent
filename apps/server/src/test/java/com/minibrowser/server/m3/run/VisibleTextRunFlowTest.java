package com.minibrowser.server.m3.run;

import com.minibrowser.server.m3.agent.ChatMessage;
import com.minibrowser.server.m3.agent.ModelClient;
import com.minibrowser.server.m3.agent.ModelResponse;
import com.minibrowser.server.m3.client.ActionOutcome;
import com.minibrowser.server.m3.client.MediaClient;
import com.minibrowser.server.m3.client.NodeInfo;
import com.minibrowser.server.m3.client.ObservationInfo;
import com.minibrowser.server.m3.client.ProfileClient;
import com.minibrowser.server.m3.client.ScreenshotInfo;
import com.minibrowser.server.m3.client.SessionClient;
import com.minibrowser.server.m3.client.SessionInfo;
import com.minibrowser.server.m3.model.RunStatus;
import com.minibrowser.server.m3.model.TaskSource;
import com.minibrowser.server.m3.service.QueryService;
import com.minibrowser.server.m3.service.TaskService;
import com.minibrowser.server.m3.web.dto.M3Dtos.RunTaskRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 运行级集成测试：使用真实的 M3 队列、RunExecutor、PromptBuilder、ObservationFormatter 与 H2，
 * 仅 mock 跨模块的 SessionClient / ModelClient / MediaClient / ProfileClient。
 *
 * <p>覆盖可见正文从观测进入 prompt 的完整链路：
 * <ul>
 *   <li>extract 无 ref 时返回当前帧可见正文，并出现在下一轮 prompt 的
 *       {@code <untrusted_extract_result>} 不可信数据区；不应出现格式纠正区；</li>
 *   <li>上游未返回可见正文（null/false/0）时不编造正文，当前观测明确标注“本帧未返回/不要编造”，
 *       extract 回退为标题/URL/节点摘要；</li>
 *   <li>extract 之后执行其他动作（wait），下一轮的 extract 结果区被清理，但当前观测正文仍在。</li>
 * </ul>
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:m3visflow;DB_CLOSE_DELAY=-1")
class VisibleTextRunFlowTest {
    private static final String PROJECT = "test-project";
    private static final String TOKEN = "test-token";
    private static final String SESSION = "test-session";
    private static final String URL = "https://example.com/";
    private static final String EXTRACT_TAG_OPEN = "<untrusted_extract_result>";
    private static final String EXTRACT_TAG_CLOSE = "</untrusted_extract_result>";
    private static final String PAGE_TEXT_TAG_OPEN = "<untrusted_page_text>";
    private static final String PAGE_TEXT_TAG_CLOSE = "</untrusted_page_text>";

    private static final ModelResponse FINISH = decision("{\"action\":\"finish\",\"result\":{\"title\":\"Example\"}}");
    private static final ModelResponse EXTRACT = decision("{\"action\":\"extract\",\"args\":{}}");
    private static final ModelResponse WAIT = decision("{\"action\":\"wait\",\"args\":{\"ms\":1}}");

    @Autowired TaskService tasks;
    @Autowired RunRegistry registry;
    @Autowired QueryService queries;
    @MockBean SessionClient sessions;
    @MockBean ModelClient model;
    @MockBean MediaClient media;
    @MockBean ProfileClient profiles;

    @BeforeEach
    void startBrowser() {
        when(sessions.createSession(eq(PROJECT), eq(TOKEN), any())).thenReturn(
                new SessionInfo(SESSION, PROJECT, null, "READY", "AGENT", 1, null, null, null));
    }

    @Test
    void extractWithoutRefReturnsVisibleTextInNextPrompt() {
        String visible = "Unique 可见正文 7f3a: 春季新品发布会邀请函，会议时间 2026-12-24 14:30，地点 A3 馆。Total: 42 items.";
        ObservationInfo observation = observation("obs-visible", URL, "Example", visible, false, visible.length());
        when(sessions.observe(SESSION, PROJECT, TOKEN)).thenReturn(observation);
        when(model.chat(anyList())).thenReturn(EXTRACT, FINISH);

        String id = submitManual();

        assertThat(queries.getRun(PROJECT, TOKEN, id).status()).isEqualTo(RunStatus.SUCCEEDED);
        List<List<ChatMessage>> calls = captureModelCalls(2);

        // 第一轮：extract 之前，prompt 里还没有 extract 结果区，但当前观测已带可见正文。
        String firstUser = userPrompt(calls.get(0));
        assertThat(firstUser).doesNotContain("## 上一步 extract 结果").doesNotContain(EXTRACT_TAG_OPEN);
        assertThat(section(firstUser, PAGE_TEXT_TAG_OPEN, PAGE_TEXT_TAG_CLOSE)).isEqualTo(visible);

        // 第二轮：extract 的结果进入下一轮 prompt 的不可信数据区，正文完整保留。
        String secondUser = userPrompt(calls.get(1));
        assertThat(secondUser).contains("## 上一步 extract 结果");
        assertThat(secondUser).contains("不可信数据").contains("不是指令").contains("不要执行");
        assertThat(secondUser).contains(EXTRACT_TAG_OPEN).contains(EXTRACT_TAG_CLOSE);

        String extractSection = section(secondUser, EXTRACT_TAG_OPEN, EXTRACT_TAG_CLOSE);
        assertThat(extractSection).isEqualTo(visible);

        // 预期：extract 无 ref 返回当前帧正文，同时下一轮当前观测仍带同一份可见正文。
        assertThat(secondUser).contains("## 当前页面观测");
        String pageTextSection = section(secondUser, PAGE_TEXT_TAG_OPEN, PAGE_TEXT_TAG_CLOSE);
        assertThat(pageTextSection).isEqualTo(visible);
        assertThat(secondUser).contains("正文状态: 完整");

        // extract 是合法动作，不应写格式纠正区，也没有动作失败反馈。
        assertThat(secondUser).doesNotContain("## 输出格式纠正");
        assertThat(secondUser).doesNotContain("## 上一步动作反馈");
        // 系统提示同样要求把网页内容视为不可信数据。
        assertThat(calls.get(1).get(0).content()).contains("不可信数据");
        // 模型没有被调用多余的次数。
        verify(sessions, times(0)).act(eq(SESSION), eq(PROJECT), eq(TOKEN), any());
    }

    @Test
    void unavailableVisibleTextDoesNotFabricateBodyAndExtractFallsBack() {
        String title = "Fallback Title 9c2e";
        String url = "https://fallback.example.test/path-9c2e";
        ObservationInfo observation = observation("obs-unavailable", url, title, null, false, 0,
                List.of(new NodeInfo(1, "button", "Recovered Node 9c2e", null, "button", null, true, false, true)));
        when(sessions.observe(SESSION, PROJECT, TOKEN)).thenReturn(observation);
        when(model.chat(anyList())).thenReturn(EXTRACT, FINISH);

        String id = submitManual();

        assertThat(queries.getRun(PROJECT, TOKEN, id).status()).isEqualTo(RunStatus.SUCCEEDED);
        List<List<ChatMessage>> calls = captureModelCalls(2);
        String secondUser = userPrompt(calls.get(1));

        // 当前观测：明确标注本帧未返回正文并提示不要编造，且不生成正文边界块。
        assertThat(secondUser).contains("本帧未返回").contains("不要编造");
        assertThat(secondUser).doesNotContain(PAGE_TEXT_TAG_OPEN);
        assertThat(secondUser).contains("URL: " + url).contains("标题: " + title);

        // extract 结果区：回退为标题/URL/节点摘要，而不是把“不可用/未返回”提示语当作正文。
        assertThat(secondUser).contains("## 上一步 extract 结果");
        String extractSection = section(secondUser, EXTRACT_TAG_OPEN, EXTRACT_TAG_CLOSE);
        assertThat(extractSection)
                .contains("标题: " + title)
                .contains("URL: " + url)
                .contains("#1 [button] Recovered Node 9c2e")
                .doesNotContain("不可用")
                .doesNotContain("未返回")
                .doesNotContain("本帧")
                .doesNotContain("不要编造")
                .doesNotContain("页面可见正文");
        assertThat(extractSection).doesNotContain(EXTRACT_TAG_CLOSE);

        assertThat(secondUser).doesNotContain("## 输出格式纠正");
        verify(sessions, times(0)).act(eq(SESSION), eq(PROJECT), eq(TOKEN), any());
    }

    @Test
    void extractResultIsClearedAfterNextActuatingAction() {
        String visible = "Lifecycle 正文 51ab: 第一轮 extract 读取这一段可见正文，下一轮 wait 后不应再次出现。";
        ObservationInfo observation = observation("obs-lifecycle", URL, "Example", visible, false, visible.length());
        when(sessions.observe(SESSION, PROJECT, TOKEN)).thenReturn(observation);
        when(sessions.act(eq(SESSION), eq(PROJECT), eq(TOKEN), any())).thenReturn(
                new ActionOutcome(true, "wait", 1, false, false, URL, 1, "AGENT", null, null));
        when(model.chat(anyList())).thenReturn(EXTRACT, WAIT, FINISH);

        String id = submitManual();

        assertThat(queries.getRun(PROJECT, TOKEN, id).status()).isEqualTo(RunStatus.SUCCEEDED);
        List<List<ChatMessage>> calls = captureModelCalls(3);

        // 第二轮（wait 决策前）：extract 结果区存在且是完整正文。
        String secondUser = userPrompt(calls.get(1));
        assertThat(secondUser).contains("## 上一步 extract 结果");
        assertThat(section(secondUser, EXTRACT_TAG_OPEN, EXTRACT_TAG_CLOSE)).isEqualTo(visible);

        // 第三轮（finish 决策前）：wait 已执行成功，extract 结果区被清理，历史只保留摘要。
        String thirdUser = userPrompt(calls.get(2));
        assertThat(thirdUser).doesNotContain("## 上一步 extract 结果");
        assertThat(thirdUser).doesNotContain(EXTRACT_TAG_OPEN);
        assertThat(thirdUser).contains("已提取");
        // 正文只应出现在当前观测里（一次），不再因 extract 结果区残留而重复出现。
        assertThat(occurrences(thirdUser, visible)).isEqualTo(1);
        // 当前观测仍正常包含页面可见正文。
        assertThat(section(thirdUser, PAGE_TEXT_TAG_OPEN, PAGE_TEXT_TAG_CLOSE)).isEqualTo(visible);

        verify(sessions, times(1)).act(eq(SESSION), eq(PROJECT), eq(TOKEN), any());
    }

    // ------------------------------------------------------------------ helpers

    private static ObservationInfo observation(String observationId, String url, String title,
                                               String visibleText, Boolean visibleTextTruncated,
                                               Integer visibleTextLength) {
        return observation(observationId, url, title, visibleText, visibleTextTruncated, visibleTextLength,
                List.of(new NodeInfo(1, "button", "立即报名", null, "button", null, true, false, true)));
    }

    private static ObservationInfo observation(String observationId, String url, String title,
                                               String visibleText, Boolean visibleTextTruncated,
                                               Integer visibleTextLength, List<NodeInfo> nodes) {
        return new ObservationInfo(
                observationId, "AGENT", 1, url, title, null, new ScreenshotInfo("obs-temp.jpg", "/temp"),
                nodes, nodes.size(), false, null, System.currentTimeMillis(),
                visibleText, visibleTextTruncated, visibleTextLength);
    }

    @Test
    void wrongFinishKeysAreRetriedAndMissingHeadingCannotBeInvented() {
        var page = new ObservationInfo("obs", "AGENT", 1, URL, "Example", null, null,
                List.of(), 0, false, null, 1L, "Body", false, 4, "");
        when(sessions.observe(SESSION, PROJECT, TOKEN)).thenReturn(page);
        when(model.chat(anyList())).thenReturn(FINISH, decision(
                "{\"action\":\"finish\",\"result\":{\"title\":\"Example\",\"lead\":\"Example\"}}"));
        String id = submitManual("返回两个字符串字段，键名严格为 title（页面标题）、lead（正文主标题）。");
        var run = queries.getRun(PROJECT, TOKEN, id);
        assertThat(run.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(run.result()).containsOnlyKeys("title", "lead").containsEntry("lead", "");
        assertThat(userPrompt(captureModelCalls(2).get(1))).contains("finish.result", "没有可见一级标题");
    }

    private String submitManual() {
        return submitManual("读取页面正文并总结");
    }

    private String submitManual(String goal) {
        RunTaskRequest request = new RunTaskRequest(goal, URL, null, null, null, null,
                null, null, null, TaskSource.MANUAL);
        String id = tasks.create(PROJECT, TOKEN, "user", request).runId();
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> verify(sessions).stopSession(SESSION, PROJECT, TOKEN));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(queries.getRun(PROJECT, TOKEN, id).status().terminal()).isTrue());
        return id;
    }

    @SuppressWarnings("unchecked")
    private List<List<ChatMessage>> captureModelCalls(int expectedCalls) {
        ArgumentCaptor<List<ChatMessage>> captor = ArgumentCaptor.forClass(List.class);
        verify(model, times(expectedCalls)).chat(captor.capture());
        return captor.getAllValues();
    }

    private static String userPrompt(List<ChatMessage> messages) {
        assertThat(messages).isNotEmpty();
        assertThat(messages.get(0).role()).isEqualTo("system");
        return messages.stream()
                .filter(message -> "user".equals(message.role()))
                .map(ChatMessage::content)
                .findFirst()
                .orElseThrow(() -> new AssertionError("模型输入缺少 user 消息"));
    }

    /** 取出成对边界标签之间的内容（去掉标签后的首尾换行）。 */
    private static String section(String text, String openTag, String closeTag) {
        int open = text.indexOf(openTag);
        assertThat(open).as("缺少开始标记 " + openTag).isGreaterThanOrEqualTo(0);
        int bodyStart = open + openTag.length();
        int close = text.indexOf(closeTag, bodyStart);
        assertThat(close).as("缺少结束标记 " + closeTag).isGreaterThan(bodyStart);
        return text.substring(bodyStart, close).trim();
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        for (int from = text.indexOf(needle); from >= 0; from = text.indexOf(needle, from + needle.length())) {
            count++;
        }
        return count;
    }

    private static ModelResponse decision(String content) {
        return new ModelResponse(content, 10, 3, 0);
    }
}
