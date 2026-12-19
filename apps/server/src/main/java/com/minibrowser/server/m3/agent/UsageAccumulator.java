package com.minibrowser.server.m3.agent;

/**
 * 单次 run 的 token 汇总：tokens_used = input + output（cached 是 input 的子集，不重复加）。
 */
public class UsageAccumulator {

    private long inputTokens;
    private long cachedTokens;
    private long outputTokens;

    public void add(long promptTokens, long completionTokens, long cachedTokens) {
        this.inputTokens += Math.max(0, promptTokens);
        this.outputTokens += Math.max(0, completionTokens);
        this.cachedTokens += Math.max(0, cachedTokens);
    }

    public void add(ModelResponse response) {
        if (response == null) return;
        add(response.promptTokens(), response.completionTokens(), response.cachedTokens());
    }

    public long inputTokens() {
        return inputTokens;
    }

    public long cachedTokens() {
        return cachedTokens;
    }

    public long outputTokens() {
        return outputTokens;
    }

    /** input + output；cached 不重复计入。 */
    public long tokensUsed() {
        return inputTokens + outputTokens;
    }

    public void reset() {
        inputTokens = 0;
        cachedTokens = 0;
        outputTokens = 0;
    }
}
