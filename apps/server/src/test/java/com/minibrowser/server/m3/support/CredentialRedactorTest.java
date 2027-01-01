package com.minibrowser.server.m3.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CredentialRedactorTest {
    @Test
    void textRulesPreserveOrdinaryContentAndDoNotExpandTheBudget() {
        String input = "https://user:SAMPLE_A@demo.test/page?first=1&access_token=SAMPLE_B&next=2\n"
                + "Cookie: item=SAMPLE_C; visit=SAMPLE_D\nAuthorization: Bearer SAMPLE_E\n"
                + "公开说明 密码：SAMPLE_F，验证码=123456\n"
                + "next https://demo.test/?code=SAMPLE_G&lang=en\n"
                + "key api_key='SAMPLE_H sample'\nBearer SAMPLE_I";
        String safe = CredentialRedactor.text(input);
        assertThat(safe).contains("公开说明", "?first=1", "&next=2", "&lang=en", "key api_key='***'")
                .doesNotContain("SAMPLE_", "123456");
        assertThat(safe.length()).isLessThanOrEqualTo(input.length());
        assertThat(CredentialRedactor.text(safe)).isEqualTo(safe);
        assertThat(CredentialRedactor.text("token=x ".repeat(1000))).hasSize(8000);
        assertThat(CredentialRedactor.containsCredentials("basic information, tokensUsed=40, code=123")).isFalse();
        assertThat(CredentialRedactor.text(null)).isNull();
    }

    @Test
    void nestedResultsKeepBusinessKeysTypesAndOriginalValues() {
        var row = new LinkedHashMap<String, Object>();
        row.put("password", "SAMPLE");
        row.put("apiKey", "SAMPLE");
        row.put("client_secret", "SAMPLE");
        row.put("refresh-token", "SAMPLE");
        row.put("token", null);
        row.put("text", "公开内容");
        row.put("code", 7);
        row.put("tokensUsed", 12);
        row.put("ok", true);
        var safe = CredentialRedactor.fields(Map.of("items", List.of(row)));
        var item = (Map<?, ?>) ((List<?>) safe.get("items")).get(0);
        assertThat(item.keySet()).isEqualTo(row.keySet());
        assertThat(item.toString()).doesNotContain("SAMPLE");
        for (String key : List.of("token", "text", "code", "tokensUsed", "ok")) {
            assertThat(item.get(key)).isEqualTo(row.get(key));
        }
        assertThat(row.get("password")).isEqualTo("SAMPLE");
    }

    @Test
    void quotedExtractKeepsValidJsonAndShieldsValuesInThePreview() throws Exception {
        String json = "{\"accessToken\":\"SAMPLE with spaces\",\"title\":\"Garden\"}";
        var safe = new ObjectMapper().readTree(CredentialRedactor.text(json));
        assertThat(safe.get("accessToken").asText()).isEqualTo("***");
        assertThat(safe.get("title").asText()).isEqualTo("Garden");
        assertThat(CredentialRedactor.text("{\"password\":\"SAMPLE with spaces")).doesNotContain("SAMPLE", "spaces");
    }
}
