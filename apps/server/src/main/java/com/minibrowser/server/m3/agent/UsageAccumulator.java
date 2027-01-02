package com.minibrowser.server.m3.agent;
public class UsageAccumulator {
    private long inputTokens, cachedTokens, outputTokens;
    public void add(long promptTokens, long completionTokens, long cachedTokens) {
        this.inputTokens += Math.max(0, promptTokens);
        this.outputTokens += Math.max(0, completionTokens);
        this.cachedTokens += Math.max(0, cachedTokens);
    }

    public void add(ModelResponse response) {
        if (response == null) return;
        add(response.promptTokens(), response.completionTokens(), response.cachedTokens());
    }

    public long inputTokens() { return inputTokens; }
    public long cachedTokens() { return cachedTokens; }
    public long outputTokens() { return outputTokens; }
    public long tokensUsed() { return inputTokens + outputTokens; }
    public void reset() {
        inputTokens = 0;
        cachedTokens = 0;
        outputTokens = 0;
    }
}
