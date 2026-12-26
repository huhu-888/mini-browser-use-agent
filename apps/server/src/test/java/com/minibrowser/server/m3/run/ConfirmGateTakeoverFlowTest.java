package com.minibrowser.server.m3.run;

import com.minibrowser.server.m3.agent.ChatMessage;
import com.minibrowser.server.m3.agent.ModelClient;
import com.minibrowser.server.m3.agent.ModelResponse;
import com.minibrowser.server.m3.client.ControlInfo;
import com.minibrowser.server.m3.client.MediaClient;
import com.minibrowser.server.m3.client.NodeInfo;
import com.minibrowser.server.m3.client.ObservationInfo;
import com.minibrowser.server.m3.client.ProfileClient;
import com.minibrowser.server.m3.client.ScreenshotInfo;
import com.minibrowser.server.m3.client.SessionClient;
import com.minibrowser.server.m3.client.SessionInfo;
import com.minibrowser.server.m3.model.RunEventType;
import com.minibrowser.server.m3.model.RunStatus;
import com.minibrowser.server.m3.model.TaskSource;
import com.minibrowser.server.m3.service.ControlService;
import com.minibrowser.server.m3.service.QueryService;
import com.minibrowser.server.m3.service.TaskService;
import com.minibrowser.server.m3.web.dto.M3Dtos.RunDetail;
import com.minibrowser.server.m3.web.dto.M3Dtos.RunStatusResponse;
import com.minibrowser.server.m3.web.dto.M3Dtos.RunTaskRequest;
import com.minibrowser.server.m3.web.dto.M3Dtos.TakeoverResponse;
import com.minibrowser.server.m3.web.dto.M3Dtos.TaskEvent;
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
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 运行级闭环测试（方案 B）：ask_human 确认门 → 确认门页人工接管 → 归还控制权 → 执行器继续决策并完成。
 *
 * <p>使用真实的 M3 队列、RunExecutor、ControlService、RunRegistry、RunFinisher、H2 与查询服务，
 * 仅 mock 跨模块的 SessionClient / ModelClient / MediaClient / ProfileClient。
 *
 * <p>验证的闭环：
 * <ol>
 *   <li>模型第一步返回 ask_human：执行器先调 M2 {@code transferControl(HUMAN, agent_handover, 1)}，
 *       本地 CAS RUNNING→WAITING_CONFIRM 并镜像控制权版本 2，写 confirm.request 后停在安全点；</li>
 *   <li>确认门页调用 {@code ControlService.takeover}：WAITING_CONFIRM→WAITING_HUMAN 仅本地 CAS，
 *       返回 WAITING_HUMAN 且 controlVersion 保持 2，不再调用 M2（无第二次 transferControl /
 *       user_takeover），执行器保持停驻、不重复 ask_human、不写 confirm.resolved；</li>
 *   <li>调用 {@code ControlService.returnControl}：以 AGENT/user_release/期望版本 2 调 M2 恰好一次，
 *       本地 CAS WAITING_HUMAN→RUNNING 并镜像版本 3，写 human.return 并唤醒循环；</li>
 *   <li>执行器继续第二轮：重新 observe、第二次调用模型得到 finish，最终 SUCCEEDED，
 *       事件顺序为 confirm.request → human.takeover → human.return → 第二轮 → run.finished，
 *       全程只执行一次 ask_human、不写 confirm.resolved。</li>
 * </ol>
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:m3confirmgate;DB_CLOSE_DELAY=-1")
class ConfirmGateTakeoverFlowTest {
    private static final String PROJECT = "test-project";
    private static final String TOKEN = "test-token";
    private static final String SESSION = "test-session";
    private static final String URL = "https://example.com/";
    private static final String QUESTION = "确认提交订单？";
    private static final String ASK_HUMAN_JSON =
            "{\"action\":\"ask_human\",\"question\":\"" + QUESTION + "\",\"options\":[\"确认\",\"取消\"]}";
    private static final ModelResponse ASK_HUMAN = decision(ASK_HUMAN_JSON);
    private static final ModelResponse FINISH = decision("{\"action\":\"finish\",\"result\":{\"title\":\"Example\"}}");

    @Autowired TaskService tasks;
    @Autowired ControlService control;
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
        when(sessions.observe(SESSION, PROJECT, TOKEN)).thenReturn(new ObservationInfo(
                "obs-confirm", "AGENT", 1, URL, "Example", null, new ScreenshotInfo("obs-temp.jpg", "/temp"),
                List.of(new NodeInfo(1, "button", "提交订单", null, "button", null, true, false, true)),
                1, false, null, System.currentTimeMillis(),
                "订单确认页正文：共 2 件商品，合计 198 元。", false, 21));
        // ask_human 把控制权交给 HUMAN（agent_handover）：M2 返回版本 2。
        when(sessions.transferControl(SESSION, PROJECT, TOKEN, "HUMAN", "agent_handover", 1))
                .thenReturn(new ControlInfo("HUMAN", 2, null));
        // returnControl 归还给 AGENT（user_release），期望版本是镜像的 2，M2 返回版本 3。
        when(sessions.transferControl(SESSION, PROJECT, TOKEN, "AGENT", "user_release", 2))
                .thenReturn(new ControlInfo("AGENT", 3, null));
        when(model.chat(anyList())).thenReturn(ASK_HUMAN, FINISH);
    }

    @Test
    void confirmGateTakeoverThenReturnResumesAgentAndFinishesWithoutDuplicateAskHuman() throws Exception {
        RunTaskRequest request = new RunTaskRequest("确认并提交订单", URL, null, null, null, null,
                null, null, null, TaskSource.MANUAL);
        String id = tasks.create(PROJECT, TOKEN, "user", request).runId();

        // ---------- 1) ask_human → WAITING_CONFIRM，执行器停在安全点 ----------
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            RunDetail run = queries.getRun(PROJECT, TOKEN, id);
            assertThat(run.status()).isEqualTo(RunStatus.WAITING_CONFIRM);
            assertThat(registry.isParked(id)).isTrue();
            assertThat(eventTypes(id)).contains(RunEventType.CONFIRM_REQUEST);
        });

        RunDetail gateRun = queries.getRun(PROJECT, TOKEN, id);
        assertThat(gateRun.status()).isEqualTo(RunStatus.WAITING_CONFIRM);
        // ask_human 已把 M2 控制锁转给 HUMAN 并镜像版本 2。
        assertThat(gateRun.controlVersion()).isEqualTo(2);
        assertThat(gateRun.sessionId()).isEqualTo(SESSION);

        List<TaskEvent> atGate = events(id);
        List<RunEventType> gateTypes = eventTypes(id);
        assertThat(gateTypes).containsSubsequence(RunEventType.RUN_STEP_START, RunEventType.AGENT_ACTION,
                RunEventType.CONFIRM_REQUEST, RunEventType.AGENT_OBSERVE);
        assertThat(gateTypes).doesNotContain(RunEventType.HUMAN_TAKEOVER, RunEventType.HUMAN_RETURN,
                RunEventType.CONFIRM_RESOLVED, RunEventType.RUN_FINISHED, RunEventType.ARTIFACT_SCREENSHOT);

        TaskEvent confirmRequest = only(atGate, RunEventType.CONFIRM_REQUEST);
        assertThat(confirmRequest.actor()).isEqualTo("AGENT");
        assertThat(confirmRequest.step()).isEqualTo(1);
        assertThat(confirmRequest.action()).isEqualTo("ask_human");
        assertThat(confirmRequest.status()).isEqualTo(RunStatus.WAITING_CONFIRM);
        assertThat(confirmRequest.payload()).containsEntry("question", QUESTION);
        assertThat(confirmRequest.payload().get("options")).isEqualTo(List.of("确认", "取消"));

        TaskEvent askAction = only(atGate, RunEventType.AGENT_ACTION);
        assertThat(askAction.action()).isEqualTo("ask_human");
        assertThat(askAction.step()).isEqualTo(1);

        // 进入确认门时：M2 只收到一次 agent_handover（期望版本 1）；模型只调过一次；未执行其他动作。
        verify(sessions, times(1)).transferControl(SESSION, PROJECT, TOKEN, "HUMAN", "agent_handover", 1);
        verify(sessions, times(1)).transferControl(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyInt());
        verify(sessions, never()).transferControl(anyString(), anyString(), anyString(), eq("HUMAN"),
                eq("user_takeover"), anyInt());
        verify(sessions, never()).act(any(), any(), any(), any());
        verify(model, times(1)).chat(anyList());
        assertThat(registry.isTakeoverPending(id)).isFalse();

        // ---------- 2) 确认门页人工接管：仅本地状态迁移，不重复调 M2 ----------
        TakeoverResponse takeover = control.takeover(PROJECT, TOKEN, id);

        assertThat(takeover.runId()).isEqualTo(id);
        assertThat(takeover.status()).isEqualTo(RunStatus.WAITING_HUMAN);
        assertThat(takeover.controlVersion()).isEqualTo(2);
        assertThat(takeover.sessionId()).isEqualTo(SESSION);
        assertThat(takeover.frameWsUrl()).isEqualTo("/ws/sessions/" + SESSION + "/frames");

        RunDetail humanRun = queries.getRun(PROJECT, TOKEN, id);
        assertThat(humanRun.status()).isEqualTo(RunStatus.WAITING_HUMAN);
        // 方案 B 核心：确认门接管不再走 user_takeover，不递增本地镜像版本。
        assertThat(humanRun.controlVersion()).isEqualTo(2);
        verify(sessions, times(1)).transferControl(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyInt());
        verify(sessions, never()).transferControl(anyString(), anyString(), anyString(), eq("HUMAN"),
                eq("user_takeover"), anyInt());
        verify(sessions, times(1)).transferControl(anyString(), anyString(), anyString(), eq("HUMAN"),
                eq("agent_handover"), anyInt());
        // 仍无模型调用、无动作执行，takeover 没有预约 M2 安全点。
        verify(model, times(1)).chat(anyList());
        verify(sessions, never()).act(any(), any(), any(), any());
        assertThat(registry.isTakeoverPending(id)).isFalse();
        assertThat(registry.isParked(id)).isTrue();

        List<TaskEvent> afterTakeover = events(id);
        assertThat(afterTakeover).hasSize(atGate.size() + 1);
        TaskEvent takeoverEvent = afterTakeover.get(afterTakeover.size() - 1);
        assertThat(takeoverEvent.type()).isEqualTo(RunEventType.HUMAN_TAKEOVER);
        assertThat(takeoverEvent.actor()).isEqualTo("HUMAN");
        assertThat(takeoverEvent.status()).isEqualTo(RunStatus.WAITING_HUMAN);
        assertThat(takeoverEvent.payload()).containsEntry("holder", "HUMAN").containsEntry("controlVersion", 2);
        assertThat(eventTypes(id)).doesNotContain(RunEventType.CONFIRM_RESOLVED);

        // 在 WAITING_HUMAN 停驻期间，执行循环不得自行推进：没有第二次模型调用、没有重复 ask_human。
        Thread.sleep(300L);
        verify(model, times(1)).chat(anyList());
        verify(sessions, times(1)).transferControl(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyInt());
        assertThat(events(id)).isEqualTo(afterTakeover);
        assertThat(eventTypes(id)).doesNotContain(RunEventType.CONFIRM_RESOLVED, RunEventType.HUMAN_RETURN,
                RunEventType.RUN_FINISHED);
        assertThat(eventTypes(id)).filteredOn(type -> type == RunEventType.CONFIRM_REQUEST).hasSize(1);
        assertThat(queries.getRun(PROJECT, TOKEN, id).status()).isEqualTo(RunStatus.WAITING_HUMAN);
        assertThat(queries.getRun(PROJECT, TOKEN, id).controlVersion()).isEqualTo(2);

        // ---------- 3) 归还控制权：AGENT/user_release 期望版本 2，唤醒执行器 ----------
        RunStatusResponse returned = control.returnControl(PROJECT, TOKEN, id);

        assertThat(returned.runId()).isEqualTo(id);
        assertThat(returned.status()).isEqualTo(RunStatus.RUNNING);
        assertThat(returned.controlVersion()).isEqualTo(3);
        assertThat(returned.asyncPending()).isFalse();
        verify(sessions, times(1)).transferControl(SESSION, PROJECT, TOKEN, "AGENT", "user_release", 2);
        verify(sessions, times(2)).transferControl(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyInt());
        verify(sessions, never()).transferControl(anyString(), anyString(), anyString(), eq("HUMAN"),
                eq("user_takeover"), anyInt());

        // ---------- 4) 执行器恢复：重新 observe → 第二次模型决策 finish → SUCCEEDED ----------
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertThat(queries.getRun(PROJECT, TOKEN, id).status()).isEqualTo(RunStatus.SUCCEEDED);
            verify(sessions, times(1)).stopSession(SESSION, PROJECT, TOKEN);
        });

        RunDetail finished = queries.getRun(PROJECT, TOKEN, id);
        assertThat(finished.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(finished.controlVersion()).isEqualTo(3);

        // 第二轮真的重新观察并再次调用模型；全程无其他动作执行。
        verify(sessions, times(2)).observe(SESSION, PROJECT, TOKEN);
        verify(sessions, never()).act(any(), any(), any(), any());
        List<List<ChatMessage>> modelCalls = captureModelCalls(2);

        // 第二次调用模型前，prompt 的历史中只有 ask_human 的摘要；没有确认驳回回灌，也没有格式纠正/动作失败反馈。
        String secondUser = userPrompt(modelCalls.get(1));
        assertThat(secondUser).contains("Step 1: ask_human question=" + QUESTION);
        assertThat(secondUser).contains("## 当前页面观测");
        assertThat(secondUser).doesNotContain("## 上一轮用户确认被驳回");
        assertThat(secondUser).doesNotContain("## 输出格式纠正");
        assertThat(secondUser).doesNotContain("## 上一步动作反馈");
        assertThat(modelCalls.get(1).get(0).role()).isEqualTo("system");

        // 最终事件：ask_human 只执行一次、confirm.request 只写一次、human.takeover 后 human.return，
        // 不写 confirm.resolved；归还后执行器重新观察并进入第二轮（run.step.start），模型返回 finish 后
        // 以 run.finished 收尾（finish 是终态决策，按现有实现只写 run.finished，不写 agent.action）。
        List<TaskEvent> finalEvents = events(id);
        List<RunEventType> finalTypes = eventTypes(id);
        assertThat(finalTypes).containsExactly(
                RunEventType.RUN_CREATED,
                RunEventType.RUN_STEP_START,
                RunEventType.AGENT_ACTION,
                RunEventType.CONFIRM_REQUEST,
                RunEventType.AGENT_OBSERVE,
                RunEventType.HUMAN_TAKEOVER,
                RunEventType.HUMAN_RETURN,
                RunEventType.RUN_STEP_START,
                RunEventType.RUN_FINISHED);
        assertThat(finalTypes).containsSubsequence(
                RunEventType.CONFIRM_REQUEST, RunEventType.AGENT_OBSERVE,
                RunEventType.HUMAN_TAKEOVER, RunEventType.HUMAN_RETURN,
                RunEventType.RUN_STEP_START, RunEventType.RUN_FINISHED);
        assertThat(finalTypes).containsSubsequence(
                RunEventType.RUN_STEP_START, RunEventType.AGENT_ACTION,
                RunEventType.CONFIRM_REQUEST, RunEventType.HUMAN_TAKEOVER,
                RunEventType.HUMAN_RETURN, RunEventType.RUN_STEP_START,
                RunEventType.RUN_FINISHED);
        assertThat(finalTypes).filteredOn(type -> type == RunEventType.CONFIRM_REQUEST).hasSize(1);
        assertThat(finalTypes).filteredOn(type -> type == RunEventType.HUMAN_TAKEOVER).hasSize(1);
        assertThat(finalTypes).filteredOn(type -> type == RunEventType.HUMAN_RETURN).hasSize(1);
        assertThat(finalTypes).filteredOn(type -> type == RunEventType.CONFIRM_RESOLVED).isEmpty();
        assertThat(finalTypes).filteredOn(type -> type == RunEventType.AGENT_ACTION).hasSize(1);
        assertThat(finalTypes).filteredOn(type -> type == RunEventType.RUN_STEP_START).hasSize(2);
        assertThat(finalTypes).filteredOn(type -> type == RunEventType.RUN_FINISHED).hasSize(1);
        assertThat(finalTypes.get(finalTypes.size() - 1)).isEqualTo(RunEventType.RUN_FINISHED);

        // 模型第一步 ask_human、第二步 finish：全程只有一次 ask_human 动作被记录和执行。
        List<TaskEvent> askActions = finalEvents.stream()
                .filter(event -> event.type() == RunEventType.AGENT_ACTION && "ask_human".equals(event.action()))
                .toList();
        assertThat(askActions).hasSize(1);
        assertThat(askActions.get(0).step()).isEqualTo(1);
        assertThat(finalEvents.stream()
                .filter(event -> event.type() == RunEventType.AGENT_ACTION && "finish".equals(event.action()))
                .toList()).isEmpty();
        // 第二轮 run.step.start 的 step 为 2，且 finish 的结果写入了 run.finished 对应的运行结果。
        List<TaskEvent> stepStarts = finalEvents.stream()
                .filter(event -> event.type() == RunEventType.RUN_STEP_START).toList();
        assertThat(stepStarts).extracting(TaskEvent::step).containsExactly(1, 2);
        assertThat(finished.result()).containsEntry("title", "Example");
        TaskEvent runFinished = only(finalEvents, RunEventType.RUN_FINISHED);
        assertThat(runFinished.step()).isNull();
        assertThat(runFinished.status()).isEqualTo(RunStatus.SUCCEEDED);
        // 现有步数口径：stepsUsed 记录已执行的动作步（ask_human=1），终态 finish 决策不计入 stepsUsed。
        assertThat(finished.stepsUsed()).isEqualTo(1);
        assertThat(runFinished.payload()).containsEntry("status", "SUCCEEDED").containsEntry("steps", 1);
        assertThat(runFinished.payload().get("result")).isEqualTo(java.util.Map.of("title", "Example"));

        // 事件序号连续且两段 human 事件参数正确。
        for (int i = 0; i < finalEvents.size(); i++) {
            assertThat(finalEvents.get(i).seq()).isEqualTo(i + 1);
        }
        TaskEvent humanTakeover = only(finalEvents, RunEventType.HUMAN_TAKEOVER);
        TaskEvent humanReturn = only(finalEvents, RunEventType.HUMAN_RETURN);
        assertThat(humanTakeover.seq()).isLessThan(humanReturn.seq());
        assertThat(humanTakeover.actor()).isEqualTo("HUMAN");
        assertThat(humanTakeover.status()).isEqualTo(RunStatus.WAITING_HUMAN);
        assertThat(humanTakeover.payload()).containsEntry("holder", "HUMAN").containsEntry("controlVersion", 2);
        assertThat(humanReturn.actor()).isEqualTo("HUMAN");
        assertThat(humanReturn.status()).isEqualTo(RunStatus.RUNNING);
        assertThat(humanReturn.payload()).containsEntry("holder", "AGENT").containsEntry("controlVersion", 3);
        // confirm.request 在 human.takeover 之前写出，且 ask_human 的 agent.observe 在 takeover 之前完成。
        assertThat(only(finalEvents, RunEventType.CONFIRM_REQUEST).seq()).isLessThan(humanTakeover.seq());
        assertThat(finalEvents.stream().filter(event -> event.type() == RunEventType.AGENT_OBSERVE).toList())
                .hasSize(1)
                .allMatch(event -> "ask_human".equals(event.action()) && event.step() == 1
                        && Boolean.TRUE.equals(event.payload().get("ok")));
        assertThat(finalEvents.stream().filter(event -> event.type() == RunEventType.AGENT_OBSERVE).findFirst()
                .orElseThrow().seq()).isLessThan(humanTakeover.seq());

        // M2 全程恰好两次 transferControl：agent_handover(1→2) 与 user_release(2→3)，没有 user_takeover。
        verify(sessions, times(1)).transferControl(SESSION, PROJECT, TOKEN, "HUMAN", "agent_handover", 1);
        verify(sessions, times(1)).transferControl(SESSION, PROJECT, TOKEN, "AGENT", "user_release", 2);
        verify(sessions, times(2)).transferControl(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyInt());
        verify(sessions, never()).transferControl(anyString(), anyString(), anyString(), eq("HUMAN"),
                eq("user_takeover"), anyInt());
        assertThat(registry.isIdle(id)).isTrue();
    }

    // ------------------------------------------------------------------ helpers

    private List<TaskEvent> events(String id) {
        return queries.listRunEvents(PROJECT, id, 0, 100).items();
    }

    private List<RunEventType> eventTypes(String id) {
        return events(id).stream().map(TaskEvent::type).toList();
    }

    private static TaskEvent only(List<TaskEvent> events, RunEventType type) {
        List<TaskEvent> matched = events.stream().filter(event -> event.type() == type).toList();
        assertThat(matched).as("事件 " + type + " 应恰好一条").hasSize(1);
        return matched.get(0);
    }

    @SuppressWarnings("unchecked")
    private List<List<ChatMessage>> captureModelCalls(int expectedCalls) {
        ArgumentCaptor<List<ChatMessage>> captor = ArgumentCaptor.forClass(List.class);
        verify(model, times(expectedCalls)).chat(captor.capture());
        return captor.getAllValues();
    }

    private static String userPrompt(List<ChatMessage> messages) {
        assertThat(messages).isNotEmpty();
        return messages.stream()
                .filter(message -> "user".equals(message.role()))
                .map(ChatMessage::content)
                .findFirst()
                .orElseThrow(() -> new AssertionError("模型输入缺少 user 消息"));
    }

    private static ModelResponse decision(String content) {
        return new ModelResponse(content, 10, 3, 0);
    }
}
