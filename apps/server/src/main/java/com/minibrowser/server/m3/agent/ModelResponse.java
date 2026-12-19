package com.minibrowser.server.m3.agent;

/**
 * 模型调用结果。
 *
 * @param content          assistant 文本内容（应为一个 JSON 决策对象）
 * @param promptTokens     usage.prompt_tokens（含缓存命中部分）
 * @param completionTokens usage.completion_tokens
 * @param cachedTokens     usage.prompt_tokens_details.cached_tokens 或 prompt_cache_hit_tokens（取不到为 0）
 */
public record ModelResponse(String content, long promptTokens, long completionTokens, long cachedTokens) {
}
