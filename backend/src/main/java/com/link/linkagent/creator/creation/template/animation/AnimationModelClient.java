package com.link.linkagent.creator.creation.template.animation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.link.linkagent.llm.DeepSeekThinkingProperties;
import com.link.linkagent.llm.RuntimeTextModelClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * 动画链路的单次模型客户端。
 *
 * <p>为什么不用现成的结构化调用：{@code LLMService.chatStructuredWithUsage} 的严格路径内部可能重试并回退 legacy，
 * 拿它无法宣称「一次决策只发一次供应商请求」。这里自己发一次普通 OpenAI 兼容 chat/completions，
 * 把 usage 的扩展字段（缓存命中、思考 token）与 finish_reason 完整拿回来，供账本结算。
 *
 * <p>三条硬规则：
 * <ul>
 *   <li>一次 call 最多一次外发 HTTP：没有 Spring retry、没有格式切换重发、没有空正文重采样；</li>
 *   <li>每次必须发送正整数 max_tokens，开了思考也不删上限；</li>
 *   <li>只把「完整成功结束」的正文当作结果，截断与空正文由调用方按失败处理。</li>
 * </ul>
 *
 * <p>{@code reasoning_content} 首版不回灌、不落日志，只记 reasoning_tokens：这条链路不使用原生工具消息，
 * 不需要靠思考链维持协议，明文保存推理反而是额外的隐私面。
 */
@Component
public class AnimationModelClient {
    private static final Logger log = LoggerFactory.getLogger(AnimationModelClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 每条消息的对话模板开销，预留守恒取偏大值。 */
    static final int MESSAGE_OVERHEAD_TOKENS = 8;
    /** 协议外包装（role 标记、结尾指令）的保守余量。 */
    static final int PROTOCOL_OVERHEAD_TOKENS = 256;

    private final RuntimeTextModelClient models;
    private final String environmentBaseUrl;
    private final String environmentApiKey;
    private final String environmentModel;
    private final Duration connectTimeout;
    private final HttpClient http;

    public AnimationModelClient(RuntimeTextModelClient models,
            @Value("${spring.ai.openai.base-url:}") String environmentBaseUrl,
            @Value("${spring.ai.openai.api-key:}") String environmentApiKey,
            @Value("${spring.ai.openai.chat.options.model:}") String environmentModel,
            @Value("${creator.template.animation.connect-timeout-seconds:10}") long connectSeconds) {
        this.models = models;
        this.environmentBaseUrl = environmentBaseUrl == null ? "" : environmentBaseUrl;
        this.environmentApiKey = environmentApiKey == null ? "" : environmentApiKey;
        this.environmentModel = environmentModel == null ? "" : environmentModel;
        this.connectTimeout = Duration.ofSeconds(Math.max(1, connectSeconds));
        this.http = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
    }

    /** 一次请求的全部参数。effort 为空表示本次不发送思考字段（例如视觉审片）。 */
    public record Request(String kind, List<JsonNode> messages, String effort, int maxTokens, boolean jsonObject,
            long timeoutSeconds) { }

    /**
     * 一次物理调用的结果。
     *
     * <p>{@code sent=false} 只用于「确定没有发出去」的情况；一旦请求已写出，任何异常都按 sent=true 处理，
     * 由账本记为 UNKNOWN 并阻断后续付费调用——本地超时不是免费的证据。
     */
    public record Response(boolean sent, boolean ok, String code, String content, String finishReason,
            String modelName, String modelFingerprint, String providerRequestId, Integer promptTokens,
            Integer cacheHitTokens, Integer completionTokens, Integer reasoningTokens, long elapsedMs,
            String message) {

        public boolean truncated() {
            return "length".equalsIgnoreCase(finishReason) || "max_tokens".equalsIgnoreCase(finishReason);
        }

        public boolean usable() {
            return ok && !truncated() && content != null && !content.isBlank();
        }
    }

    /** 当前选中的模型与端点；密钥只在这里短暂出现，不进入调用账本与消息。 */
    public record Snapshot(String baseUrl, String modelName, String apiKey, String fingerprint) { }

    public Snapshot snapshot() {
        Optional<RuntimeTextModelClient.TextConfig> active = models == null ? Optional.empty() : models.active();
        if (active.isPresent()) {
            var config = active.get();
            return new Snapshot(config.baseUrl(), config.modelName(), config.apiKey(),
                    models.configurationFingerprint());
        }
        return new Snapshot(environmentBaseUrl, environmentModel, environmentApiKey,
                models == null ? digest("ENV:" + environmentBaseUrl + ":" + environmentModel)
                        : models.configurationFingerprint());
    }

    /**
     * 普通 completions 地址：兼容已有 base URL 前缀，不拼出重复的 /v1。
     * 与 Spring AI 默认 completionsPath 保持一致，避免同一份配置在这条链路指向另一个端点。
     */
    static String completionsUri(String baseUrl) {
        String base = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
        if (base.isEmpty()) throw new IllegalStateException("文本模型地址未配置，无法发起动画请求");
        if (base.endsWith("/chat/completions")) return base;
        if (base.matches(".*/v\\d+$")) return base + "/chat/completions";
        return base + "/v1/chat/completions";
    }

    /**
     * 发一次请求。返回结果一定可结算：成功带 usage，失败带受控 code。
     * 不抛业务异常，交给编排器按 code 决定停还是修。
     */
    public Response call(Request request) {
        Snapshot snapshot = snapshot();
        if (snapshot.apiKey() == null || snapshot.apiKey().isBlank())
            return new Response(false, false, "MODEL_NOT_CONFIGURED", null, null, snapshot.modelName(),
                    snapshot.fingerprint(), null, null, null, null, null, 0, "没有可用的文本模型密钥");
        if (request.maxTokens() < 1)
            return new Response(false, false, "BAD_REQUEST", null, null, snapshot.modelName(),
                    snapshot.fingerprint(), null, null, null, null, null, 0, "max_tokens 必须为正整数");
        ObjectNode body = buildBody(request, snapshot);
        long started = System.currentTimeMillis();
        try {
            var builder = HttpRequest.newBuilder(URI.create(completionsUri(snapshot.baseUrl())))
                    .timeout(Duration.ofSeconds(Math.max(1, request.timeoutSeconds())))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + snapshot.apiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body), StandardCharsets.UTF_8));
            var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long elapsed = System.currentTimeMillis() - started;
            return parse(response, snapshot, elapsed);
        } catch (IOException | InterruptedException error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            long elapsed = System.currentTimeMillis() - started;
            // 请求可能已经到达供应商：按已发送的未知结果处理，绝不在这里重试。
            log.info("动画模型调用失败 类型={} 模型={}", error.getClass().getSimpleName(), snapshot.modelName());
            return new Response(true, false, "TRANSPORT_UNKNOWN", null, null, snapshot.modelName(),
                    snapshot.fingerprint(), null, null, null, null, null, elapsed,
                    "调用结果不可确认：" + error.getClass().getSimpleName());
        }
    }

    private ObjectNode buildBody(Request request, Snapshot snapshot) {
        ObjectNode body = JSON.createObjectNode();
        body.put("model", snapshot.modelName());
        body.put("max_tokens", request.maxTokens());
        body.put("temperature", 0);
        body.put("stream", false);
        if (request.jsonObject()) body.putObject("response_format").put("type", "json_object");
        ArrayNode messages = body.putArray("messages");
        for (JsonNode message : request.messages()) messages.add(message);
        // 思考参数只发给已知支持该字段的模型；其它兼容模型不猜字段含义。
        if (DeepSeekThinkingProperties.isDeepSeekFlashModel(snapshot.modelName())) {
            String effort = request.effort();
            boolean enabled = effort != null && !effort.isBlank();
            body.putObject("thinking").put("type", enabled ? "enabled" : "disabled");
            if (enabled) body.put("reasoning_effort", effort);
        }
        return body;
    }

    private Response parse(HttpResponse<String> response, Snapshot snapshot, long elapsed) {
        String requestId = response.headers().firstValue("x-request-id").orElse(null);
        int status = response.statusCode();
        JsonNode root = null;
        try {
            root = JSON.readTree(response.body());
        } catch (IOException ignored) {
            // 解析失败也要按已发送处理：这次调用可能已经产生费用。
        }
        if (status != 200) {
            String code = status == 429 ? "RATE_LIMITED" : status >= 500 ? "PROVIDER_ERROR" : "PROVIDER_REJECTED";
            String message = root == null ? "HTTP " + status : root.path("error").path("message").asText("HTTP " + status);
            // 4xx 是明确拒绝，可以释放预留；429/5xx 不证明没有消耗，交给账本判为 UNKNOWN。
            boolean rejected = status >= 400 && status < 500 && status != 408 && status != 429;
            return new Response(!rejected, false, code, null, null, snapshot.modelName(), snapshot.fingerprint(),
                    requestId, null, null, null, null, elapsed, message);
        }
        JsonNode choice = root == null ? null : root.path("choices").path(0);
        String content = choice == null ? null : choice.path("message").path("content").asText(null);
        String finish = choice == null ? null : choice.path("finish_reason").asText(null);
        JsonNode usage = root == null ? null : root.path("usage");
        Integer prompt = integer(usage, "prompt_tokens");
        Integer completion = integer(usage, "completion_tokens");
        Integer hit = integer(usage, "prompt_cache_hit_tokens");
        if (hit == null) hit = integer(usage.path("prompt_tokens_details"), "cached_tokens");
        Integer reasoning = integer(usage.path("completion_tokens_details"), "reasoning_tokens");
        if (reasoning == null) reasoning = integer(usage, "reasoning_tokens");
        // 思考与正文共用输出预算：拿不到思考明细时 visible 只能是 null，不能用字数除以四冒充事实。
        Integer visible = completion != null && reasoning != null ? Math.max(0, completion - reasoning) : null;
        String code = content == null || content.isBlank() ? "EMPTY_CONTENT" : "OK";
        return new Response(true, true, code, content, finish, snapshot.modelName(), snapshot.fingerprint(),
                requestId, prompt, hit, completion, reasoning, elapsed, null);
    }

    private static Integer integer(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) return null;
        JsonNode value = node.path(field);
        // 明细段是对象不是数字：这里必须判类型，否则会把整个对象读成 0 并当成真实用量。
        if (!value.isNumber()) return null;
        return value.asInt(0);
    }

    /** 输入侧的保守估算：逐条消息计数再加固定协议开销，用于发送前预留。 */
    public static int estimateInputTokens(List<JsonNode> messages, java.util.function.ToIntFunction<String> counter) {
        int total = PROTOCOL_OVERHEAD_TOKENS;
        for (JsonNode message : messages) {
            total += MESSAGE_OVERHEAD_TOKENS;
            total += counter.applyAsInt(message.toString());
        }
        return total;
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new IllegalStateException("运行环境不支持摘要", error);
        }
    }
}
