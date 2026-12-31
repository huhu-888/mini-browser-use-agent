package com.minibrowser.server.m3.agent;

import com.minibrowser.server.m3.client.ObservationInfo;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class ResultFieldsTest {
    private static final String GOAL = "返回三个顶层字符串字段，键名严格为 docLabel（页面标题）、"
            + "customKey（正文主标题）、landingAddress（浏览器最终完整网址），不得增加或改名。";
    private static final String URL = "https://example.test/";
    private final ResultFields spec = new ResultFields(GOAL);
    private final Map<String, Object> guess = Map.of("docLabel", "网页名", "customKey", "网页名", "landingAddress", URL);

    private ObservationInfo page(String heading) {
        return new ObservationInfo("o", "AGENT", 1, URL, "网页名", null, null, List.of(), 0,
                false, null, 1L, "这是正文", false, 4, heading);
    }

    @Test
    void explicitKeysAndStringTypesAreCheckedBeforeSaving() {
        for (Map<String, ?> incorrect : List.of(
                Map.of("docLabel", "网页名", "customKey", "标题"),
                Map.of("docLabel", "网页名", "customKey", "", "landingAddress", URL, "note", "extra"),
                Map.of("docLabel", "网页名", "customKey", 123, "landingAddress", URL))) {
            assertThatThrownBy(() -> spec.verify(new java.util.LinkedHashMap<>(incorrect), page("标题")))
                    .isInstanceOf(ModelOutputInvalidException.class).hasMessageStartingWith("finish.result ");
        }
    }

    @Test
    void headingUsesOnlyCurrentBrowserEvidenceAndKeepsCustomKeys() {
        assertThat(spec.verify(guess, page("实际标题"))).containsOnlyKeys(guess.keySet())
                .containsEntry("customKey", "实际标题").containsEntry("docLabel", "网页名");
        assertThat(spec.verify(guess, page(""))).containsEntry("customKey", "");
        assertThat(spec.verify(guess, page(null))).containsEntry("customKey", "");
        assertThat(guess).containsEntry("customKey", "网页名");
    }

    @Test
    void caseHandlesOldAndNewAliasesAndRejectsPrematureFinish() {
        var fields = new ResultFields("打开起始网址，提取正文主标题和最终页面地址。");
        for (String key : List.of("mainTitle", "mainHeading", "正文主标题")) {
            assertThat(fields.verify(Map.of(key, "网页名", "url", URL), page("")))
                    .containsEntry(key, "").containsEntry("url", URL);
        }
        var blank = new ObservationInfo("o", "AGENT", 1, "about:blank", "", null, null, List.of(), 0,
                false, null, 1L);
        assertThatThrownBy(() -> fields.verify(Map.of("mainHeading", ""), blank))
                .isInstanceOf(ModelOutputInvalidException.class);
    }

    @Test
    void mentionOfHeadingDoesNotForceTextIntoAggregationsOrInstructions() {
        Map<String, Object> count = Map.of("total", 2);
        for (String goal : List.of("统计一级标题数量", "读取一级标题个数", "不要返回正文主标题", "比较两页正文主标题的差异")) {
            assertThat(new ResultFields(goal).verify(count, page("示例"))).isSameAs(count);
        }
    }

    @Test
    void unrelatedNotesAndNestedAnswersRemainUnchanged() {
        Map<String, Object> other = Map.of("heading", "自拟标题", "nested", List.of("1", "2"));
        assertThat(new ResultFields("总结文章").verify(other, page(""))).isSameAs(other);
        assertThat(new ResultFields("键名严格为 heading、nested（列表）").verify(other, page(""))).isSameAs(other);
    }

    @Test
    void structuredExtractDistinguishesAbsentAndUnavailable() {
        var action = new AgentAction("extract", Map.of("schema", Map.of("type", "object",
                "properties", Map.of("mainHeading", Map.of("type", "string")),
                "required", List.of("mainHeading"))), null, null, null, null);
        assertThat(ObservationExtractor.extract(page(""), action)).isEqualTo("{\"mainHeading\":\"\"}");
        assertThat(ObservationExtractor.extract(page("实际标题"), action)).contains("实际标题");
        assertThatThrownBy(() -> ObservationExtractor.extract(page(null), action))
                .isInstanceOf(ModelOutputInvalidException.class);
    }
}
