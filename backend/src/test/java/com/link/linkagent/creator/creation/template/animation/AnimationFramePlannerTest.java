package com.link.linkagent.creator.creation.template.animation;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 抽帧计划的时间必须是真实存在的帧，且重要事件不会被上限截掉。
 */
class AnimationFramePlannerTest {

    @Test
    void lastFrameIsIndexNotDuration() {
        // 6000ms / 30fps = 180 帧，合法帧号 0..179，最后一帧对应 5967ms。
        var frames = AnimationFramePlanner.plan(6000, 30, List.of(), List.of(), List.of(), true, 12);
        assertEquals(0, frames.get(0).index());
        assertEquals(179, frames.get(frames.size() - 1).index());
        assertEquals(5967, frames.get(frames.size() - 1).timeMs());
    }

    @Test
    void includesSentenceStartsAndVisualEvents() {
        var events = List.of(new AnimationFramePlanner.VisualEvent("evt-1", 0, 2200L, "#packet", "开始右移"));
        var frames = AnimationFramePlanner.plan(6000, 30, List.of(1200L, 2400L), events, List.of(), true, 12);
        var times = frames.stream().map(AnimationFramePlanner.Frame::timeMs).toList();
        assertTrue(times.contains(1200L));
        assertTrue(times.contains(2400L));
        assertTrue(times.contains(2200L));
    }

    @Test
    void explicitRequestWinsAndOutputIsOrdered() {
        var frames = AnimationFramePlanner.plan(4000, 30, List.of(1000L), List.of(), List.of(3000L, 500L), false, 12);
        assertEquals(List.of(500L, 3000L), frames.stream().map(AnimationFramePlanner.Frame::timeMs).toList());
    }

    @Test
    void capsFrameCountAndDedupesSameFrame() {
        var dense = List.of(0L, 100L, 200L, 300L, 400L, 500L, 600L, 700L, 800L, 900L, 1000L, 1100L, 1200L);
        var frames = AnimationFramePlanner.plan(6000, 30, dense, List.of(), List.of(), true, 12);
        assertEquals(12, frames.size());
        // 同一帧不会出现两次：1200ms 与 1233ms 在 30fps 下可能落到同一帧。
        long distinct = frames.stream().map(AnimationFramePlanner.Frame::index).distinct().count();
        assertEquals(frames.size(), distinct);
    }

    @Test
    void tooShortSceneYieldsNoFramesInsteadOfFakeOnes() {
        assertTrue(AnimationFramePlanner.plan(0, 30, List.of(), List.of(), List.of(), true, 12).isEmpty());
        assertEquals(0, AnimationFramePlanner.totalFrames(0, 30));
        assertEquals(180, AnimationFramePlanner.totalFrames(6000, 30));
    }
}
