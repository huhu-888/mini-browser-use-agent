package com.minibrowser.worker.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link PageProbe#mapNode(int, Map)} 的纯逻辑测试：验证口令框的值不会进入节点表（M1 脱敏）。
 */
class PageProbeTest {

    private static Map<String, Object> node(String role, Object value, Object secret) {
        Map<String, Object> m = new HashMap<>();
        m.put("role", role);
        m.put("name", "登录密码");
        m.put("value", value);
        if (secret != null) {
            m.put("secret", secret);
        }
        m.put("htmlTag", "input");
        m.put("x", 10);
        m.put("y", 20);
        m.put("w", 100);
        m.put("h", 30);
        m.put("enabled", true);
        m.put("focused", false);
        m.put("inViewport", true);
        return m;
    }

    @Test
    @DisplayName("带 secret 标记的节点：value 一律变 null，其余字段照常映射")
    void secretFlagNullsValue() {
        PageProbe.Node n = PageProbe.mapNode(3, node("textbox", "super-secret-password", true));
        assertThat(n.value()).isNull();
        assertThat(n.ref()).isEqualTo(3);
        assertThat(n.role()).isEqualTo("textbox");
        assertThat(n.name()).isEqualTo("登录密码");
        assertThat(n.htmlTag()).isEqualTo("input");
        assertThat(n.x()).isEqualTo(10);
        assertThat(n.y()).isEqualTo(20);
        assertThat(n.w()).isEqualTo(100);
        assertThat(n.h()).isEqualTo(30);
        assertThat(n.enabled()).isTrue();
        assertThat(n.focused()).isFalse();
        assertThat(n.inViewport()).isTrue();
    }

    @Test
    @DisplayName("role=password（哪怕脚本没打 secret 标记、aria role 覆盖了实际类型）：value 也必须为 null")
    void passwordRoleAloneNullsValue() {
        assertThat(PageProbe.mapNode(0, node("password", "p@ssw0rd", null)).value()).isNull();
        assertThat(PageProbe.mapNode(0, node("PASSWORD", "p@ssw0rd", false)).value()).isNull();
        // 双重判断：标记缺失/为 false 也不能把 role=password 的明文带出去
        assertThat(PageProbe.mapNode(0, node("password", "p@ssw0rd", true)).value()).isNull();
    }

    @Test
    @DisplayName("非口令节点保留原值；本来就没有值时为 null / 空串语义保持")
    void nonSecretValueIsKept() {
        assertThat(PageProbe.mapNode(0, node("textbox", "普通输入", false)).value()).isEqualTo("普通输入");
        assertThat(PageProbe.mapNode(0, node("textbox", "普通输入", null)).value()).isEqualTo("普通输入");
        assertThat(PageProbe.mapNode(0, node("textbox", null, false)).value()).isNull();
        assertThat(PageProbe.mapNode(0, node("textbox", "", false)).value()).isEmpty();
        // 数字值也按字符串映射，不因类型不是 String 而丢值
        assertThat(PageProbe.mapNode(0, node("spinbutton", 42, false)).value()).isEqualTo("42");
    }

    @Test
    @DisplayName("role 缺失不报错：按非口令处理，布尔/数字字段缺省为 false/0")
    void missingFieldsGetDefaults() {
        Map<String, Object> partial = new HashMap<>();
        partial.put("value", "abc");
        PageProbe.Node n = PageProbe.mapNode(1, partial);
        assertThat(n.role()).isEmpty();
        assertThat(n.value()).isEqualTo("abc");
        assertThat(n.x()).isZero();
        assertThat(n.enabled()).isFalse();
    }
}
