package com.minibrowser.server.m3.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * M3 配置（application.yml app.m3.*，全部可用环境变量覆盖）。
 * 不写死外部地址/密钥；未配置模型时服务可启动，但 run 最终以 MODEL_ERROR 结束。
 */
@Component
@ConfigurationProperties(prefix = "app.m3")
public class M3Properties {
    private String contractBaseUrl = "http://localhost:8080/api";
    private int maxConcurrentRuns = 4;
    private int queueCapacity = 20;
    private int defaultMaxSteps = 30;
    private int defaultDeadlineSeconds = 600;
    private int defaultBudgetTokens = 200000;
    private int evidenceRetentionDays = 30;
    private int llmScopeTimeoutMs = 120000;
    private long deadlineScanIntervalMs = 5000;
    private int maxRejects = 2;
    private Model model = new Model();

    public static class Model {
        private String baseUrl = "https://api.deepseek.com";
        private String apiKey = "";
        private String name = "deepseek-chat";
        private int maxRetries = 3;

        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public int getMaxRetries() { return maxRetries; }
        public void setMaxRetries(int maxRetries) { this.maxRetries = maxRetries; }
    }

    public String getContractBaseUrl() { return contractBaseUrl; }
    public void setContractBaseUrl(String contractBaseUrl) { this.contractBaseUrl = contractBaseUrl; }
    public int getMaxConcurrentRuns() { return maxConcurrentRuns; }
    public void setMaxConcurrentRuns(int maxConcurrentRuns) { this.maxConcurrentRuns = maxConcurrentRuns; }
    public int getQueueCapacity() { return queueCapacity; }
    public void setQueueCapacity(int queueCapacity) { this.queueCapacity = queueCapacity; }
    public int getDefaultMaxSteps() { return defaultMaxSteps; }
    public void setDefaultMaxSteps(int defaultMaxSteps) { this.defaultMaxSteps = defaultMaxSteps; }
    public int getDefaultDeadlineSeconds() { return defaultDeadlineSeconds; }
    public void setDefaultDeadlineSeconds(int defaultDeadlineSeconds) { this.defaultDeadlineSeconds = defaultDeadlineSeconds; }
    public int getDefaultBudgetTokens() { return defaultBudgetTokens; }
    public void setDefaultBudgetTokens(int defaultBudgetTokens) { this.defaultBudgetTokens = defaultBudgetTokens; }
    public int getEvidenceRetentionDays() { return evidenceRetentionDays; }
    public void setEvidenceRetentionDays(int evidenceRetentionDays) { this.evidenceRetentionDays = evidenceRetentionDays; }
    public int getLlmScopeTimeoutMs() { return llmScopeTimeoutMs; }
    public void setLlmScopeTimeoutMs(int llmScopeTimeoutMs) { this.llmScopeTimeoutMs = llmScopeTimeoutMs; }
    public long getDeadlineScanIntervalMs() { return deadlineScanIntervalMs; }
    public void setDeadlineScanIntervalMs(long deadlineScanIntervalMs) { this.deadlineScanIntervalMs = deadlineScanIntervalMs; }
    public int getMaxRejects() { return maxRejects; }
    public void setMaxRejects(int maxRejects) { this.maxRejects = maxRejects; }
    public Model getModel() { return model; }
    public void setModel(Model model) { this.model = model; }
}
