package com.minibrowser.server.m3.agent;

import java.util.List;

/** 模型调用抽象（OpenAI 兼容 /chat/completions）。 */
public interface ModelClient {

    /**
     * 发起一次决策调用。
     *
     * @param messages system + user 消息
     * @return content 与 usage
     * @throws ModelThrottledException 429 重试耗尽（→ 终态 MODEL_THROTTLED）
     * @throws ModelCallException      其它调用失败（网络/5xx 重试耗尽、4xx、未配置、坏响应等 → 终态 MODEL_ERROR）
     */
    ModelResponse chat(List<ChatMessage> messages);
}
