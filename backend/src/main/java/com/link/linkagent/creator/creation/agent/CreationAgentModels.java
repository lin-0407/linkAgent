package com.link.linkagent.creator.creation.agent;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 创作 Agent 的公共模型：预算、用量、运行与步骤。
 *
 * <p>这些类型只描述「花了多少、走到哪一步」，不携带提示词原文。
 * 日志是给复盘和续跑用的，不应该成为第二份可能泄露用户材料的副本。
 */
public final class CreationAgentModels {
    private CreationAgentModels() { }

    /** 运行类型。同一个业务对象只有一条运行记录，重跑会原地续跑而不是新开一份账。 */
    public static final class Subject {
        public static final String TEMPLATE = "TEMPLATE";
        public static final String STORYBOARD = "STORYBOARD";
        public static final String SCENE_RERENDER = "SCENE_RERENDER";
        private Subject() { }
    }

    public static final class Status {
        public static final String RUNNING = "RUNNING";
        public static final String COMPLETED = "COMPLETED";
        public static final String BUDGET_EXCEEDED = "BUDGET_EXCEEDED";
        public static final String FAILED = "FAILED";
        public static final String CANCELLED = "CANCELLED";
        private Status() { }
    }

    public static final class Action {
        public static final String READ_CONTRACT = "READ_CONTRACT";
        public static final String RENDER = "RENDER";
        public static final String READ_BRIEF = "READ_BRIEF";
        public static final String WRITE_SCENE = "WRITE_SCENE";
        public static final String CHECK = "CHECK";
        public static final String RERENDER = "RERENDER";
        public static final String FINISH = "FINISH";
        public static final String STOP = "STOP";
        private Action() { }
    }

    /**
     * 一次运行的硬上限。
     *
     * <p>四个维度都要卡：轮次防死循环，token 与费用防成本失控，墙钟防模型长时间不返回。
     * 任一维度耗尽都必须带着「已有合格产物」退出，而不是把最后一版当结果。
     */
    public record Budget(int maxRounds, int maxTokens, BigDecimal maxCostCny, long maxWallMillis) {
        public Budget {
            if (maxRounds < 1) throw new IllegalArgumentException("Agent 至少允许一轮");
            if (maxTokens < 1) throw new IllegalArgumentException("Agent token 上限必须为正");
            if (maxCostCny == null || maxCostCny.signum() < 0) throw new IllegalArgumentException("Agent 费用上限不能为负");
            if (maxWallMillis < 1000) throw new IllegalArgumentException("Agent 墙钟上限至少一秒");
        }
    }

    /** 一次模型调用的真实用量；供应商没返回时 token 为 null，费用按未知处理而不是当零。 */
    public record Usage(Integer promptTokens, Integer completionTokens, BigDecimal costCny, long elapsedMs) {
        public static Usage zero() { return new Usage(0, 0, BigDecimal.ZERO, 0); }
        public int tokens() { return (promptTokens == null ? 0 : promptTokens) + (completionTokens == null ? 0 : completionTokens); }
        public boolean known() { return promptTokens != null && completionTokens != null && costCny != null; }
    }

    public record Run(String runId, String taskId, String ownerId, String subjectType, String subjectId,
            String sceneId, String status, String mode, int roundCount, int promptTokens, int completionTokens,
            BigDecimal costCny, String budgetJson, String stateJson, String stopReason,
            LocalDateTime createTime, LocalDateTime updateTime) {
        public boolean terminal() {
            return !Status.RUNNING.equals(status);
        }
    }

    public record Step(long stepNo, String runId, String taskId, String ownerId, String subjectType, String subjectId,
            String sceneId, int roundNo, String action, String status, String summary, String detailJson,
            int promptTokens, int completionTokens, BigDecimal costCny, long elapsedMs, LocalDateTime createTime) { }

    /** 单幕累计用量：P2-2 的「费用按幕记」直接读这里，不再另建一份账。 */
    public record SceneUsage(String sceneId, int versions, int promptTokens, int completionTokens,
            BigDecimal costCny, long elapsedMs) { }
}
