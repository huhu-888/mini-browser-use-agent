package com.minibrowser.server.m3.run;

import com.minibrowser.server.m3.agent.AgentAction;
import com.minibrowser.server.m3.client.NodeInfo;
import com.minibrowser.server.m3.client.ObservationInfo;
import com.minibrowser.server.m3.support.TextUtils;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RunExecutor.extractText 的纯 JVM 行为单测：
 * 无 ref 优先返回当前观测可见正文；空串/不可用/旧帧的区分；带 ref 只返回节点摘要；空观测提示。
 */
class ExtractTextBehaviorTest {

    // ------------------------------------------------------------------ helpers

    private static ObservationInfo obs(String url, String title, String visibleText, Boolean truncated,
                                       Integer length, List<NodeInfo> nodes) {
        List<NodeInfo> safe = nodes == null ? List.of() : nodes;
        return new ObservationInfo("obs-extract-1", "AGENT", 1, url, title, null, null, safe, safe.size(),
                false, null, 1_700_000_000_000L, visibleText, truncated, length);
    }

    private static NodeInfo node(int ref, String role, String name, String value) {
        return new NodeInfo(ref, role, name, value, "div", null, true, false, true);
    }

    private static AgentAction extract(Map<String, Object> args) {
        return new AgentAction("extract", args, null, null, null, null);
    }

    private static void assertNoUnpairedSurrogates(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                assertThat(i + 1)
                        .as("unpaired high surrogate at index " + i)
                        .isLessThan(value.length());
                assertThat(Character.isLowSurrogate(value.charAt(i + 1)))
                        .as("high surrogate not followed by low surrogate at index " + i)
                        .isTrue();
                i++;
            } else {
                assertThat(Character.isLowSurrogate(c))
                        .as("unpaired low surrogate at index " + i)
                        .isFalse();
            }
        }
    }

    // ------------------------------------------------------------------ no ref: visible text priority

    @Test
    void noRefReturnsFullVisibleTextVerbatim() {
        String raw = "页面正文开始：" + "这是完整正文。".repeat(60) + "UNIQUE_END";
        assertThat(raw.length()).isBetween(400, 4000);
        ObservationInfo o = obs("https://example.com/article", "不应出现的标题", raw, false, raw.length(),
                List.of(node(1, "button", "不应出现的节点", null)));

        assertThat(RunExecutor.extractText(o, extract(Map.of()))).isEqualTo(raw);
        assertThat(RunExecutor.extractText(o, extract(null))).isEqualTo(raw);
        assertThat(RunExecutor.extractText(o, null)).isEqualTo(raw);
        assertThat(RunExecutor.extractText(o, extract(Map.of("foo", "bar")))).isEqualTo(raw);
    }

    @Test
    void visibleTextLongerThanMaxExtractCharsIsTruncatedTo4000() {
        assertThat(RunExecutor.MAX_EXTRACT_CHARS).isEqualTo(4000);
        String raw = "HEAD|" + "x".repeat(5000) + "|TAIL";
        ObservationInfo o = obs("https://example.com/long", "长正文", raw, true, 5000, List.of());

        String result = RunExecutor.extractText(o, extract(Map.of()));

        assertThat(result).hasSize(RunExecutor.MAX_EXTRACT_CHARS);
        assertThat(result).isEqualTo(raw.substring(0, 3997) + "...");
        assertThat(result).startsWith("HEAD|").endsWith("...");
        assertThat(result).doesNotContain("|TAIL");

        String chinese = "中".repeat(5000);
        ObservationInfo zh = obs("https://example.com/long-zh", "长中文", chinese, true, 5000, List.of());
        String zhResult = RunExecutor.extractText(zh, extract(Map.of()));
        assertThat(zhResult).hasSize(4000);
        assertThat(zhResult).isEqualTo("中".repeat(3997) + "...");
    }

    @Test
    void emptyVisibleTextReturnsExplicitEmptyMessageWithoutFallback() {
        ObservationInfo newFrame = obs("https://example.com/empty", "空页标题", "", false, 0,
                List.of(node(1, "button", "空页按钮", null)));
        ObservationInfo legacyEmpty = obs("https://example.com/empty", "空页标题", "", null, null,
                List.of(node(1, "button", "空页按钮", null)));

        for (ObservationInfo o : List.of(newFrame, legacyEmpty)) {
            String result = RunExecutor.extractText(o, extract(Map.of()));
            assertThat(result).isEqualTo("当前页面没有可见正文（visibleText 为空串）");
            assertThat(result).doesNotContain("空页标题", "空页按钮", "https://example.com/empty", "未返回", "尚未取得");
        }
    }

    // ------------------------------------------------------------------ no ref: null visible text fallback

    @Test
    void nullVisibleTextFallsBackToTitleUrlAndNodeSummaryForUnavailableAndLegacyFrames() {
        List<NodeInfo> nodes = List.of(
                node(1, "button", "登录", null),
                node(2, "textbox", "用户名", "alice"));
        ObservationInfo unavailable = obs("https://example.com/fallback", "回退标题", null, false, 0, nodes);
        ObservationInfo legacy = obs("https://example.com/fallback", "回退标题", null, null, null, nodes);

        String expected = "标题: 回退标题\n"
                + "URL: https://example.com/fallback\n"
                + "#1 [button] 登录\n"
                + "#2 [textbox] 用户名 = alice";
        String unavailableResult = RunExecutor.extractText(unavailable, extract(Map.of()));
        String legacyResult = RunExecutor.extractText(legacy, extract(Map.of()));

        assertThat(unavailableResult).isEqualTo(expected);
        assertThat(legacyResult).isEqualTo(expected);
        assertThat(unavailableResult).doesNotContain("尚未取得", "未返回", "空串", "当前页面没有可见正文");
    }

    @Test
    void fallbackHandlesMissingTitleUrlNodesAndLongValue() {
        String longValue = "v".repeat(1500);
        ObservationInfo o = obs(null, null, null, false, 0,
                List.of(node(5, "textbox", "长值", longValue)));

        String result = RunExecutor.extractText(o, extract(Map.of()));

        assertThat(result).startsWith("#5 [textbox] 长值 = vvv");
        assertThat(result).contains("v".repeat(997) + "...");
        assertThat(result).doesNotContain("v".repeat(998));
        assertThat(result.length()).isLessThanOrEqualTo(RunExecutor.MAX_EXTRACT_CHARS);

        ObservationInfo emptySummary = obs(null, null, null, null, null, List.of());
        assertThat(RunExecutor.extractText(emptySummary, extract(Map.of()))).isEmpty();
    }

    // ------------------------------------------------------------------ with ref

    @Test
    void refReturnsOnlyThatNodeSummaryEvenWhenVisibleTextIsPresent() {
        ObservationInfo o = obs("https://example.com/ref", "整页标题不要返回", "整页正文不要返回UNIQUE", false, 10,
                List.of(
                        node(1, "button", "其他节点UNIQUE", "ignored"),
                        node(7, "textbox", "用户名", "alice")));

        String result = RunExecutor.extractText(o, extract(Map.of("ref", 7)));

        assertThat(result).isEqualTo("[textbox] 用户名 = alice");
        assertThat(result).doesNotContain("整页正文", "整页标题", "其他节点", "ignored");
        assertThat(RunExecutor.extractText(o, extract(Map.of("ref", "7")))).isEqualTo(result);
        assertThat(RunExecutor.extractText(o, extract(Map.of("ref", 1))))
                .isEqualTo("[button] 其他节点UNIQUE = ignored");
    }

    @Test
    void refNodeWithoutRoleOrValueIsSummarizedMinimally() {
        ObservationInfo o = obs("https://example.com/ref-min", "整页标题", "整页正文", false, 4,
                List.of(
                        node(2, null, "仅名称节点", null),
                        new NodeInfo(3, "", "  ", "仅值", "div", null, true, false, true)));

        assertThat(RunExecutor.extractText(o, extract(Map.of("ref", 2)))).isEqualTo("仅名称节点");
        assertThat(RunExecutor.extractText(o, extract(Map.of("ref", 3)))).isEqualTo("仅值");
    }

    @Test
    void missingRefReportsNotFoundWithoutFallingBackToPageText() {
        ObservationInfo o = obs("https://example.com/missing-ref", "整页标题", "整页正文UNIQUE", false, 6,
                List.of(node(1, "button", "节点一", null)));

        String result = RunExecutor.extractText(o, extract(Map.of("ref", 99)));

        assertThat(result).isEqualTo("未找到 ref=99 对应的节点");
        assertThat(result).doesNotContain("整页正文", "整页标题", "节点一");

        ObservationInfo noNodes = obs("https://example.com/no-nodes", "无节点标题", null, false, 0, List.of());
        assertThat(RunExecutor.extractText(noNodes, extract(Map.of("ref", 3))))
                .isEqualTo("未找到 ref=3 对应的节点");
    }

    // ------------------------------------------------------------------ surrogate pair truncation

    @Test
    void visibleTextTruncationDoesNotSplitSurrogatePair() {
        String head = "HEAD|";
        String prefix = head + "a".repeat(3991);
        String raw = prefix + "😀" + "TAIL_AFTER_EMOJI";
        assertThat(prefix).hasSize(3996);
        assertThat(Character.isHighSurrogate(raw.charAt(3996))).isTrue();
        assertThat(Character.isLowSurrogate(raw.charAt(3997))).isTrue();
        ObservationInfo o = obs("https://example.com/emoji-cut", "表情页", raw, false, raw.length(), List.of());

        String result = RunExecutor.extractText(o, extract(Map.of()));

        // 预算切点 4000-3=3997 恰落在代理对中间：回退 1 位保留完整前缀，结果比预算少 1 char。
        assertThat(result).isEqualTo(prefix + "...");
        assertThat(result).hasSize(3999).hasSizeLessThanOrEqualTo(RunExecutor.MAX_EXTRACT_CHARS);
        assertNoUnpairedSurrogates(result);
        assertThat(result).doesNotContain("😀", "TAIL_AFTER_EMOJI");
    }

    @Test
    void visibleTextTruncationKeepsWholeSurrogatePairWhenItFitsBeforeCut() {
        String prefix = "HEAD|" + "a".repeat(3990);
        String raw = prefix + "😀" + "TAIL_AFTER_EMOJI";
        assertThat(prefix).hasSize(3995);
        assertThat(Character.isHighSurrogate(raw.charAt(3995))).isTrue();
        assertThat(Character.isLowSurrogate(raw.charAt(3996))).isTrue();
        ObservationInfo o = obs("https://example.com/emoji-fit", "表情页", raw, false, raw.length(), List.of());

        String result = RunExecutor.extractText(o, extract(Map.of()));

        assertThat(result).isEqualTo(prefix + "😀...");
        assertThat(result).hasSize(4000).hasSizeLessThanOrEqualTo(RunExecutor.MAX_EXTRACT_CHARS);
        assertNoUnpairedSurrogates(result);
        assertThat(result).doesNotContain("TAIL_AFTER_EMOJI");
    }

    @Test
    void refNodeValueTruncationDoesNotSplitSurrogatePair() {
        String prefix = "值".repeat(996);
        String nodeValue = prefix + "😀" + "尾".repeat(50);
        assertThat(nodeValue.length()).isGreaterThan(1000);
        assertThat(Character.isHighSurrogate(nodeValue.charAt(996))).isTrue();
        assertThat(Character.isLowSurrogate(nodeValue.charAt(997))).isTrue();
        ObservationInfo o = obs("https://example.com/emoji-ref", "整页标题", "整页正文不应返回",
                false, 8, List.of(node(4, "textbox", "输入框", nodeValue)));

        String result = RunExecutor.extractText(o, extract(Map.of("ref", 4)));

        // 节点值预算 1000：切点 997 落在代理对中间，回退到 996 后加 "..."。
        assertThat(result).isEqualTo("[textbox] 输入框 = " + prefix + "...");
        assertThat(result).hasSize(1015).hasSizeLessThanOrEqualTo(RunExecutor.MAX_EXTRACT_CHARS);
        assertNoUnpairedSurrogates(result);
        assertThat(result).doesNotContain("😀", "尾", "整页正文");
    }

    // ------------------------------------------------------------------ TextUtils.truncate trailing lone surrogate

    @Test
    void textUtilsTruncateStripsTrailingLoneHighSurrogateWhenWithinMax() {
        String raw = "abc\uD83D";
        assertThat(raw).hasSize(4);

        String result = TextUtils.truncate(raw, 10);

        assertThat(result).isEqualTo("abc");
        assertNoUnpairedSurrogates(result);
        assertThat(TextUtils.truncate("\uD83D", 10)).isEmpty();
        assertThat(TextUtils.truncate("abc\uD83D\uD83D", 10)).isEqualTo("abc");
    }

    @Test
    void textUtilsTruncateKeepsWellFormedEmojiPair() {
        String legal = "abc😀";
        assertThat(legal).hasSize(5);

        assertThat(TextUtils.truncate(legal, 5)).isEqualTo(legal);
        assertThat(TextUtils.truncate(legal, 10)).isEqualTo(legal);
        assertNoUnpairedSurrogates(TextUtils.truncate(legal, 10));
    }

    @Test
    void textUtilsTruncateCutPointBacksOverConsecutiveLoneHighSurrogates() {
        String raw = "ab\uD83D\uD83D" + "Z".repeat(20);
        assertThat(raw).hasSize(24);

        String ellipsized = TextUtils.truncate(raw, 7);
        assertThat(ellipsized).isEqualTo("ab...");
        assertNoUnpairedSurrogates(ellipsized);

        String plain = TextUtils.truncate(raw, 3);
        assertThat(plain).isEqualTo("ab");
        assertNoUnpairedSurrogates(plain);
    }

    @Test
    void extractTextStripsTrailingLoneHighSurrogateFromVisibleText() {
        ObservationInfo shortObs = obs("https://example.com/emoji-tail", "尾部坏代理", "正文\uD83D", true, 3,
                List.of(node(1, "button", "按钮", null)));
        String shortResult = RunExecutor.extractText(shortObs, extract(Map.of()));
        assertThat(shortResult).isEqualTo("正文");
        assertNoUnpairedSurrogates(shortResult);

        String atBudget = "X".repeat(3999) + "\uD83D";
        assertThat(atBudget).hasSize(4000);
        ObservationInfo fullObs = obs("https://example.com/emoji-tail-4000", "满预算尾部坏代理", atBudget,
                true, 4001, List.of());
        String fullResult = RunExecutor.extractText(fullObs, extract(Map.of()));
        assertThat(fullResult).isEqualTo("X".repeat(3999)).hasSize(3999);
        assertNoUnpairedSurrogates(fullResult);
    }

    // ------------------------------------------------------------------ null observation

    @Test
    void nullObservationReportsNotObservedYet() {
        assertThat(RunExecutor.extractText(null, extract(Map.of()))).isEqualTo("尚未取得页面观测");
        assertThat(RunExecutor.extractText(null, extract(Map.of("ref", 1)))).isEqualTo("尚未取得页面观测");
        assertThat(RunExecutor.extractText(null, null)).isEqualTo("尚未取得页面观测");
    }
}
