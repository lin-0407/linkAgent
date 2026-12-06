package com.link.linkagent.evaluation;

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
import com.link.linkagent.memory.MemoryMessage;
import com.link.linkagent.memory.ShortTermMemory;
import com.link.linkagent.memory.SummaryMemory;
import com.link.linkagent.memory.model.ConversationMessageRecord;
import com.link.linkagent.settings.service.RuntimeSettingService;
import jakarta.validation.Validation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.http.MediaType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 验证 Java 适配边界，模型与持久层使用本地替身；不把这些结果当作记忆准确率。 */
class MemoryEvaluationServiceTest {
    private AgentExecutor agent;
    private ConversationSessionMapper conversations;
    private LongTermMemoryExtractionCoordinator coordinator;
    private LLMService llm;
    private JdbcTemplate jdbc;
    private MockEnvironment environment;
    private MemoryEvaluationService service;
    private List<ConversationMessageRecord> saved;
    private ShortTermMemory shortTerm;
    private SummaryMemory summaries;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() {
        environment = new MockEnvironment().withProperty("spring.datasource.url", "jdbc:mysql://127.0.0.1:3306/link_agent_evaluation")
                .withProperty("spring.data.redis.database", "15").withProperty("agent.memory.extract.worker-enabled", "false")
                .withProperty("spring.ai.openai.chat.options.model", "fixture-reader");
        agent = mock(AgentExecutor.class);
        conversations = mock(ConversationSessionMapper.class);
        coordinator = mock(LongTermMemoryExtractionCoordinator.class);
        llm = mock(LLMService.class);
        jdbc = mock(JdbcTemplate.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        ListOperations<String, String> lists = mock(ListOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForList()).thenReturn(lists);
        when(values.get(anyString())).thenReturn("200");
        when(redis.execute(any(RedisCallback.class))).thenReturn("PONG");
        when(agent.prepareMemoryContext(anyString(), anyString(), anyString())).thenReturn(new AgentExecutor.PreparedMemoryContext("Recalled memories only", null));
        when(llm.chatWithUsage(anyString(), anyString())).thenReturn(new LlmCallResult("Go", "fixture-reader", 10, 3, 13, 1L));
        when(jdbc.queryForList(anyString(), anyString())).thenReturn(List.of(Map.of("scene", "评测回答", "model_category", "TEXT",
                "model_name", "fixture-reader", "prompt_tokens", 10, "completion_tokens", 3, "total_tokens", 13, "status", "SUCCESS")));
        AtomicLong ids = new AtomicLong();
        saved = new ArrayList<>();
        doAnswer(invocation -> {
            ConversationMessageRecord message = invocation.getArgument(0);
            message.setId(ids.incrementAndGet());
            saved.add(message);
            return 1;
        }).when(conversations).insertMessage(any(ConversationMessageRecord.class));
        shortTerm = mock(ShortTermMemory.class);
        summaries = mock(SummaryMemory.class);
        when(summaries.getRetainedTokenBudget()).thenReturn(16_000);
        service = new MemoryEvaluationService(environment, agent, conversations, shortTerm, summaries,
                mock(LongTermMemory.class), coordinator, mock(MemoryExtractionAccumulator.class), mock(MemoryExtractionQueue.class),
                redis, llm, mock(TokenCounter.class), jdbc, new ObjectMapper(), mock(RuntimeSettingService.class));
    }

    @AfterEach
    void close() {
        service.close();
    }

    private MemoryEvaluationRequest request(String strategy) {
        return requestWithTurns(strategy, List.of(
                new MemoryEvaluationRequest.Turn("assistant", "Original assistant opening"),
                new MemoryEvaluationRequest.Turn("user", "Use Go"),
                new MemoryEvaluationRequest.Turn("assistant", "Original acknowledgement")));
    }

    private MemoryEvaluationRequest requestWithTurns(String strategy, List<MemoryEvaluationRequest.Turn> turns) {
        return new MemoryEvaluationRequest("fixture-run", "fixture-case", strategy, "Which language?", "2023/04/11 (Tue) 23:07", List.of(
                new MemoryEvaluationRequest.Session("source-session", "2023/04/10 (Mon) 17:50", turns)), "new");
    }

    private Map<String, Object> finish(String id) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            Map<String, Object> value = service.get(id);
            if (Set.of("completed", "failed", "cancelled").contains(value.get("status"))) {
                return value;
            }
            Thread.sleep(10);
        }
        fail("任务没有在本地验证时限内结束");
        return Map.of();
    }

    @Test
    void fullHistoryKeepsOriginalRolesDatesAndDoesNotWriteMemory() throws Exception {
        service.verifyIsolation();
        var started = service.start(request("full_history"));
        var result = finish((String) started.get("id"));
        assertEquals("completed", result.get("status"), result.toString());
        assertEquals("Go", result.get("actual_output"));
        var prompt = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(llm).chatWithUsage(anyString(), prompt.capture());
        assertTrue(prompt.getValue().contains("Original assistant opening"));
        assertTrue(prompt.getValue().contains("2023/04/10 (Mon) 17:50"));
        assertTrue(prompt.getValue().contains("2023/04/11 (Tue) 23:07"));
        assertFalse(prompt.getValue().contains("expected_output"));
        verify(conversations, never()).insertMessage(any());
        verify(coordinator, never()).afterTurn(anyString(), anyString(), anyString(), anyString(), any());
        assertEquals(true, service.delete((String) started.get("id")).get("cleaned"));
    }

    @Test
    void longTermImportsOriginalAssistantAndUsesANewProbeSession() throws Exception {
        var started = service.start(request("long_term"));
        var result = finish((String) started.get("id"));
        assertEquals("completed", result.get("status"), result.toString());
        assertEquals(List.of("Original assistant opening", "Use Go", "Original acknowledgement"), saved.stream().map(ConversationMessageRecord::getContent).toList());
        assertEquals(List.of("assistant", "user", "assistant"), saved.stream().map(ConversationMessageRecord::getRole).toList());
        assertEquals("2023-04-10", saved.getFirst().getCreateTime().toLocalDate().toString());
        assertEquals("17:50", saved.getFirst().getCreateTime().toLocalTime().toString());
        assertTrue(saved.stream().allMatch(message -> message.getUserId().startsWith("eval-")));
        verify(coordinator).afterTurn(anyString(), anyString(), eq(""), eq("Original assistant opening"), eq(1L));
        verify(coordinator).afterTurn(anyString(), anyString(), eq("Use Go"), eq("Original acknowledgement"), eq(3L));
        verify(llm, times(1)).chatWithUsage(anyString(), eq("Recalled memories only"));
        var probes = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(agent, times(2)).prepareMemoryContext(probes.capture(), anyString(), anyString());
        assertNotEquals(probes.getAllValues().getFirst(), probes.getAllValues().getLast());
        service.delete((String) started.get("id"));
    }

    @Test
    void nativeToolCallPairIsReplayedAsTwoMessagesAndSkipsMemoryExtraction() throws Exception {
        // 原生协议：assistant 工具调用消息（content 空）+ tool 结果消息（同 tool_call_id）两条；
        // 它们都不是独立助手轮，不能触发长期记忆 afterTurn。
        String toolCallId = "call_fixture_1";
        String toolResultContent = "共 42 条评论";
        var started = service.start(requestWithTurns("long_term", List.of(
                new MemoryEvaluationRequest.Turn("user", "Use Go"),
                new MemoryEvaluationRequest.Turn("assistant", "", toolCallId, "get_comments", "video=BV1xx,page=1"),
                new MemoryEvaluationRequest.Turn("tool", toolResultContent, toolCallId, "get_comments", null),
                new MemoryEvaluationRequest.Turn("assistant", "Original acknowledgement"))));
        var result = finish((String) started.get("id"));
        assertEquals("completed", result.get("status"), result.toString());

        assertEquals(List.of("user", "assistant", "tool", "assistant"),
                saved.stream().map(ConversationMessageRecord::getRole).toList());
        ConversationMessageRecord call = saved.get(1);
        assertEquals("", call.getContent());
        assertEquals(toolCallId, call.getToolCallId());
        assertEquals("get_comments", call.getToolName());
        assertEquals("video=BV1xx,page=1", call.getToolArguments());
        ConversationMessageRecord toolMessage = saved.get(2);
        assertEquals(toolResultContent, toolMessage.getContent());
        assertEquals(toolCallId, toolMessage.getToolCallId());
        assertEquals("get_comments", toolMessage.getToolName());
        assertNull(toolMessage.getToolArguments());

        // 短期记忆按生产形态追加两条 MemoryMessage：调用（content 空、toolArguments 非空）+ 结果（content=结果）
        var appended = org.mockito.ArgumentCaptor.forClass(MemoryMessage.class);
        verify(shortTerm, times(2)).append(anyString(), appended.capture());
        List<MemoryMessage> toolMessages = appended.getAllValues();
        // 评测回放保留原始角色名：assistant 调用消息 + tool 结果消息（结果映射成生产角色 Tool）
        assertEquals("assistant", toolMessages.get(0).role());
        assertTrue(toolMessages.get(0).isToolCall());
        assertEquals("", toolMessages.get(0).content());
        assertEquals(toolCallId, toolMessages.get(0).toolCallId());
        assertEquals("get_comments", toolMessages.get(0).toolName());
        assertEquals("video=BV1xx,page=1", toolMessages.get(0).toolArguments());
        assertEquals(ShortTermMemory.ROLE_TOOL, toolMessages.get(1).role());
        assertTrue(toolMessages.get(1).isToolResult());
        assertEquals(toolResultContent, toolMessages.get(1).content());
        assertEquals(toolCallId, toolMessages.get(1).toolCallId());
        assertNull(toolMessages.get(1).toolArguments());
        // 普通 user/assistant 消息仍按 role/content 追加
        verify(shortTerm).append(anyString(), eq("user"), eq("Use Go"), any(Long.class));
        verify(shortTerm).append(anyString(), eq("assistant"), eq("Original acknowledgement"), any(Long.class));

        // prepare 只发生在用户回合和探针上（2 次）；工具调用/结果都不触发 afterTurn
        verify(agent, times(2)).prepareMemoryContext(anyString(), anyString(), anyString());
        verify(coordinator, times(1)).afterTurn(anyString(), anyString(), eq("Use Go"),
                eq("Original acknowledgement"), any(Long.class));
        service.delete((String) started.get("id"));
    }

    @Test
    void summaryReplayPersistsNativeToolCallPairWithoutMemoryExtraction() throws Exception {
        // 摘要策略同样按原生协议成对回放工具消息；工具消息不触发压缩，也不触发长期记忆
        when(agent.prepareSummaryContext(anyString(), anyString(), anyString()))
                .thenReturn(new AgentExecutor.PreparedMemoryContext("Conversation summary:\n历史\n\nRecent conversation:\n", null));
        String toolCallId = "call_summary_1";
        var started = service.start(requestWithTurns("summary", List.of(
                new MemoryEvaluationRequest.Turn("user", "Use Go"),
                new MemoryEvaluationRequest.Turn("assistant", "", toolCallId, "get_comments", "video=BV1xx"),
                new MemoryEvaluationRequest.Turn("tool", "42 条评论", toolCallId, "get_comments", null),
                new MemoryEvaluationRequest.Turn("assistant", "Original acknowledgement"))));
        var result = finish((String) started.get("id"));
        assertEquals("completed", result.get("status"), result.toString());

        assertEquals(List.of("user", "assistant", "tool", "assistant"),
                saved.stream().map(ConversationMessageRecord::getRole).toList());
        assertEquals("", saved.get(1).getContent());
        assertEquals(toolCallId, saved.get(1).getToolCallId());
        assertEquals("42 条评论", saved.get(2).getContent());
        assertEquals(toolCallId, saved.get(2).getToolCallId());

        var appended = org.mockito.ArgumentCaptor.forClass(MemoryMessage.class);
        verify(shortTerm, times(2)).append(anyString(), appended.capture());
        assertTrue(appended.getAllValues().get(0).isToolCall());
        assertTrue(appended.getAllValues().get(1).isToolResult());
        verify(coordinator, never()).afterTurn(anyString(), anyString(), anyString(), anyString(), any());
        // 摘要策略只走 prepareSummaryContext：用户回合 1 次 + 探针 1 次
        verify(agent, times(2)).prepareSummaryContext(anyString(), anyString(), anyString());
        verify(agent, never()).prepareMemoryContext(anyString(), anyString(), anyString());
        service.delete((String) started.get("id"));
    }

    @Test
    void malformedNativeToolPairsFailJobWithExplicitError() throws Exception {
        // 1) tool 结果跟在不同 tool_call_id 的 assistant 调用后面
        var mismatched = service.start(requestWithTurns("long_term", List.of(
                new MemoryEvaluationRequest.Turn("user", "Use Go"),
                new MemoryEvaluationRequest.Turn("assistant", "", "call_a", "get_comments", "video=BV1xx"),
                new MemoryEvaluationRequest.Turn("tool", "结果", "call_b", "get_comments", null),
                new MemoryEvaluationRequest.Turn("assistant", "Original acknowledgement"))));
        var mismatchedResult = finish((String) mismatched.get("id"));
        assertEquals("failed", mismatchedResult.get("status"), mismatchedResult.toString());
        assertTrue(String.valueOf(mismatchedResult.get("error"))
                .contains("tool 结果必须紧跟同 tool_call_id 的 assistant 工具调用"));

        // 2) tool 结果是第一条，前面没有 assistant 调用
        var orphan = service.start(requestWithTurns("long_term", List.of(
                new MemoryEvaluationRequest.Turn("tool", "结果", "call_a", "get_comments", null),
                new MemoryEvaluationRequest.Turn("assistant", "Original acknowledgement"))));
        var orphanResult = finish((String) orphan.get("id"));
        assertEquals("failed", orphanResult.get("status"), orphanResult.toString());
        assertTrue(String.valueOf(orphanResult.get("error"))
                .contains("tool 结果消息前面没有 assistant 工具调用"));

        // 协议错误在 ingest 阶段就失败，不进入回答模型调用
        verify(llm, never()).chatWithUsage(anyString(), anyString());
        service.delete((String) mismatched.get("id"));
        service.delete((String) orphan.get("id"));
    }

    @Test
    void nativeProtocolTurnFieldsAreValidatedAndParsedFromJson() throws Exception {
        String body = """
                {"run_id":"r","case_id":"c","strategy":"long_term","question":"Q","question_date":"2023-01-01",
                 "sessions":[{"id":"s","date":"2023-01-01 10:00","turns":[
                     {"role":"user","content":"Use Go"},
                     {"role":"assistant","content":"","tool_call_id":"call_1","tool_name":"get_comments",
                      "tool_arguments":"video=BV1xx"},
                     {"role":"tool","content":"42 条","tool_call_id":"call_1","tool_name":"get_comments"}]}],
                 "probe_session":"new"}
                """;
        var parsed = new ObjectMapper().readValue(body, MemoryEvaluationRequest.class);
        List<MemoryEvaluationRequest.Turn> turns = parsed.sessions().getFirst().turns();
        assertEquals("", turns.get(1).content());
        assertEquals("call_1", turns.get(1).toolCallId());
        assertEquals("get_comments", turns.get(1).toolName());
        assertEquals("video=BV1xx", turns.get(1).toolArguments());
        assertEquals("call_1", turns.get(2).toolCallId());
        assertNull(turns.get(2).toolArguments());

        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertTrue(validator.validate(turns.get(1)).isEmpty());
            assertTrue(validator.validate(turns.get(2)).isEmpty());
            var violations = validator.validate(new MemoryEvaluationRequest.Turn("system", "不是合法角色"));
            assertTrue(violations.stream().anyMatch(violation -> violation.getPropertyPath().toString().endsWith("role")));
        }

        // assistant 正文为空时必须带 tool_call_id/tool_name；tool 结果必须带 tool_call_id；user 不能带工具字段
        assertThrows(IllegalArgumentException.class,
                () -> new MemoryEvaluationRequest.Turn("assistant", "", null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new MemoryEvaluationRequest.Turn("assistant", "", "call_1", null, "参数"));
        assertThrows(IllegalArgumentException.class,
                () -> new MemoryEvaluationRequest.Turn("tool", "结果", null, "get_comments", null));
        assertThrows(IllegalArgumentException.class,
                () -> new MemoryEvaluationRequest.Turn("user", "hi", "call_1", null, null));
    }

    @Test
    void capabilitiesExposeRetainedTokenBudgetAndToolHistoryPolicy() {
        var capabilities = service.capabilities();
        @SuppressWarnings("unchecked")
        var memoryConfig = (Map<String, Object>) capabilities.get("memory_config");
        // 摘要策略的探针按同一个 token 预算保留尾部，评测 GUI 要能读到这次配置值
        assertEquals(16_000, memoryConfig.get("summary_retained_tokens"));
        assertTrue(memoryConfig.containsKey("summary_retained_messages"));
        // 原生协议：capabilities 要说明 tool_call_id 配对落库、工具消息不触发 afterTurn
        assertTrue(capabilities.get("history_policy").toString().contains("tool_call_id"));
        assertTrue(capabilities.get("scoring_turn_policy").toString().contains("工具调用"));
        assertTrue(capabilities.get("scoring_turn_policy").toString().contains("不触发"));
    }

    @Test
    void summaryStrategyReadsOnlySummaryContextAndSkipsLongTermMemory() throws Exception {
        // 摘要策略的探针只给「摘要 + 最近消息」，且历史回放不能走长期记忆的 afterTurn/补提取。
        when(agent.prepareSummaryContext(anyString(), anyString(), anyString()))
                .thenReturn(new AgentExecutor.PreparedMemoryContext("Conversation summary:\n用户用 Go\n\nRecent conversation:\n", null));
        var started = service.start(request("summary"));
        var result = finish((String) started.get("id"));
        assertEquals("completed", result.get("status"), result.toString());
        verify(coordinator, never()).afterTurn(anyString(), anyString(), anyString(), anyString(), any());
        verify(agent, never()).prepareMemoryContext(anyString(), anyString(), anyString());
        var system = org.mockito.ArgumentCaptor.forClass(String.class);
        var prompt = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(llm).chatWithUsage(system.capture(), prompt.capture());
        assertTrue(system.getValue().contains("conversation summary"));
        assertFalse(system.getValue().contains("long-term memory"));
        assertEquals("Conversation summary:\n用户用 Go\n\nRecent conversation:\n", prompt.getValue());
        service.delete((String) started.get("id"));
    }

    @Test
    void memoryFailureCannotBecomeACompletedAnswer() throws Exception {
        doThrow(new IllegalStateException("fixture memory failed")).when(coordinator).afterTurn(anyString(), anyString(), anyString(), anyString(), any());
        var started = service.start(request("long_term"));
        var result = finish((String) started.get("id"));
        assertEquals("failed", result.get("status"));
        assertTrue(result.get("error").toString().contains("fixture memory failed"));
        verify(llm, never()).chatWithUsage(anyString(), anyString());
        service.delete((String) started.get("id"));
    }

    @Test
    void cancellationWaitsForCurrentCallAndCleanupRejectsRunningJobs() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(llm.chatWithUsage(anyString(), anyString())).thenAnswer(invocation -> {
            assertTrue(LlmUsageContext.current().taskId().startsWith("eval-"));
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return new LlmCallResult("Go", "fixture-reader", 10, 3, 13, 1L);
        });
        var started = service.start(request("full_history"));
        String id = (String) started.get("id");
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.delete(id)).getStatusCode().value());
            service.cancel(id);
        } finally {
            release.countDown();
        }
        assertEquals("cancelled", finish(id).get("status"));
        assertEquals(true, service.delete(id).get("cleaned"));
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> service.delete("not-owned")).getStatusCode().value());
    }

    @Test
    void missingUsageIsUnknownInsteadOfZero() {
        when(jdbc.queryForList(anyString(), anyString())).thenReturn(List.of());
        var result = service.usage("eval-empty");
        assertNull(result.get("prompt_tokens"));
        assertNull(result.get("completion_tokens"));
        assertEquals(false, result.get("complete"));
    }

    @Test
    void embeddingWithoutGeneratedTokensIsCompleteAndKeepsRawNull() {
        Map<String, Object> embedding = new java.util.HashMap<>(Map.of("scene", "长期记忆向量化",
                "model_category", "EMBEDDING", "prompt_tokens", 21, "total_tokens", 21));
        embedding.put("completion_tokens", null);
        when(jdbc.queryForList(anyString(), anyString())).thenReturn(List.of(
                Map.of("scene", "评测回答", "model_category", "TEXT", "prompt_tokens", 10,
                        "completion_tokens", 3, "total_tokens", 13), embedding));
        var result = service.usage("eval-mixed");
        assertEquals(true, result.get("complete"));
        assertEquals(0L, result.get("missing_usage_calls"));
        assertEquals(31L, result.get("prompt_tokens"));
        assertEquals(3L, result.get("completion_tokens"));
        assertEquals(34L, result.get("total_tokens"));
        assertNull(embedding.get("completion_tokens"));
    }

    @Test
    void missingTextOutputOrEmbeddingInputStillMakesUsageIncomplete() {
        when(jdbc.queryForList(anyString(), anyString())).thenReturn(List.of(
                Map.of("model_category", "TEXT", "prompt_tokens", 10, "total_tokens", 13)));
        assertEquals(false, service.usage("eval-text-missing").get("complete"));
        when(jdbc.queryForList(anyString(), anyString())).thenReturn(List.of(
                Map.of("model_category", "EMBEDDING", "total_tokens", 21)));
        var result = service.usage("eval-embedding-missing");
        assertEquals(false, result.get("complete"));
        assertEquals(1L, result.get("missing_usage_calls"));
        assertNull(result.get("prompt_tokens"));
    }

    @Test
    void devDatabaseCannotEnableEvaluation() {
        environment.withProperty("spring.datasource.url", "jdbc:mysql://localhost:3306/link_agent");
        assertThrows(IllegalStateException.class, service::verifyIsolation);
    }

    @Test
    void ordinaryProfileDoesNotRegisterImportController() {
        new ApplicationContextRunner().withUserConfiguration(MemoryEvaluationController.class)
                .withBean(MemoryEvaluationService.class, () -> service).withPropertyValues("agent.evaluation.enabled=true")
                .run(context -> assertFalse(context.containsBean("memoryEvaluationController")));
    }

    @Test
    void targetDtoRejectsGoldAndEvidenceFields() {
        String body = """
                {"run_id":"r","case_id":"c","strategy":"full_history","question":"Q","question_date":"2023-01-01",
                 "sessions":[],"expected_output":"LEAK"}
                """;
        assertThrows(com.fasterxml.jackson.databind.JsonMappingException.class, () -> new ObjectMapper().readValue(body, MemoryEvaluationRequest.class));
    }

    @Test
    void actualControllerJsonContractSupportsSubmitPollAndCleanup() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new MemoryEvaluationController(service)).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/evaluation/capabilities"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.protocol_version").value("memory-eval-v1"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.memory_config.reasoning_effort.answer").value("max"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.memory_config.reasoning_effort.judge").value("low"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.memory_config.reasoning_effort.memory").value("low"))
                // 摘要策略的尾部保留预算随 capabilities 暴露给评测 GUI；tool 回合也是协议的一部分
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.memory_config.summary_retained_tokens").value(16_000));
        var response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/evaluation/memory/cases")
                .contentType(MediaType.APPLICATION_JSON).content(new ObjectMapper().writeValueAsString(request("full_history"))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isAccepted()).andReturn();
        String id = new ObjectMapper().readTree(response.getResponse().getContentAsString()).get("id").asText();
        finish(id);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/evaluation/memory/cases/" + id))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.actual_output").value("Go"));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/evaluation/memory/cases/" + id))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.cleaned").value(true));
    }
}
