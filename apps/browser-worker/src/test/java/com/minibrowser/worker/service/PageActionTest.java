package com.minibrowser.worker.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link PageAction} 的纯逻辑测试：不启动 Chromium，只验证定位策略优先级（M2）
 * 与页面内查找脚本的分支顺序、失败不静默回落。
 */
class PageActionTest {

    private static PageAction.Command command(Integer ref, PageAction.Target target) {
        return new PageAction.Command(
                "click", "obs_1", ref, target,
                null, null, null, null, null, null, null);
    }

    @Test
    @DisplayName("三种定位同时给出：role+name 优先于 selector，selector 优先于坐标")
    void roleBeatsSelectorAndCoordinates() {
        PageAction.Target all = new PageAction.Target("button", "提交", 0, "#submit", 10, 20);
        assertThat(PageAction.strategy(command(null, all))).isEqualTo("role");
        // 只有 role（没有 name）也算 role 定位
        assertThat(PageAction.strategy(command(null,
                new PageAction.Target("button", null, null, "#submit", 10, 20)))).isEqualTo("role");
    }

    @Test
    @DisplayName("selector 与坐标同时给出：selector 优先")
    void selectorBeatsCoordinates() {
        PageAction.Target selectorAndPoint = new PageAction.Target(null, null, 0, "#submit", 10, 20);
        assertThat(PageAction.strategy(command(null, selectorAndPoint))).isEqualTo("selector");
        // role 为空白串（而不是 null）时视为未给出 role，继续看 selector
        PageAction.Target blankRole = new PageAction.Target("   ", null, null, "#submit", 10, 20);
        assertThat(PageAction.strategy(command(null, blankRole))).isEqualTo("selector");
    }

    @Test
    @DisplayName("只有同时给出 x 和 y 才算坐标定位；缺少任一维或 selector 为空白则无可执行策略")
    void coordinatesNeedBothAxes() {
        assertThat(PageAction.strategy(command(null,
                new PageAction.Target(null, null, null, null, 10, 20)))).isEqualTo("coordinates");
        // selector 是空白串时退到坐标
        assertThat(PageAction.strategy(command(null,
                new PageAction.Target(null, null, null, "   ", 10, 20)))).isEqualTo("coordinates");
        assertThat(PageAction.strategy(command(null,
                new PageAction.Target(null, null, null, null, 10, null)))).isEqualTo("none");
        assertThat(PageAction.strategy(command(null,
                new PageAction.Target(null, null, null, null, null, 20)))).isEqualTo("none");
        assertThat(PageAction.strategy(command(null, null))).isEqualTo("none");
    }

    @Test
    @DisplayName("ref 优先于一切 target：有 ref 时直接走 ref 分支")
    void refBeatsEverything() {
        PageAction.Target all = new PageAction.Target("button", "提交", 0, "#submit", 10, 20);
        assertThat(PageAction.strategy(command(7, all))).isEqualTo("ref");
        assertThat(PageAction.strategy(command(0, null))).isEqualTo("ref");
    }

    @Test
    @DisplayName("页面查找脚本：ref 最先，role 在 selector 之前；role 分支未命中只返回 null，不会回落到 selector")
    void findScriptOrderAndNoSilentFallback() {
        String js = PageAction.findScript();
        int ref = js.indexOf("if (a.ref !== null");
        int role = js.indexOf("if (a.role)");
        int selector = js.indexOf("if (a.selector)");
        assertThat(ref).isGreaterThanOrEqualTo(0);
        assertThat(role).isGreaterThan(ref);
        assertThat(selector).isGreaterThan(role);

        // role 分支内部：命中返回元素，未命中（包括 nth 越界）在分支结束前 return null；
        // 在 role 与 selector 两个分支之间不允许出现任何对 selector 的查询。
        String roleBranch = js.substring(role, selector);
        assertThat(roleBranch).contains("return alive(store.els[k])");
        assertThat(roleBranch).contains("return null;");
        assertThat(roleBranch).doesNotContain("querySelectorAll");
        // role 定位依赖本次观察留在页面上的元素表，obsId 不匹配时不命中旧帧元素
        assertThat(roleBranch).contains("store.id !== a.obsId");
        // 已脱离文档的节点视为不存在
        assertThat(js).contains("isConnected");
        // nth 缺省为 0
        assertThat(js).contains("const i = (a.nth === null || a.nth === undefined) ? 0 : a.nth;");
    }

    @Test
    @DisplayName("NAVIGATION_BLOCKED 错误码常量与契约 ActError.NAVIGATION_BLOCKED 对齐")
    void navigationBlockedConstant() {
        assertThat(PageAction.NAVIGATION_BLOCKED).isEqualTo("NAVIGATION_BLOCKED");
    }
}
