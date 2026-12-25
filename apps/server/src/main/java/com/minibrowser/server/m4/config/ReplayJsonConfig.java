package com.minibrowser.server.m4.config;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.minibrowser.server.contract.model.ReplaySummary;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * C4 回放摘要的可选字段输出策略：{@code recording} 无值时省略，不输出显式 null。
 *
 * <p>只给 {@link ReplaySummary} 挂 mixin，不改全局配置，避免影响其它模块生成模型
 * 的可空字段语义（例如 Recording.retentionUntil 是 required + nullable，不能省略）。
 */
@Configuration
public class ReplayJsonConfig {

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer replayJsonNonNullCustomizer() {
        return builder -> builder.mixIn(ReplaySummary.class, NonNull.class);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    abstract static class NonNull {
    }
}
