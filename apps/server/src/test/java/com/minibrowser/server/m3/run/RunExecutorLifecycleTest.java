package com.minibrowser.server.m3.run;

import com.minibrowser.server.m3.client.SessionClient;
import com.minibrowser.server.m3.client.SessionInfo;
import com.minibrowser.server.m3.entity.AgentRunEntity;
import com.minibrowser.server.m3.entity.AgentTaskEntity;
import com.minibrowser.server.m3.model.RunFailReason;
import com.minibrowser.server.m3.repo.AgentRunRepository;
import com.minibrowser.server.m3.repo.AgentTaskRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RunExecutorLifecycleTest {
    @Mock AgentRunRepository runs;
    @Mock AgentTaskRepository tasks;
    @Mock PlatformTransactionManager transactions;
    @Mock RunFinisher finisher;
    @Mock SessionClient browser;
    @Spy RunRegistry registry;
    @Spy RunCredentials credentials;
    @InjectMocks RunExecutor executor;

    @BeforeEach
    void addCredentials() {
        credentials.put("run", "test-token");
    }

    @AfterEach
    void cleanUp() {
        executor.stopTimer();
        assertThat(credentials.contains("run")).isFalse();
        assertThat(registry.isActive("run")).isFalse();
    }

    @Test
    void lookupFailureAndFinalizationFailureCannotRetainCredentials() {
        when(runs.findById("run")).thenThrow(new IllegalStateException("read"));
        when(finisher.finishFailed(eq("run"), eq(RunFailReason.INTERNAL), anyString()))
                .thenThrow(new IllegalStateException("write"));
        executor.execute("run");
        verify(finisher).finishFailed(eq("run"), eq(RunFailReason.INTERNAL), anyString());
        verify(registry, never()).unregister(any());
        verifyNoInteractions(browser);
    }

    private void queuedRun() {
        var row = new AgentRunEntity();
        row.setTaskId("task");
        row.setStatus("QUEUED");
        var task = new AgentTaskEntity();
        task.setProjectId("project");
        task.setGoal("读取标题");
        when(runs.findById("run")).thenReturn(Optional.of(row));
        when(tasks.findById("task")).thenReturn(Optional.of(task));
    }

    @Test
    void assertionDuringStartupIsFinalizedOnceAndDoesNotLeakItsMessage() {
        queuedRun();
        when(runs.casStatus(eq("run"), any(), eq("QUEUED"))).thenThrow(new AssertionError("private detail"));
        executor.execute("run");
        verify(finisher).finishFailed(eq("run"), eq(RunFailReason.INTERNAL),
                argThat(message -> message.contains("AssertionError") && !message.contains("private detail")));
        verify(registry).unregister("run");
        verifyNoInteractions(browser);
    }

    @Test
    void fatalVmFailurePropagatesAfterReleasingHandleAndCredentials() {
        queuedRun();
        var fatal = new InternalError("synthetic");
        when(runs.casStatus(eq("run"), any(), eq("QUEUED"))).thenThrow(fatal);
        assertThatThrownBy(() -> executor.execute("run")).isSameAs(fatal);
        verifyNoInteractions(finisher, browser);
        verify(registry).unregister("run");
    }

    @Test
    void failedBindingClosesTheNewBrowserSessionExactlyOnce() {
        queuedRun();
        when(browser.createSession(eq("project"), eq("test-token"), any())).thenReturn(
                new SessionInfo("session", "project", "run", "READY", "AGENT", 1, null, null, null));
        when(runs.markRunning(eq("run"), eq("session"), eq(1), any())).thenThrow(new IllegalStateException("bind"));
        executor.execute("run");
        verify(browser).stopSession("session", "project", "test-token");
        verify(browser, never()).observe(any(), any(), any());
        verify(finisher).finishFailed(eq("run"), eq(RunFailReason.INTERNAL), anyString());
    }
}
