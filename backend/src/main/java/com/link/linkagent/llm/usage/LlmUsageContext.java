package com.link.linkagent.llm.usage;

import com.link.linkagent.common.util.TextUtil;

import java.util.UUID;

/**
 * 模型调用上下文。
 * 用 ThreadLocal 是因为一次 HTTP 请求内的文本模型、Embedding、rerank 往往分散在多层服务里，
 * 显式把 taskId / scene 层层传参会污染业务方法签名；ThreadLocal 只保存追踪元数据，不保存业务数据。
 */
public final class LlmUsageContext {

    private static final ThreadLocal<LlmUsageContext> CURRENT = new ThreadLocal<>();

    private final String taskId;
    private final String traceId;
    private final String requestId;
    private final String scene;
    private final String workflowSessionId;
    private final String workflowStepId;
    private final String workflowStepName;
    private final String workflowStage;

    private LlmUsageContext(String taskId,
                            String traceId,
                            String requestId,
                            String scene,
                            String workflowSessionId,
                            String workflowStepId,
                            String workflowStepName,
                            String workflowStage) {
        this.taskId = TextUtil.trimToNull(taskId);
        this.traceId = TextUtil.trimToNull(traceId);
        this.requestId = TextUtil.trimToNull(requestId);
        this.scene = TextUtil.trimToNull(scene);
        this.workflowSessionId = TextUtil.trimToNull(workflowSessionId);
        this.workflowStepId = TextUtil.trimToNull(workflowStepId);
        this.workflowStepName = TextUtil.trimToNull(workflowStepName);
        this.workflowStage = TextUtil.trimToNull(workflowStage);
    }

    public static LlmUsageContext current() {
        return CURRENT.get();
    }

    public static UsageScope restore(LlmUsageContext context) {
        LlmUsageContext previous = CURRENT.get();
        if (context == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(context);
        }
        return new UsageScope(previous);
    }

    /**
     * 请求级入口：只建立追踪字段，不声明场景。
     * <p>
     * 由 HTTP 过滤器在请求线程上调用，scene 仍交给业务层用 {@link #scene(String)} 声明，
     * 避免把「哪个接口」误当成「哪段业务」。
     */
    public static UsageScope openRequest(String taskId, String traceId, String requestId) {
        LlmUsageContext previous = CURRENT.get();
        LlmUsageContext next = new LlmUsageContext(
                firstNonBlank(taskId, previous == null ? null : previous.taskId),
                resolveId(traceId, previous == null ? null : previous.traceId),
                resolveId(requestId, previous == null ? null : previous.requestId),
                previous == null ? null : previous.scene,
                previous == null ? null : previous.workflowSessionId,
                previous == null ? null : previous.workflowStepId,
                previous == null ? null : previous.workflowStepName,
                previous == null ? null : previous.workflowStage
        );
        CURRENT.set(next);
        return new UsageScope(previous);
    }

    public static UsageScope open(String taskId, String scene) {
        LlmUsageContext previous = CURRENT.get();
        String resolvedScene = previous != null && previous.workflowStepId != null && previous.scene != null
                ? previous.scene
                : scene;
        LlmUsageContext next = new LlmUsageContext(
                // taskId 为空时继承上层：业务方法普遍只传场景，覆盖成 null 会让整条链路丢掉任务归属。
                firstNonBlank(taskId, previous == null ? null : previous.taskId),
                resolveId(null, previous == null ? null : previous.traceId),
                resolveId(null, previous == null ? null : previous.requestId),
                resolvedScene,
                previous == null ? null : previous.workflowSessionId,
                previous == null ? null : previous.workflowStepId,
                previous == null ? null : previous.workflowStepName,
                previous == null ? null : previous.workflowStage
        );
        CURRENT.set(next);
        return new UsageScope(previous);
    }

    public static UsageScope scene(String scene) {
        LlmUsageContext previous = CURRENT.get();
        if (previous == null) {
            CURRENT.set(new LlmUsageContext(null, UUID.randomUUID().toString(), UUID.randomUUID().toString(), scene,
                    null, null, null, null));
        } else {
            CURRENT.set(new LlmUsageContext(previous.taskId, previous.traceId, previous.requestId, scene,
                    previous.workflowSessionId, previous.workflowStepId, previous.workflowStepName, previous.workflowStage));
        }
        return new UsageScope(previous);
    }

    public static UsageScope openWorkflowStep(String taskId,
                                              String workflowSessionId,
                                              String workflowStepId,
                                              String workflowStepName,
                                              String workflowStage,
                                              String scene) {
        LlmUsageContext previous = CURRENT.get();
        LlmUsageContext next = new LlmUsageContext(
                firstNonBlank(taskId, previous == null ? null : previous.taskId),
                resolveId(null, previous == null ? null : previous.traceId),
                resolveId(null, previous == null ? null : previous.requestId),
                scene,
                firstNonBlank(workflowSessionId, previous == null ? null : previous.workflowSessionId),
                firstNonBlank(workflowStepId, previous == null ? null : previous.workflowStepId),
                firstNonBlank(workflowStepName, previous == null ? null : previous.workflowStepName),
                firstNonBlank(workflowStage, previous == null ? null : previous.workflowStage)
        );
        CURRENT.set(next);
        return new UsageScope(previous);
    }

    /** 优先取显式值，缺省沿用上层；两边都为空时生成新 ID。 */
    private static String resolveId(String preferred, String fallback) {
        String resolved = firstNonBlank(preferred, fallback);
        return resolved == null ? UUID.randomUUID().toString() : resolved;
    }

    private static String firstNonBlank(String preferred, String fallback) {
        String trimmed = TextUtil.trimToNull(preferred);
        return trimmed != null ? trimmed : TextUtil.trimToNull(fallback);
    }

    public String taskId() {
        return taskId;
    }

    public String traceId() {
        return traceId;
    }

    public String requestId() {
        return requestId;
    }

    public String scene() {
        return scene;
    }

    public String workflowSessionId() {
        return workflowSessionId;
    }

    public String workflowStepId() {
        return workflowStepId;
    }

    public String workflowStepName() {
        return workflowStepName;
    }

    public String workflowStage() {
        return workflowStage;
    }

    public static final class UsageScope implements AutoCloseable {

        private final LlmUsageContext previous;
        private boolean closed;

        private UsageScope(LlmUsageContext previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}
