package com.link.linkagent.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.llm.usage.LlmApiUsageService;
import com.link.linkagent.llm.usage.LlmUsageFields;
import com.link.linkagent.settings.service.RuntimeSettingService;
import com.link.linkagent.tool.Tool;
import com.link.linkagent.common.util.TextUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.ResponseFormat;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * LLM 调用服务层 —— 封装与 DeepSeek 模型的所有交互。
 * <p>
 * 在架构中的位置：位于业务层（AgentExecutor / 上层工具）与 Spring AI ChatClient 之间，
 * 承担三层核心职责：①统一调用入口（文本/结构化/指定模型）；②成本保护（Prompt 长度校验）；
 * ③失败回退（主 Provider 失败时自动对接 {@link LlmProviderManager} 的备用链）。
 * <p>
 * 核心设计决策：
 * <ul>
 *   <li><b>正式与 Beta 客户端分离</b>：普通调用复用主 ChatClient；strict Function Calling
 *       使用独立 Beta 客户端，避免实验端点影响普通对话、RAG 和回退链。</li>
 *   <li><b>结构化输出归 LLM 层</b>：{@link #chatStructured} 放在本服务而非上层，因为结构化输出
 *       本质是"调模型"能力（严格结果函数优先，json_object + BeanOutputConverter 作为回退），
 *       归 LLM 层最自然，并复用这里的成本 guard（{@link #validatePromptLength}），不让上层各自持有 ChatClient 选项细节。</li>
 *   <li><b>流式/非流式分离</b>：当前阶段统一使用非流式同步调用（{@code .call().chatResponse()}），
 *       流式 SSE 响应在 Controller 层通过 ChatClient.stream() 直接处理，不在本服务封装。</li>
 *   <li><b>耗时统计</b>：每次 LLM 调用均以 {@code System.nanoTime()} 计时，用于后续成本分析和性能监控。</li>
 * </ul>
 */
@Service
public class LLMService {

    private static final String STRUCTURED_RESULT_FUNCTION = "return_structured_result";

    /**
     * 思考模式允许的唯一 tool_choice 取值。
     * 指定具体函数（以及 required）都会被服务端以 400 拒绝，见 structuredResultToolChoice 的说明。
     */
    private static final String AUTO_TOOL_CHOICE = "auto";
    public static final String EXECUTE_TOOL_FUNCTION = "execute_tool";

    private static final Logger log = LoggerFactory.getLogger(LLMService.class);

    /**
     * 结构化解析失败的最大尝试次数。
     * <p>
     * 为什么是 3：DeepSeek 的 JSON 输出偶尔会出现字段名漂移或嵌套层级异常，这类问题是概率性的——
     * 单次重试有高概率恢复；连续 3 次失败说明 prompt 或 schema 本身有问题，继续重试只是浪费 Token。
     * 先用常量硬编码，等后续接入 Langfuse 观测真实重试率后再考虑外置为配置项。
     */
    private static final int STRUCTURED_MAX_ATTEMPTS = 3;

    /** Spring AI 的正式 ChatClient；文本、指定模型和旧结构化回退共用，strict 请求使用独立 Beta 客户端。 */
    private final ChatClient chatClient;
    private ChatClient multiAgentClient;
    private RuntimeTextModelClient runtimeTextModel;

    @Autowired
    public void configureRuntimeTextModel(RuntimeTextModelClient runtimeTextModel) {
        this.runtimeTextModel = runtimeTextModel;
    }

    @Autowired
    void configureMultiAgentClient(org.springframework.ai.openai.OpenAiChatModel model,
                                   org.springframework.ai.openai.api.OpenAiApi api,
                                   org.springframework.web.client.RestClient.Builder rest,
                                   @org.springframework.beans.factory.annotation.Value("${agent.multi.worker-timeout-seconds:120}") long timeoutSeconds) {
        // SDK 和 HTTP 客户端都可能重发请求，多 Agent 单独使用一次请求的客户端。
        var http = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(10)).build();
        var requestFactory = new org.springframework.http.client.JdkClientHttpRequestFactory(http);
        requestFactory.setReadTimeout(java.time.Duration.ofSeconds(Math.max(1, timeoutSeconds)));
        var singleApi = api.mutate().restClientBuilder(rest.clone().requestFactory(requestFactory))
                .responseErrorHandler(new org.springframework.web.client.DefaultResponseErrorHandler()).build();
        var singleModel = model.mutate().openAiApi(singleApi).retryTemplate(
                org.springframework.retry.support.RetryTemplate.builder().maxAttempts(1).noBackoff().build()).build();
        multiAgentClient = ChatClient.create(singleModel);
    }

    private TextRequest textRequest(OpenAiChatOptions options, boolean disableThinking) {
        return textRequest(options, disableThinking, false);
    }

    private TextRequest textRequest(OpenAiChatOptions options, boolean disableThinking, boolean singleAttempt) {
        com.link.linkagent.agent.multi.MultiAgentExecutionContext.check();
        boolean useBoundedClient = singleAttempt || com.link.linkagent.agent.multi.MultiAgentExecutionContext.active();
        ChatClient selectedClient = null;
        boolean environment = true;
        if (runtimeTextModel != null) {
            var selected = runtimeTextModel.request(options, useBoundedClient, false);
            environment = selected.environment();
            options = selected.options();
            if (!environment) selectedClient = ChatClient.create(selected.model());
        }
        if (selectedClient == null) {
            selectedClient = useBoundedClient ? multiAgentClient : chatClient;
            if (selectedClient == null) throw new IllegalStateException("模型客户端未初始化");
        }
        if (disableThinking && options != null
                && (environment || DeepSeekThinkingProperties.isDeepSeekFlashModel(options.getModel()))) {
            options.setExtraBody(Map.of("thinking", Map.of("type", "disabled")));
            options.setReasoningEffort(null);
        }
        return new TextRequest(selectedClient, options);
    }

    private record TextRequest(ChatClient client, OpenAiChatOptions options) { }

    /** Prompt 长度限制配置：在调用模型前短路超限请求，避免产生无效 Token 消耗。 */
    private final LlmCallGuardProperties guardProperties;

    /** 本地 token 计量器：guard 上限按 token 比较，字符数与 token 数不成比例，不能混用。 */
    private final TokenCounter tokenCounter;

    /** 运行期设置服务：用于读取"成本保护开关"等可动态调整的配置，生产环境实时生效无需重启。 */
    private final RuntimeSettingService runtimeSettingService;

    /** LLM API 用量统计服务：记录每次调用的耗时、Token 消耗、成功/失败状态，供成本分析和告警。 */
    private final LlmApiUsageService llmApiUsageService;

    /** Jackson 反序列化器：结构化调用改为手动解析后，需要复用 Spring Boot 的全局 JSON 配置。 */
    private final ObjectMapper objectMapper;

    /**
     * 多 Provider 回退链管理器：当主 ChatClient 调用失败时，按配置顺序依次尝试备用 Provider。
     * 允许为 null——单测或不需要回退链的场景不注入此依赖。
     */
    private final LlmProviderManager llmProviderManager;

    /** DeepSeek Flash 思考参数工厂，保证主请求、回退请求和日志使用同一套模型判断。 */
    private final DeepSeekThinkingOptionsFactory deepSeekThinkingOptionsFactory;

    /** DeepSeek Beta strict 客户端；只承载严格结构化输出和原生工具决策，失败时回退现有正式链路。 */
    private final StrictFunctionCallingClient strictFunctionCallingClient;

    /**
     * 无参构造器：供 Spring 框架代理（CGLIB）使用，不用于生产环境的实际注入。
     * 所有字段置为 null/默认值，防止误用——真正的初始化由主构造器完成。
     */
    protected LLMService() {
        this.chatClient = null;
        this.guardProperties = new LlmCallGuardProperties();
        this.tokenCounter = new TokenCounter();
        this.runtimeSettingService = null;
        this.llmApiUsageService = null;
        this.objectMapper = new ObjectMapper();
        this.llmProviderManager = null;
        this.deepSeekThinkingOptionsFactory = null;
        this.strictFunctionCallingClient = null;
    }

    /**
     * 主构造器：Spring 自动装配入口，注入所有 LLM 调用所需的依赖。
     *
     * @param builder Spring AI 提供的 ChatClient.Builder，此处调用 .build() 创建单例 ChatClient
     * @param guardProperties Prompt 长度限制等成本保护配置
     * @param runtimeSettingService 运行期设置服务（成本保护开关可在线启停）
     * @param llmApiUsageService API 用量统计服务
     * @param objectMapper Spring Boot 共享 JSON 解析器
     * @param llmProviderManager 多 Provider 回退链管理器，可为 null
     * @param deepSeekThinkingOptionsFactory DeepSeek Flash 思考参数工厂
     * @param strictFunctionCallingClient DeepSeek Beta strict Function Calling 独立客户端
     */
    @Autowired
    public LLMService(ChatClient.Builder builder,
                      LlmCallGuardProperties guardProperties,
                      TokenCounter tokenCounter,
                      RuntimeSettingService runtimeSettingService,
                      LlmApiUsageService llmApiUsageService,
                      ObjectMapper objectMapper,
                      LlmProviderManager llmProviderManager,
                      DeepSeekThinkingOptionsFactory deepSeekThinkingOptionsFactory,
                      StrictFunctionCallingClient strictFunctionCallingClient) {
        this.chatClient = builder.build();
        this.guardProperties = guardProperties;
        this.tokenCounter = tokenCounter;
        this.runtimeSettingService = runtimeSettingService;
        this.llmApiUsageService = llmApiUsageService;
        this.objectMapper = objectMapper;
        this.llmProviderManager = llmProviderManager;
        this.deepSeekThinkingOptionsFactory = deepSeekThinkingOptionsFactory;
        this.strictFunctionCallingClient = strictFunctionCallingClient;
    }

    /**
     * 测试用构造器：仅注入 guardProperties，其他依赖置为 null。
     * 用于单元测试中验证 Prompt 长度校验逻辑，无需启动完整的 Spring 上下文。
     *
     * @param guardProperties 成本保护配置（通常用 mock 或测试值）
     */
    LLMService(LlmCallGuardProperties guardProperties) {
        this.chatClient = null;
        this.guardProperties = guardProperties;
        // 单测直接使用真实计量器（懒加载，只在真正调用 validatePromptLength 时才解析词表）。
        this.tokenCounter = new TokenCounter();
        this.runtimeSettingService = null;
        this.llmApiUsageService = null;
        this.objectMapper = new ObjectMapper();
        this.llmProviderManager = null;
        this.deepSeekThinkingOptionsFactory = null;
        this.strictFunctionCallingClient = null;
    }

    /**
     * 最简文本对话：使用内置的默认 system prompt（编程助手角色），仅返回文本内容。
     * 适用于无需自定系统提示词的简单问答场景（如 /agent/chat 的兜底路径）。
     *
     * @param userMessage 用户输入文本
     * @return LLM 生成的文本回复
     */
    public String chat(String userMessage) {
        String systemPrompt = buildSystemPrompt();
        return chatWithUsage(systemPrompt, userMessage).content();
    }

    /**
     * 文本对话（使用外部构建的 system prompt），仅返回文本内容。
     * <p>
     * ReAct 专用重载：AgentExecutor 需要注入工具描述和格式约定到 system prompt，
     * 走此重载而非默认的 {@link #chat(String)}，让调用方完全控制 system prompt 的构建逻辑。
     *
     * @param systemPrompt 由调用方构建的完整系统提示词（含工具描述、格式约定等）
     * @param userMessage 用户输入文本
     * @return LLM 生成的文本回复
     */
    public String chat(String systemPrompt, String userMessage) {
        return chatWithUsage(systemPrompt, userMessage).content();
    }

    /** 后台批处理在调用失败后能保留已有结果，单次请求有读超时并记录模型用量。 */
    public String chatOnce(String systemPrompt, String userMessage) {
        return chatWithUsage(systemPrompt, userMessage, true).content();
    }

    /**
     * 带用量统计的最简文本对话：使用内置 system prompt，返回含 Token 消耗和耗时的 {@link LlmCallResult}。
     * <p>
     * 适用于前端调用需要展示 Token 消耗信息的场景（如创作者工作台的成本透明展示）。
     *
     * @param userMessage 用户输入文本
     * @return 包含回复内容、模型名称、Token 消耗和耗时的完整结果
     */
    public LlmCallResult chatWithUsage(String userMessage) {
        String systemPrompt = buildSystemPrompt();
        return chatWithUsage(systemPrompt, userMessage);
    }

    /**
     * 带用量统计的文本对话（使用外部 system prompt）——LLM 调用的核心入口方法。
     * <p>
     * 所有 {@code chat} 和 {@code chatWithUsage} 重载最终都汇聚到此方法。保留旧的仅返回 String 的
     * chat 方法，是为了不强迫所有调用方一次性改造（渐进式升级策略）；新增的 chatWithUsage 系列
     * 先服务于评测系统和成本统计模块，等上游全部改造完成后再考虑废弃旧接口。
     * <p>
     * 故障转移机制：主 ChatClient 调用失败时，自动查询 {@link #llmProviderManager} 是否有可用备用
     * Provider——若有则执行回退链，若备用链也全挂才抛出原始异常（保持主 Provider 的失败原因供排查）。
     * 这个"不吞掉原始异常"的设计是为了：①日志中能看到主 Provider 为什么失败；②上游可以根据
     * 异常类型做差异化处理（如 400 Bad Request 可能是 Prompt 超长，不应重试）。
     *
     * @param systemPrompt 系统提示词（由调用方控制内容）
     * @param userMessage 用户输入文本
     * @return 包含回复内容、模型名称、Token 消耗和耗时的完整结果
     * @throws RuntimeException 主 Provider 失败且无备用 Provider 可用（或备用链全挂）
     */
    public LlmCallResult chatWithUsage(String systemPrompt, String userMessage) {
        return chatWithUsage(systemPrompt, userMessage, false);
    }

    private LlmCallResult chatWithUsage(String systemPrompt, String userMessage, boolean singleAttempt) {
        com.link.linkagent.agent.multi.MultiAgentExecutionContext.check();
        validatePromptLength(systemPrompt, userMessage);
        long startNanos = System.nanoTime();
        TextRequest request = null;
        try {
            request = textRequest(defaultThinkingOptions(), false, singleAttempt);
            OpenAiChatOptions options = request.options();
            ChatResponse chatResponse = request.client()
                    .prompt()
                    .system(systemPrompt)
                    .user(userMessage)
                    .options(options)
                    .call()
                    .chatResponse();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            LlmCallResult result = toCallResult(chatResponse, elapsedMs);
            recordTextSuccess(result);
            // 记录真实请求形状与消息供下一轮摘要压缩重放；只有 AgentExecutor 打开了轮次作用域时才生效。
            ChatReplayContext.record(ChatRequestEnvelope.main(systemPrompt,
                    List.of(new UserMessage(userMessage == null ? "" : userMessage)), options));
            return result;
        } catch (RuntimeException exception) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            recordTextFailure(request == null ? null : request.options().getModel(), elapsedMs, exception);
            // 节点失败可能只是响应丢失，不能在多 Agent 内隐式切到备用供应商再次付费。
            if (singleAttempt || com.link.linkagent.agent.multi.MultiAgentExecutionContext.active()) throw exception;
            // 方案四：主 Provider 失败时尝试备用 Provider 回退链
            if (llmProviderManager != null && llmProviderManager.hasAvailableProvider()) {
                log.warn("主 LLM Provider 调用失败，尝试备用 Provider 回退链：{}", exception.getMessage());
                try {
                    LlmCallResult fallbackResult = llmProviderManager.tryFallback(systemPrompt, userMessage);
                    recordTextSuccess(fallbackResult);
                    log.info("备用 Provider 回退成功，使用模型：{}", fallbackResult.modelName());
                    return fallbackResult;
                } catch (RuntimeException fallbackException) {
                    log.error("备用 Provider 回退链也全部失败", fallbackException);
                    // 抛出原始异常，保留主 Provider 的失败原因供排查
                }
            }
            throw exception;
        }
    }

    /**
     * 指定模型名称的文本对话（带用量统计），仅返回文本内容。
     * <p>
     * 用于自动补全、快速分类等场景调用轻量模型（如 dpv4flash），与主分析模型（如 deepseek-chat）区分。
     * 复用同一个 ChatClient 实例，只通过 options 覆盖 model 字段——不额外创建连接池或客户端对象，
     * 因为 Spring AI 的 ChatClient 本身是无状态的，.options() 只是做请求级覆盖，不会影响其他调用。
     * <p>
     * 注意：此方法不经过 Provider 回退链（llmProviderManager），因为轻量调用如果主 Provider 挂了，
     * 说明基础设施有问题，重试备用 Provider 大概率也是同样结果，直接快速失败让上游处理更合适。
     *
     * @param modelName 要使用的模型名称（如 "deepseek-chat"、"dpv4flash"），覆盖全局默认模型
     * @param systemPrompt 系统提示词
     * @param userMessage 用户输入文本
     * @return LLM 生成的文本回复
     * @throws RuntimeException 模型调用失败时直接向上抛出，不在此处吞掉
     */
    public String chatWithModel(String modelName, String systemPrompt, String userMessage) {
        validatePromptLength(systemPrompt, userMessage);
        TextRequest request = textRequest(thinkingOptions(modelName), false);
        String selectedModelName = request.options().getModel();
        long startNanos = System.nanoTime();
        try {
            ChatResponse chatResponse = request.client()
                    .prompt()
                    .system(systemPrompt)
                    .user(userMessage)
                    .options(request.options())
                    .call()
                    .chatResponse();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            LlmCallResult result = toCallResult(chatResponse, elapsedMs);
            recordTextSuccess(result, selectedModelName);
            return result.content();
        } catch (RuntimeException exception) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            recordTextFailure(selectedModelName, elapsedMs, exception);
            throw exception;
        }
    }

    /**
     * 结构化对话：让 LLM 产出受目标类型 schema 约束的强类型对象，替代「提示词哄 JSON + 正则/字符串截取」的低可靠方案。
     * <p>
     * <b>为什么需要结构化输出（阶段 5.4）</b>
     * 传统做法是在 prompt 里说"请返回 JSON 格式"然后用正则提取，但 DeepSeek 偶尔会：
     * ①在 JSON 外包裹解释文字；②字段名漂移（如 thought 写成 Thinking）；③嵌套层级异常。
     * 结构化输出从 API 级消除这些不确定性。
     * <p>
     * <b>确定性来自两层叠加</b>
     * <ol>
     *   <li>DeepSeek strict Function Calling：强制调用固定结果函数，函数参数必须匹配目标 DTO 的
     *       JSON Schema，包括必填字段、字段类型和禁止额外字段。</li>
     *   <li>本地强类型与业务校验：{@link BeanOutputConverter} 把函数参数反序列化为目标类型，DTO
     *       构造器和业务 Service 继续检查空内容、列表数量和跨字段规则。</li>
     * </ol>
     * strict 未配置、Beta 端点异常或未获得有效业务对象时，自动回退原有
     * {@code response_format=json_object + BeanOutputConverter} 链路，避免实验能力影响主流程可用性。
     * <p>
     * <b>为什么放在 LLMService 而非 AgentExecutor</b>
     * 结构化输出本质是"调模型"能力，归 LLM 层最自然，并自然复用这里的成本 guard
     *（{@link #validatePromptLength}）；不让上层（AgentExecutor / 业务工具）各自持有 ChatClient
     * 的选项细节，保持关注点分离。泛型设计使 ReAct 步（{@link com.link.linkagent.agent.ReActStep}）
     * 与业务 JSON（如建议 record）共用同一出口，无需维护两套结构化调用逻辑。
     * <p>
     * <b>Token 用量说明</b>
     * 两条路径都保留完整 {@link ChatResponse}，以便从 metadata 中提取 usage。
     *
     * @param systemPrompt 系统提示词（由调用方构建，不含 schema 描述——schema 由 BeanOutputConverter 自动追加）
     * @param userMessage 用户输入文本
     * @param type 目标类型的 Class 对象（如 {@code ReActStep.class} 或业务 record.class）
     * @param <T> 目标类型泛型
     * @return 解析后的强类型对象，字段按目标类型定义
     * @throws RuntimeException strict 与旧链路均未获得有效对象时抛出最后一次异常，
     *                          调用方应按场景兜底（如切文本 ReAct 或返回错误给用户）
     */
    public <T> T chatStructured(String systemPrompt, String userMessage, Class<T> type) {
        return chatStructuredWithUsage(systemPrompt, userMessage, type).entity();
    }

    /**
     * 轻量场景的结构化调用：显式关闭思考并限制单次输出长度。
     * <p>
     * 2026-09-19 作者确认只对「长期记忆重要性打分」这类机械判断降级——它只需要一个 1-100 的整数，
     * 思考跑飞会写出上万 token 又拖慢每轮对话；摘要生成、复核、事实点抽取保持思考，避免影响质量。
     *
     * @param maxTokens 单次输出上限；null 表示不限制
     */
    public <T> T chatStructured(String systemPrompt, String userMessage, Class<T> type,
                                boolean disableThinking, Integer maxTokens) {
        return chatStructuredWithUsage(systemPrompt, userMessage, type, disableThinking, maxTokens).entity();
    }

    /**
     * 带用量统计的结构化对话。
     * <p>
     * strict 路径从被强制调用的结果函数读取参数；旧路径显式追加
     * {@link BeanOutputConverter#getFormat()} 并读取 JSON 文本。两者都先取得完整响应再转换，
     * 避免 Spring AI 的 {@code .entity(type)} 丢失 token metadata。
     *
     * @param systemPrompt 系统提示词
     * @param userMessage 用户输入文本
     * @param type 目标结构化类型
     * @param <T> 目标结构化类型泛型
     * @return 结构化实体和本次调用 usage
     */
    public <T> StructuredCallResult<T> chatStructuredWithUsage(String systemPrompt, String userMessage, Class<T> type) {
        return chatStructuredWithUsage(systemPrompt, userMessage, type, false, null);
    }

    /** 原生消息列表版：返回结构化结果，调用方拿到 usage（含缓存命中 token）用于统计。 */
    public <T> StructuredCallResult<T> chatStructuredWithUsage(String systemPrompt, List<Message> messages, Class<T> type) {
        return chatStructuredWithUsage(systemPrompt, messages, type, false, null);
    }

    /** 原生消息列表版：只取结构化实体。 */
    public <T> T chatStructured(String systemPrompt, List<Message> messages, Class<T> type) {
        return chatStructuredWithUsage(systemPrompt, messages, type).entity();
    }

    /**
     * 复用已有消息前缀的结构化调用：不挂 strict 结果函数、也不设置 response_format。
     * <p>
     * 摘要复核要复用生成调用的完整消息前缀，但 strict 链路会给请求挂一个「结果函数」，工具声明会被渲染进
     * prompt 前缀；response_format=json_object 同样会被供应商渲染进前缀（2026-10-18 实测：同一段 13k 原文，
     * 带 json_object 的复核请求 cached_tokens=0，不带的缓存命中 98.5%）。所以复核两条都不能用，
     * 只能靠末尾的格式说明 + converter 解析 + 解析失败重试保证 JSON。
     * <p>
     * 代价是不再依赖服务端对结果函数做 Schema 校验，改由 converter 解析和 DTO 校验兜底；
     * 复核失败仍然是 fail-closed（不裁剪原文），可靠性不降低。
     */
    public <T> T chatStructuredWithPrefixReuse(String systemPrompt, List<Message> messages, Class<T> type) {
        String messageText = messages == null ? "" : messages.stream()
                .map(Message::getText)
                .filter(Objects::nonNull)
                .collect(Collectors.joining("\n"));
        validatePromptLength(systemPrompt, messageText);
        return chatStructuredLegacyWithUsage(systemPrompt, messages, type, false, null, false).entity();
    }

    /**
     * 带「关思考 / 输出上限」的结构化调用。
     *
     * @param disableThinking 本次调用是否显式关闭思考；开启后的强度由调用场景与运行期设置决定
     * @param maxTokens       单次输出上限；null 表示不限制
     */
    public <T> StructuredCallResult<T> chatStructuredWithUsage(String systemPrompt, String userMessage, Class<T> type,
                                                               boolean disableThinking, Integer maxTokens) {
        validatePromptLength(systemPrompt, userMessage);
        return chatStructuredWithUsage(systemPrompt,
                List.of(new UserMessage(userMessage == null ? "" : userMessage)), type, disableThinking, maxTokens);
    }

    /**
     * 带原生消息列表的结构化调用：给「需要复用上一次请求前缀」的调用方用（摘要复核要接在摘要生成之后）。
     * <p>
     * strict 路径直接把消息列表发出去，system 与消息前缀保持不变，模型侧 KV cache 才能命中；
     * 旧 json_object 链路只在末尾追加一条格式说明，不重写前面的消息。
     */
    public <T> StructuredCallResult<T> chatStructuredWithUsage(String systemPrompt, List<Message> messages,
                                                               Class<T> type, boolean disableThinking,
                                                               Integer maxTokens) {
        com.link.linkagent.agent.multi.MultiAgentExecutionContext.check();
        String messageText = messages == null ? "" : messages.stream()
                .map(Message::getText)
                .filter(Objects::nonNull)
                .collect(Collectors.joining("\n"));
        validatePromptLength(systemPrompt, messageText);
        if (isStrictFunctionCallingEnabled()) {
            try {
                return chatStructuredStrictWithUsage(systemPrompt, messages, type, disableThinking, maxTokens);
            } catch (RuntimeException strictException) {
                if (com.link.linkagent.agent.multi.MultiAgentExecutionContext.active()) throw strictException;
                // strict 目前依赖 DeepSeek Beta；端点异常或业务校验未通过时回旧链路，不能让结构化能力整体中断。
                log.warn("严格结构化调用未获得有效结果，回退 json_object：{}", strictException.getMessage());
            }
        }
        return chatStructuredLegacyWithUsage(systemPrompt, messages, type, disableThinking, maxTokens, true);
    }

    /**
     * 用强制 Function Calling 承载固定 DTO。
     * tool_choice 固定为结果函数，模型不能改成普通文本；strict=true 让函数参数严格服从 DTO Schema，
     * DTO 构造器中的现有校验继续负责非空内容、列表数量等业务语义。
     */
    private <T> StructuredCallResult<T> chatStructuredStrictWithUsage(String systemPrompt,
                                                                       List<Message> messages,
                                                                       Class<T> type,
                                                                       boolean disableThinking,
                                                                       Integer maxTokens) {
        BeanOutputConverter<T> converter = new BeanOutputConverter<>(type, objectMapper);
        Map<String, Object> schema = DeepSeekStrictJsonSchema.normalize(converter.getJsonSchemaMap(), objectMapper);
        OpenAiApi.FunctionTool.Function function = new OpenAiApi.FunctionTool.Function(
                "返回符合业务 DTO 的最终结构化结果，不要调用其它函数。",
                STRUCTURED_RESULT_FUNCTION,
                schema,
                true
        );
        OpenAiApi.FunctionTool resultTool = new OpenAiApi.FunctionTool(function);
        // 思考 + 工具在官方是「一轮多步子请求」：最后一步必须能产出正文才收尾，所以只允许 tool_choice=auto。
        // 这里用提示词把「必须调工具」补回来，失败时带着上次的错误重试，最后一轮降级为关思考 + 指定函数。
        boolean thinkingEnabled = !disableThinking && strictFunctionCallingClient.isThinkingEnabled();
        String thinkingSystem = thinkingEnabled && systemPrompt != null
                ? systemPrompt + STRUCTURED_TOOL_DIRECTIVE : systemPrompt;
        List<Message> conversation = new ArrayList<>(messages == null ? List.of() : messages);
        RuntimeException lastError = null;

        for (int attempt = 1; attempt <= STRUCTURED_MAX_ATTEMPTS; attempt++) {
            // 最后一轮：关掉思考，恢复「必须调用指定函数」的服务端强约束，宁可不推理也要拿到结构化结果。
            boolean degrade = thinkingEnabled && attempt == STRUCTURED_MAX_ATTEMPTS;
            boolean thinkingCall = thinkingEnabled && !degrade;
            Object toolChoice = thinkingCall ? AUTO_TOOL_CHOICE : namedToolChoice(STRUCTURED_RESULT_FUNCTION);
            if (degrade) {
                log.info("严格结构化连续 {} 次未拿到合格函数调用，最后一次改为关闭思考的强制函数调用：{}",
                        attempt - 1, type.getSimpleName());
            }
            com.link.linkagent.agent.multi.MultiAgentExecutionContext.check();
            long startNanos = System.nanoTime();
            ChatResponse chatResponse;
            try {
                chatResponse = strictFunctionCallingClient.call(
                        thinkingEnabled ? thinkingSystem : systemPrompt,
                        conversation,
                        List.of(resultTool),
                        toolChoice,
                        disableThinking || degrade,
                        maxTokens
                );
            } catch (RuntimeException providerException) {
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                recordTextFailure(null, elapsedMs, providerException);
                // Provider/端点失败不是采样问题，继续请求 Beta 只会重复失败，立即交给旧链路回退。
                throw providerException;
            }

            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            LlmCallResult callResult = toCallResult(chatResponse, elapsedMs);
            try {
                String arguments = extractSingleFunctionArguments(chatResponse, STRUCTURED_RESULT_FUNCTION);
                T entity = converter.convert(arguments);
                recordTextSuccess(callResult);
                return new StructuredCallResult<>(
                        entity,
                        callResult.promptTokens(),
                        callResult.completionTokens(),
                        callResult.totalTokens(),
                        elapsedMs
                );
            } catch (RuntimeException validationException) {
                // auto 模式下模型偶尔会直接给正文而不是函数调用：正文能解析成目标 DTO 就直接接受，
                // 省掉「再重试两次 + 最后回退旧链路」的额外调用；解析不了再走原来的重试与回退。
                T textEntity = thinkingCall ? tryParseStructuredText(callResult, type) : null;
                if (textEntity != null) {
                    recordTextSuccess(callResult);
                    log.info("严格结构化调用未返回函数调用，已按正文 JSON 接受：{}", type.getSimpleName());
                    return new StructuredCallResult<>(textEntity,
                            callResult.promptTokens(), callResult.completionTokens(),
                            callResult.totalTokens(), elapsedMs);
                }
                recordTextFailure(callResult.modelName(), elapsedMs, validationException, callResult);
                if (com.link.linkagent.agent.multi.MultiAgentExecutionContext.active()) throw validationException;
                lastError = validationException;
                log.warn("严格结构化输出第 {}/{} 次业务校验失败：{}",
                        attempt, STRUCTURED_MAX_ATTEMPTS, validationException.getMessage());
                // 带上这次错在哪，下一轮模型才有依据纠正；只重复原提示等于换个随机样本。
                if (thinkingCall) conversation.add(structuredToolReminder(validationException));
            }
        }
        throw lastError;
    }

    /** 保留原有 json_object 路径，作为非 DeepSeek Provider 和 Beta 端点异常时的可用性回退。 */
    private <T> StructuredCallResult<T> chatStructuredLegacyWithUsage(String systemPrompt,
                                                                       String userMessage,
                                                                       Class<T> type,
                                                                       boolean disableThinking,
                                                                       Integer maxTokens) {
        // 保留 DeepSeek Flash 思考参数，再叠加结构化输出要求，避免 options 覆盖掉思考字段；
        // 显式关闭和输出上限必须在回退链路同样生效；记忆打分的 low 则沿用场景强度。
        OpenAiChatOptions options = defaultThinkingOptions();
        if (maxTokens != null) {
            options.setMaxTokens(maxTokens);
        }
        options.setResponseFormat(new ResponseFormat(ResponseFormat.Type.JSON_OBJECT, null));
        TextRequest request = textRequest(options, disableThinking);
        BeanOutputConverter<T> outputConverter = new BeanOutputConverter<>(type);
        String structuredUserMessage = appendStructuredFormat(userMessage, outputConverter.getFormat());
        RuntimeException lastError = null;
        for (int attempt = 1; attempt <= STRUCTURED_MAX_ATTEMPTS; attempt++) {
            com.link.linkagent.agent.multi.MultiAgentExecutionContext.check();
            long startNanos = System.nanoTime();
            LlmCallResult callResult = null;
            try {
                ChatResponse chatResponse = request.client()
                        .prompt()
                        .system(systemPrompt)
                        .user(structuredUserMessage)
                        .options(request.options())
                        .call()
                        .chatResponse();
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                callResult = toCallResult(chatResponse, elapsedMs);
                T entity = parseStructuredEntity(callResult.content(), type);
                recordTextSuccess(callResult);
                return new StructuredCallResult<>(
                        entity,
                        callResult.promptTokens(),
                        callResult.completionTokens(),
                        callResult.totalTokens(),
                        elapsedMs
                );
            } catch (RuntimeException ex) {
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                recordTextFailure(request.options().getModel(), elapsedMs, ex, callResult);
                if (com.link.linkagent.agent.multi.MultiAgentExecutionContext.active()) throw ex;
                // json_object 只保证语法、不保证字段，偶发字段不符或空内容时重试；保留最后一次异常向上抛
                lastError = ex;
                log.warn("结构化输出第 {}/{} 次解析失败：{}", attempt, STRUCTURED_MAX_ATTEMPTS, ex.getMessage());
            }
        }
        throw lastError;
    }

    /**
     * 原生消息列表版结构化回退：前面的消息原样发出，只在末尾追加格式说明。
     * <p>
     * 不把格式说明拼进第一条用户消息，是为了让前缀保持不变。
     *
     * @param jsonObjectMode 是否设置 response_format=json_object；摘要复核必须传 false，
     *                       否则供应商把 JSON 模式渲染进 prompt，前面再一致的原文也命中不了缓存
     */
    private <T> StructuredCallResult<T> chatStructuredLegacyWithUsage(String systemPrompt,
                                                                       List<Message> messages,
                                                                       Class<T> type,
                                                                       boolean disableThinking,
                                                                       Integer maxTokens,
                                                                       boolean jsonObjectMode) {
        OpenAiChatOptions options = defaultThinkingOptions();
        if (maxTokens != null) {
            options.setMaxTokens(maxTokens);
        }
        if (jsonObjectMode) {
            options.setResponseFormat(new ResponseFormat(ResponseFormat.Type.JSON_OBJECT, null));
        }
        TextRequest request = textRequest(options, disableThinking);
        BeanOutputConverter<T> outputConverter = new BeanOutputConverter<>(type);
        List<Message> requestMessages = new ArrayList<>(messages == null ? List.of() : messages);
        requestMessages.add(new UserMessage(outputConverter.getFormat()));
        RuntimeException lastError = null;
        for (int attempt = 1; attempt <= STRUCTURED_MAX_ATTEMPTS; attempt++) {
            com.link.linkagent.agent.multi.MultiAgentExecutionContext.check();
            long startNanos = System.nanoTime();
            LlmCallResult callResult = null;
            try {
                ChatResponse chatResponse = request.client()
                        .prompt()
                        .system(systemPrompt)
                        .messages(requestMessages)
                        .options(request.options())
                        .call()
                        .chatResponse();
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                callResult = toCallResult(chatResponse, elapsedMs);
                T entity = parseStructuredEntity(callResult.content(), type);
                recordTextSuccess(callResult);
                return new StructuredCallResult<>(
                        entity,
                        callResult.promptTokens(),
                        callResult.completionTokens(),
                        callResult.totalTokens(),
                        elapsedMs
                );
            } catch (RuntimeException ex) {
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                recordTextFailure(request.options().getModel(), elapsedMs, ex, callResult);
                if (com.link.linkagent.agent.multi.MultiAgentExecutionContext.active()) throw ex;
                lastError = ex;
                log.warn("结构化输出第 {}/{} 次解析失败：{}", attempt, STRUCTURED_MAX_ATTEMPTS, ex.getMessage());
            }
        }
        throw lastError;
    }

    public boolean isStrictFunctionCallingEnabled() {
        return strictFunctionCallingClient != null && strictFunctionCallingClient.isEnabled();
    }

    /**
     * 用采集到的真实请求信封重放一次文本调用。
     * <p>
     * 调用方负责传入与真实请求一致的开头消息（通常是「上一轮对话前缀」），再在末尾追加压缩/复核指令。
     * 信封里的 system、tools、thinking、tool_choice 必须与真实请求逐字节一致，供应商才可能命中前缀缓存；
     * 这也是摘要压缩能省掉 25 万 token 冷启动的唯一前提。
     *
     * @param envelope 上一轮真实请求的信封
     * @param messages 重放用的消息列表（前缀 + 追加指令）
     * @return 模型返回内容与用量
     */
    public LlmCallResult replayChat(ChatRequestEnvelope envelope, List<Message> messages) {
        return replayChat(envelope, messages, null);
    }

    /**
     * 带输出上限的信封重放：摘要生成用它把输出钉在预算内。
     * <p>
     * max_tokens 只是解码参数，不进入 prompt，所以不影响前缀缓存命中；它只防止模型跑飞写出几万 token。
     */
    public LlmCallResult replayChat(ChatRequestEnvelope envelope, List<Message> messages, Integer maxOutputTokens) {
        validatePromptLength(envelope.systemPrompt(), joinMessageText(messages));
        long startNanos = System.nanoTime();
        try {
            ChatResponse response = sendReplayRequest(envelope, messages, maxOutputTokens);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            LlmCallResult result = toCallResult(response, elapsedMs);
            recordTextSuccess(result);
            return result;
        } catch (RuntimeException exception) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            recordTextFailure(null, elapsedMs, exception);
            throw exception;
        }
    }

    /**
     * 用真实请求信封重放一次结构化调用：末尾追加输出格式说明，JSON 解析失败重试。
     * <p>
     * 不挂 strict 结果函数、也不设置 response_format：这两个都会改写请求形状，让前面的前缀缓存失效。
     * 模型侧靠末尾的格式说明产出 JSON，解析交给 converter 和 DTO 校验，失败三次后抛出由调用方 fail-closed。
     */
    public <T> StructuredCallResult<T> replayStructured(ChatRequestEnvelope envelope, List<Message> messages,
                                                         Class<T> type) {
        return replayStructured(envelope, messages, type, null);
    }

    /** 带输出上限的信封结构化重放：复核 JSON 很小，钉上限可以防止思考/输出跑飞。 */
    public <T> StructuredCallResult<T> replayStructured(ChatRequestEnvelope envelope, List<Message> messages,
                                                         Class<T> type, Integer maxOutputTokens) {
        BeanOutputConverter<T> converter = new BeanOutputConverter<>(type);
        List<Message> requestMessages = new ArrayList<>(messages == null ? List.of() : messages);
        requestMessages.add(new UserMessage(converter.getFormat()));
        validatePromptLength(envelope.systemPrompt(), joinMessageText(requestMessages));
        RuntimeException lastError = null;
        for (int attempt = 1; attempt <= STRUCTURED_MAX_ATTEMPTS; attempt++) {
            long startNanos = System.nanoTime();
            try {
                ChatResponse response = sendReplayRequest(envelope, requestMessages, maxOutputTokens);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                LlmCallResult callResult = toCallResult(response, elapsedMs);
                if (callResult.truncatedByOutputLimit()) {
                    // 输出被截断时 JSON 必然不完整，不再进入解析/重试，直接把失败交给调用方 fail-closed。
                    throw new IllegalArgumentException("重放结构化输出被 max_tokens 截断（finishReason="
                            + callResult.finishReason() + "）");
                }
                T entity = parseStructuredEntity(callResult.content(), type);
                recordTextSuccess(callResult);
                return new StructuredCallResult<>(
                        entity,
                        callResult.promptTokens(),
                        callResult.completionTokens(),
                        callResult.totalTokens(),
                        elapsedMs
                );
            } catch (RuntimeException exception) {
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                recordTextFailure(null, elapsedMs, exception);
                lastError = exception;
                log.warn("信封重放结构化输出第 {}/{} 次解析失败：{}", attempt, STRUCTURED_MAX_ATTEMPTS,
                        exception.getMessage());
            }
        }
        throw lastError;
    }

    /** 按信封选择出口发一次请求；strict 与普通出口的请求形状必须与真实请求完全一致。 */
    private ChatResponse sendReplayRequest(ChatRequestEnvelope envelope, List<Message> messages) {
        return sendReplayRequest(envelope, messages, null);
    }

    /**
     * @param maxOutputTokens 本次重放的输出上限；null 表示沿用真实请求/默认值。
     *                        它只影响解码，不影响 prompt 前缀缓存。
     */
    private ChatResponse sendReplayRequest(ChatRequestEnvelope envelope, List<Message> messages,
                                           Integer maxOutputTokens) {
        if (envelope.strictTransport() && isStrictFunctionCallingEnabled()) {
            Integer maxTokens = maxOutputTokens != null ? maxOutputTokens : envelope.maxTokens();
            return strictFunctionCallingClient.call(
                    envelope.systemPrompt(),
                    messages == null ? List.of() : messages,
                    envelope.tools(),
                    envelope.toolChoice(),
                    envelope.disableThinking(),
                    maxTokens
            );
        }
        // options 为 null 表示真实请求没显式覆盖选项（走 ChatClient 默认），重放时同样不传 options。
        OpenAiChatOptions replayOptions = envelope.options() == null ? null : envelope.options().copy();
        if (envelope.strictTransport()) {
            // 切换到普通兼容供应商后，旧 strict 信封仍走当前端点，不能再次使用旧 Beta 密钥。
            replayOptions = defaultThinkingOptions();
            replayOptions.setTools(envelope.tools());
            replayOptions.setToolChoice(envelope.toolChoice());
            replayOptions.setInternalToolExecutionEnabled(false);
            replayOptions.setParallelToolCalls(false);
        }
        TextRequest request = textRequest(replayOptions, envelope.disableThinking());
        replayOptions = request.options();
        ChatClient.ChatClientRequestSpec spec = request.client().prompt()
                .system(envelope.systemPrompt())
                .messages(messages == null ? List.of() : messages);
        if (replayOptions != null) {
            if (maxOutputTokens != null) {
                replayOptions.setMaxTokens(maxOutputTokens);
            }
            spec = spec.options(replayOptions);
        }
        return spec.call().chatResponse();
    }

    private String joinMessageText(List<Message> messages) {
        return messages == null ? "" : messages.stream()
                .map(Message::getText)
                .filter(Objects::nonNull)
                .collect(Collectors.joining("\n"));
    }

    /**
     * 执行一轮原生工具决策，但不自动执行工具。
     *
     * 项目当前 Tool 契约统一接收字符串，因此对模型只暴露一个严格的 execute_tool 函数：toolName
     * 由注册中心名称生成 enum，input 保持字符串。这样既约束工具名和参数字段，又兼容本地工具与 MCP。
     */
    public ToolCallingCallResult chatWithStrictToolsWithUsage(String systemPrompt,
                                                               List<Message> messages,
                                                               Collection<Tool> tools) {
        if (!isStrictFunctionCallingEnabled()) {
            throw new IllegalStateException("严格 Function Calling 未启用");
        }
        String messageText = messages == null ? "" : messages.stream()
                .map(Message::getText)
                .filter(text -> text != null)
                .collect(Collectors.joining("\n"));
        validatePromptLength(systemPrompt, messageText);

        Set<String> allowedToolNames = tools == null ? Set.of() : tools.stream()
                .map(Tool::getName)
                .filter(name -> name != null && !name.isBlank())
                .map(String::trim)
                .collect(Collectors.toUnmodifiableSet());
        List<OpenAiApi.FunctionTool> functionTools = allowedToolNames.isEmpty()
                ? List.of()
                : List.of(buildToolDispatcher(allowedToolNames));

        long startNanos = System.nanoTime();
        try {
            ChatResponse chatResponse = strictFunctionCallingClient.call(
                    systemPrompt,
                    messages == null ? List.of() : messages,
                    functionTools,
                    null,
                    true
            );
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            LlmCallResult callResult = toCallResult(chatResponse, elapsedMs);
            AssistantMessage assistantMessage = extractAssistantMessage(chatResponse);
            List<StrictToolCall> toolCalls = parseStrictToolCalls(assistantMessage, allowedToolNames);
            String content = assistantMessage.getText();
            if (toolCalls.isEmpty() && TextUtil.isBlank(content)) {
                throw new IllegalArgumentException("模型既未返回最终内容，也未返回工具调用");
            }
            recordTextSuccess(callResult);
            return new ToolCallingCallResult(
                    assistantMessage,
                    content,
                    toolCalls,
                    callResult.promptTokens(),
                    callResult.completionTokens(),
                    callResult.totalTokens(),
                    elapsedMs
            );
        } catch (RuntimeException exception) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            recordTextFailure(null, elapsedMs, exception);
            throw exception;
        }
    }

    /**
     * 流式执行一轮原生工具决策（普通 Function Calling，<b>非</b> strict）。
     *
     * <p><b>为什么另开一条链路，而不是把 {@link #chatWithStrictToolsWithUsage} 改成流式：</b>
     * 严格 Function Calling 是给「结构化输出」用的（{@link #chatStructuredWithUsage} 那条链），
     * 它必须拿到完整、可校验的 JSON；而 Agent 对话要的是「边生成边推给前端」。
     * 两者的响应消费方式根本不同，混在一起会让结构化输出失去 strict 保证。
     * 所以这里独立实现，<b>严格客户端与 chatStructured 系列保持原样，完全不参与流式</b>。
     *
     * <p><b>为什么要自己做分片合并：</b>Spring AI 1.1.4 的 {@code OpenAiChatModel.stream()}
     * 是逐片原样吐 delta、不做合并的（{@code OpenAiChatModel.java:306} 只做
     * {@code completionChunks.map(this::chunkToChatCompletion)}），而真实接口返回的
     * {@code delta.tool_calls[].function.arguments} 是按片到达的，必须按位置拼接后才能解析。
     * 这一点已用 curl 对真实接口验证过。
     *
     * <p><b>思考内容怎么读：</b>Spring AI 把 {@code reasoning_content} 放进助手消息的 metadata，
     * 键名是 {@code reasoningContent}（{@code OpenAiChatModel.java:323}）。
     * 模型不返回思考内容时该键为空，回调一次都不会触发。
     *
     * @param systemPrompt    系统提示词
     * @param messages        已累积的对话消息（含历史工具调用与工具结果）
     * @param tools           当前注册的可用工具，决定 execute_tool 的 toolName 枚举
     * @param onContent       正文增量回调，每片调用一次，用于 SSE 打字机效果
     * @param onThinking      思考增量回调，模型不返回思考内容时不会调用
     * @param disableThinking 是否关闭思考模式。多轮工具调用场景必须关闭：
     *                        Spring AI 1.1.4 不会把 reasoning_content 写回下一轮请求，
     *                        继续开启思考会违反 DeepSeek 的工具调用协议。
     */
    public ToolCallingCallResult streamWithToolsWithUsage(String systemPrompt,
                                                          List<Message> messages,
                                                          Collection<Tool> tools,
                                                          Consumer<String> onContent,
                                                          Consumer<String> onThinking,
                                                          boolean disableThinking) {
        String messageText = messages == null ? "" : messages.stream()
                .map(Message::getText)
                .filter(text -> text != null)
                .collect(Collectors.joining("\n"));
        validatePromptLength(systemPrompt, messageText);

        Set<String> allowedToolNames = tools == null ? Set.of() : tools.stream()
                .map(Tool::getName)
                .filter(name -> name != null && !name.isBlank())
                .map(String::trim)
                .collect(Collectors.toUnmodifiableSet());

        OpenAiChatOptions options = defaultThinkingOptions();
        TextRequest request = textRequest(options, disableThinking);
        options = request.options();
        if (!allowedToolNames.isEmpty()) {
            // 非 strict 工具：schema 与严格模式完全一致，只是不要求服务端做 strict 校验，
            // 这样才能在普通 /chat/completions 上流式返回。
            options.setTools(List.of(buildToolDispatcher(allowedToolNames, false)));
            options.setToolChoice("auto");
            options.setInternalToolExecutionEnabled(false);
            options.setParallelToolCalls(false);
        }

        StringBuilder content = new StringBuilder();
        // 工具调用按「出现顺序」归并：本轮只允许一次调用（parallelToolCalls=false），
        // 首片带 id 与函数名，后续片只带 arguments 片段，所以三个字段分开累积。
        List<String> toolIds = new ArrayList<>();
        List<String> toolNames = new ArrayList<>();
        List<StringBuilder> toolArguments = new ArrayList<>();
        AtomicReference<ChatResponse> lastResponse = new AtomicReference<>();

        long startNanos = System.nanoTime();
        try {
            Flux<ChatResponse> flux = request.client().prompt()
                    .system(systemPrompt == null ? "" : systemPrompt)
                    .messages(messages == null ? List.of() : messages)
                    .options(options)
                    .stream()
                    .chatResponse();

            // blockLast 消费到流结束；增量在 doOnNext 里同步推给回调，保证前端按到达顺序收到。
            flux.doOnNext(response -> {
                lastResponse.set(response);
                AssistantMessage delta = peekAssistantMessage(response);
                if (delta == null) {
                    return;
                }
                String textDelta = delta.getText();
                if (textDelta != null && !textDelta.isEmpty()) {
                    content.append(textDelta);
                    if (onContent != null) {
                        onContent.accept(textDelta);
                    }
                }
                String thinkingDelta = reasoningContentOf(delta);
                if (!thinkingDelta.isEmpty() && onThinking != null) {
                    onThinking.accept(thinkingDelta);
                }
                mergeToolCallDelta(delta, toolIds, toolNames, toolArguments);
            }).blockLast();

            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            LlmCallResult callResult = toCallResult(lastResponse.get(), elapsedMs);
            recordTextSuccess(callResult);
            // 记录真实请求形状（含流式工具循环的 tools/tool_choice/thinking 选项）与消息，
            // 下一轮摘要压缩重放时才能和这次请求共享同一段 prompt 前缀。
            ChatReplayContext.record(ChatRequestEnvelope.main(systemPrompt,
                    messages == null ? List.of() : messages, options));

            List<AssistantMessage.ToolCall> mergedToolCalls = buildMergedToolCalls(toolIds, toolNames, toolArguments);
            AssistantMessage assistantMessage = AssistantMessage.builder()
                    .content(content.toString())
                    .toolCalls(mergedToolCalls)
                    .build();
            List<StrictToolCall> toolCalls = allowedToolNames.isEmpty()
                    ? List.of()
                    : parseStrictToolCalls(assistantMessage, allowedToolNames);
            String finalContent = content.length() == 0 ? null : content.toString();
            if (toolCalls.isEmpty() && TextUtil.isBlank(finalContent)) {
                throw new IllegalArgumentException("模型既未返回最终内容，也未返回工具调用");
            }
            return new ToolCallingCallResult(
                    assistantMessage,
                    finalContent,
                    toolCalls,
                    callResult.promptTokens(),
                    callResult.completionTokens(),
                    callResult.totalTokens(),
                    elapsedMs
            );
        } catch (RuntimeException exception) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            recordTextFailure(null, elapsedMs, exception);
            throw exception;
        }
    }

    /** 从流式分片里取助手消息，分片可能没有结果（例如只有 usage 的收尾帧），此时返回 null。 */
    private AssistantMessage peekAssistantMessage(ChatResponse chatResponse) {
        if (chatResponse == null || chatResponse.getResult() == null) {
            return null;
        }
        return chatResponse.getResult().getOutput();
    }

    /** 读分片里的思考增量；Spring AI 把它放在 metadata 的 reasoningContent 键上。 */
    private String reasoningContentOf(AssistantMessage assistantMessage) {
        Object value = assistantMessage.getMetadata().get("reasoningContent");
        return value instanceof String text ? text : "";
    }

    /** 把分片里的工具调用按出现顺序并进三个累积列表。 */
    private void mergeToolCallDelta(AssistantMessage delta,
                                     List<String> toolIds,
                                     List<String> toolNames,
                                     List<StringBuilder> toolArguments) {
        if (!delta.hasToolCalls()) {
            return;
        }
        List<AssistantMessage.ToolCall> deltas = delta.getToolCalls();
        for (int i = 0; i < deltas.size(); i++) {
            AssistantMessage.ToolCall toolCall = deltas.get(i);
            while (toolIds.size() <= i) {
                toolIds.add(null);
                toolNames.add(null);
                toolArguments.add(new StringBuilder());
            }
            if (TextUtil.hasText(toolCall.id()) && toolIds.get(i) == null) {
                toolIds.set(i, toolCall.id());
            }
            if (TextUtil.hasText(toolCall.name()) && toolNames.get(i) == null) {
                toolNames.set(i, toolCall.name());
            }
            if (TextUtil.hasText(toolCall.arguments())) {
                toolArguments.get(i).append(toolCall.arguments());
            }
        }
    }

    /** 把累积结果还原成 Spring AI 的 ToolCall 列表，供下一轮消息与参数解析使用。 */
    private List<AssistantMessage.ToolCall> buildMergedToolCalls(List<String> toolIds,
                                                                  List<String> toolNames,
                                                                  List<StringBuilder> toolArguments) {
        List<AssistantMessage.ToolCall> merged = new ArrayList<>();
        for (int i = 0; i < toolNames.size(); i++) {
            if (toolNames.get(i) == null) {
                continue;
            }
            merged.add(new AssistantMessage.ToolCall(
                    toolIds.get(i),
                    "function",
                    toolNames.get(i),
                    toolArguments.get(i).toString()
            ));
        }
        return merged;
    }

    private OpenAiApi.FunctionTool buildToolDispatcher(Set<String> allowedToolNames) {
        return buildToolDispatcher(allowedToolNames, true);
    }

    private OpenAiApi.FunctionTool buildToolDispatcher(Set<String> allowedToolNames, boolean strict) {
        Map<String, Object> toolName = new LinkedHashMap<>();
        toolName.put("type", "string");
        toolName.put("description", "必须选择系统提示词中列出的一个工具名");
        toolName.put("enum", allowedToolNames.stream().sorted().toList());

        Map<String, Object> input = new LinkedHashMap<>();
        input.put("type", "string");
        input.put("description", "直接传给所选工具的完整字符串参数");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("toolName", toolName);
        properties.put("input", input);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("toolName", "input"));
        schema.put("additionalProperties", false);

        OpenAiApi.FunctionTool.Function function = new OpenAiApi.FunctionTool.Function(
                "调用 LinkAgent 注册中心中的一个工具。每轮最多调用一次；证据足够时直接返回最终回答。",
                EXECUTE_TOOL_FUNCTION,
                schema,
                // strict=true 时服务端会校验参数结构，只有结构化输出场景需要；
                // Agent 对话走普通模式，才能在 /chat/completions 上流式返回。
                strict
        );
        return new OpenAiApi.FunctionTool(function);
    }

    private List<StrictToolCall> parseStrictToolCalls(AssistantMessage assistantMessage,
                                                       Set<String> allowedToolNames) {
        if (!assistantMessage.hasToolCalls()) {
            return List.of();
        }
        if (assistantMessage.getToolCalls().size() != 1) {
            throw new IllegalArgumentException("当前 Agent 每轮只允许一次工具调用");
        }
        AssistantMessage.ToolCall toolCall = assistantMessage.getToolCalls().get(0);
        if (!"function".equals(toolCall.type()) || TextUtil.isBlank(toolCall.id())) {
            throw new IllegalArgumentException("模型返回的工具调用类型或 tool_call_id 无效");
        }
        if (!EXECUTE_TOOL_FUNCTION.equals(toolCall.name())) {
            throw new IllegalArgumentException("模型调用了未声明的函数：" + toolCall.name());
        }
        try {
            JsonNode arguments = objectMapper.readTree(toolCall.arguments());
            JsonNode toolNameNode = arguments.get("toolName");
            JsonNode inputNode = arguments.get("input");
            if (toolNameNode == null || !toolNameNode.isTextual() || inputNode == null || !inputNode.isTextual()) {
                throw new IllegalArgumentException("工具调用参数缺少 toolName 或 input");
            }
            String toolName = toolNameNode.asText().trim();
            if (!allowedToolNames.contains(toolName)) {
                throw new IllegalArgumentException("模型请求了未注册工具：" + toolName);
            }
            return List.of(new StrictToolCall(
                    toolCall.id(),
                    toolCall.name(),
                    toolName,
                    inputNode.asText()
            ));
        } catch (IllegalArgumentException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IllegalArgumentException("工具调用参数解析失败：" + exception.getMessage(), exception);
        }
    }

    private String extractSingleFunctionArguments(ChatResponse chatResponse, String expectedFunctionName) {
        AssistantMessage assistantMessage = extractAssistantMessage(chatResponse);
        if (!assistantMessage.hasToolCalls() || assistantMessage.getToolCalls().size() != 1) {
            throw new IllegalArgumentException("严格结构化响应必须包含且只包含一个结果函数调用");
        }
        AssistantMessage.ToolCall toolCall = assistantMessage.getToolCalls().get(0);
        if (!"function".equals(toolCall.type())) {
            throw new IllegalArgumentException("严格结构化响应的工具调用类型无效：" + toolCall.type());
        }
        if (!expectedFunctionName.equals(toolCall.name())) {
            throw new IllegalArgumentException("严格结构化响应调用了错误函数：" + toolCall.name());
        }
        if (TextUtil.isBlank(toolCall.arguments())) {
            throw new IllegalArgumentException("严格结构化响应缺少函数参数");
        }
        return toolCall.arguments();
    }

    private AssistantMessage extractAssistantMessage(ChatResponse chatResponse) {
        if (chatResponse == null || chatResponse.getResult() == null || chatResponse.getResult().getOutput() == null) {
            throw new IllegalArgumentException("模型返回空响应");
        }
        return chatResponse.getResult().getOutput();
    }

    private Map<String, Object> namedToolChoice(String functionName) {
        return Map.of(
                "type", "function",
                "function", Map.of("name", functionName)
        );
    }

    /**
     * 严格结构化调用使用的 tool_choice。
     * <p>
     * 思考模式只接受 {@code auto}：指定具体函数、以及 {@code required}，都会被服务端以
     * {@code 400 Thinking mode does not support this tool_choice} 拒绝（2026-09-19 用真实接口逐组实测）。
     * 这一路只挂一个结果函数（{@link #STRUCTURED_RESULT_FUNCTION}），auto 的实际效果就是模型用这个函数交结果；
     * 非思考模式继续强制指定，行为与改造前完全一致。
     *
     * @param thinkingEnabled 本次 strict 调用是否开着思考
     */
    /** 思考模式下 tool_choice 只能是 auto，只能用提示词把「必须调工具」这条硬要求补回来。 */
    private static final String STRUCTURED_TOOL_DIRECTIVE = """

            【输出方式（硬性要求，优先于其它格式说明）】
            先在思考里完成全部推理，把内容想清楚、写完；推理结束后必须调用 return_structured_result，
            把最终结果完整放进这个函数的参数。不要用普通文本作答，不要把结果写在正文里。
            推理可以很长，但最后一步一定是这个工具调用。
            """;

    /** 重试时附带的纠错说明：告诉模型上一轮具体错在哪，而不是把原提示再发一遍。 */
    private static UserMessage structuredToolReminder(RuntimeException error) {
        String reason = error.getMessage() == null ? "未按要求调用 return_structured_result" : error.getMessage();
        if (reason.length() > 400) reason = reason.substring(0, 400);
        return new UserMessage("""
                上一次回复不合格：%s
                请重新作答，并且必须满足：
                1. 先在思考中完成推理；
                2. 推理结束后调用 return_structured_result，把完整结果放进函数参数；
                3. 不要输出普通正文代替这次函数调用。
                """.formatted(reason));
    }

    Object structuredResultToolChoice(boolean thinkingEnabled) {
        return thinkingEnabled ? AUTO_TOOL_CHOICE : namedToolChoice(STRUCTURED_RESULT_FUNCTION);
    }

    /**
     * auto 模式的正文兜底解析。
     * <p>
     * {@code auto} 不保证模型一定调用函数。拿不到函数调用时，正文如果是合法 JSON 就按旧链路的方式解析接受，
     * 避免白跑三次重试；解析失败返回 null，让调用方继续原有的重试与回退逻辑。
     */
    private <T> T tryParseStructuredText(LlmCallResult callResult, Class<T> type) {
        if (TextUtil.isBlank(callResult.content())) {
            return null;
        }
        try {
            return parseStructuredEntity(callResult.content(), type);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * 给结构化调用追加 schema 格式约束。
     * <p>
     * 这里把格式约束拼到 user message 末尾，是为了保持调用方已有 system prompt 不变，同时确保 DeepSeek
     * 明确看到 JSON 输出要求；如果用户消息为空，也会单独发送格式要求，避免缺少 json 关键字导致兼容接口拒绝。
     */
    private String appendStructuredFormat(String userMessage, String format) {
        String normalizedUserMessage = userMessage == null ? "" : userMessage;
        return normalizedUserMessage + "\n\n请严格按照以下 JSON schema 返回，不要输出 Markdown 或额外解释：\n" + format;
    }

    /**
     * 将模型返回文本解析为目标结构化对象。
     * <p>
     * 解析失败统一转为 IllegalArgumentException，是为了复用结构化调用已有的重试机制；
     * 对上层来说，字段不匹配和非 JSON 输出都属于“本次结构化响应不可用”。
     */
    private <T> T parseStructuredEntity(String content, Class<T> type) {
        try {
            return objectMapper.readValue(LlmJsonUtil.extractJsonObject(content), type);
        } catch (Exception exception) {
            throw new IllegalArgumentException("结构化输出解析失败：" + exception.getMessage(), exception);
        }
    }

    /**
     * 校验本次请求的输入是否超出成本保护上限——在调用模型前短路，把超限问题控制在业务层。
     * <p>
     * <b>为什么按 token 而不是字符</b>
     * 字符数与 token 数不成比例（中文实测约 0.55 token/字符，代码和 JSON 约 0.25），
     * 同一个字符上限对中文文稿和代码的约束强度差一倍以上，也没法和 256k 压缩阈值、1M 窗口换算。
     * 所以这里改用官方词表在本地计量，计量对象是 LLMService 实际收到的全部文本：
     * 系统提示词 + 全部消息（含对话历史与工具结果）；工具定义约 160 token，不在其中。
     * <p>
     * <b>为什么在调用前校验而非事后检查</b>
     * DeepSeek 的 API 在 prompt 超长时仍可能接受请求但返回截断结果，或者在中间件层返回 400——
     * 两种情况都浪费了网络 IO 和部分 Token。业务层提前校验可以把问题暴露给用户（"请精简输入"），
     * 而非让用户得到一个不完整的回答或神秘的 400 错误。
     * <p>
     * <b>安全下限保护</b>
     * Math.max(1, ...)：当 maxPromptTokens 被误配为 0 时（配置错误或未初始化），
     * 不会让所有请求都绕过校验——至少保留 1 token 的下限，实际效果是几乎所有请求都被拒，
     * 这是一种"fail-safe"设计：配错配置宁可全部拒绝，也不悄无声息地放行成本。
     * <p>
     * 可见性：包级别（default）——仅 LLMService 自身和同包测试可见，外部不允许绕过校验直接调模型。
     *
     * @param systemPrompt 系统提示词
     * @param userMessage 用户输入文本
     * @throws ResponseStatusException (HTTP 400) 当输入 token 数超过限制时
     */
    void validatePromptLength(String systemPrompt, String userMessage) {
        if (!isGuardEnabled()) {
            return;
        }
        // 关闭保护必须显式设置 enabled=false，避免上限误配成 0 时反而绕过成本保护。
        int maxPromptTokens = Math.max(1, guardProperties.getMaxPromptTokens());
        int promptTokens = tokenCounter.count(systemPrompt) + tokenCounter.count(userMessage);
        if (promptTokens <= maxPromptTokens) {
            return;
        }
        // 在调用模型前短路，是为了把超限问题控制在业务层，避免已经产生模型请求后才失败。
        throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "本次 AI 分析输入过长，当前限制约 " + maxPromptTokens + " token（按模型分词计量），"
                        + "请先精简文稿、评论或弹幕样例后重试。"
        );
    }

    /**
     * 判断成本保护（Prompt 长度校验）是否开启。
     * <p>
     * 遵循双层决策：生产环境走 RuntimeSettingService（在线热更无需重启），
     * 测试构造器未注入设置服务时回退到 guardProperties 的静态配置值。
     */
    private boolean isGuardEnabled() {
        // 测试构造器不注入设置服务时，回退原配置值，避免单元测试必须感知设置模块。
        return runtimeSettingService == null
                ? guardProperties.isEnabled()
                : runtimeSettingService.isLlmGuardEnabled();
    }

    /**
     * 将 Spring AI 的 ChatResponse 转换为本项目的统一结果对象 {@link LlmCallResult}。
     * <p>
     * 处理三个边缘情况：
     * <ol>
     *   <li>chatResponse 为 null：可能是 Spring AI 内部异常前的半成品，兜底返回空结果。</li>
     *   <li>metadata/model 为 null：不同供应商返回的 model 字段完整度不同，trimToNull 将空白转为 null。</li>
     *   <li>usage 为 EmptyUsage（token 全 0）：Spring AI 内部用 EmptyUsage 表示"未得到 usage"，
     *       这里转回 null，避免把"供应商未返回"误统计成"真实 Token 消耗为 0"（差额会在成本报表中产生误导）。</li>
     * </ol>
     *
     * @param chatResponse Spring AI 的原始响应对象
     * @param elapsedMs 从调用到收到响应的耗时（毫秒）
     * @return 统一格式的调用结果
     */
    private LlmCallResult toCallResult(ChatResponse chatResponse, long elapsedMs) {
        ChatResponseMetadata metadata = chatResponse == null ? null : chatResponse.getMetadata();
        Usage usage = metadata == null ? null : metadata.getUsage();
        // 不同模型供应商返回 usage 的完整度不一致；缺失时保留 null，比伪造 0 更利于后续排查统计口径。
        return new LlmCallResult(
                extractContent(chatResponse),
                metadata == null ? null : TextUtil.trimToNull(metadata.getModel()),
                extractPromptTokens(usage),
                extractCompletionTokens(usage),
                extractTotalTokens(usage),
                extractCachedPromptTokens(usage),
                extractFinishReason(chatResponse),
                elapsedMs
        );
    }

    /**
     * 提取供应商的结束原因。
     * <p>
     * 摘要生成必须据此识别 {@code length}：输出被 max_tokens 截断时不能当作完整摘要继续复核。
     * 取不到时返回 null（老供应商/流式末帧缺字段），按“未知、不据此拦截”处理。
     */
    String extractFinishReason(ChatResponse chatResponse) {
        if (chatResponse == null || chatResponse.getResult() == null
                || chatResponse.getResult().getMetadata() == null) {
            return null;
        }
        return TextUtil.trimToNull(chatResponse.getResult().getMetadata().getFinishReason());
    }

    /**
     * 提取命中前缀缓存的输入 token 数，读不到时返回 null。
     * <p>
     * DeepSeek 的 usage 里带 {@code prompt_tokens_details.cached_tokens}，Spring AI 1.1.4 的
     * {@code OpenAiApi.Usage.PromptTokensDetails} 已经解析了这个字段；这里只做一层安全取值。
     * 供应商不返回（或返回非 OpenAI 形状）时保持 null，不能让「没有缓存信息」被当成「命中 0」。
     */
    Integer extractCachedPromptTokens(Usage usage) {
        return LlmUsageFields.cachedPromptTokens(usage);
    }

    /**
     * 安全提取 Prompt Token 数量：Usage 缺失或为 EmptyUsage 时返回 null。
     * 包级可见：同包测试可以验证 Usage 提取逻辑的正确性。
     */
    Integer extractPromptTokens(Usage usage) {
        return LlmUsageFields.promptTokens(usage);
    }

    /**
     * 安全提取 Completion Token 数量：Usage 缺失或为 EmptyUsage 时返回 null。
     */
    Integer extractCompletionTokens(Usage usage) {
        return LlmUsageFields.completionTokens(usage);
    }

    /**
     * 安全提取 Total Token 数量：Usage 缺失或为 EmptyUsage 时返回 null。
     */
    Integer extractTotalTokens(Usage usage) {
        return LlmUsageFields.totalTokens(usage);
    }

    /**
     * 判断 Usage 是否缺失：null 或 Spring AI 的 EmptyUsage（三项 token 全为 0/null）。
     * <p>
     * 为什么不能简单地检查 usage.getTotalTokens() > 0：
     * EmptyUsage 是 Spring AI 在未收到供应商返回 usage 时创建的特殊实现，其 getPromptTokens()
     * 等方法返回 0（而非 null）——如果只检查 total > 0，会把 EmptyUsage 视为”消耗了 0 个 Token”
     * 的真实记录，在后续统计中污染平均值和总额。这里转回 null，让上游消费方能准确区分
     * “供应商确实返回了 0”（几乎不可能）和”供应商未返回”（正常情况）。
     *
     * @param usage Spring AI 的 Usage 对象
     * @return true 表示 Usage 不可用，应视为 null
     */
    private boolean isMissingUsage(Usage usage) {
        return LlmUsageFields.isMissing(usage);
    }

    /**
     * 从 ChatResponse 中安全提取文本内容。
     * <p>
     * 防御性编程：ChatResponse → Generation → AssistantMessage 的链条中任一环节可能为 null
     *（如模型返回空响应、Spring AI 的流式中断场景等），逐级判空比直接链式调用更安全。
     *
     * @param chatResponse Spring AI 的响应对象，允许为 null
     * @return 提取的文本内容，空响应或 null 时返回空字符串 “”
     */
    private String extractContent(ChatResponse chatResponse) {
        if (chatResponse == null || chatResponse.getResult() == null || chatResponse.getResult().getOutput() == null) {
            return "";
        }
        return chatResponse.getResult().getOutput().getText();
    }

    /**
     * 记录文本调用的成功指标：模型名称、Token 消耗、耗时。
     * <p>
     * 调用前判空（llmApiUsageService、result）：测试构造器可能不注入用量服务，
     * 防御性检查避免 NPE 污染主调用链路——用量统计是旁路关注点，不应该影响 LLM 调用本身。
     */
    private void recordTextSuccess(LlmCallResult result) {
        recordTextSuccess(result, null);
    }

    private void recordTextSuccess(LlmCallResult result, String requestedModelName) {
        if (llmApiUsageService == null || result == null) {
            return;
        }
        String modelName = TextUtil.trimToNull(result.modelName());
        if (modelName == null) {
            modelName = TextUtil.trimToNull(requestedModelName);
        }
        // 日志展示优先保留接口返回的实际模型，但思考等级必须按本次请求指定的模型判断，避免网关返回别名时误记为未发送。
        String thinkingModelName = TextUtil.trimToNull(requestedModelName);
        if (thinkingModelName == null) {
            thinkingModelName = modelName;
        }
        String reasoningEffort = reasoningEffortForLog(thinkingModelName);
        llmApiUsageService.recordTextSuccess(
                modelName,
                result.promptTokens(),
                result.completionTokens(),
                result.totalTokens(),
                result.cachedPromptTokens(),
                reasoningEffort,
                result.elapsedMs()
        );
        log.info("LLM 调用成功：model={}, reasoningEffort={}, promptTokens={}, completionTokens={}, "
                        + "totalTokens={}, cachedPromptTokens={}, cacheHitRate={}, elapsedMs={}",
                modelName,
                reasoningEffort,
                result.promptTokens(),
                result.completionTokens(),
                result.totalTokens(),
                result.cachedPromptTokens(),
                cacheHitRate(result.cachedPromptTokens(), result.promptTokens()),
                result.elapsedMs());
    }

    /**
     * 缓存命中率：命中 token / 输入 token。
     * 供应商没返回缓存字段时返回 "unknown"，不能显示成 0%——那是两种不同的状态。
     */
    private String cacheHitRate(Integer cachedPromptTokens, Integer promptTokens) {
        if (cachedPromptTokens == null || promptTokens == null || promptTokens <= 0) {
            return "unknown";
        }
        return String.format(java.util.Locale.ROOT, "%.1f%%", cachedPromptTokens * 100.0 / promptTokens);
    }

    /**
     * 记录 LLM 调用失败指标：耗时 + 异常。
     * <p>
     * 只在 llmApiUsageService 已注入时执行——测试场景可选择性注入 mock 用量服务来验证失败记录逻辑。
     */
    private void recordTextFailure(String modelName, long elapsedMs, RuntimeException exception) {
        recordTextFailure(modelName, elapsedMs, exception, null);
    }

    private void recordTextFailure(String modelName, long elapsedMs, RuntimeException exception,
                                   LlmCallResult result) {
        if (llmApiUsageService == null) {
            return;
        }
        String resolvedModelName = result != null && TextUtil.hasText(result.modelName())
                ? result.modelName() : effectiveModelName(modelName);
        String reasoningEffort = reasoningEffortForLog(resolvedModelName);
        if (result == null) {
            llmApiUsageService.recordTextFailure(resolvedModelName, reasoningEffort, elapsedMs, exception);
        } else {
            llmApiUsageService.recordTextFailure(resolvedModelName, result.promptTokens(), result.completionTokens(),
                    result.totalTokens(), result.cachedPromptTokens(), reasoningEffort, elapsedMs, exception);
        }
        log.warn("LLM 调用失败：model={}, reasoningEffort={}, elapsedMs={}, errorType={}, error={}",
                resolvedModelName,
                reasoningEffort,
                elapsedMs,
                exception.getClass().getSimpleName(),
                TextUtil.trimToDefault(exception.getMessage(), "未知错误"));
    }

    private OpenAiChatOptions defaultThinkingOptions() {
        OpenAiChatOptions options = deepSeekThinkingOptionsFactory == null
                ? OpenAiChatOptions.builder().build()
                : deepSeekThinkingOptionsFactory.optionsForDefaultModel();
        return options;
    }

    private OpenAiChatOptions thinkingOptions(String modelName) {
        OpenAiChatOptions options = deepSeekThinkingOptionsFactory == null
                ? OpenAiChatOptions.builder().model(modelName).build()
                : deepSeekThinkingOptionsFactory.optionsForModel(modelName);
        return options;
    }

    private String effectiveModelName(String modelName) {
        if (TextUtil.isBlank(modelName) && runtimeTextModel != null) {
            var selected = runtimeTextModel.active();
            if (selected.isPresent()) return selected.get().modelName();
        }
        return deepSeekThinkingOptionsFactory == null
                ? modelName
                : deepSeekThinkingOptionsFactory.effectiveModelName(modelName);
    }

    private String reasoningEffortForLog(String modelName) {
        return deepSeekThinkingOptionsFactory == null
                ? null
                : deepSeekThinkingOptionsFactory.reasoningEffortForLog(modelName);
    }

    /**
     * 构建默认的 system prompt（编程助手角色）。
     * <p>
     * 仅在调用方未显式提供 system prompt 时作为兜底使用。内容是固定的通用编程助手角色设定，
     * 适用于 /agent/chat 的非 ReAct 简单问答路径。ReAct 场景走 AgentExecutor 自定义的 system prompt。
     *
     * @return 默认的编程助手 system prompt 文本
     */
    private String buildSystemPrompt() {
        return """
                你是一名资深编程助手，精通 Java、Spring Boot 及主流技术栈。
                先直接回答用户真正的问题，再补必要依据；表达简短、自然，避免报告腔、套话和无意义编号。
                用户的判断和你的推理都可能有错，发现问题可以直接质疑，但必须说明具体依据。
                区分已知事实、用户观点和你的推断；不确定时明确说明，不要自行补全前提。
                只提供当前问题需要的代码和解释，不主动扩展成更大的方案。
                所有回答必须遵纪守法，拒绝生成恶意代码或协助非法行为。
                """;
    }
}
