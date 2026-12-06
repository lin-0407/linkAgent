package com.link.linkagent.creator.creation.template;

import com.link.linkagent.creator.creation.service.CreationRuntimeService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 回退固定循环只在「质量没达标」时成立。
 *
 * <p>预算耗尽属于授权问题：再跑一套循环就是同一笔任务预算里的第二次授权，
 * 覆盖掉刚刚生效的上限。取消同理。
 */
class SceneTemplateFallbackPolicyTest {

    private final SceneTemplateService service = mock(SceneTemplateService.class);
    private final SceneTemplateAgent agent = mock(SceneTemplateAgent.class);
    private final CreationRuntimeService runtime = mock(CreationRuntimeService.class);
    // 这里验证的是旧链路的回退策略：显式关掉整片动画引擎，让 Agent 与固定循环照原样运行。
    private final SceneTemplateGenerator generator =
            new SceneTemplateGenerator(service, agent, runtime, new TemplateProgressService(), null, true, true, false);

    @Test
    void budgetExhaustionStopsInsteadOfRunningTheFixedLoopAgain() throws Exception {
        when(agent.generate("task", "default", "board", "s1", true))
                .thenThrow(new SceneTemplateAgent.NoCandidate("模板 Agent 连续 3 轮没有产出可用版本（BUDGET_EXCEEDED）",
                        "BUDGET_EXCEEDED"));

        assertThatThrownBy(() -> generator.generate("task", "default", "board", "s1", true, "high"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("预算");
        verify(service, never()).generate(anyString(), anyString(), anyString(), anyString(), anyBoolean(), any());
    }

    @Test
    void qualityFailureStillFallsBackToTheFixedLoop() throws Exception {
        when(agent.generate("task", "default", "board", "s1", true))
                .thenThrow(new SceneTemplateAgent.NoCandidate("模板 Agent 连续 5 轮没有产出可用版本（FINISH）", "FINISH"));
        var expected = new SceneTemplateService.Result("s1", "t1", CreationTemplate.ACCEPTED, true, null, null,
                null, null, 0, 1, java.util.List.of(), false, java.util.List.of(), false, java.util.List.of(),
                null, false, "AGENT", 1, java.math.BigDecimal.ZERO);
        when(service.generate("task", "default", "board", "s1", true, "high")).thenReturn(expected);

        assertThat(generator.generate("task", "default", "board", "s1", true, "high")).isSameAs(expected);
        verify(service).generate("task", "default", "board", "s1", true, "high");
    }

    @Test
    void entryChecksTaskBudgetBeforePayingForAnything() throws Exception {
        org.mockito.Mockito.doThrow(new IllegalStateException("任务预算已用尽"))
                .when(runtime).requireTemplateBudget("task", "default");

        assertThatThrownBy(() -> generator.generate("task", "default", "board", "s1", false, "low"))
                .hasMessageContaining("预算已用尽");
        verify(agent, never()).generate(anyString(), anyString(), anyString(), anyString(), anyBoolean());
        verify(service, never()).generate(eq("task"), eq("default"), eq("board"), eq("s1"), anyBoolean(), any());
    }

    @Test
    void secondCallForTheSameSceneIsRejectedWhileTheFirstIsStillRunning() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var gate = new java.util.concurrent.CountDownLatch(1);
        when(agent.generate("task", "default", "board", "s1", true)).thenAnswer(call -> {
            entered.countDown();
            gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return null;
        });

        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var first = pool.submit(() -> generator.generate("task", "default", "board", "s1", true, "high"));
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            // 模型调用发生在第一版渲染之前，那段时间没有 GENERATING 行：这里必须挡住第二次点击。
            assertThatThrownBy(() -> generator.generate("task", "default", "board", "s1", true, "high"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("正在生成");
            gate.countDown();
            assertThat(first.get(5, java.util.concurrent.TimeUnit.SECONDS)).isNull();
            // 结束后槽位必须释放，否则这一幕再也生成不了。
            assertThat(generator.generate("task", "default", "board", "s1", false, "high")).isNull();
        } finally {
            pool.shutdownNow();
        }
    }
}
