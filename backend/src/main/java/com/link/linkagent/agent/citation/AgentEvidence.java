package com.link.linkagent.agent.citation;

import com.link.linkagent.common.util.TextUtil;

/**
 * Agent 可引用的最小证据单元。
 * <p>
 * 每条最终回答里的事实性句子都应该能追到这里，而不是追到一整段不可定位的 Worker 原文。
 * <p>
 * <b>content 与 quote 是两个粒度，不是两个副本：</b>
 * <ul>
 *   <li>{@code content}——证据原文（截到 {@value #CONTENT_PREVIEW_LENGTH} 字），
 *       给 {@link com.link.linkagent.agent.plan.AgentAnswerAuditor} 用。审查器要判断回答有没有
 *       缩窄、扩展或漏掉限制条件，必须看到摘录之外的上下文。</li>
 *   <li>{@code quote}——给 Synthesizer 的摘录（截到 {@value #QUOTE_PREVIEW_LENGTH} 字），
 *       只用于写答案时的最小事实锚点，避免证据池把提示词撑爆。</li>
 * </ul>
 * 同源传参（例如工具 observation 既是原文也是唯一可摘录内容）是允许的，
 * 但任何新增消费方都必须先声明自己读的是哪一层，避免又退化成只读 quote。
 *
 * @param confidence 置信度，由 {@link EvidenceConfidence} 按可观察信号估算，不是来源类型的常量
 */
public record AgentEvidence(
        String evidenceId,
        EvidenceSourceType sourceType,
        String sourceRef,
        String content,
        String quote,
        Double confidence
) {

    /** 审查器可见的原文上限。 */
    static final int CONTENT_PREVIEW_LENGTH = 700;

    /** Synthesizer 可见的摘录上限。 */
    private static final int QUOTE_PREVIEW_LENGTH = 300;

    public AgentEvidence {
        evidenceId = TextUtil.trimToDefault(evidenceId, "UNKNOWN-EVIDENCE");
        sourceType = sourceType == null ? EvidenceSourceType.SYSTEM_LIMITATION : sourceType;
        sourceRef = TextUtil.trimToDefault(sourceRef, "未说明来源位置");
        content = TextUtil.preview(content, CONTENT_PREVIEW_LENGTH, "无可用证据内容");
        quote = TextUtil.preview(quote, QUOTE_PREVIEW_LENGTH, content);
        confidence = confidence == null ? EvidenceConfidence.UNKNOWN
                : Math.max(0D, Math.min(1D, confidence));
    }

    /**
     * 从 Plan 步骤的成功观察构造证据。
     * <p>
     * 工具返回的 observation 既是原文也是唯一可摘录内容，因此 content 与 quote 同源传入，
     * 由紧凑构造器按各自上限截断成两个粒度。置信度按工具类别与平台业务信号估算
     * （见 {@link EvidenceConfidence}），不再对同一来源类型返回固定值。
     */
    public static AgentEvidence fromPlanStep(int stepId, String action, String observation) {
        String evidenceId = "P" + stepId + "-E1";
        return new AgentEvidence(
                evidenceId,
                EvidenceSourceType.TOOL_OBSERVATION,
                "plan.step." + stepId + ":" + TextUtil.trimToDefault(action, "unknown_tool"),
                observation,
                observation,
                EvidenceConfidence.forToolObservation(action, observation)
        );
    }

    /** 从 Worker 内部 Plan 步骤的观察构造证据，规则与 {@link #fromPlanStep} 一致，仅 ID/来源前缀不同。 */
    public static AgentEvidence fromWorkerPlanStep(int callId, int stepId, String action, String observation) {
        String evidenceId = "W" + callId + "-P" + stepId + "-E1";
        return new AgentEvidence(
                evidenceId,
                EvidenceSourceType.TOOL_OBSERVATION,
                "worker." + callId + ".plan.step." + stepId + ":" + TextUtil.trimToDefault(action, "unknown_tool"),
                observation,
                observation,
                EvidenceConfidence.forToolObservation(action, observation)
        );
    }

    /**
     * 从 Worker 摘要构造推理证据。
     * <p>
     * Worker 摘要属于模型推断，置信度基准低于任何工具观察，并按摘要长度和不确定措辞下调。
     */
    public static AgentEvidence fromWorkerSummary(int callId, String workerName, String summary) {
        String evidenceId = "W" + callId + "-S1";
        return new AgentEvidence(
                evidenceId,
                EvidenceSourceType.WORKER_REASONING,
                "worker." + callId + ":" + TextUtil.trimToDefault(workerName, "unknown_worker"),
                summary,
                summary,
                EvidenceConfidence.forWorkerReasoning(summary)
        );
    }
}
