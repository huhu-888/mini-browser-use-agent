package com.minibrowser.server.m3.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minibrowser.server.m3.config.M3Properties;
import com.minibrowser.server.m3.support.TextUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI 兼容 Chat Completions 客户端（DeepSeek 默认）：直接 POST {@code ${base-url}/chat/completions}。
 *
 * <p>重试口径（任务书）：429/5xx/网络异常在客户端内部有界重试 model.maxRetries 次（指数退避
 * 0.5s/1s/2s/4s 封顶；测试可注入 Sleeper 与更短基延迟）。429 重试耗尽抛
 * {@link ModelThrottledException}（→ MODEL_THROTTLED）；其它失败抛 {@link ModelCallException}
 * （→ MODEL_ERROR）。apiKey 为空时不发请求直接失败。任何日志/异常都不包含 apiKey。
 */
@Component
public class HttpModelClient implements ModelClient {

    private static final Logger log = LoggerFactory.getLogger(HttpModelClient.class);

    /** 可注入的睡眠器（测试用）。 */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis);
    }

    private final RestClient restClient;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String chatCompletionsUrl;
    private final String apiKey;
    private final String modelName;
    private final int attempts;
    private final long retryBaseDelayMs;
    private final Sleeper sleeper;

    @Autowired
    public HttpModelClient(M3Properties props) {
        this(props, buildRestClient(props), 500L, HttpModelClient::defaultSleep);
    }

    /** 测试/定制构造：注入已构建的 RestClient、短退避、假 Sleeper。 */
    public HttpModelClient(M3Properties props, RestClient restClient, long retryBaseDelayMs, Sleeper sleeper) {
        this.restClient = restClient;
        this.apiKey = props.getModel() == null ? "" : (props.getModel().getApiKey() == null ? "" : props.getModel().getApiKey().trim());
        String base = props.getModel() == null || props.getModel().getBaseUrl() == null ? "https://api.deepseek.com" : props.getModel().getBaseUrl().trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        this.chatCompletionsUrl = base + "/chat/completions";
        this.modelName = props.getModel() == null || props.getModel().getName() == null ? "deepseek-chat" : props.getModel().getName();
        int retries = props.getModel() == null ? 0 : Math.max(0, props.getModel().getMaxRetries());
        this.attempts = retries + 1;
        this.retryBaseDelayMs = Math.max(0L, retryBaseDelayMs);
        this.sleeper = sleeper == null ? HttpModelClient::defaultSleep : sleeper;
    }

    private static RestClient buildRestClient(M3Properties props) {
        int timeout = Math.max(1000, props.getLlmScopeTimeoutMs());
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Math.min(10000, timeout));
        factory.setReadTimeout(timeout);
        return RestClient.builder().requestFactory(factory).build();
    }

    private static void defaultSleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelCallException("model retry sleep interrupted", e);
        }
    }

    @Override
    public ModelResponse chat(List<ChatMessage> messages) {
        if (apiKey.isEmpty()) {
            // 未配置模型：不发请求、不打印任何配置值
            throw new ModelCallException("model-not-configured");
        }
        List<Map<String, Object>> wireMessages = new ArrayList<>();
        for (ChatMessage m : ChatMessage.of(messages)) {
            wireMessages.add(m.toWire());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", modelName);
        body.put("messages", wireMessages);
        body.put("stream", false);

        for (int attempt = 0; attempt < attempts; attempt++) {
            boolean last = attempt == attempts - 1;
            RawResponse raw;
            try {
                raw = post(body);
            } catch (ResourceAccessException net) {
                if (!last) {
                    log.warn("model call network error attempt={}/{}: {}", attempt + 1, attempts, TextUtils.truncate(net.getMessage(), 200));
                    sleepBackoff(attempt, null);
                    continue;
                }
                throw new ModelCallException("model network error after " + attempts + " attempts", null, net);
            } catch (RuntimeException ex) {
                if (ex instanceof ModelCallException mce) throw mce;
                if (!last) {
                    log.warn("model call error attempt={}/{}: {}", attempt + 1, attempts, TextUtils.truncate(ex.toString(), 200));
                    sleepBackoff(attempt, null);
                    continue;
                }
                throw new ModelCallException("model call failed: " + TextUtils.truncate(ex.toString(), 200), null, ex);
            }

            int status = raw.status;
            if (status >= 200 && status < 300) {
                return parseResponse(raw.body);
            }
            if (status == 429) {
                if (!last) {
                    Long retryAfter = raw.retryAfterSeconds;
                    log.warn("model rate limited (429) attempt={}/{} retryAfter={}s", attempt + 1, attempts, retryAfter);
                    sleepBackoff(attempt, retryAfter);
                    continue;
                }
                throw new ModelThrottledException("model rate limited (429) after " + attempts + " attempts");
            }
            if (status >= 500) {
                if (!last) {
                    log.warn("model upstream {} attempt={}/{}", status, attempt + 1, attempts);
                    sleepBackoff(attempt, null);
                    continue;
                }
                throw new ModelCallException("model upstream http " + status + ": " + errorSnippet(raw.body), status, null);
            }
            // 其它 4xx：不重试
            throw new ModelCallException("model http " + status + ": " + errorSnippet(raw.body), status, null);
        }
        throw new ModelCallException("model call failed: retries exhausted");
    }

    private void sleepBackoff(int attempt, Long retryAfterSeconds) {
        if (retryBaseDelayMs <= 0) return;
        long delay = retryBaseDelayMs << Math.min(attempt, 4);
        if (retryAfterSeconds != null && retryAfterSeconds > 0) {
            delay = Math.max(delay, Math.min(5000L, retryAfterSeconds * 1000L));
        }
        delay = Math.min(delay, 15000L);
        try {
            sleeper.sleep(delay);
        } catch (ModelCallException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ModelCallException("model retry sleep interrupted", e);
        }
    }

    private RawResponse post(Map<String, Object> body) {
        RawResponse raw = restClient.post()
                .uri(chatCompletionsUrl)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .headers(h -> h.set(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey))
                .body(body)
                .exchange((request, response) -> {
                    int status = response.getStatusCode().value();
                    String text = readAll(response.getBody());
                    long retryAfter = -1;
                    String ra = response.getHeaders().getFirst("Retry-After");
                    if (ra != null) {
                        try {
                            retryAfter = Long.parseLong(ra.trim());
                        } catch (NumberFormatException ignored) {
                            retryAfter = -1;
                        }
                    }
                    return new RawResponse(status, text, retryAfter < 0 ? null : retryAfter);
                });
        return raw == null ? new RawResponse(0, "", null) : raw;
    }

    private static String readAll(InputStream in) {
        if (in == null) return "";
        try {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private String errorSnippet(String body) {
        if (body == null || body.isBlank()) return "(empty)";
        try {
            JsonNode root = mapper.readTree(body);
            String msg = root.path("error").path("message").asText(null);
            if (msg == null) msg = root.path("message").asText(null);
            if (msg != null) return TextUtils.truncate(TextUtils.redactSecrets(msg), 300);
        } catch (Exception ignored) {
            // 非 JSON 体，直接截断
        }
        return TextUtils.truncate(TextUtils.redactSecrets(body), 300);
    }

    /** 解析 chat/completions 响应：content + usage（cached 取 prompt_tokens_details.cached_tokens / prompt_cache_hit_tokens）。 */
    ModelResponse parseResponse(String body) {
        JsonNode root;
        try {
            root = mapper.readTree(body);
        } catch (Exception e) {
            throw new ModelCallException("model invalid-response: not json", 502, e);
        }
        if (root == null || !root.isObject()) throw new ModelCallException("model invalid-response: not object");
        JsonNode choice0 = root.path("choices").path(0);
        JsonNode msg = choice0.path("message");
        String content = msg.hasNonNull("content") ? msg.get("content").asText() : null;
        if (content == null || content.isBlank()) {
            String finish = choice0.path("finish_reason").asText("");
            throw new ModelCallException("model invalid-response: empty content" + (finish.isEmpty() ? "" : " (finish_reason=" + finish + ")"), 502, null);
        }
        JsonNode usage = root.path("usage");
        long promptTokens = firstLong(usage, "prompt_tokens", "input_tokens");
        long completionTokens = firstLong(usage, "completion_tokens", "output_tokens");
        long cached = 0;
        JsonNode details = usage.path("prompt_tokens_details");
        if (details.isObject() && details.has("cached_tokens") && details.get("cached_tokens").isNumber()) {
            cached = details.get("cached_tokens").asLong();
        } else if (usage.has("prompt_cache_hit_tokens") && usage.get("prompt_cache_hit_tokens").isNumber()) {
            cached = usage.get("prompt_cache_hit_tokens").asLong();
        } else if (usage.has("cached_tokens") && usage.get("cached_tokens").isNumber()) {
            cached = usage.get("cached_tokens").asLong();
        }
        return new ModelResponse(content, promptTokens, completionTokens, cached);
    }

    private static long firstLong(JsonNode node, String... names) {
        if (node == null || !node.isObject()) return 0;
        for (String n : names) {
            JsonNode v = node.get(n);
            if (v != null && v.isNumber()) return v.asLong();
        }
        return 0;
    }

    private record RawResponse(int status, String body, Long retryAfterSeconds) {
    }
}
