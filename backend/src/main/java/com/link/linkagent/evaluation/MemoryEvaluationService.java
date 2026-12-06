package com.link.linkagent.evaluation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.agent.AgentExecutor;
import com.link.linkagent.llm.LLMService;
import com.link.linkagent.llm.LlmCallResult;
import com.link.linkagent.llm.TokenCounter;
import com.link.linkagent.llm.usage.LlmUsageContext;
import com.link.linkagent.memory.ConversationSessionMapper;
import com.link.linkagent.memory.LongTermMemory;
import com.link.linkagent.memory.LongTermMemoryExtractionCoordinator;
import com.link.linkagent.memory.MemoryExtractionAccumulator;
import com.link.linkagent.memory.MemoryExtractionQueue;
import com.link.linkagent.memory.MemoryExtractionTask;
import com.link.linkagent.memory.MemoryMessage;
import com.link.linkagent.memory.MemoryObservationContext;
import com.link.linkagent.memory.ShortTermMemory;
import com.link.linkagent.memory.SummaryMemory;
import com.link.linkagent.memory.model.ConversationMessageRecord;
import com.link.linkagent.memory.model.ConversationSessionRecord;
import com.link.linkagent.settings.service.RuntimeSettingService;
import com.link.linkagent.common.util.TextUtil;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 在独立实例回放真实历史，复用生产记忆管线；两种策略共用同一文本 reader，避免混入工具差异。
 * 每个任务只管理自己生成的身份与会话，调用方不能指定任意待清理用户。
 */
@Service
@Profile("evaluation")
@ConditionalOnProperty(prefix = "agent.evaluation", name = "enabled", havingValue = "true")
public class MemoryEvaluationService {
    private static final String QUEUE_KEY = "link-agent:memory:extract:queue";
    private static final String READER_SYSTEM = """
            Answer the question using only the supplied conversation history or recalled memories.
            History timestamps are metadata, not statements by the user. Resolve relative dates against the timestamp of each conversation.
            Use the latest explicitly updated fact when facts conflict. If the required information is unavailable, say that it is unavailable.
            When the recent conversation and long-term memory disagree, prefer the explicit statement made by the user in the recent conversation: long-term memory is a derived summary and may be stale, or may have misattributed an assistant suggestion.
            If the recent conversation also contains a later user correction, the later correction wins over both sources.
            Statements and numbers in assistant messages are advice or suggestions, not facts about the user, unless the user confirms them.
            Assistant tool-call messages (an assistant message carrying a tool call) and the following tool messages are the assistant's own
            tool execution records (call + result), not statements by the user; their numbers, paths and conclusions are execution evidence
            you may quote, but they do not express user preferences or confirmations.
            A brief later correction ("actually, I was wrong...", "I misspoke", "不对，是...") overrides an earlier statement even if the correction is only one sentence; do not prefer an earlier statement just because it is longer or more detailed.
            If a recent statement is tentative ("I think", "maybe", "I am not sure") and long-term memory states a definite value, trust the memory.
            If two long-term memories conflict, prefer the one whose content reflects the later date; if the dates cannot be compared, say both only if the question requires it.
            Before saying the information is unavailable, check both the recent conversation and long-term memory; the answer may exist in only one of them.
            For counting or total questions, first list every matching item found in memory, then compute the number; do not count the comparison target itself in a "before" count.
            Quote exact numbers, dates, names, and places from memory; do not round them or replace them with "about" or "at least" unless memory has no exact value.
            If the question refers to a specific context that the memories do not support, say the information is unavailable instead of substituting a similar memory.
            For ordering or interval questions, list each event with its explicit date first; if a date is missing, say which part cannot be determined.
            Return the answer directly. Do not call tools and do not invent missing facts.
            """.strip();

    /**
     * 摘要评测专用回答提示词。
     * <p>
     * 不能复用 READER_SYSTEM：它大量规则围绕长期记忆与最近会话的冲突，而摘要策略的上下文里根本没有长期记忆；
     * 提示词反复提一个不存在的来源会把模型的注意力引到错误位置。这里只约束「摘要 + 最近消息」两个来源，
     * summary_original 对照也使用同一套提示词，保证两组唯一变量是「给摘要还是给原文」。
     */
    private static final String SUMMARY_READER_SYSTEM = """
            Answer the question using only the supplied context. The context is either a compressed conversation summary
            plus the most recent messages, or the full original conversation. History timestamps are metadata, not statements by the user.
            Resolve relative dates against the timestamp of the conversation.
            A conversation summary is a lossy compressed record of earlier turns: it can omit details but must never be treated as
            evidence that something did not happen; if a detail is absent from the summary and the recent messages, say it is unavailable.
            Use the latest explicitly updated fact when sources conflict. A brief later correction overrides an earlier statement even if
            the correction is only one sentence; do not prefer an earlier statement just because it is longer or more detailed.
            Statements and numbers in assistant messages are advice or suggestions, not facts about the user, unless the user confirms them.
            Assistant tool-call messages and the tool messages following them are the assistant's own tool execution records, not statements by
            the user; their numbers and conclusions are execution evidence, not user preferences or confirmations.
            Quote exact numbers, dates, names, and list items from the context; do not round them or replace them with "about".
            For counting or list questions, first enumerate every matching item found in the summary and the recent messages, then answer.
            For ordering or interval questions, list each event with its explicit date first; if a date is missing, say which part cannot be determined.
            Return the answer directly. Do not call tools and do not invent missing facts.
            """.strip();
    private static final Set<String> TERMINAL = Set.of("completed", "failed", "cancelled");
    private final Environment environment;
    private final AgentExecutor agent;
    private final ConversationSessionMapper conversations;
    private final ShortTermMemory shortTerm;
    private final SummaryMemory summaries;
    private final LongTermMemory longTerm;
    private final LongTermMemoryExtractionCoordinator coordinator;
    private final MemoryExtractionAccumulator accumulator;
    private final MemoryExtractionQueue queue;
    private final StringRedisTemplate redis;
    private final LLMService llm;
    private final TokenCounter tokenCounter;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final RuntimeSettingService settings;
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "memory-evaluation");
        thread.setDaemon(true);
        return thread;
    });

    public MemoryEvaluationService(Environment environment, AgentExecutor agent, ConversationSessionMapper conversations,
                                   ShortTermMemory shortTerm, SummaryMemory summaries, LongTermMemory longTerm,
                                   LongTermMemoryExtractionCoordinator coordinator, MemoryExtractionAccumulator accumulator,
                                   MemoryExtractionQueue queue, StringRedisTemplate redis, LLMService llm,
                                   TokenCounter tokenCounter, JdbcTemplate jdbc, ObjectMapper mapper,
                                   RuntimeSettingService settings) {
        this.environment = environment;
        this.agent = agent;
        this.conversations = conversations;
        this.shortTerm = shortTerm;
        this.summaries = summaries;
        this.longTerm = longTerm;
        this.coordinator = coordinator;
        this.accumulator = accumulator;
        this.queue = queue;
        this.redis = redis;
        this.llm = llm;
        this.tokenCounter = tokenCounter;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.settings = settings;
    }

    @PostConstruct
    void verifyIsolation() {
        String url = environment.getProperty("spring.datasource.url", "");
        int redisDatabase = environment.getProperty("spring.data.redis.database", Integer.class, 0);
        boolean worker = environment.getProperty("agent.memory.extract.worker-enabled", Boolean.class, true);
        if (!url.matches("jdbc:mysql://[^/]+/link_agent_eval[a-zA-Z0-9_]*(?:\\?.*)?") || redisDatabase < 1 || worker) {
            throw new IllegalStateException("评测实例必须使用 link_agent_eval 前缀的独立数据库、非零 Redis database，并关闭默认记忆消费者");
        }
    }

    public Map<String, Object> capabilities() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("summary_enabled", settings.isSummaryMemoryEnabled());
        config.put("summary_trigger_tokens", summaries.getTokenThreshold());
        config.put("summary_retained_tokens", summaries.getRetainedTokenBudget());
        config.put("summary_retained_messages", summaries.getRetainedMessageCount());
        config.put("summary_max_chars", environment.getProperty("agent.memory.summary.max-chars", Integer.class, 0));
        config.put("summary_fact_importance_threshold", summaries.getFactImportanceThreshold());
        config.put("budget_initial", accumulator.getInitialBudget());
        config.put("batch_message_limit", environment.getProperty("agent.memory.extract.batch-message-limit", Integer.class, 200));
        config.put("max_candidates", environment.getProperty("agent.memory.extract.max-candidates", Integer.class, 5));
        config.put("retrieval_top_k", environment.getProperty("agent.memory.retrieval.top-k", Integer.class, 10));
        config.put("embedding_model_type", environment.getProperty("spring.ai.model.embedding", "none"));
        config.put("embedding_model", environment.getProperty("spring.ai.openai.embedding.options.model", "unknown"));
        config.put("embedding_dimensions", environment.getProperty("spring.ai.openai.embedding.options.dimensions", Integer.class));
        config.put("force_flush", false);
        config.put("first_read_completion", true);
        config.put("thinking_enabled", settings.isDeepSeekThinkingEnabled());
        config.put("reasoning_effort", Map.of("answer", "max", "judge", "low", "memory", "low"));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocol_version", "memory-eval-v1");
        result.put("memory_adapter", true);
        result.put("strategies", List.of("long_term", "summary", "summary_original", "full_history"));
        // 探针会话决定回答时能看到什么：new 只有长期记忆；last 还包含短期与摘要记忆。
        result.put("probe_sessions", List.of("new", "last"));
        String model = environment.getProperty("spring.ai.openai.chat.options.model", environment.getProperty("LLM_MODEL", "unknown"));
        result.put("model", model);
        result.put("answer_model", model);
        result.put("judge_model", model);
        result.put("reader", "shared_text_reader");
        result.put("judge_adapter", true);
        result.put("profile", "evaluation");
        result.put("memory_config", config);
        result.put("settings", config);
        result.put("history_policy", "按原文件顺序保留原角色和正文；assistant 工具调用消息（带 tool_call_id/tool_name/tool_arguments）与其后的 tool 结果消息按原生协议成对落库并进短期记忆；日期作为独立元数据进入模型；不重生成历史助手回复。");
        result.put("scoring_turn_policy", "每条历史最终助手消息完成后调用生产 afterTurn；此前连续用户消息合并供重要性评分，无用户时传空串；assistant 工具调用与 tool 结果不触发 prepare/afterTurn，只落库并进短期记忆；原消息仍逐条存储。");
        result.put("completion_policy", "串行消费实际入队任务；新会话首次读取前复用生产入口补完已落库的旧历史；探针在已有会话末尾时，提问前补完该用户所有待提取历史，再把实际召回记忆交给 reader；失败明确返回；回答不读取旧会话原文。summary 策略只回放历史（工具调用与结果按原生协议成对进短期记忆）并触发摘要压缩，不读写长期记忆，探针只把摘要与最近消息交给 reader；summary_original 把原文全文按同一套摘要回答提示词交给 reader 作对照。");
        result.put("cancellation_policy", "停止后续调用；正在进行的模型请求需等待返回，不能保证停止供应商计费。");
        return result;
    }

    public Map<String, Object> start(MemoryEvaluationRequest request) {
        parseDateTime(request.questionDate());
        request.sessions().forEach(session -> parseDateTime(session.date()));
        if (request.sessions().stream().map(MemoryEvaluationRequest.Session::id).distinct().count() != request.sessions().size()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "历史会话 id 重复");
        }
        if ("last".equals(request.probeSession()) && request.sessions().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "探针会话为 last 时至少需要一个历史会话");
        }
        Job job = new Job(request, capabilities());
        jobs.put(job.id, job);
        executor.submit(() -> execute(job));
        return job.snapshot();
    }

    public Map<String, Object> get(String id) {
        return requireJob(id).snapshot();
    }

    public Map<String, Object> cancel(String id) {
        Job job = requireJob(id);
        job.cancelled.set(true);
        return job.snapshot();
    }

    private Job requireJob(String id) {
        Job job = jobs.get(id);
        if (job == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "本进程没有创建这条评测任务");
        }
        return job;
    }

    private void execute(Job job) {
        String strategy = job.request.strategy();
        String scene = "summary".equals(strategy) ? "摘要压缩评测"
                : "summary_original".equals(strategy) ? "摘要原文对照评测"
                : "长期记忆评测";
        try (LlmUsageContext.UsageScope scope = LlmUsageContext.open(job.userId, scene)) {
            checkCancelled(job);
            if ("long_term".equals(strategy)) {
                ingest(job);
            } else if ("summary".equals(strategy)) {
                ingestSummary(job);
            }
            checkCancelled(job);
            job.update("answering");
            String prompt;
            String question = "[问题时间=" + job.request.questionDate() + "]\n" + job.request.question();
            try (MemoryObservationContext.Scope observation = observation(job, job.request.questionDate())) {
                if ("long_term".equals(strategy)) {
                    if ("last".equals(job.request.probeSession())) {
                        // 探针接在已有会话末尾时，生产链路可能还没轮到补提取；评测只问一次，
                        // 不补完会把“还没提取”误判成“记忆能力差”，所以提问前显式补完待提取历史。
                        flushPendingHistory(job);
                    }
                    prompt = prepare(job, job.probeSessionId, question);
                    drain(job);
                } else if ("summary".equals(strategy)) {
                    // 摘要策略没有长期记忆可补提取：提问前只组装一次「摘要 + 最近消息」的上下文。
                    prompt = prepareSummary(job, job.probeSessionId, question);
                } else {
                    // full_history 与 summary_original 读的是同一段原文，区别只在读它用的系统提示词。
                    prompt = originalHistoryPrompt(job, question);
                }
            }
            checkCancelled(job);
            job.update("answering");
            String readerSystem = ("summary".equals(strategy) || "summary_original".equals(strategy))
                    ? SUMMARY_READER_SYSTEM
                    : READER_SYSTEM;
            job.put("reader_prompt_tokens_local", tokenCounter.count(readerSystem) + tokenCounter.count(prompt));
            if (!"full_history".equals(strategy)) {
                // 记忆链路重跑成本远高于回答本身。把回答侧实际输入随结果留存，
                // 后续只调整回答提示词、模型或思考强度时可以直接重放，不必重新抽取和向量化。
                job.put("reader_system", readerSystem);
                job.put("reader_prompt", prompt);
            }
            LlmCallResult answer;
            try (LlmUsageContext.UsageScope readerScope = LlmUsageContext.scene("评测回答")) {
                answer = llm.chatWithUsage(readerSystem, prompt);
            }
            checkCancelled(job);
            if (answer == null || answer.content() == null || answer.content().isBlank()) {
                throw new IllegalStateException("模型没有返回完整回答");
            }
            job.put("actual_output", answer.content());
            job.put("model", answer.modelName());
            if ("long_term".equals(strategy)) {
                job.put("memories", longTerm.listByUser(job.userId));
                job.put("diagnostics", memoryState(job));
            } else if ("summary".equals(strategy)) {
                job.put("memories", List.of());
                job.put("diagnostics", summaryState(job));
            } else {
                job.put("memories", List.of());
            }
            job.update("completed");
        } catch (Cancelled ignored) {
            job.update("cancelled");
        } catch (Exception exception) {
            job.put("error", exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage());
            job.update("failed");
        } finally {
            try {
                boolean settled = job.pendingCalls.awaitIdle(30000);
                Map<String, Object> usage = usage(job.userId);
                usage.put("complete", settled && Boolean.TRUE.equals(usage.get("complete")));
                usage.put("pending_calls", job.pendingCalls.activeCount());
                job.put("usage", usage);
                if (!settled) {
                    job.put("error", "仍有历史模型调用未实际退出，不能结算完整用量或清理数据");
                    job.update("failed");
                }
            } catch (Exception exception) {
                job.put("usage_error", exception.getMessage());
            }
            job.put("memory_trace", job.memoryTrace.snapshot());
            // 终态只在用量快照也读取完后对外可见，避免 GUI 抢先保存不完整报告。
            job.finished.set(true);
        }
    }

    private void ingest(Job job) throws Exception {
        job.update("ingesting");
        if (!"PONG".equalsIgnoreCase(redis.execute((RedisCallback<String>) connection -> connection.ping()))) {
            throw new IllegalStateException("独立 Redis 不可用，不能把长期记忆静默降级当成评测成功");
        }
        for (int index = 0; index < job.request.sessions().size(); index++) {
            MemoryEvaluationRequest.Session session = job.request.sessions().get(index);
            String sessionId = job.sessionIds.get(index);
            checkCancelled(job);
            ConversationSessionRecord record = new ConversationSessionRecord();
            record.setSessionId(sessionId);
            record.setUserId(job.userId);
            record.setTitle("评测历史 " + session.id());
            record.setStatus(1);
            record.setCreateTime(parseDateTime(session.date()));
            record.setUpdateTime(record.getCreateTime());
            conversations.upsertSession(record);
            List<String> pendingUser = new ArrayList<>();
            List<MemoryEvaluationRequest.Turn> turns = session.turns();
            for (int turnIndex = 0; turnIndex < turns.size(); turnIndex++) {
                MemoryEvaluationRequest.Turn turn = turns.get(turnIndex);
                checkCancelled(job);
                job.update("ingesting");
                validateToolPair(turns, turnIndex);
                try (MemoryObservationContext.Scope observation = observation(job, session.date())) {
                    if ("user".equals(turn.role())) {
                        prepare(job, sessionId, "[本轮历史对话时间=" + session.date() + "]\n" + turn.content());
                        drain(job);
                    }
                }
                ConversationMessageRecord message = buildHistoryMessage(job.userId, sessionId, session.date(), turn);
                if (conversations.insertMessage(message) != 1 || message.getId() == null) {
                    throw new IllegalStateException("原始历史未能完整写入独立消息表");
                }
                job.locations.put(message.getId(), new MemoryObservationContext.Location(session.id(), session.date()));
                appendHistoryMessage(sessionId, turn, message.getId());
                if ("user".equals(turn.role())) {
                    pendingUser.add(turn.content());
                } else if (isFinalAssistantTurn(turn)) {
                    try (MemoryObservationContext.Scope observation = observation(job, session.date())) {
                        coordinator.afterTurn(job.userId, sessionId, String.join("\n", pendingUser), turn.content(), message.getId());
                        if (redis.opsForValue().get("link-agent:memory:extract:budget:" + job.userId) == null) {
                            throw new IllegalStateException("重要性预算未落入 Redis，长期记忆链路不可用");
                        }
                        drain(job);
                    }
                    pendingUser.clear();
                }
                // assistant 工具调用与 tool 结果只落库并进短期记忆：它们不是独立助手轮，
                // 触发 afterTurn 会把中间步骤当成一轮对话，污染重要性预算与消息区间。
                job.incrementProgress();
            }
        }
    }

    /**
     * 摘要策略的历史回放：只写会话、消息表和短期记忆，用户轮进入上下文时按生产阈值触发压缩。
     * <p>
     * 刻意不调用生产 afterTurn、不消费提取队列：长期记忆一开，压缩时抽到的高分事实点会在回答时被召回，
     * 摘要漏掉的信息会被长期记忆补回来，测出来的「摘要完整性」偏乐观。
     */
    private void ingestSummary(Job job) throws Exception {
        job.update("ingesting");
        if (!"PONG".equalsIgnoreCase(redis.execute((RedisCallback<String>) connection -> connection.ping()))) {
            throw new IllegalStateException("独立 Redis 不可用，短期记忆与摘要检查点无法写入");
        }
        for (int index = 0; index < job.request.sessions().size(); index++) {
            MemoryEvaluationRequest.Session session = job.request.sessions().get(index);
            String sessionId = job.sessionIds.get(index);
            checkCancelled(job);
            ConversationSessionRecord record = new ConversationSessionRecord();
            record.setSessionId(sessionId);
            record.setUserId(job.userId);
            record.setTitle("评测历史 " + session.id());
            record.setStatus(1);
            record.setCreateTime(parseDateTime(session.date()));
            record.setUpdateTime(record.getCreateTime());
            conversations.upsertSession(record);
            List<MemoryEvaluationRequest.Turn> turns = session.turns();
            for (int turnIndex = 0; turnIndex < turns.size(); turnIndex++) {
                MemoryEvaluationRequest.Turn turn = turns.get(turnIndex);
                checkCancelled(job);
                job.update("ingesting");
                validateToolPair(turns, turnIndex);
                if ("user".equals(turn.role())) {
                    // 只有用户轮会进入模型上下文；历史助手回复保留原文、不重新生成。
                    // 工具调用/结果也不触发压缩：生产里它们是本轮执行中写入，压缩只发生在下一次用户请求组装上下文时。
                    prepareSummary(job, sessionId, "[本轮历史对话时间=" + session.date() + "]\n" + turn.content());
                }
                ConversationMessageRecord message = buildHistoryMessage(job.userId, sessionId, session.date(), turn);
                if (conversations.insertMessage(message) != 1 || message.getId() == null) {
                    throw new IllegalStateException("原始历史未能完整写入独立消息表");
                }
                appendHistoryMessage(sessionId, turn, message.getId());
                job.incrementProgress();
            }
        }
    }

    /**
     * 组装一条回放消息：原生协议工具调用消息把 tool_call_id/tool_name/tool_arguments 一起落库，
     * tool 结果消息也带同一组字段（tool_arguments 为空），长期记忆增量查询靠 tool_call_id 排除工具行。
     */
    private ConversationMessageRecord buildHistoryMessage(String userId, String sessionId, String date,
                                                          MemoryEvaluationRequest.Turn turn) {
        ConversationMessageRecord message = new ConversationMessageRecord();
        message.setSessionId(sessionId);
        message.setUserId(userId);
        message.setRole(turn.role());
        message.setContent(turn.content());
        message.setToolName(turn.toolName());
        message.setToolCallId(turn.toolCallId());
        message.setToolArguments(turn.toolArguments());
        message.setTokenCount(0);
        message.setCreateTime(parseDateTime(date));
        return message;
    }

    /**
     * 按生产短期记忆的形态追加回放消息：assistant 工具调用与 tool 结果是两条、用 toolCallId 配对；
     * 普通 user/assistant 消息仍按原角色追加。
     */
    private void appendHistoryMessage(String sessionId, MemoryEvaluationRequest.Turn turn, Long messageId) {
        String role = shortTermRole(turn.role());
        if (isToolCallTurn(turn)) {
            shortTerm.append(sessionId, MemoryMessage.toolCall(role, messageId, turn.toolCallId(),
                    turn.toolName(), turn.toolArguments()));
            return;
        }
        if ("tool".equals(turn.role())) {
            shortTerm.append(sessionId, MemoryMessage.toolResult(role, messageId, turn.toolCallId(),
                    turn.toolName(), turn.content()));
            return;
        }
        shortTerm.append(sessionId, role, turn.content(), messageId);
    }

    /** assistant 带 tool_call_id 时是工具调用消息，不是最终回答。 */
    private static boolean isToolCallTurn(MemoryEvaluationRequest.Turn turn) {
        return "assistant".equals(turn.role()) && TextUtil.hasText(turn.toolCallId());
    }

    /** 不带 tool_call_id 的 assistant 才是最终回答；afterTurn 只能对它触发。 */
    private static boolean isFinalAssistantTurn(MemoryEvaluationRequest.Turn turn) {
        return "assistant".equals(turn.role()) && !TextUtil.hasText(turn.toolCallId());
    }

    /** 原生协议要求 tool 结果紧跟同 id 的 assistant 工具调用；数据集/协议错误要显式失败，不能静默写脏历史。 */
    private static void validateToolPair(List<MemoryEvaluationRequest.Turn> turns, int index) {
        MemoryEvaluationRequest.Turn turn = turns.get(index);
        if (!"tool".equals(turn.role())) {
            return;
        }
        if (index == 0) {
            throw new IllegalStateException("tool 结果消息前面没有 assistant 工具调用");
        }
        MemoryEvaluationRequest.Turn previous = turns.get(index - 1);
        if (!isToolCallTurn(previous) || !previous.toolCallId().equals(turn.toolCallId())) {
            throw new IllegalStateException("tool 结果必须紧跟同 tool_call_id 的 assistant 工具调用");
        }
    }

    /** 短期记忆角色名：生产写入用 Human/AI/Tool；评测普通对话保留 user/assistant，tool 单独映射成 Tool。 */
    private static String shortTermRole(String role) {
        return "tool".equals(role) ? ShortTermMemory.ROLE_TOOL : role;
    }

    private String prepare(Job job, String sessionId, String question) {
        checkCancelled(job);
        AgentExecutor.PreparedMemoryContext context = agent.prepareMemoryContext(sessionId, job.userId, question);
        if (context.compression() != null) {
            Map<String, Object> compression = new LinkedHashMap<>(context.compression());
            compression.put("session_id", sessionId);
            job.addCompression(compression);
        }
        return context.text();
    }

    /** 摘要策略的探针上下文：AgentExecutor 的纯摘要入口已保证不检索、不写长期记忆。 */
    private String prepareSummary(Job job, String sessionId, String question) {
        checkCancelled(job);
        AgentExecutor.PreparedMemoryContext context = agent.prepareSummaryContext(sessionId, job.userId, question);
        if (context.compression() != null) {
            Map<String, Object> compression = new LinkedHashMap<>(context.compression());
            compression.put("session_id", sessionId);
            job.addCompression(compression);
        }
        return context.text();
    }

    /** 原文全文对照：full_history 与 summary_original 使用同一段历史，区别只在读它的系统提示词。 */
    private String originalHistoryPrompt(Job job, String question) throws JsonProcessingException {
        return "Timestamped conversation history (original order):\n"
                + mapper.writeValueAsString(job.request.sessions()) + "\n\nQuestion:\n" + question;
    }

    private void drain(Job job) throws JsonProcessingException {
        // 默认消费者已禁用；任务完成依据是每个真实任务的处理结果，不能依据空队列推断。
        while (true) {
            checkCancelled(job);
            String head = redis.opsForList().index(QUEUE_KEY, 0);
            if (head == null) {
                return;
            }
            MemoryExtractionTask expected = mapper.readValue(head, MemoryExtractionTask.class);
            if (!job.userId.equals(expected.userId())) {
                throw new IllegalStateException("评测队列存在本任务以外的消息，拒绝消费其他身份的数据");
            }
            MemoryExtractionTask task = queue.poll(1).orElseThrow(() -> new IllegalStateException("已入队任务未能完整取出"));
            job.update("extracting");
            if (!job.userId.equals(task.userId()) || !coordinator.processTaskWithResult(task)) {
                throw new IllegalStateException("真实长期记忆任务重试后仍失败，不能继续生成通过结果");
            }
            if (task.hasMessageRange() && accumulator.getCursor(job.userId) < task.toMessageId()) {
                throw new IllegalStateException("长期记忆任务没有成功推进游标");
            }
        }
    }

    /**
     * 探针接在已有会话末尾时，提问前补完该用户所有尚未提取的历史。
     * <p>
     * 生产链路要等递减预算再次归零或新会话首次读取才会补提取；评测只问一次，
     * 不补的话最后几轮历史会一直停在短期记忆里，把“还没轮到提取”误判成“记忆缺失”。
     */
    private void flushPendingHistory(Job job) throws JsonProcessingException {
        drain(job);
        Long boundary = jdbc.queryForObject(
                "SELECT COALESCE(MAX(id), 0) FROM t_conversation_message WHERE user_id = ? AND role IN ('user','assistant') AND is_deleted = 0",
                Long.class, job.userId);
        long through = boundary == null ? 0 : boundary;
        long cursor = accumulator.getCursor(job.userId);
        int guard = 0;
        while (cursor < through) {
            if (++guard > 1000) {
                throw new IllegalStateException("补提取批次异常，停止以免无限循环");
            }
            checkCancelled(job);
            MemoryExtractionTask task = MemoryExtractionTask.forMessageRange(job.userId, job.probeSessionId,
                    cursor, through, OffsetDateTime.now().toString());
            job.update("extracting");
            if (!coordinator.processTaskWithResult(task)) {
                throw new IllegalStateException("评测问答前的补提取失败，不能继续生成通过结果");
            }
            long next = accumulator.getCursor(job.userId);
            if (next <= cursor || next > through) {
                throw new IllegalStateException("评测补提取游标没有按历史边界推进");
            }
            cursor = next;
            drain(job);
        }
    }

    private MemoryObservationContext.Scope observation(Job job, String date) {
        return MemoryObservationContext.restore(new MemoryObservationContext.Snapshot(job.locations, parseDate(date), job.pendingCalls, job.memoryTrace));
    }

    private Map<String, Object> memoryState(Job job) {
        long cursor = accumulator.getCursor(job.userId);
        Long pending = jdbc.queryForObject("SELECT COUNT(*) FROM t_conversation_message WHERE user_id = ? AND id > ? AND role IN ('user','assistant') AND is_deleted = 0", Long.class, job.userId, cursor);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("cursor_message_id", cursor);
        result.put("remaining_budget", redis.opsForValue().get("link-agent:memory:extract:budget:" + job.userId));
        result.put("unextracted_messages", pending);
        boolean forceFlush = "last".equals(job.request.probeSession());
        result.put("force_flush", forceFlush);
        result.put("first_read_completion", true);
        result.put("note", forceFlush
                ? "探针接在已有会话末尾：提问前补完所有待提取历史，再使用实际召回记忆回答。"
                : "复用生产新会话首次读取前的补提取与写入；评测不额外强制提取，也不向回答模型提供旧会话原文。");
        return result;
    }

    /** 摘要策略的诊断：次数、压缩前后 token、摘要字数；不读长期记忆游标与预算。 */
    private Map<String, Object> summaryState(Job job) {
        List<Map<String, Object>> compressions = job.compressionSnapshot();
        String summary = summaries.getSummary(job.probeSessionId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("compression_count", compressions.size());
        result.put("summary_chars", summary == null ? 0 : summary.length());
        result.put("first_tokens_before", compressions.isEmpty() ? null : compressions.get(0).get("tokens_before"));
        result.put("last_tokens_after", compressions.isEmpty() ? null : compressions.get(compressions.size() - 1).get("tokens_after"));
        result.put("long_term_memory", "disabled_for_summary_strategy");
        result.put("note", "只回放历史并触发摘要压缩；压缩时抽取的事实点不写长期记忆，回答侧只读摘要与最近消息，避免长期记忆把摘要的缺口补回来。");
        return result;
    }

    Map<String, Object> usage(String taskId) {
        // cached_prompt_tokens 单独取出来：摘要生成/复核是否真的吃到 DeepSeek 前缀缓存，只看 prompt_tokens 看不出来。
        // 评测任务清理会删掉这些调用行，这里如果没有快照，跑完就再也查不到缓存命中率。
        List<Map<String, Object>> calls = jdbc.queryForList("SELECT id, scene, model_category, model_name, reasoning_effort, prompt_tokens, completion_tokens, total_tokens, cached_prompt_tokens, elapsed_ms, status FROM llm_api_call_log WHERE task_id = ? ORDER BY id", taskId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("call_count", calls.size());
        result.put("calls", calls);
        result.put("prompt_tokens", sumKnown(calls, "prompt_tokens"));
        result.put("completion_tokens", sumKnown(calls, "completion_tokens"));
        result.put("total_tokens", sumKnown(calls, "total_tokens"));
        result.put("cached_prompt_tokens", sumKnown(calls, "cached_prompt_tokens"));
        result.put("cache_hit_rate", cacheHitRate(calls));
        result.put("missing_usage_calls", calls.stream().filter(call -> !hasCompleteUsage(call)).count());
        result.put("complete", !calls.isEmpty() && calls.stream().allMatch(MemoryEvaluationService::hasCompleteUsage));
        result.put("scope", "case_pipeline");
        result.put("note", "本任务已完成调用的供应商日志；评分模型单列。向量模型没有生成输出，completion_tokens 汇总仅包含文本调用；原始明细保留 null。不同模型和类别的 token 合计不等于费用。");
        Map<String, Object> stages = new LinkedHashMap<>();
        for (String stage : List.of("answer", "memory")) {
            List<Map<String, Object>> entries = calls.stream().filter(call -> stage.equals("answer") == "评测回答".equals(call.get("scene"))).toList();
            Map<String, Object> usage = new LinkedHashMap<>();
            usage.put("call_count", entries.size());
            usage.put("prompt_tokens", sumKnown(entries, "prompt_tokens"));
            usage.put("completion_tokens", sumKnown(entries, "completion_tokens"));
            usage.put("cached_prompt_tokens", sumKnown(entries, "cached_prompt_tokens"));
            stages.put(stage, usage);
        }
        result.put("stages", stages);
        return result;
    }

    /** 整条任务链路的缓存命中率（命中 token / 输入 token）；供应商未返回缓存字段时保持 null。 */
    private static Double cacheHitRate(List<Map<String, Object>> calls) {
        Long cached = sumKnown(calls, "cached_prompt_tokens");
        Long prompt = sumKnown(calls, "prompt_tokens");
        if (cached == null || prompt == null || prompt <= 0) {
            return null;
        }
        return Math.round(cached * 10000.0 / prompt) / 100.0;
    }

    private static Long sumKnown(List<Map<String, Object>> calls, String field) {
        if (calls.isEmpty()) {
            return null;
        }
        long total = 0;
        for (Map<String, Object> call : calls) {
            // 向量模型不生成文本，输出用量不适用；只跳过该类别，文本模型缺失仍保持未知。
            if (field.equals("completion_tokens") && "EMBEDDING".equals(call.get("model_category"))) {
                continue;
            }
            if (!(call.get(field) instanceof Number number)) {
                return null;
            }
            total += number.longValue();
        }
        return total;
    }

    private static boolean hasCompleteUsage(Map<String, Object> call) {
        return call.get("prompt_tokens") instanceof Number
                && call.get("total_tokens") instanceof Number
                && ("EMBEDDING".equals(call.get("model_category")) || call.get("completion_tokens") instanceof Number);
    }

    public Map<String, Object> judge(String prompt) {
        // 裁判调用使用单独 taskId，不能混进被测记忆任务的 token 数。
        try (LlmUsageContext.UsageScope scope = LlmUsageContext.open("eval-judge-" + UUID.randomUUID(), "评测裁判")) {
            LlmCallResult answer = llm.chatWithUsage("You are an evaluation judge. Follow the scoring instruction and return only the requested format.", prompt);
            Map<String, Object> usage = new LinkedHashMap<>();
            usage.put("prompt_tokens", answer.promptTokens());
            usage.put("completion_tokens", answer.completionTokens());
            usage.put("total_tokens", answer.totalTokens());
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("text", answer.content());
            result.put("model", answer.modelName());
            result.put("usage", usage);
            return result;
        }
    }

    public Map<String, Object> delete(String id) {
        Job job = requireJob(id);
        synchronized (job) {
            if (!job.finished.get() || job.pendingCalls.activeCount() > 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "任务还在运行，先取消并等待终态再清理");
            }
            for (String sessionId : job.sessionIds) {
                shortTerm.clearSession(sessionId);
                summaries.forgetSession(sessionId);
            }
            shortTerm.clearSession(job.probeSessionId);
            summaries.forgetSession(job.probeSessionId);
            redis.delete(List.of("link-agent:memory:extract:budget:" + job.userId, "link-agent:memory:extract:cursor:" + job.userId));
            List<String> queued = redis.opsForList().range(QUEUE_KEY, 0, -1);
            if (queued != null) {
                for (String payload : queued) {
                    try {
                        if (job.userId.equals(mapper.readValue(payload, MemoryExtractionTask.class).userId())) {
                            redis.opsForList().remove(QUEUE_KEY, 0, payload);
                        }
                    } catch (JsonProcessingException exception) {
                        throw new IllegalStateException("队列载荷无法确认归属，保留原数据并停止清理", exception);
                    }
                }
            }
            // SQL 的范围只取本进程生成并持有的身份，不能根据请求传入 userId 扩大删除范围。
            jdbc.update("DELETE FROM t_long_term_memory WHERE user_id = ?", job.userId);
            jdbc.update("DELETE FROM t_conversation_message WHERE user_id = ?", job.userId);
            jdbc.update("DELETE FROM t_conversation_session WHERE user_id = ?", job.userId);
            jdbc.update("DELETE FROM llm_api_call_log WHERE task_id = ?", job.userId);
            jobs.remove(id, job);
        }
        return Map.of("id", id, "deleted", true, "cleaned", true);
    }

    private static LocalDate parseDate(String date) {
        try {
            return LocalDate.parse(date.substring(0, 10).replace('/', '-'));
        } catch (RuntimeException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "日期应以 YYYY-MM-DD 或 YYYY/MM/DD 开头");
        }
    }

    private static LocalDateTime parseDateTime(String value) {
        LocalDate date = parseDate(value);
        // 官方日期中的星期保留在原始元数据里，消息时间仍使用实际给出的小时和分钟。
        String time = value.substring(10).replaceFirst("^\\s*\\([^)]*\\)", "").strip();
        if (time.startsWith("T")) {
            time = time.substring(1);
        }
        if (time.isEmpty()) {
            return date.atStartOfDay();
        }
        try {
            return date.atTime(LocalTime.parse(time));
        } catch (RuntimeException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "会话时间应使用 HH:mm 或 HH:mm:ss，日期与时间需完整保留");
        }
    }

    private static void checkCancelled(Job job) {
        if (job.cancelled.get()) {
            throw new Cancelled();
        }
    }

    private static final class Cancelled extends RuntimeException {
    }

    @PreDestroy
    public void close() {
        jobs.values().forEach(job -> job.cancelled.set(true));
        executor.shutdown();
    }

    private static final class Job {
        private final String id = UUID.randomUUID().toString();
        private final String userId = "eval-" + id;
        private final String probeSessionId;
        private final MemoryEvaluationRequest request;
        private final List<String> sessionIds;
        private final Map<Long, MemoryObservationContext.Location> locations = new LinkedHashMap<>();
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicBoolean finished = new AtomicBoolean();
        private final MemoryObservationContext.PendingCalls pendingCalls = new MemoryObservationContext.PendingCalls();
        private final MemoryObservationContext.Trace memoryTrace = new MemoryObservationContext.Trace();
        private final Map<String, Object> values = new LinkedHashMap<>();
        private final List<Map<String, Object>> compressions = new ArrayList<>();
        private int completedTurns;

        private Job(MemoryEvaluationRequest request, Map<String, Object> capabilities) {
            this.request = request;
            this.sessionIds = request.sessions().stream().map(session -> "eval-" + UUID.randomUUID()).toList();
            // last：问题接在最后一个历史会话里问，短期与摘要记忆会一起进入上下文，和真实用法一致。
            this.probeSessionId = "last".equals(request.probeSession())
                    ? sessionIds.get(sessionIds.size() - 1)
                    : "eval-" + UUID.randomUUID();
            values.put("id", id);
            values.put("run_id", request.runId());
            values.put("case_id", request.caseId());
            values.put("strategy", request.strategy());
            values.put("user_id", userId);
            values.put("session_ids", sessionIds);
            values.put("probe_session_id", probeSessionId);
            values.put("status", "queued");
            values.put("actual_output", null);
            values.put("error", null);
            values.put("usage", null);
            values.put("memories", List.of());
            values.put("compressions", compressions);
            values.put("capabilities", capabilities);
            values.put("profile", capabilities);
        }

        private synchronized void update(String status) {
            values.put("status", status);
        }

        private synchronized void put(String key, Object value) {
            values.put(key, value);
        }

        private synchronized void incrementProgress() {
            completedTurns++;
        }

        private synchronized void addCompression(Map<String, Object> compression) {
            compressions.add(compression);
        }

        private synchronized List<Map<String, Object>> compressionSnapshot() {
            return List.copyOf(compressions);
        }

        private synchronized Map<String, Object> snapshot() {
            Map<String, Object> result = new LinkedHashMap<>(values);
            if (!finished.get() && TERMINAL.contains(result.get("status"))) {
                result.put("status", "answering");
            }
            result.put("compressions", List.copyOf(compressions));
            result.put("progress", Map.of("completed", completedTurns, "total", request.sessions().stream().mapToInt(session -> session.turns().size()).sum()));
            return result;
        }
    }
}
