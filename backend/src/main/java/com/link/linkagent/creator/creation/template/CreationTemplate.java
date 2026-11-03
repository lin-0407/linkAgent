package com.link.linkagent.creator.creation.template;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一幕代码动画的冻结版本。
 *
 * 为什么单独建记录而不是把结果写回故事板：故事板是「作者意图」，模板是「一次渲染产物」。
 * 两者混在一起，解绑与回退就没有干净的恢复点；分开存才能做到停用即恢复原场景。
 */
@Data
public class CreationTemplate {
    /** 七种状态；只有 ACCEPTED 与确认过的 WARNING / GENERATED 允许接入整片。 */
    public static final String GENERATING = "GENERATING";
    public static final String GENERATED = "GENERATED";
    public static final String ACCEPTED = "ACCEPTED";
    public static final String WARNING = "WARNING";
    public static final String FAILED = "FAILED";
    public static final String DISABLED = "DISABLED";
    /** 同一幕生成了多版，未被选中的合格版本降级保留：可追溯，但不能再被整片引用。 */
    public static final String SUPERSEDED = "SUPERSEDED";

    private String templateId;
    private String taskId;
    private String ownerId;
    private String storyboardId;
    private long storyboardRevision;
    private String sceneId;
    private String renderSpecHash;
    private String cacheKey;
    private String artifactSha256;
    private String kitHash;
    private String rendererVersion;
    private String styleId;
    private String status;
    private boolean confirmed;
    private String videoAssetId;
    private long durationMs;
    private int frameCount;
    private String html;
    private String originalSceneJson;
    private String checkJson;
    private String qualityJson;
    private String visionJson;
    private String failureCode;
    private String failureMessage;
    private int attempts;
    private long elapsedMs;
    /** 生成方式与用量：同一幕可能由固定循环或 Agent 产出，界面要能分辨，费用也要能按版本追溯。 */
    private String generationMode;
    private String agentRunId;
    private int agentRounds;
    private int promptTokens;
    private int completionTokens;
    private java.math.BigDecimal llmCostCny;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;

    /** 是否允许被整片使用：通过检查，或用户明确接受了警告。 */
    public boolean bindable() {
        if (ACCEPTED.equals(status)) return true;
        return confirmed && (WARNING.equals(status) || GENERATED.equals(status));
    }
}
