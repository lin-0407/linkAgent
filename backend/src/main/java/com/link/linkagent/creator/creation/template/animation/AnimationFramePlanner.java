package com.link.linkagent.creator.creation.template.animation;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 抽帧计划：按「事件与旁白」取样，不按 20/50/80% 平均取。
 *
 * <p>为什么必须卡帧号：渲染器按 fps 量化时长，最后一个合法帧是 totalFrames-1，
 * 把 durationMs 的精确终点当最后一帧会取到不存在的画面，审片会看到黑帧并误判。
 *
 * <p>优先级从高到低：显式请求的时刻、首尾边界、视觉事件、句子起点、动作中点。
 * 去重后按时间顺序返回；超过上限时按优先级取舍，而不是把主要事件全部截掉。
 */
public final class AnimationFramePlanner {
    private AnimationFramePlanner() { }

    /** 视觉事件：作者声明的「这一刻应该发生什么」，可校验但不是质量证据。 */
    public record VisualEvent(String id, Integer sentenceIndex, Long timeMs, String targetSelector,
            String expectedChange) { }

    public record Frame(int index, long timeMs) { }

    public static List<Frame> plan(long durationMs, int fps, List<Long> sentenceStarts, List<VisualEvent> events,
            List<Long> requested, boolean includeBoundary, int maxFrames) {
        int total = totalFrames(durationMs, fps);
        if (total < 1) return List.of();
        int limit = Math.max(1, Math.min(12, maxFrames));
        List<Long> priority = new ArrayList<>();
        boolean explicit = false;
        if (requested != null) {
            for (Long time : requested) {
                if (time != null) {
                    priority.add(time);
                    explicit = true;
                }
            }
        }
        if (includeBoundary) {
            priority.add(0L);
            priority.add(indexToMs(total - 1, fps));
        }
        // 显式请求的时刻就是调用方要的样本（例如接缝检查只看首尾）：不再混入默认采样点。
        if (explicit) return ordered(priority, limit, durationMs, fps, total);
        if (events != null) {
            for (VisualEvent event : events) {
                if (event == null || event.timeMs() == null) continue;
                priority.add(event.timeMs());
            }
        }
        if (sentenceStarts != null) for (Long time : sentenceStarts) if (time != null) priority.add(time);
        // 动作中点：在相邻事件之间补一帧，避免只看到「开始」和「结束」两个状态。
        List<Long> marks = new ArrayList<>(priority);
        for (int index = 1; index < marks.size(); index++) {
            long gap = marks.get(index) - marks.get(index - 1);
            if (gap > 1200) priority.add(marks.get(index - 1) + gap / 2);
        }
        if (priority.isEmpty()) {
            priority.add(0L);
            priority.add(durationMs / 2);
            priority.add(indexToMs(total - 1, fps));
        }
        return ordered(priority, limit, durationMs, fps, total);
    }

    /** 去重、按优先级取前 N 个、再按时间排序；同一帧不会重复出现。 */
    private static List<Frame> ordered(List<Long> priority, int limit, long durationMs, int fps, int total) {
        LinkedHashSet<Integer> chosen = new LinkedHashSet<>();
        for (Long time : priority) {
            if (chosen.size() >= limit) break;
            chosen.add(frameIndex(time, durationMs, fps, total));
        }
        List<Frame> frames = new ArrayList<>();
        for (int index : chosen) frames.add(new Frame(index, indexToMs(index, fps)));
        frames.sort((left, right) -> Integer.compare(left.index(), right.index()));
        return frames;
    }

    /** 帧数按四舍五入与渲染器一致：少一帧都不能进整片。 */
    public static int totalFrames(long durationMs, int fps) {
        if (durationMs <= 0 || fps <= 0) return 0;
        return (int) Math.round(durationMs * (double) fps / 1000.0);
    }

    public static long indexToMs(int index, int fps) {
        return Math.round(index * 1000.0 / Math.max(1, fps));
    }

    static int frameIndex(long timeMs, long durationMs, int fps, int totalFrames) {
        long clamped = Math.max(0, Math.min(timeMs, durationMs));
        int index = (int) Math.round(clamped * fps / 1000.0);
        return Math.max(0, Math.min(totalFrames - 1, index));
    }
}
