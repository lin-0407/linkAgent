package com.link.linkagent.llm;

import com.link.linkagent.settings.service.RuntimeSettingService;
import com.link.linkagent.llm.usage.LlmUsageContext;
import com.link.linkagent.common.util.TextUtil;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.Callable;

/**
 * 统一构造 DeepSeek 思考参数。
 *
 * Spring AI 请求和备用 Provider 都经过这里判断模型，避免把 DeepSeek 专用字段发送给其它兼容模型；
 * 运行期设置从数据库读取，因此设置页修改后下一次请求即可生效，无需重启后端。
 */
@Component
public class DeepSeekThinkingOptionsFactory {

    /**
     * 单次调用临时覆盖思考强度。生成按钮选 low/high/max 时只影响这一批请求，
     * 不改设置页里的全局默认值；ThreadLocal 保证并发请求互不干扰。
     */
    private static final ThreadLocal<String> OVERRIDE = new ThreadLocal<>();

    private final DeepSeekThinkingProperties properties;
    private final RuntimeSettingService runtimeSettingService;

    public DeepSeekThinkingOptionsFactory(DeepSeekThinkingProperties properties,
                                          RuntimeSettingService runtimeSettingService) {
        this.properties = properties;
        this.runtimeSettingService = runtimeSettingService;
    }

    /**
     * 在指定思考强度下执行一段调用，结束后恢复原值。
     * effort 为空或非法时按原逻辑走全局设置，避免把脏值发到接口。
     */
    public static <T> T withReasoningEffort(String effort, Callable<T> action) throws Exception {
        String normalized = DeepSeekThinkingProperties.normalizeReasoningEffort(effort);
        String previous = OVERRIDE.get();
        if (normalized == null) OVERRIDE.remove();
        else OVERRIDE.set(normalized);
        try {
            return action.call();
        } finally {
            if (previous == null) OVERRIDE.remove();
            else OVERRIDE.set(previous);
        }
    }

    /**
     * 为系统默认模型构造请求级选项；不显式覆盖模型名，保留 Spring AI 的默认模型合并逻辑。
     */
    public OpenAiChatOptions optionsForDefaultModel() {
        return optionsForModel(null);
    }

    /**
     * 为指定模型构造请求级选项，modelName 非空时同时覆盖本次请求的模型名。
     */
    public OpenAiChatOptions optionsForModel(String modelName) {
        String effectiveModel = effectiveModelName(modelName);
        OpenAiChatOptions.Builder builder = OpenAiChatOptions.builder();
        String normalizedModel = TextUtil.trimToNull(modelName);
        if (normalizedModel != null) {
            builder.model(normalizedModel);
        }
        applyThinkingOptions(builder, effectiveModel);
        return builder.build();
    }

    /**
     * 为直接使用 ChatClient.Builder 的 RAG 组件应用默认请求参数。
     * clone 是为了不改变 Spring 注入的原始 Builder，避免不同组件互相污染默认配置。
     */
    public ChatClient.Builder configureDefaultBuilder(ChatClient.Builder builder) {
        ChatClient.Builder configuredBuilder = builder.clone();
        applyThinkingOptions(configuredBuilder, optionsForDefaultModel());
        return configuredBuilder;
    }

    /**
     * 为手写 OpenAI 兼容请求体追加官方思考字段，与 Spring AI 请求保持完全一致。
     */
    public void applyToRequest(ObjectNode requestBody, String modelName) {
        if (!DeepSeekThinkingProperties.isDeepSeekFlashModel(effectiveModelName(modelName))) {
            return;
        }
        boolean enabled = isEnabled();
        ObjectNode thinking = requestBody.putObject("thinking");
        thinking.put("type", enabled ? "enabled" : "disabled");
        if (enabled) {
            requestBody.put("reasoning_effort", reasoningEffort());
        }
    }

    /**
     * 当前模型与运行期设置下，本次请求是否会实际带上思考参数。
     * <p>
     * 抽成公开判断是因为调用方要据此选择请求形状：思考模式不接受强制 tool_choice
     * （指定具体函数返回 {@code 400 Thinking mode does not support this tool_choice}，2026-09-19 真实接口实测），
     * 严格结构化调用需要在「强制结果函数」和 auto 之间切换。
     */
    public boolean isThinkingEnabled(String modelName) {
        return DeepSeekThinkingProperties.isDeepSeekFlashModel(effectiveModelName(modelName)) && isEnabled();
    }

    /**
     * 返回日志需要记录的思考等级；非 Flash 或关闭思考时为空，避免把未发送的参数伪装成实际请求参数。
     */
    public String reasoningEffortForLog(String modelName) {
        return isThinkingEnabled(modelName) ? reasoningEffort() : null;
    }

    public String effectiveModelName(String modelName) {
        return TextUtil.trimToDefault(modelName, TextUtil.trimToDefault(properties.getDefaultModel(), "deepseek-chat"));
    }

    private void applyThinkingOptions(OpenAiChatOptions.Builder builder, String modelName) {
        if (!DeepSeekThinkingProperties.isDeepSeekFlashModel(modelName)) {
            return;
        }
        boolean enabled = isEnabled();
        builder.extraBody(Map.of("thinking", Map.of("type", enabled ? "enabled" : "disabled")));
        if (enabled) {
            builder.reasoningEffort(reasoningEffort());
        }
    }

    private void applyThinkingOptions(ChatClient.Builder builder, OpenAiChatOptions options) {
        if (options.getExtraBody() != null || options.getReasoningEffort() != null) {
            builder.defaultOptions(options);
        }
    }

    private boolean isEnabled() {
        // 显式选了强度就代表要用思考，即使设置页把思考总开关关了。
        if (OVERRIDE.get() != null) return true;
        return runtimeSettingService == null
                ? properties.isEnabled()
                : runtimeSettingService.isDeepSeekThinkingEnabled();
    }

    private String reasoningEffort() {
        String override = OVERRIDE.get();
        if (override != null) return override;
        LlmUsageContext context = LlmUsageContext.current();
        if (context != null) {
            // 只有评测的最终答题需要最高强度；记忆维护和批改使用 low，异步任务沿用已有场景传递。
            switch (context.scene() == null ? "" : context.scene()) {
                case "评测回答":
                    return "max";
                case "评测裁判", "长期记忆抽取", "长期记忆写入决策", "长期记忆重要性打分",
                        "摘要生成", "摘要复核", "摘要事实点抽取":
                    return "low";
                default:
                    break;
            }
        }
        String value = runtimeSettingService == null
                ? properties.resolvedReasoningEffort()
                : runtimeSettingService.getDeepSeekReasoningEffort();
        String normalized = DeepSeekThinkingProperties.normalizeReasoningEffort(value);
        return normalized == null ? DeepSeekThinkingProperties.DEFAULT_REASONING_EFFORT : normalized;
    }
}
