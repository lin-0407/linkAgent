package com.link.linkagent.creator.creation;

/**
 * 成片规模的技术边界，不是产品限制。
 *
 * <p>业务上不再限制视频时长：能否生成只由「本次费用估算是否超过任务剩余预算」决定。
 * 估算按幕数/秒数线性增长（见 {@code StoryboardPersistence.estimatedCalls} 与
 * {@code ExecutionPlanner.estimate}），所以长视频会自然撞上预算闸门。
 *
 * <p>下面这些上限只用来防止毫秒数、帧数、字幕条数溢出以及渲染器内存失控，
 * 默认 2 小时 / 2000 幕，正常创作不会触及。不要把它们当成业务规则再加回入口校验。
 */
public final class CreationLimits {
    /** 最短 1 秒：少于 1 帧无法构成可播放画面。 */
    public static final long MIN_DURATION_MS = 1000L;
    /** 2 小时：仅作数值防溢出保护，实际可生成多长由预算决定。 */
    public static final long MAX_DURATION_MS = 2L * 60 * 60 * 1000L;
    public static final int MAX_DURATION_SECONDS = (int) (MAX_DURATION_MS / 1000L);
    /** 单幕最短 1 秒、最长 12 秒，2 小时最多约 7200 幕；2000 幕留足余量。 */
    public static final int MAX_SCENES = 2000;
    public static final int MAX_CUES = 20000;

    private CreationLimits() {}

    public static boolean validDuration(long ms) {
        return ms >= MIN_DURATION_MS && ms <= MAX_DURATION_MS;
    }

    /** 按 fps 换算技术帧数上限；返回值仍远小于 int 上限。 */
    public static int maxFrames(int fps) {
        return fps * MAX_DURATION_SECONDS;
    }
}
