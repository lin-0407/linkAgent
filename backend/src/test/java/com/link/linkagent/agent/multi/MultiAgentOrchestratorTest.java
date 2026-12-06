package com.link.linkagent.agent.multi;

import com.link.linkagent.agent.plan.AgentAnswerSynthesizer;
import com.link.linkagent.llm.LLMService;
import com.link.linkagent.prompt.service.PromptService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MultiAgentOrchestratorTest {

    @Test
    void unavailableJournalStopsBeforeCallingPlanner() {
        MultiAgentPlanner planner = mock(MultiAgentPlanner.class);
        MultiAgentJournal journal = mock(MultiAgentJournal.class);
        doThrow(new MultiAgentJournalException("检查点不可用")).when(journal).ensureAvailable();
        MultiAgentOrchestrator orchestrator = new MultiAgentOrchestrator(planner, mock(AgentAnswerSynthesizer.class),
                List.of(), journal, 1);
        try {
            assertThatThrownBy(() -> orchestrator.run("上下文", "请求", "session"))
                    .isInstanceOf(MultiAgentJournalException.class);
            verifyNoInteractions(planner);
        } finally { orchestrator.shutdown(); }
    }

    @Test
    void directWorkerDistinguishesEmptyResponseFromUnknownNetworkFailure() {
        LLMService llm = mock(LLMService.class);
        PromptService prompts = mock(PromptService.class);
        when(prompts.get(anyString())).thenReturn("系统提示");
        when(llm.chat(anyString(), anyString())).thenReturn("").thenThrow(new IllegalStateException("网络断开"));
        var worker = new DirectReasoningWorkerAgent(llm, prompts);
        var call = new WorkerCall(1, worker.name(), "推理", "", List.of());
        assertThat(worker.execute(call, "上下文", "请求").status()).isEqualTo(WorkerStatus.FAILED);
        assertThat(worker.execute(call, "上下文", "请求").status()).isEqualTo(WorkerStatus.OUTCOME_UNKNOWN);
    }

    @Test
    void shouldExecuteIndependentWorkersAndKeepTraceOrder() {
        MultiAgentPlanner planner = mock(MultiAgentPlanner.class);
        AgentAnswerSynthesizer synthesizer = mock(AgentAnswerSynthesizer.class);
        RecordingWorker worker = new RecordingWorker("worker_a", WorkerStatus.SUCCESS);
        when(planner.plan(anyString(), anyString(), anyList())).thenReturn(new WorkerPlan(
                "目标",
                List.of(
                        new WorkerCall(2, "worker_a", "子任务2", "", List.of()),
                        new WorkerCall(1, "worker_a", "子任务1", "", List.of())
                ),
                "并行执行独立 Worker",
                "覆盖用户诉求"
        ));
        when(synthesizer.synthesizeMultiAgentResult(anyString(), anyString(), anyList())).thenReturn("ok");

        MultiAgentOrchestrator orchestrator = new MultiAgentOrchestrator(planner, synthesizer, List.of(worker));

        var result = orchestrator.run("", "测试请求");

        assertThat(result.workerTraces())
                .extracting(AgentWorkerTrace::callId)
                .containsExactly(1, 2);
        assertThat(worker.executedCallIds()).containsExactlyInAnyOrder(1, 2);
    }

    @Test
    void shouldSkipWorkerWhenDependencyFailed() {
        MultiAgentPlanner planner = mock(MultiAgentPlanner.class);
        AgentAnswerSynthesizer synthesizer = mock(AgentAnswerSynthesizer.class);
        RecordingWorker worker = new RecordingWorker("worker_a", WorkerStatus.FAILED);
        when(planner.plan(anyString(), anyString(), anyList())).thenReturn(new WorkerPlan(
                "目标",
                List.of(
                        new WorkerCall(1, "worker_a", "失败子任务", "", List.of()),
                        new WorkerCall(2, "worker_a", "依赖失败子任务", "", List.of(1))
                ),
                "依赖失败时跳过后续 Worker",
                "覆盖用户诉求"
        ));
        when(synthesizer.synthesizeMultiAgentResult(anyString(), anyString(), anyList())).thenReturn("ok");

        MultiAgentOrchestrator orchestrator = new MultiAgentOrchestrator(planner, synthesizer, List.of(worker));

        var result = orchestrator.run("", "测试请求");

        assertThat(result.workerTraces())
                .extracting(AgentWorkerTrace::status)
                .containsExactly(WorkerStatus.FAILED, WorkerStatus.SKIPPED);
        assertThat(worker.executedCallIds()).containsExactly(1);
    }

    /**
     * 验证 dependsOn 不只是放行门禁，前置结论会被拼进下游 Worker 的 sharedContext。
     * 没有依赖的 1 号调用不应被改动；依赖 1 号的 2 号调用应拿到 1 号 brief 里的结论。
     */
    @Test
    void shouldInjectUpstreamConclusionIntoDependentWorkerContext() {
        MultiAgentPlanner planner = mock(MultiAgentPlanner.class);
        AgentAnswerSynthesizer synthesizer = mock(AgentAnswerSynthesizer.class);
        RecordingWorker worker = new RecordingWorker("worker_a", WorkerStatus.SUCCESS);
        when(planner.plan(anyString(), anyString(), anyList())).thenReturn(new WorkerPlan(
                "目标",
                List.of(
                        new WorkerCall(1, "worker_a", "先取证", "用户原话", List.of()),
                        new WorkerCall(2, "worker_a", "基于取证给建议", "另一条背景", List.of(1))
                ),
                "依赖承载数据流",
                "覆盖用户诉求"
        ));
        when(synthesizer.synthesizeMultiAgentResult(anyString(), anyString(), anyList())).thenReturn("ok");

        MultiAgentOrchestrator orchestrator = new MultiAgentOrchestrator(planner, synthesizer, List.of(worker));

        orchestrator.run("", "测试请求");

        assertThat(worker.receivedSharedContexts().get(1)).isEqualTo("用户原话");
        assertThat(worker.receivedSharedContexts().get(2))
                .startsWith("另一条背景")
                .contains("【前置 Worker 已完成的结论】")
                .contains("测试摘要");
    }

    private static class RecordingWorker implements WorkerAgent {

        private final String name;
        private final WorkerStatus status;
        private final List<Integer> executedCallIds = new CopyOnWriteArrayList<>();
        /** 记录每个调用实际收到的 sharedContext，用于验证前置结论是否被注入 */
        private final Map<Integer, String> receivedSharedContexts = new ConcurrentHashMap<>();

        private RecordingWorker(String name, WorkerStatus status) {
            this.name = name;
            this.status = status;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String role() {
            return "测试 Worker";
        }

        @Override
        public String capability() {
            return "用于验证多 Agent 调度。";
        }

        @Override
        public AgentWorkerTrace execute(WorkerCall call, String conversationContext, String userMessage) {
            executedCallIds.add(call.id());
            receivedSharedContexts.put(call.id(), call.sharedContext());
            return new AgentWorkerTrace(
                    call.id(),
                    name(),
                    role(),
                    capability(),
                    status,
                    call.subTask(),
                    call.sharedContext(),
                    status == WorkerStatus.SUCCESS ? "成功" : null,
                    WorkerBrief.fromSummary("测试摘要", List.of(), status),
                    List.of(),
                    status == WorkerStatus.SUCCESS ? null : "测试失败",
                    null,
                    List.of()
            );
        }

        private List<Integer> executedCallIds() {
            return executedCallIds;
        }

        private Map<Integer, String> receivedSharedContexts() {
            return receivedSharedContexts;
        }
    }
}
