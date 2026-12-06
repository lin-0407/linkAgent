package com.link.linkagent.agent.multi;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.common.web.GlobalExceptionHandler;
import com.link.linkagent.agent.controller.MultiAgentRunController;
import com.link.linkagent.memory.ConversationSessionMapper;
import com.link.linkagent.memory.RedisShortTermMemoryStore;
import com.link.linkagent.memory.ShortTermMemory;
import com.link.linkagent.agent.plan.AgentAnswerSynthesizer;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 使用独立 MySQL 验证检查点和重试；模型及 Worker 为受控夹具，不调用真实供应商。 */
@Testcontainers
class MultiAgentJournalIntegrationTest {
    @Container
    static final GenericContainer<?> MYSQL = new GenericContainer<>("mysql:8.4")
            .withEnv("MYSQL_ROOT_PASSWORD", "multi-agent-isolated-test")
            .withEnv("MYSQL_ROOT_HOST", "%").withEnv("MYSQL_DATABASE", "link_agent")
            .withLabels(Map.of("linkagent.scope", "multi-agent-journal-test"))
            .withExposedPorts(3306).waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(2)));
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine")
            .withLabels(Map.of("linkagent.scope", "multi-agent-journal-test"))
            .withExposedPorts(6379).waitingFor(Wait.forListeningPort());
    static JdbcTemplate jdbc;
    static MultiAgentRunMapper mapper;
    static ConversationSessionMapper conversations;
    static MultiAgentRetrySessionMapper sessions;
    static DataSourceTransactionManager transactions;
    static LettuceConnectionFactory redisConnections;
    static StringRedisTemplate redis;
    static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);
    MultiAgentJournal journal;
    MultiAgentOrchestrator orchestrator;

    @BeforeAll
    static void setup() throws Exception {
        var source = new DriverManagerDataSource("jdbc:mysql://" + MYSQL.getHost() + ":" + MYSQL.getMappedPort(3306)
                + "/link_agent?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai", "root", "multi-agent-isolated-test");
        jdbc = new JdbcTemplate(source);
        transactions = new DataSourceTransactionManager(source);
        String sql;
        try (var stream = MultiAgentJournalIntegrationTest.class.getResourceAsStream("/sql/init.sql")) {
            sql = new String(Objects.requireNonNull(stream).readAllBytes(), StandardCharsets.UTF_8);
        }
        for (String table : List.of("t_conversation_session", "t_conversation_message", "t_multi_agent_run")) {
            int start = sql.indexOf("CREATE TABLE IF NOT EXISTS " + table);
            jdbc.execute(sql.substring(start, sql.indexOf(';', start) + 1));
        }
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(MultiAgentRunMapper.class);
        configuration.addMapper(ConversationSessionMapper.class);
        configuration.addMapper(MultiAgentRetrySessionMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        var template = new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
        mapper = template.getMapper(MultiAgentRunMapper.class);
        conversations = template.getMapper(ConversationSessionMapper.class);
        sessions = template.getMapper(MultiAgentRetrySessionMapper.class);
        redisConnections = new LettuceConnectionFactory(new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        redisConnections.afterPropertiesSet();
        redis = new StringRedisTemplate(redisConnections);
        redis.afterPropertiesSet();
    }

    @AfterAll static void closeRedis() { if (redisConnections != null) redisConnections.destroy(); }

    @BeforeEach void createJournal() { journal = new MultiAgentJournal(mapper, new ObjectMapper(), KEY); }
    @AfterEach void close() { if (orchestrator != null) orchestrator.shutdown(); journal.shutdown(); }

    @Test
    void persistsCompletedNodeBeforeOtherNodeFinishesAndRetryReusesSuccess() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Map<Integer, AtomicInteger> attempts = new ConcurrentHashMap<>();
        WorkerAgent worker = worker("direct_reasoning_worker", call -> {
            int number = attempts.computeIfAbsent(call.id(), ignored -> new AtomicInteger()).incrementAndGet();
            if (call.id() == 2 && number == 1) {
                try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return trace(call, WorkerStatus.FAILED);
            }
            return trace(call, WorkerStatus.SUCCESS);
        });
        WorkerPlan plan = plan(List.of(call(1, "direct_reasoning_worker"), call(2, "direct_reasoning_worker"),
                new WorkerCall(3, "direct_reasoning_worker", "下游", "", List.of(2))));
        MultiAgentPlanner planner = mock(MultiAgentPlanner.class);
        when(planner.plan(anyString(), anyString(), anyList())).thenReturn(plan);
        AgentAnswerSynthesizer synth = mock(AgentAnswerSynthesizer.class);
        when(synth.synthesizeMultiAgentResult(anyString(), anyString(), anyList())).thenReturn("合成结果");
        orchestrator = new MultiAgentOrchestrator(planner, synth, List.of(worker), journal, 10);
        String session = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO t_conversation_session(session_id,user_id,title,status,create_time,update_time) VALUES(?,?,?,0,NOW(),NOW())",
                session, "test-owner", "测试会话");
        var future = CompletableFuture.supplyAsync(() -> orchestrator.run("固定上下文", "用户的私密内容", session));
        try {
            MultiAgentJournal.RunView running = waitUntil(session, v -> v.nodes().get(0).status().equals("SUCCESS"));
            assertThat(running.nodes().get(1).status()).isEqualTo("RUNNING");
            String cipher = jdbc.queryForObject("SELECT snapshot FROM t_multi_agent_run WHERE run_id=?", String.class, running.runId());
            assertThat(cipher).doesNotContain("用户的私密内容").doesNotContain("固定上下文");
            release.countDown();
            future.get(10, TimeUnit.SECONDS);
            var partial = journal.list(session).get(0);
            assertThat(partial.status()).isEqualTo("PARTIAL");
            assertThat(partial.nodes()).extracting(MultiAgentJournal.NodeView::status).containsExactly("SUCCESS", "FAILED", "SKIPPED");
            assertThat(partial.canRetry()).isTrue();
            var memory = new ShortTermMemory(new RedisShortTermMemoryStore(redis));
            var history = new MultiAgentRetryHistory(conversations, sessions, memory, transactions);
            var http = MockMvcBuilders.standaloneSetup(new MultiAgentRunController(journal, orchestrator, history))
                    .setControllerAdvice(new GlobalExceptionHandler()).build();
            http.perform(get("/api/agent/multi-runs").param("sessionId", session))
                    .andExpect(status().isOk()).andExpect(jsonPath("$[0].canRetry").value(true));
            http.perform(post("/api/agent/multi-runs/{id}/retry", partial.runId())
                            .contentType(MediaType.APPLICATION_JSON).content("{\"sessionId\":\"wrong-session\"}"))
                    .andExpect(status().isBadRequest());
            http.perform(post("/api/agent/multi-runs/{id}/retry", partial.runId())
                            .contentType(MediaType.APPLICATION_JSON).content("{\"sessionId\":\"" + session + "\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.run.status").value("SUCCEEDED"))
                    .andExpect(jsonPath("$.historyRecorded").value(true));
            assertThat(memory.getRecentMessages(session)).extracting(message -> message.content())
                    .containsExactly("重试未完成的节点", "合成结果");
            assertThat(conversations.listMessagesBySession(session)).extracting(message -> message.getContent())
                    .containsExactly("重试未完成的节点", "合成结果");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM t_conversation_message WHERE session_id=? AND tool_name IS NOT NULL", Integer.class, session)).isZero();
            var done = journal.list(session).get(0);
            assertThat(done.status()).isEqualTo("SUCCEEDED");
            assertThat(done.nodes()).extracting(MultiAgentJournal.NodeView::status).containsExactly("SUCCESS", "SUCCESS", "SUCCESS");
            assertThat(attempts.get(1)).hasValue(1);
            assertThat(attempts.get(2)).hasValue(2);
            assertThat(attempts.get(3)).hasValue(1);
            verify(planner, times(1)).plan(anyString(), anyString(), anyList());
        } finally { release.countDown(); }
    }

    @Test
    void timeoutReturnsWithoutWaitingForWorkerAndNeverMakesItRetryable() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        WorkerAgent worker = worker("direct_reasoning_worker", call -> {
            while (release.getCount() > 0) {
                try { release.await(100, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
            }
            return trace(call, WorkerStatus.SUCCESS);
        });
        var planner = mock(MultiAgentPlanner.class);
        when(planner.plan(anyString(), anyString(), anyList())).thenReturn(plan(List.of(call(1, worker.name()))));
        var synth = mock(AgentAnswerSynthesizer.class);
        when(synth.synthesizeMultiAgentResult(anyString(), anyString(), anyList())).thenReturn("部分结果");
        orchestrator = new MultiAgentOrchestrator(planner, synth, List.of(worker), journal, 1);
        String session = UUID.randomUUID().toString();
        try {
            var future = CompletableFuture.supplyAsync(() -> orchestrator.run("上下文", "超时", session));
            var result = future.get(4, TimeUnit.SECONDS);
            assertThat(result.workerTraces().get(0).status()).isEqualTo(WorkerStatus.OUTCOME_UNKNOWN);
            var view = journal.list(session).get(0);
            assertThat(view.canRetry()).isFalse();
            release.countDown();
            assertThat(journal.list(session).get(0).nodes().get(0).status()).isEqualTo("OUTCOME_UNKNOWN");
        } finally { release.countDown(); }
    }

    @Test
    void expiredLeaseMarksRunningNodeUnknown() {
        String session = UUID.randomUUID().toString();
        try (var handle = journal.begin(session, plan(List.of(call(1, "direct_reasoning_worker"))), "上下文", "中断", null)) {
            handle.snapshot().nodes().put(1, new MultiAgentJournal.Node("RUNNING", null, 1));
            handle.checkpoint();
            jdbc.update("UPDATE t_multi_agent_run SET lease_until=DATE_SUB(CURRENT_TIMESTAMP(6),INTERVAL 1 SECOND) WHERE run_id=?", handle.id());
            var view = journal.list(session).get(0);
            assertThat(view.status()).isEqualTo("INTERRUPTED");
            assertThat(view.nodes().get(0).status()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(view.canRetry()).isFalse();
        }
    }

    @Test
    void onlyOneRequestCanClaimRetryAndToolFailuresAreNotRetryable() throws Exception {
        String session = UUID.randomUUID().toString();
        WorkerCall direct = call(1, "direct_reasoning_worker");
        WorkerCall tool = call(2, "plan_execute_worker");
        String id;
        try (var handle = journal.begin(session, plan(List.of(direct, tool)), "上下文", "并发", null)) {
            id = handle.id();
            handle.snapshot().nodes().put(1, new MultiAgentJournal.Node("FAILED", trace(direct, WorkerStatus.FAILED), 1));
            handle.snapshot().nodes().put(2, new MultiAgentJournal.Node("FAILED", trace(tool, WorkerStatus.FAILED), 1));
            handle.checkpoint();
            handle.finish("PARTIAL", null, "部分失败");
        }
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        List<Future<MultiAgentJournal.Handle>> attempts = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) attempts.add(threads.submit(() -> {
                start.await();
                try { return journal.claim(session, id); }
                catch (IllegalStateException e) { return null; }
            }));
            start.countDown();
            List<MultiAgentJournal.Handle> accepted = new ArrayList<>();
            for (var attempt : attempts) {
                MultiAgentJournal.Handle handle = attempt.get(5, TimeUnit.SECONDS);
                if (handle != null) accepted.add(handle);
            }
            assertThat(accepted).hasSize(1);
            try (var first = accepted.get(0)) {
            assertThat(first.snapshot().nodes().get(1).status()).isEqualTo("PENDING");
            assertThat(first.snapshot().nodes().get(2).status()).isEqualTo("FAILED");
            first.finish("PARTIAL", null, "测试结束");
            }
        } finally {
            start.countDown();
            threads.shutdownNow();
        }
    }

    private MultiAgentJournal.RunView waitUntil(String session, java.util.function.Predicate<MultiAgentJournal.RunView> condition) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < end) {
            var found = journal.list(session);
            if (!found.isEmpty() && condition.test(found.get(0))) return found.get(0);
            Thread.sleep(30);
        }
        throw new AssertionError("未等到节点检查点");
    }
    private static WorkerCall call(int id, String worker) { return new WorkerCall(id, worker, "节点" + id, "", List.of()); }
    private static WorkerPlan plan(List<WorkerCall> calls) { return new WorkerPlan("目标", calls, "原因", "覆盖"); }
    private static AgentWorkerTrace trace(WorkerCall call, WorkerStatus status) {
        String result = status == WorkerStatus.SUCCESS ? "节点结果" : "明确失败";
        return new AgentWorkerTrace(call.id(), call.workerName(), "测试", "", status, call.subTask(), call.sharedContext(),
                status == WorkerStatus.SUCCESS ? result : null, WorkerBrief.fromSummary(result, List.of(), status), List.of(),
                status == WorkerStatus.SUCCESS ? null : result, null, List.of());
    }
    private static WorkerAgent worker(String name, java.util.function.Function<WorkerCall, AgentWorkerTrace> execute) {
        return new WorkerAgent() {
            public String name() { return name; }
            public String role() { return "测试"; }
            public String capability() { return "测试"; }
            public AgentWorkerTrace execute(WorkerCall call, String context, String message) { return execute.apply(call); }
        };
    }
}
