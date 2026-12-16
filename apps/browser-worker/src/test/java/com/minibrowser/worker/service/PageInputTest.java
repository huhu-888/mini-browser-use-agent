package com.minibrowser.worker.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link PageInput#clickCount} 的纯逻辑测试：不启动浏览器，只验证 clickCount 的缺省与越界校验。
 */
class PageInputTest {

    @Test
    @DisplayName("不传 clickCount：click 默认 1，double 默认 2")
    void defaultsWhenAbsent() {
        assertThat(PageInput.clickCount("click", null)).isEqualTo(1);
        assertThat(PageInput.clickCount("double", null)).isEqualTo(2);
    }

    @Test
    @DisplayName("显式 clickCount 1..3 原样返回（包括三击与 double 上显式给 1）")
    void explicitValueInRangeIsKept() {
        for (String action : new String[] {"click", "double", "down", "up", "move"}) {
            for (int count = 1; count <= 3; count++) {
                assertThat(PageInput.clickCount(action, count))
                        .as("action=%s clickCount=%d", action, count)
                        .isEqualTo(count);
            }
        }
        // 显式值优先于 action 隐含值：double + clickCount=1 就是单击，不做"至少两击"的静默修正
        assertThat(PageInput.clickCount("double", 1)).isEqualTo(1);
        // 显式值可以表达三击
        assertThat(PageInput.clickCount("click", 3)).isEqualTo(3);
    }

    @Test
    @DisplayName("显式 clickCount 越界（0 / 4 / 负数）必须抛出 IllegalArgumentException，不能静默截断")
    void outOfRangeIsRejected() {
        for (String action : new String[] {"click", "double", "down", "up", "move"}) {
            for (int bad : new int[] {0, 4, -1}) {
                assertThatThrownBy(() -> PageInput.clickCount(action, bad))
                        .as("action=%s clickCount=%d", action, bad)
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("clickCount")
                        .hasMessageContaining("1~3");
            }
        }
    }
}
