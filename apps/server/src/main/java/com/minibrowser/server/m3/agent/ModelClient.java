package com.minibrowser.server.m3.agent;
import java.util.List;

// 模型调用抽象（OpenAI 兼容 /chat/completions）。
public interface ModelClient { ModelResponse chat(List<ChatMessage> messages); }
