package com.minibrowser.server.m3.run;

import com.minibrowser.server.m3.entity.AgentRunEntity;
import com.minibrowser.server.m3.model.Actor;
import com.minibrowser.server.m3.repo.AgentRunRepository;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** DeadlineScanner：到期 run 逐个以 reason=deadline / actor=SYSTEM 收口，单个失败不阻断其它 run。 */
class DeadlineScannerTest {

    private static AgentRunEntity run(String id) {
        AgentRunEntity r = new AgentRunEntity();
        r.setId(id);
        r.setStatus("RUNNING");
        return r;
    }

    @Test
    void closesAllExpiredRunsAndIsolatesFailures() {
        AgentRunRepository repo = mock(AgentRunRepository.class);
        RunFinisher finisher = mock(RunFinisher.class);
        when(repo.findByStatusNotInAndDeadlineAtLessThanEqual(anyCollection(), any()))
                .thenReturn(List.of(run("r1"), run("r2")));
        when(finisher.stopRun("r1", "deadline", Actor.SYSTEM)).thenThrow(new IllegalStateException("boom"));
        when(finisher.stopRun("r2", "deadline", Actor.SYSTEM)).thenReturn(true);

        DeadlineScanner scanner = new DeadlineScanner(repo, finisher);
        assertDoesNotThrow(scanner::scanAndCloseExpired);

        verify(finisher).stopRun("r1", "deadline", Actor.SYSTEM);
        verify(finisher).stopRun("r2", "deadline", Actor.SYSTEM);

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<Collection<String>> captor = org.mockito.ArgumentCaptor.forClass(Collection.class);
        verify(repo).findByStatusNotInAndDeadlineAtLessThanEqual(captor.capture(), any());
        Collection<String> terminal = captor.getValue();
        for (String s : List.of("SUCCEEDED", "FAILED", "STOPPED")) {
            org.junit.jupiter.api.Assertions.assertTrue(terminal.contains(s), "terminal set should contain " + s);
        }
        org.junit.jupiter.api.Assertions.assertEquals(3, terminal.size());
    }

    @Test
    void noExpiredRunsDoesNothing() {
        AgentRunRepository repo = mock(AgentRunRepository.class);
        RunFinisher finisher = mock(RunFinisher.class);
        when(repo.findByStatusNotInAndDeadlineAtLessThanEqual(anyCollection(), any())).thenReturn(List.of());

        new DeadlineScanner(repo, finisher).scanAndCloseExpired();

        verify(finisher, never()).stopRun(any(), any(), any());
    }

    @Test
    void repositoryFailureIsSwallowed() {
        AgentRunRepository repo = mock(AgentRunRepository.class);
        RunFinisher finisher = mock(RunFinisher.class);
        when(repo.findByStatusNotInAndDeadlineAtLessThanEqual(anyCollection(), any()))
                .thenThrow(new RuntimeException("db down"));

        assertDoesNotThrow(() -> new DeadlineScanner(repo, finisher).scanAndCloseExpired());

        verify(finisher, never()).stopRun(any(), any(), any());
    }
}
