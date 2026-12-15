package com.minibrowser.server.m6.eval;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.minibrowser.server.contract.model.EvalFailureCount;
import com.minibrowser.server.contract.model.EvalReport;
import com.minibrowser.server.contract.model.EvalRun;
import com.minibrowser.server.contract.model.EvalRunList;
import com.minibrowser.server.contract.model.EvalTaskResult;
import com.minibrowser.server.contract.model.EvalTaskResultList;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * C6 新 schema 的 x-null-policy：可选字段无值省略，禁止输出显式 null。
 *
 * <p>只给 C6 的生成模型挂 mixin，不改全局配置，避免影响 C1–C5 既有响应。
 */
@Configuration
public class EvalJsonConfig {

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer evalJsonNonNullCustomizer() {
        return builder -> builder
                .mixIn(EvalRun.class, NonNull.class)
                .mixIn(EvalRunList.class, NonNull.class)
                .mixIn(EvalTaskResult.class, NonNull.class)
                .mixIn(EvalTaskResultList.class, NonNull.class)
                .mixIn(EvalReport.class, NonNull.class)
                .mixIn(EvalFailureCount.class, NonNull.class);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    abstract static class NonNull {
    }
}
