package com.link.linkagent.creator.creation.storyboard.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 预留调用数必须按「单幕最长 8 秒」估真实幕数，否则长视频刚够一次过，
 * 任何一幕要重写就撞上限、整单失败（150 秒实测 19 幕、20 次调用）。
 */
class StoryboardCallBudgetTest {

    @Test
    void oneHundredFiftySecondsCoversOneRewritePerScene() {
        // 150000 / 8000 = 18.75 → 19 幕；19 × 2 + 4 = 42。
        assertThat(StoryboardPersistence.estimatedCalls(150_000, 50, true)).isEqualTo(42);
    }

    @Test
    void shortVideoDoesNotReserveForLongOne() {
        // 30 秒 → 4 幕 → 12 次，不该因为长视频的上限把短视频也占满。
        assertThat(StoryboardPersistence.estimatedCalls(30_000, 50, true)).isEqualTo(12);
        assertThat(StoryboardPersistence.estimatedCalls(67_733, 50, true)).isEqualTo(22);
    }

    @Test
    void threeMinuteVideoCoversOneRewritePerScene() {
        // 180 秒 → 23 幕；23 × 2 + 4 = 50。
        assertThat(StoryboardPersistence.estimatedCalls(180_000, 50, true)).isEqualTo(50);
        // 不再封顶：10 分钟 → 75 幕 → 154 次，估算随时长增长，预算闸门才有效。
        assertThat(StoryboardPersistence.estimatedCalls(600_000, 200, true)).isEqualTo(154);
        // 2 小时 → 900 幕 → 1804 次；长视频的费用估算必须显著高于短视频。
        assertThat(StoryboardPersistence.estimatedCalls(7_200_000, 10_000, true)).isEqualTo(1804);
    }

    @Test
    void disabledAgentReservesSingleCall() {
        assertThat(StoryboardPersistence.estimatedCalls(150_000, 50, false)).isEqualTo(1);
    }

    @Test
    void minimumReserveStillCoversOutlineAndOneScene() {
        assertThat(StoryboardPersistence.estimatedCalls(1_000, 50, true)).isEqualTo(10);
        assertThat(StoryboardPersistence.estimatedCalls(1_000, 2, true)).isEqualTo(4);
    }
}
