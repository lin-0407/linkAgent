package com.link.linkagent.creator.creation.template.animation;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 整片动画链路的公共类型。
 *
 * <p>身份定义严格分开，混用会直接导致对不上账：
 * session 是整片逻辑会话，run 是一次用户授权操作，revision 是不可变源码版本，
 * call 是一次物理模型请求，action 是一次本地工具执行。
 */
public final class AnimationModels {
    private AnimationModels() { }

    /** 动画运行在 agent_run 里的类型。subject_id 用 runId，不能用 taskId/sessionId，否则第二次修改无法新建运行。 */
    public static final String SUBJECT = "TEMPLATE_VIDEO";

    /** 状态取值。PAUSED 由 stopReason 区分原因，前三类不能由后台自动继续。 */
    public static final class RunStatus {
        public static final String QUEUED = "QUEUED";
        public static final String RUNNING = "RUNNING";
        public static final String CANCELLING = "CANCELLING";
        public static final String PAUSED = "PAUSED";
        public static final String COMPLETED = "COMPLETED";
        public static final String FAILED = "FAILED";
        public static final String CANCELLED = "CANCELLED";
        public static final String BUDGET_EXCEEDED = "BUDGET_EXCEEDED";
        private RunStatus() { }
    }

    /** 各幕状态。待确认不等于通过，不能当成成功计数。 */
    public static final class SceneStatus {
        public static final String PENDING = "PENDING";
        public static final String RUNNING = "RUNNING";
        public static final String SUCCEEDED = "SUCCEEDED";
        public static final String NEEDS_CONFIRMATION = "NEEDS_CONFIRMATION";
        public static final String FAILED = "FAILED";
        public static final String CANCELLED = "CANCELLED";
        private SceneStatus() { }
    }

    /** 有限编排阶段。服务端按阶段拒绝动作，不能只靠提示词限制。 */
    public static final class Phase {
        public static final String PREPARE = "PREPARE";
        public static final String RESOURCE = "RESOURCE";
        public static final String AUTHOR = "AUTHOR";
        public static final String VERIFY = "VERIFY";
        public static final String DIAGNOSE = "DIAGNOSE";
        public static final String REPAIR = "REPAIR";
        public static final String FINALIZE = "FINALIZE";
        public static final String DONE = "DONE";
        private Phase() { }
    }

    /** 物理调用种类。本地工具执行不属于任何一种。 */
    public static final class CallKind {
        public static final String RESOURCE_DECISION = "RESOURCE_DECISION";
        public static final String AUTHOR = "AUTHOR";
        public static final String REPAIR = "REPAIR";
        public static final String VISION = "VISION";
        public static final String SEAM_REVIEW = "SEAM_REVIEW";
        private CallKind() { }
    }

    /** 调用状态。UNKNOWN 保留占用并阻断后续付费调用。 */
    public static final class CallStatus {
        public static final String RESERVED = "RESERVED";
        public static final String SENT = "SENT";
        public static final String SETTLED = "SETTLED";
        public static final String RELEASED = "RELEASED";
        public static final String UNKNOWN = "UNKNOWN";
        private CallStatus() { }
    }

    /** 停止/暂停原因。 */
    public static final class StopReason {
        public static final String INPUT_CHANGED = "INPUT_CHANGED";
        public static final String MODEL_CHANGED = "MODEL_CHANGED";
        public static final String COST_UNKNOWN = "COST_UNKNOWN";
        public static final String BUDGET_EXCEEDED = "BUDGET_EXCEEDED";
        public static final String CANCELLED = "CANCELLED";
        public static final String WALL_EXCEEDED = "WALL_EXCEEDED";
        public static final String CONTEXT_LIMIT = "CONTEXT_LIMIT";
        public static final String SLOTS_EXHAUSTED = "SLOTS_EXHAUSTED";
        public static final String INFRA_UNAVAILABLE = "INFRA_UNAVAILABLE";
        private StopReason() { }
    }

    public record Session(String sessionId, String taskId, String ownerId, String protocolVersion, String bundleVersion,
            long inputEpoch, long contextEpoch, String inputSnapshotJson, String visualBibleJson,
            String modelFingerprint, long lastMessageSeq, long rowVersion, String activeRunId, String leaseOwner,
            long leaseGeneration, java.time.LocalDateTime leaseExpiresAt) { }

    public record Message(long seq, String sessionId, String runId, long inputEpoch, long contextEpoch,
            String sceneId, String role, String eventType, String content, String callId, String actionId,
            String contentHash, java.time.LocalDateTime createTime) { }

    public record Revision(String revisionId, String sessionId, String runId, String taskId, String ownerId,
            String boardId, long inputEpoch, String sceneId, String parentRevisionId, String sourceHtml,
            String sourceHash, String sourceFormat, String contractHash, String rendererVersion, String kitHash,
            String bundleVersion, String visualEventsJson, String createdByActionId, String checkJson,
            String checkSourceHash, String previewManifestJson, String visionReportJson, String linkedTemplateId,
            java.time.LocalDateTime createTime) { }

    public record Call(String callId, String sessionId, String runId, String taskId, String ownerId, String boardId,
            String sceneId, String kind, int turnNo, int attemptNo, String requestHash, long inputMessageEndSeq,
            String modelFingerprint, String modelName, String effort, int maxOutputTokens, String priceSnapshotJson,
            String status, String resultCode, String finishReason, String providerRequestId, Long elapsedMs,
            Integer inputTokens, Integer cacheHitTokens, Integer cacheMissTokens, Integer completionTokens,
            Integer reasoningTokens, Integer visibleTokens, BigDecimal reservedCny, BigDecimal settledCny,
            String settlementKind) { }

    /** 一次运行的冻结状态，写进 agent_run.state_json，用于刷新页面与重启后续跑。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RunState {
        public String runId;
        public String sessionId;
        public String boardId;
        public long storyboardRevision;
        public String mode;
        public String effortPolicy;
        public BigDecimal authorizedCny = BigDecimal.ZERO;
        public List<String> targets = new ArrayList<>();
        public Map<String, SceneProgress> scenes = new LinkedHashMap<>();
        /** 已做过的接缝复核：键是 "上一幕->下一幕"，值是一次结论摘要；同一接缝在一次运行里只审一次。 */
        public Map<String, String> seams = new LinkedHashMap<>();
        public int cursor;
        public String stopReason;
        public String note;

        public SceneProgress scene(String sceneId) {
            return scenes.computeIfAbsent(sceneId, key -> new SceneProgress(key));
        }

        public boolean hasFailures() {
            for (SceneProgress scene : scenes.values()) {
                if (SceneStatus.FAILED.equals(scene.status)) return true;
            }
            return false;
        }

        public int count(String status) {
            int total = 0;
            for (SceneProgress scene : scenes.values()) if (status.equals(scene.status)) total++;
            return total;
        }
    }

    /** 单幕进度。token 与费用是本幕所有物理调用的聚合，不是「输出池」。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SceneProgress {
        public String sceneId;
        public String status = SceneStatus.PENDING;
        public String phase = Phase.PREPARE;
        public String revisionId;
        public String templateId;
        public String reason;
        public int authorCalls;
        public int repairCalls;
        public int resourceCalls;
        public int previewCalls;
        public int visionCalls;
        public long promptTokens;
        public long completionTokens;
        public BigDecimal costCny = BigDecimal.ZERO;
        public long wallMs;
        public long startedAt;
        public long endedAt;

        public SceneProgress() { }

        public SceneProgress(String sceneId) { this.sceneId = sceneId; }

        public long tokens() { return promptTokens + completionTokens; }
    }

    /** 对外的一次运行视图：只给状态与结论，不暴露全部原文会话。 */
    public record RunView(String runId, String sessionId, String boardId, String mode, String status, String phase,
            String currentSceneId, String effortPolicy, String stopReason, boolean hasFailures,
            List<SceneView> scenes, Budget budget, long inputEpoch, String createTime, String updateTime) { }

    public record SceneView(String sceneId, String status, String phase, String revisionId, String templateId,
            String reason, int authorCalls, int repairCalls, int previewCalls, int visionCalls,
            int promptTokens, int completionTokens, BigDecimal costCny, long wallMs) { }

    /**
     * 费用视图。estimated 是本地按冻结价格估算，不是供应商账单；
     * unknown 是已发送但拿不到可信结果的占用，存在时不允许再发起付费调用。
     */
    public record Budget(BigDecimal authorizedCny, BigDecimal reservedCny, BigDecimal settledCny,
            BigDecimal unknownCny) { }

    /** 受理一次运行的结果；兼容入口据此决定返回 200 还是 202。 */
    public record Accepted(String runId, String sessionId, String status, String sceneId, boolean reused,
            String templateId, String message) { }
}
