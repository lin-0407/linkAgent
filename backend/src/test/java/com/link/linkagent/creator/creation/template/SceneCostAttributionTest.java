package com.link.linkagent.creator.creation.template;

import com.link.linkagent.creator.creation.agent.CreationAgentModels.SceneUsage;
import com.link.linkagent.creator.creation.agent.CreationAgentRunMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 按幕费用要覆盖「花了钱但一块画面都没产出来」的失败运行。 */
class SceneCostAttributionTest {

    private final SceneTemplateService templates = mock(SceneTemplateService.class);
    private final SceneTemplateGenerator generator = mock(SceneTemplateGenerator.class);
    private final TemplateRegistry registry = mock(TemplateRegistry.class);
    private final CreationAgentRunMapper usage = mock(CreationAgentRunMapper.class);
    private final SceneRerenderService service =
            new SceneRerenderService(templates, generator, registry, usage, new TemplateProgressService());

    @Test
    void failedRunWithoutAnyVersionStillShowsUpAsSceneCost() {
        when(usage.templateUsage(anyString(), anyString(), anyString())).thenReturn(List.of());
        // 一次 RENDER 都没成功：没有模板行，只有运行步骤。
        when(usage.agentUsage("task", "default", "board")).thenReturn(List.of(
                new SceneUsage("s1", 3, 1200, 400, new BigDecimal("0.018000"), 900)));

        var costs = service.costs("task", "default", "board");

        assertThat(costs).hasSize(1);
        assertThat(costs.getFirst().sceneId()).isEqualTo("s1");
        assertThat(costs.getFirst().versions()).isZero();
        assertThat(costs.getFirst().costCny()).isEqualByComparingTo("0.018");
    }

    @Test
    void versionsAndRunCostOfTheSameSceneAreAddedWithoutDoubleCounting() {
        when(usage.templateUsage("task", "default", "board")).thenReturn(List.of(
                new SceneUsage("s1", 1, 500, 100, new BigDecimal("0.010000"), 3000)));
        when(usage.agentUsage("task", "default", "board")).thenReturn(List.of(
                new SceneUsage("s1", 2, 700, 200, new BigDecimal("0.012000"), 900)));

        var costs = service.costs("task", "default", "board");

        assertThat(costs).hasSize(1);
        // 版本数只数模板行；token 与费用两边相加；耗时只取模板行（已是整轮墙钟）。
        assertThat(costs.getFirst().versions()).isEqualTo(1);
        assertThat(costs.getFirst().promptTokens()).isEqualTo(1200);
        assertThat(costs.getFirst().completionTokens()).isEqualTo(300);
        assertThat(costs.getFirst().costCny()).isEqualByComparingTo("0.022");
        assertThat(costs.getFirst().elapsedMs()).isEqualTo(3000);
    }
}
