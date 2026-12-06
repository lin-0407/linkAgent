package com.link.linkagent.agent.controller;

import com.link.linkagent.agent.dto.AgentChatRequest;
import com.link.linkagent.agent.dto.AgentChatResponse;
import com.link.linkagent.assistant.AssistantInvocationContext;
import com.link.linkagent.assistant.PlatformAssistantContextService;
import com.link.linkagent.agent.AgentExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.RequestParam;
import com.link.linkagent.agent.dto.SessionListItem;
import com.link.linkagent.agent.dto.SessionMessageItem;
import com.link.linkagent.agent.AgentExecutor;
import com.link.linkagent.llm.usage.LlmUsageContext;
import com.link.linkagent.memory.ConversationSessionMapper;
import com.link.linkagent.memory.ConversationHistory;
import com.link.linkagent.memory.MemoryMessage;
import com.link.linkagent.memory.ShortTermMemory;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Agent 对话接口，驱动 ReAct 循环并管理会话记忆。
 * <p>
 * <b>架构定位：</b>
 * 这是本项目的核心控制器 —— 所有带工具调用、多步推理的能力都通过此控制器暴露。
 * 与 {@link ChatController}（纯 LLM 对话）相比，本控制器走完整的 Agent 编排链路：
 * Thought → Action → Observation 迭代，并自动维护短期记忆。
 * <p>
 * <b>路由前缀：</b>{@code /api/agent}
 * <p>
 * <b>端点一览：</b>
 * <ul>
 *   <li>{@code POST /api/agent/chat} — 发起 Agent 对话</li>
 *   <li>{@code GET  /api/agent/sessions} — 列出所有会话</li>
 *   <li>{@code GET  /api/agent/sessions/{sessionId}} — 查看会话消息历史</li>
 * </ul>
 *
 * @see AgentExecutor ReAct 主循环实现
 * @see ShortTermMemory Redis 短期记忆存储
 */
@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private static final Logger log = LoggerFactory.getLogger(AgentController.class);

    /** 主对话场景名：页面按场景聚合时，Agent 循环内所有模型调用（含工具压缩）都归到这一项。 */
    private static final String SCENE_AGENT_CHAT = "Agent 对话";

    private final AgentExecutor agentExecutor;
    /** 短期记忆服务，用于会话列表和消息历史查询。 */
    private final ShortTermMemory shortTermMemory;
    /** 会话消息表：摘要检查点持久化在这里，历史接口要把最近一条摘要补在短期记忆之前。 */
    private final ConversationSessionMapper conversationSessionMapper;
    private final ConversationHistory conversationHistory;
    private final PlatformAssistantContextService assistantContext;

    @Autowired
    public AgentController(AgentExecutor agentExecutor, ShortTermMemory shortTermMemory,
                           ConversationSessionMapper conversationSessionMapper,
                           PlatformAssistantContextService assistantContext) {
        this.agentExecutor = agentExecutor;
        this.shortTermMemory = shortTermMemory;
        this.conversationSessionMapper = conversationSessionMapper;
        this.conversationHistory = new ConversationHistory(conversationSessionMapper, shortTermMemory);
        this.assistantContext = assistantContext;
    }

    public AgentController(AgentExecutor agentExecutor, ShortTermMemory shortTermMemory,
                           ConversationSessionMapper conversationSessionMapper) {
        this(agentExecutor,shortTermMemory,conversationSessionMapper,null);
    }

    /**
     * 发起 Agent 对话，走完整 ReAct 循环。
     * <p>
     * <b>端点：</b>{@code POST /api/agent/chat}
     * <p>
     * <b>请求格式：</b>
     * <pre>{@code
     * {
     *   "sessionId": "uuid-string",       // 可选，不传则自动创建新会话
     *   "userId": "user-123",             // 可选
     *   "message": "分析这段视频文稿...",   // 必填
     *   "executionMode": "REACT"          // 可选，默认 REACT
     * }
     * }</pre>
     * <p>
     * <b>响应格式：</b>见 {@link AgentChatResponse}，包含：
     * <ul>
     *   <li>{@code finalAnswer} — 最终答案</li>
     *   <li>{@code steps} — 完整 ReAct 步骤追踪（Thought/Action/Observation）</li>
     *   <li>{@code totalSteps} — 步骤总数</li>
     *   <li>{@code stopReason} — 停止原因（max_iterations / final_answer）</li>
     *   <li>{@code executionMode} — 实际使用的执行模式</li>
     * </ul>
     * <p>
     * <b>核心流程：</b>
     * <ol>
     *   <li>参数校验（@Valid 触发，message 必填由 DTO 保证）</li>
     *   <li>委托 {@link AgentExecutor#run} 启动 ReAct 主循环</li>
     *   <li>循环内 LLM 输出 → 解析 Thought/Action → 执行工具 → 回灌 Observation</li>
     *   <li>达到最终答案或最大迭代次数时退出，返回完整追踪信息</li>
     * </ol>
     *
     * @param request Agent 聊天请求
     * @return Agent 聊天响应，包含最终答案和步骤追踪
     */
    @PostMapping("/chat")
    public AgentChatResponse chat(@Valid @RequestBody AgentChatRequest request) {
        // 场景由入口声明：请求过滤器只带 task/trace，业务语义（对话、优化、试映）必须在这里或更内层标注。
        try (var usage = LlmUsageContext.scene(SCENE_AGENT_CHAT)) {
            if (request.context()==null) {
                return agentExecutor.run(request.sessionId(),request.userId(),request.message(),request.executionMode());
            }
            String context=assistantContext.prompt(request.context());
            try (var scope=AssistantInvocationContext.open(new AssistantInvocationContext.State(request.context().taskId(),true))) {
                return agentExecutor.run(assistantContext.sessionId(request.sessionId(),request.context().taskId()),
                        request.userId(),request.message(),assistantMode(request),context);
            }
        }
    }

    /**
     * 发起流式 Agent 对话（SSE），走完整 ReAct 循环并以事件流形式实时推送。
     * <p>
     * <b>端点：</b>{@code POST /api/agent/chat/stream}
     * <p>
     * 与 {@link #chat(AgentChatRequest)} 的最大区别：本端点返回 SSE（Server-Sent Events）流，
     * 在每个 ReAct 步骤完成时实时推送 {@code step} 事件，最终答案以 {@code token} 事件逐字符流式发送，
     * 最后以 {@code done} 事件结束。
     * <p>
     * <b>SSE 事件类型：</b>
     * <ul>
     *   <li>{@code session} — 连接建立后立即发送，携带 sessionId</li>
     *   <li>{@code step} — 每个 ReAct 步骤完成后推送，包含 thought/action/actionInput/observation</li>
     *   <li>{@code token} — 最终答案的单个字符或小片段，用于前端打字机效果</li>
     *   <li>{@code error} — 错误发生时推送，携带 message 字段</li>
     *   <li>{@code done} — 流结束信号，携带 sessionId</li>
     * </ul>
     * <p>
     * <b>超时设置：</b>SSE 连接最长保持 5 分钟（300000ms），超过此时间未完成则自动断开。
     * 这是为了在 Agent 陷入长循环或 LLM 响应极慢时，保护前端不无限等待。
     * <p>
     * <b>异步执行：</b>Agent 推理在独立线程中异步执行，Controller 立即返回 SseEmitter，
     * 让 HTTP 连接升级为 SSE 长连接。
     *
     * @param request Agent 聊天请求
     * @return SseEmitter 实例，由 Spring 管理其生命周期
     */
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@Valid @RequestBody AgentChatRequest request) {
        String context=request.context()==null ? "" : assistantContext.prompt(request.context());
        String sessionId=request.context()==null ? request.sessionId()
                : assistantContext.sessionId(request.sessionId(),request.context().taskId());
        // 5 分钟超时：覆盖大多数 ReAct 推理场景（通常 30s-2min），也保护前端不无限等待
        SseEmitter emitter = new SseEmitter(300_000L);
        // LlmUsageContext 是 ThreadLocal：异步分支跑在 commonPool 上，必须先把上下文取出来带过去，
        // 否则整条流式对话的模型调用都没有归属（这正是之前 41% 调用缺场景的主因之一）。
        LlmUsageContext usageContext = LlmUsageContext.current();
        // 异步执行 Agent 推理：让 Controller 立即返回 emitter 建立 SSE 连接，
        // Agent 推理在独立线程中逐步推送事件；不阻塞 HTTP 响应发送
        CompletableFuture.runAsync(() -> {
            try (var usage = LlmUsageContext.restore(usageContext);
                 var scene = LlmUsageContext.scene(SCENE_AGENT_CHAT);
                 var scope=AssistantInvocationContext.open(request.context()==null ? null
                    : new AssistantInvocationContext.State(request.context().taskId(),true))) {
                agentExecutor.runStreaming(
                        sessionId, request.userId(), request.message(),
                        assistantMode(request), emitter,context);
            } catch (Throwable error) {
                // 为什么必须兜住 Throwable：runStreaming 只处理 Exception，NoClassDefFoundError、
                // UnsatisfiedLinkError 这类 Error 会直接逃出异步任务，而 CompletableFuture 会把它们吞掉——
                // 结果就是客户端"发了消息一直没有响应"，日志里连一行都没有。
                log.error("流式 Agent 执行抛出未捕获错误，sessionId={}", request.sessionId(), error);
                try {
                    emitter.send(SseEmitter.event().name("error")
                            .data(Map.of("message", "服务内部错误：" + error.getClass().getSimpleName())));
                } catch (Exception ignored) {
                    // 客户端可能已断开，这里不再二次处理
                }
                emitter.completeWithError(error);
            }
        });
        return emitter;
    }

    /**
     * 列出所有活跃会话的摘要信息。
     * <p>
     * <b>端点：</b>{@code GET /api/agent/sessions}
     * <p>
     * <b>响应格式：</b>JSON 数组，每个元素包含：
     * <ul>
     *   <li>{@code sessionId} — 会话唯一标识</li>
     *   <li>{@code preview} — 最后一条消息的预览文本</li>
     *   <li>{@code messageCount} — 会话消息总数</li>
     * </ul>
     * <p>
     * <b>用途：</b>前端会话列表页面，用户可查看和切换历史会话。
     *
     * @return 会话摘要列表
     */
    @GetMapping("/sessions")
    public List<SessionListItem> sessions(@RequestParam(required=false) String taskId,
                                         @RequestParam(defaultValue="false") boolean assistant,
                                         @RequestParam(required=false) String userId) {
        return conversationHistory.listSessions(resolveUserId(userId)).stream()
                .filter(item -> !assistant || item.sessionId().startsWith(assistantContext.sessionPrefix(taskId)))
                .map(item -> new SessionListItem(item.sessionId(), item.preview(), item.messageCount()))
                .toList();
    }

    private AgentExecutionMode assistantMode(AgentChatRequest request) {
        // 普通使用问题不因提到“评论”“方案”就启动重编排，业务入口自己选择所需执行模式。
        return request.context()!=null && AgentExecutionMode.normalize(request.executionMode())==AgentExecutionMode.AUTO
                ? AgentExecutionMode.REACT : request.executionMode();
    }

    /**
     * 查看指定会话的完整消息历史。
     * <p>
     * <b>端点：</b>{@code GET /api/agent/sessions/{sessionId}}
     * <p>
     * <b>路径参数：</b>
     * <ul>
     *   <li>{@code sessionId} — 会话唯一标识</li>
     * </ul>
     * <p>
     * <b>响应格式：</b>JSON 数组，每个元素包含：
     * <ul>
     *   <li>{@code role} — 消息角色（user / assistant / summary）</li>
     *   <li>{@code content} — 消息内容；role=summary 时是摘要正文</li>
     *   <li>{@code tokenCount} — 摘要检查点压缩释放的 token 数，普通消息为 null</li>
     * </ul>
     * <p>
     * <b>用途：</b>前端点击会话后展开消息历史，或用于调试 ReAct 步骤历史。
     * 被压缩的原文不在返回结果里：只返回最近一条摘要检查点（若有）和它之后保留的消息，与模型实际看到的内容一致。
     *
     * @param sessionId 会话唯一标识（路径参数）
     * @return 会话消息历史列表
     */
    @GetMapping("/sessions/{sessionId}")
    public List<SessionMessageItem> sessionMessages(@org.springframework.web.bind.annotation.PathVariable String sessionId,
                                                   @RequestParam(required=false) String userId) {
        List<SessionMessageItem> items = new ArrayList<>();
        ConversationHistory.Snapshot history = conversationHistory.load(sessionId, resolveUserId(userId));
        if (history.summary() != null) {
            var summary = history.summary();
            items.add(new SessionMessageItem(summary.getRole(), summary.getContent(), summary.getTokenCount()));
        }
        history.messages().stream()
                // 工具调用/结果消息是模型上下文的一部分（原生协议成对存储），不是给人看的对话内容：
                // 调用消息正文为空、结果消息是原始工具输出，直接展示会在会话历史里冒出空气泡和「用户口吻」的工具日志。
                // 真实执行过程已由流式 steps 事件实时展示，历史视图保持原来的 user/assistant/summary 语义。
                .filter(message -> !message.isToolCall() && !message.isToolResult())
                .map(this::toMessageItem)
                .forEach(items::add);
        return items;
    }

    private String resolveUserId(String userId) {
        return userId == null || userId.isBlank() ? "default" : userId.trim();
    }

    /**
     * 将内存层的 {@link MemoryMessage} 转换为 API 响应层的 {@link SessionMessageItem}。
     * 普通消息没有释放 token 的概念，tokenCount 传 null；只有摘要检查点才带这个数字。
     */
    private SessionMessageItem toMessageItem(MemoryMessage message) {
        return new SessionMessageItem(message.role(), message.content(), null);
    }
}
