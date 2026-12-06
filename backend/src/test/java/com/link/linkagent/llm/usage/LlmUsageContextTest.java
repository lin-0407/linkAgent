package com.link.linkagent.llm.usage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 上下文继承规则的回归测试。
 * <p>
 * 这几条规则直接决定统计表里 task/session/stage 是否有值，改错不会报错、只会让数据静默变空，
 * 所以用测试把「谁覆盖谁」钉死。
 */
class LlmUsageContextTest {

    @AfterEach
    void clearThreadLocal() {
        LlmUsageContext.restore(null).close();
    }

    @Test
    void openRequestShouldSeedTaskAndIds() {
        try (var ignored = LlmUsageContext.openRequest("task-1", "trace-1", "request-1")) {
            LlmUsageContext context = LlmUsageContext.current();
            assertThat(context.taskId()).isEqualTo("task-1");
            assertThat(context.traceId()).isEqualTo("trace-1");
            assertThat(context.requestId()).isEqualTo("request-1");
            assertThat(context.scene()).isNull();
        }
        assertThat(LlmUsageContext.current()).isNull();
    }

    @Test
    void sceneShouldInheritTaskAndIdsFromRequest() {
        try (var request = LlmUsageContext.openRequest("task-2", null, null);
             var scene = LlmUsageContext.scene("Agent 对话")) {
            LlmUsageContext seeded = LlmUsageContext.current();
            assertThat(seeded.taskId()).isEqualTo("task-2");
            assertThat(seeded.traceId()).isNotBlank();
            assertThat(seeded.requestId()).isNotBlank();
            assertThat(seeded.scene()).isEqualTo("Agent 对话");
        }
    }

    @Test
    void openShouldInheritTaskWhenCallerPassesNull() {
        try (var request = LlmUsageContext.openRequest("task-3", "trace-3", "request-3");
             var inner = LlmUsageContext.open(null, "工具结果压缩")) {
            LlmUsageContext context = LlmUsageContext.current();
            assertThat(context.taskId()).isEqualTo("task-3");
            assertThat(context.traceId()).isEqualTo("trace-3");
            assertThat(context.requestId()).isEqualTo("request-3");
            assertThat(context.scene()).isEqualTo("工具结果压缩");
        }
    }

    @Test
    void openShouldKeepExplicitTask() {
        try (var request = LlmUsageContext.openRequest("task-4", null, null);
             var inner = LlmUsageContext.open("task-5", "评测回答")) {
            assertThat(LlmUsageContext.current().taskId()).isEqualTo("task-5");
        }
    }

    @Test
    void openWorkflowStepShouldKeepStepFieldsForNestedOpen() {
        try (var request = LlmUsageContext.openRequest("task-6", "trace-6", "request-6");
             var step = LlmUsageContext.openWorkflowStep(
                     "task-6", "session-1", "step-1", "对齐创作想法", "PRE_PUBLISH", "创作想法对齐");
             var nested = LlmUsageContext.open("task-6", "发布前优化 LLM 回退")) {
            LlmUsageContext context = LlmUsageContext.current();
            assertThat(context.workflowSessionId()).isEqualTo("session-1");
            assertThat(context.workflowStepId()).isEqualTo("step-1");
            assertThat(context.workflowStage()).isEqualTo("PRE_PUBLISH");
            // 步骤内的嵌套调用沿用步骤场景，避免同一步骤被拆成多个 scene 统计。
            assertThat(context.scene()).isEqualTo("创作想法对齐");
        }
    }

    @Test
    void openWorkflowStepShouldInheritMissingStageAndIds() {
        try (var request = LlmUsageContext.openRequest("task-7", "trace-7", "request-7");
             var step = LlmUsageContext.openWorkflowStep(
                     "task-7", null, "step-2", "独立步骤", null, "故事板准备")) {
            LlmUsageContext context = LlmUsageContext.current();
            assertThat(context.taskId()).isEqualTo("task-7");
            assertThat(context.traceId()).isEqualTo("trace-7");
            assertThat(context.workflowStepId()).isEqualTo("step-2");
            assertThat(context.workflowStage()).isNull();
        }
    }

    @Test
    void scopeCloseShouldRestorePreviousContext() {
        try (var request = LlmUsageContext.openRequest("task-8", "trace-8", "request-8")) {
            try (var compressed = LlmUsageContext.scene("工具结果压缩")) {
                assertThat(LlmUsageContext.current().scene()).isEqualTo("工具结果压缩");
            }
            assertThat(LlmUsageContext.current().scene()).isNull();
            assertThat(LlmUsageContext.current().taskId()).isEqualTo("task-8");
        }
    }

    @Test
    void sceneShouldWorkWithoutRequestContext() {
        try (var scene = LlmUsageContext.scene("知识库案例向量索引")) {
            LlmUsageContext context = LlmUsageContext.current();
            assertThat(context.scene()).isEqualTo("知识库案例向量索引");
            assertThat(context.taskId()).isNull();
            assertThat(context.traceId()).isNotBlank();
        }
    }
}
