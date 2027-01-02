package com.minibrowser.server.m3.agent;

import com.minibrowser.server.m3.client.ActCommand;
import com.minibrowser.server.m3.client.ObservationInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ActionCommandTest {
    private final ActionParser parser = new ActionParser();
    private final ActionExecutor executor = new ActionExecutor(null);
    private final ObservationInfo obs = new ObservationInfo("obs-7", "AGENT", 4, "https://example.com", "Example",
            null, null, List.of(), 0, false, null, 1L);

    private ActCommand command(String name, String fields) {
        var action = parser.parse("{\"action\":\"" + name + "\",\"args\":{" + fields + "}}");
        var cmd = executor.buildCommand(obs, action, 4);
        assertThat(cmd.observationId()).isEqualTo("obs-7");
        assertThat(cmd.expectedVersion()).isEqualTo(4);
        return cmd;
    }

    @Test
    void typeRespectsExplicitEmptyTextAndFallsBackOnlyForNull() {
        assertThat(command("type", "\"ref\":2,\"value\":\"标题\"").text()).isEqualTo("标题");
        assertThat(command("type", "\"ref\":2,\"text\":null,\"value\":false").text()).isEqualTo("false");
        assertThat(command("type", "\"ref\":2,\"text\":\"\",\"value\":\"旧值\"").text()).isEmpty();
    }

    @Test
    void selectUsesTheSamePrecedenceAsValidation() {
        assertThat(command("select", "\"ref\":1,\"value\":null,\"option\":\"A\"").optionValue()).isEqualTo("A");
        assertThat(command("select", "\"ref\":1,\"optionValue\":\"A\",\"value\":\"B\"").optionValue()).isEqualTo("A");
    }

    @Test
    void waitKeepsZeroAndTheM2ContractLimitForEitherSpelling() {
        assertThat(command("wait", "\"milliseconds\":312").ms()).isEqualTo(312);
        assertThat(command("wait", "\"ms\":0,\"milliseconds\":32").ms()).isZero();
        assertThat(command("wait", "\"milliseconds\":10000").ms()).isEqualTo(10000);
        assertThat(command("wait", "\"ms\":10000").ms()).isEqualTo(10000);
    }

    @ParameterizedTest
    @ValueSource(strings = {"-1", "0.25", "10001", "30000", "60000", "4294967297"})
    void invalidWaitIsRejectedBeforeDispatchForBothSpellings(String delay) {
        for (String key : List.of("ms", "milliseconds")) {
            String json = "{\"action\":\"wait\",\"args\":{\"" + key + "\":" + delay + "}}";
            assertThatThrownBy(() -> parser.parse(json)).isInstanceOf(ModelOutputInvalidException.class);
            var direct = new AgentAction("wait", java.util.Map.of(key, delay), null, null, null, null);
            assertThatThrownBy(() -> executor.buildCommand(obs, direct, 4))
                    .isInstanceOf(ModelOutputInvalidException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"dx\":-7,\"dy\":11", "\"scrollX\":-7,\"scrollY\":11",
            "\"deltaX\":-7,\"dx\":0,\"deltaY\":11,\"scrollY\":7"})
    void scrollUsesValidatedAxes(String fields) {
        var cmd = command("scroll", fields);
        assertThat(cmd.deltaX()).isEqualTo(-7);
        assertThat(cmd.deltaY()).isEqualTo(11);
    }

    @ParameterizedTest
    @ValueSource(strings = {"4294967297", "-4294967295", "2147483648", "-2147483649", "0.75"})
    void invalidReferencesCannotBecomeAnotherNode(String ref) {
        assertThatThrownBy(() -> command("click", "\"ref\":" + ref)).isInstanceOf(ModelOutputInvalidException.class);
    }
}
