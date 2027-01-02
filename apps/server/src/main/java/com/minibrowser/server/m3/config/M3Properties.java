package com.minibrowser.server.m3.config;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component @ConfigurationProperties(prefix = "app.m3") @lombok.Getter @lombok.Setter
public class M3Properties {
    private boolean requireConfirmSeq;
    private String contractBaseUrl = "http://localhost:8080/api";
    private int maxConcurrentRuns = 4, queueCapacity = 20, defaultMaxSteps = 30, defaultDeadlineSeconds = 600;
    private int defaultBudgetTokens = 200000, evidenceRetentionDays = 30, llmScopeTimeoutMs = 120000;
    private long decisionSnapshotIntervalMs = 300_000L, deadlineScanIntervalMs = 5000;
    private int maxRejects = 2;
    private Model model = new Model();
    @lombok.Getter @lombok.Setter
    public static class Model {
        private String baseUrl = "https://api.deepseek.com";
        private String apiKey = "", name = "deepseek-chat";
        private int maxRetries = 3, requestsPerMinute = 25;
        private boolean visionEnabled;
    }
}
