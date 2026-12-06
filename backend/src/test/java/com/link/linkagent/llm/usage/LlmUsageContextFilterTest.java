package com.link.linkagent.llm.usage;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LlmUsageContextFilterTest {

    @Test
    void shouldExtractTaskIdFromCreatorTaskPath() {
        assertThat(LlmUsageContextFilter.extractTaskId("/api/creator/tasks/2f01d06f-d5b5-4fe0-8307-2520d995b2c6/workflow/sessions"))
                .isEqualTo("2f01d06f-d5b5-4fe0-8307-2520d995b2c6");
        assertThat(LlmUsageContextFilter.extractTaskId("/api/creator/tasks/abc")).isEqualTo("abc");
    }

    @Test
    void shouldNotTreatOtherPathsAsTask() {
        assertThat(LlmUsageContextFilter.extractTaskId("/api/agent/chat")).isNull();
        assertThat(LlmUsageContextFilter.extractTaskId("/api/creator/tasks")).isNull();
        assertThat(LlmUsageContextFilter.extractTaskId(null)).isNull();
    }
}
