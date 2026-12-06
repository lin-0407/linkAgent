package com.link.linkagent.creator.creation.template.animation;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * 整片动画链路的全部硬上限。
 *
 * <p>集中在一处的原因：这条链路同时受「单次输出上限、每幕调用槽、每幕累计 token、费用、墙钟」
 * 五类约束，散落在各个类里就没法回答「这一幕为什么停下」。默认值是验收起点，不是实测最优值。
 *
 * <p>与原 {@code creator.template.agent.max-tokens} 的区别：旧值表示「累计输入加输出」，
 * 新链路用它作为每幕累计 token 的缺省继承值，并明确统计本幕所有物理调用（含命中缓存与视觉审片）。
 */
@Component
@ConfigurationProperties(prefix = "creator.template.animation")
public class AnimationProperties {
    /** 新链路总开关。关闭时退回旧的单幕 Agent / 固定循环，便于对照与回滚。 */
    private boolean enabled = true;
    /** 单次作者调用输出上限：首版 24576，够写一幕完整 HTML 且留出收尾余量。 */
    private int authorMaxTokens = 24576;
    /** 第一次修复的输出上限：只需要局部补丁，给太多会诱导整段重写。 */
    private int firstRepairMaxTokens = 12288;
    /** 最后一次修复 / 受控整篇恢复的上限。 */
    private int finalRepairMaxTokens = 32768;
    /** 资源决策与诊断这类轻量调用的上限。 */
    private int decisionMaxTokens = 2048;
    /** 视觉审片与接缝审片的输出上限；首版固定非思考。 */
    private int visionMaxTokens = 2048;
    /** 每幕资源决策调用最多几次，达到上限就带着已有上下文进入写作。 */
    private int resourceSlots = 4;
    /** 每幕作者调用槽：首次写作 1 次。 */
    private int authorSlots = 1;
    /** 每幕修复槽：默认 2（一次常规补丁 + 一次可整篇恢复的末槽）。 */
    private int repairSlots = 2;
    /** 每幕最多预览几次，避免靠反复抽帧碰运气。 */
    private int previewCallsPerScene = 3;
    /** 单次预览最多几帧。 */
    private int maxPreviewFrames = 12;
    /** 单次审片最多送几帧；超过就按事件重要性降采样，而不是偷偷超支。 */
    private int maxVisionFrames = 8;
    /** 动画上下文上限：还必须同时满足模型窗口与全局 guard，取最小值。 */
    private int maxInputTokens = 131072;
    /** 每幕累计 token 上限；原 max-tokens 缺省由调用方继承。 */
    private int maxTotalTokensPerScene = 256000;
    /** 每幕费用上限，受任务余额与本次运行授权进一步收紧。 */
    private BigDecimal maxCostCny = new BigDecimal("2.00");
    /** 每幕墙钟上限，沿用现有部署值。 */
    private long maxWallSeconds = 1800;
    /** 单次模型请求超时；受本幕剩余墙钟再收紧。 */
    private long modelTimeoutSeconds = 300;
    /** 连接超时。 */
    private long connectTimeoutSeconds = 10;
    /** 单次写入 HTML 的字节上限。 */
    private int maxHtmlBytes = 256 * 1024;
    /** 单次补丁最多几段替换。 */
    private int maxPatchEdits = 12;
    /** 单次补丁替换的总体积上限（按字符计，与字节上限分开是为了便于给出可读原因）。 */
    private int maxPatchChars = 64 * 1024;
    /** 播放器缓存命中的输入单价（每百万 token，美元），用于结算时区分 hit/miss。 */
    private BigDecimal cacheHitUsdPerMillionTokens = new BigDecimal("0.05");
    /** 输出单价（每百万 token，美元）。与 CreationBillingProperties 的缺省口径保持一致。 */
    private BigDecimal outputUsdPerMillionTokens = new BigDecimal("0.80");
    /** 输入单价（每百万 token，美元），预留按全部未命中计。 */
    private BigDecimal inputUsdPerMillionTokens = new BigDecimal("0.20");
    /** 默认思考策略：AUTO 表示 low 起步、必要时升 high。 */
    private String defaultEffortPolicy = "AUTO";
    /** Worker 数量：首版 1，同一时刻只跑一个动画运行，避免抢渲染进程。 */
    private int workerThreads = 1;
    /** 恢复扫描间隔。 */
    private long scanIntervalMs = 3000;
    /** 会话写入权租约秒数。 */
    private long leaseSeconds = 60;
    /** 心跳秒数，必须短于租约。 */
    private long heartbeatSeconds = 15;
    /** 兼容入口最多等待多久再返回 202。 */
    private long compatWaitSeconds = 25;
    /** 资源包版本；部署升级不覆盖已有会话的固定版本。 */
    private String bundleVersion = "2026-11-11.1";

    @PostConstruct
    public void validate() {
        positive("authorMaxTokens", authorMaxTokens);
        positive("firstRepairMaxTokens", firstRepairMaxTokens);
        positive("finalRepairMaxTokens", finalRepairMaxTokens);
        positive("decisionMaxTokens", decisionMaxTokens);
        positive("visionMaxTokens", visionMaxTokens);
        positive("resourceSlots", resourceSlots);
        positive("authorSlots", authorSlots);
        positive("repairSlots", repairSlots);
        positive("previewCallsPerScene", previewCallsPerScene);
        positive("maxPreviewFrames", maxPreviewFrames);
        positive("maxVisionFrames", maxVisionFrames);
        positive("maxInputTokens", maxInputTokens);
        positive("maxTotalTokensPerScene", maxTotalTokensPerScene);
        positive("maxHtmlBytes", maxHtmlBytes);
        positive("maxPatchEdits", maxPatchEdits);
        positive("maxPatchChars", maxPatchChars);
        positive("workerThreads", workerThreads);
        positive("scanIntervalMs", scanIntervalMs);
        positive("leaseSeconds", leaseSeconds);
        positive("heartbeatSeconds", heartbeatSeconds);
        if (heartbeatSeconds >= leaseSeconds)
            throw new IllegalStateException("creator.template.animation.heartbeat-seconds 必须小于 lease-seconds");
        if (maxCostCny == null || maxCostCny.signum() <= 0)
            throw new IllegalStateException("creator.template.animation.max-cost-cny 必须为正数");
        if (maxWallSeconds < 1) throw new IllegalStateException("creator.template.animation.max-wall-seconds 必须为正数");
        if (modelTimeoutSeconds < 1) throw new IllegalStateException("模型超时必须为正数");
        // 配置写成 0 不能静默代表「无限制」：这里直接拒绝启动，避免上限形同虚设。
        if (!java.util.Set.of("AUTO", "FIXED_LOW", "FIXED_HIGH", "FIXED_MAX").contains(defaultEffortPolicy))
            throw new IllegalStateException("creator.template.animation.default-effort-policy 只能是 AUTO / FIXED_LOW / FIXED_HIGH / FIXED_MAX");
    }

    private static void positive(String name, long value) {
        if (value < 1) throw new IllegalStateException("creator.template.animation." + name + " 必须为正数");
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getAuthorMaxTokens() { return authorMaxTokens; }
    public void setAuthorMaxTokens(int value) { this.authorMaxTokens = value; }
    public int getFirstRepairMaxTokens() { return firstRepairMaxTokens; }
    public void setFirstRepairMaxTokens(int value) { this.firstRepairMaxTokens = value; }
    public int getFinalRepairMaxTokens() { return finalRepairMaxTokens; }
    public void setFinalRepairMaxTokens(int value) { this.finalRepairMaxTokens = value; }
    public int getDecisionMaxTokens() { return decisionMaxTokens; }
    public void setDecisionMaxTokens(int value) { this.decisionMaxTokens = value; }
    public int getVisionMaxTokens() { return visionMaxTokens; }
    public void setVisionMaxTokens(int value) { this.visionMaxTokens = value; }
    public int getResourceSlots() { return resourceSlots; }
    public void setResourceSlots(int value) { this.resourceSlots = value; }
    public int getAuthorSlots() { return authorSlots; }
    public void setAuthorSlots(int value) { this.authorSlots = value; }
    public int getRepairSlots() { return repairSlots; }
    public void setRepairSlots(int value) { this.repairSlots = value; }
    public int getPreviewCallsPerScene() { return previewCallsPerScene; }
    public void setPreviewCallsPerScene(int value) { this.previewCallsPerScene = value; }
    public int getMaxPreviewFrames() { return maxPreviewFrames; }
    public void setMaxPreviewFrames(int value) { this.maxPreviewFrames = value; }
    public int getMaxVisionFrames() { return maxVisionFrames; }
    public void setMaxVisionFrames(int value) { this.maxVisionFrames = value; }
    public int getMaxInputTokens() { return maxInputTokens; }
    public void setMaxInputTokens(int value) { this.maxInputTokens = value; }
    public int getMaxTotalTokensPerScene() { return maxTotalTokensPerScene; }
    public void setMaxTotalTokensPerScene(int value) { this.maxTotalTokensPerScene = value; }
    public BigDecimal getMaxCostCny() { return maxCostCny; }
    public void setMaxCostCny(BigDecimal value) { this.maxCostCny = value; }
    public long getMaxWallSeconds() { return maxWallSeconds; }
    public void setMaxWallSeconds(long value) { this.maxWallSeconds = value; }
    public long getModelTimeoutSeconds() { return modelTimeoutSeconds; }
    public void setModelTimeoutSeconds(long value) { this.modelTimeoutSeconds = value; }
    public long getConnectTimeoutSeconds() { return connectTimeoutSeconds; }
    public void setConnectTimeoutSeconds(long value) { this.connectTimeoutSeconds = value; }
    public int getMaxHtmlBytes() { return maxHtmlBytes; }
    public void setMaxHtmlBytes(int value) { this.maxHtmlBytes = value; }
    public int getMaxPatchEdits() { return maxPatchEdits; }
    public void setMaxPatchEdits(int value) { this.maxPatchEdits = value; }
    public int getMaxPatchChars() { return maxPatchChars; }
    public void setMaxPatchChars(int value) { this.maxPatchChars = value; }
    public BigDecimal getCacheHitUsdPerMillionTokens() { return cacheHitUsdPerMillionTokens; }
    public void setCacheHitUsdPerMillionTokens(BigDecimal value) { this.cacheHitUsdPerMillionTokens = value; }
    public BigDecimal getOutputUsdPerMillionTokens() { return outputUsdPerMillionTokens; }
    public void setOutputUsdPerMillionTokens(BigDecimal value) { this.outputUsdPerMillionTokens = value; }
    public BigDecimal getInputUsdPerMillionTokens() { return inputUsdPerMillionTokens; }
    public void setInputUsdPerMillionTokens(BigDecimal value) { this.inputUsdPerMillionTokens = value; }
    public String getDefaultEffortPolicy() { return defaultEffortPolicy; }
    public void setDefaultEffortPolicy(String value) { this.defaultEffortPolicy = value; }
    public int getWorkerThreads() { return workerThreads; }
    public void setWorkerThreads(int value) { this.workerThreads = value; }
    public long getScanIntervalMs() { return scanIntervalMs; }
    public void setScanIntervalMs(long value) { this.scanIntervalMs = value; }
    public long getLeaseSeconds() { return leaseSeconds; }
    public void setLeaseSeconds(long value) { this.leaseSeconds = value; }
    public long getHeartbeatSeconds() { return heartbeatSeconds; }
    public void setHeartbeatSeconds(long value) { this.heartbeatSeconds = value; }
    public long getCompatWaitSeconds() { return compatWaitSeconds; }
    public void setCompatWaitSeconds(long value) { this.compatWaitSeconds = value; }
    public String getBundleVersion() { return bundleVersion; }
    public void setBundleVersion(String value) { this.bundleVersion = value; }
}
