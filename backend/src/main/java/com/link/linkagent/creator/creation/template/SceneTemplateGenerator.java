package com.link.linkagent.creator.creation.template;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * 模板生成的入口：默认走 Agent，Agent 确认没有任何合格版本时回退固定循环。
 *
 * <p>只在这种「确定没有产物」的情况下回退，不在模型超时、数据库异常时回退——
 * 那些是基础设施问题，重跑一遍固定循环只会再花一次钱，并且掩盖真正的原因。
 */
@Service
@ConditionalOnProperty(prefix = "creator.media", name = "enabled", havingValue = "true")
public class SceneTemplateGenerator {
    private static final Logger log = LoggerFactory.getLogger(SceneTemplateGenerator.class);

    /**
     * 同一幕同一时间只受理一次生成。
     *
     * <p>渲染阶段有 GENERATING 行挡重复提交，但模型调用发生在第一版渲染之前，那段时间没有任何数据库记录：
     * 页面超时重试、两个标签页、或者批量补齐点两次，都会变成两次模型调用。这里补上这段空窗。
     * 进程内判定：重启即清空，不会把崩溃前的任务永久锁死；多实例部署时需要换成数据库或分布式锁。
     */
    private static final java.util.Set<String> RUNNING = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private final SceneTemplateService service;
    private final SceneTemplateAgent agent;
    private final com.link.linkagent.creator.creation.service.CreationRuntimeService runtime;
    private final TemplateProgressService progress;
    private final com.link.linkagent.creator.creation.template.animation.AnimationCompatAdapter animation;
    private final boolean agentEnabled;
    private final boolean fallbackToLoop;
    private final boolean animationEnabled;

    public SceneTemplateGenerator(SceneTemplateService service, SceneTemplateAgent agent,
            com.link.linkagent.creator.creation.service.CreationRuntimeService runtime,
            TemplateProgressService progress,
            com.link.linkagent.creator.creation.template.animation.AnimationCompatAdapter animation,
            @Value("${creator.template.agent.enabled:true}") boolean agentEnabled,
            @Value("${creator.template.agent.fallback-to-loop:true}") boolean fallbackToLoop,
            @Value("${creator.template.animation.enabled:true}") boolean animationEnabled) {
        this.service = service;
        this.agent = agent;
        this.runtime = runtime;
        this.progress = progress;
        this.animation = animation;
        this.agentEnabled = agentEnabled;
        this.fallbackToLoop = fallbackToLoop;
        this.animationEnabled = animationEnabled;
    }

    public SceneTemplateService.Result generate(String task, String owner, String boardId, String sceneId,
            boolean regenerate) throws Exception {
        return generate(task, owner, boardId, sceneId, regenerate, null, null);
    }

    /**
     * effort = low / high / max：只覆盖本次生成期间发出的模型请求，不改设置页的全局默认值。
     * Agent 与固定循环共用同一个覆盖，避免两条路径对同一档位给出不同结果。
     */
    public SceneTemplateService.Result generate(String task, String owner, String boardId, String sceneId,
            boolean regenerate, String effort) throws Exception {
        return generate(task, owner, boardId, sceneId, regenerate, effort, null);
    }

    /**
     * @param idempotencyKey 旧同步入口的幂等键；同一次点击重试不会创建第二个运行，也不会二次计费
     */
    public SceneTemplateService.Result generate(String task, String owner, String boardId, String sceneId,
            boolean regenerate, String effort, String idempotencyKey) throws Exception {
        String slot = task + "|" + owner + "|" + boardId + "|" + sceneId;
        if (!RUNNING.add(slot))
            throw new IllegalStateException("这一幕的动画正在生成，等这一版结束或刷新页面后再试");
        // 从这里开始就对外可见：后面的模型思考可能几分钟没有响应，界面需要一个「还活着」的证据。
        progress.start(task, owner, boardId, sceneId);
        try {
            // 单幕动画没有走费用预留与结算，至少在入口挡一次：任务预算用尽或存在待核实费用时不再发起付费调用。
            runtime.requireTemplateBudget(task, owner);
            progress.stage(task, owner, boardId, sceneId, TemplateProgressService.Stage.PREPARE,
                    "检查任务预算与这一幕的冻结输入");
            // 缺省也走思考（默认最高强度）：这条链路靠模型自检与重写，关掉推理降质明显。
            String normalized = java.util.Objects.requireNonNullElse(
                    com.link.linkagent.llm.DeepSeekThinkingProperties.normalizeReasoningEffort(effort),
                    SceneTemplateService.DEFAULT_EFFORT);
            // 新链路自己按阶段决定思考档位（AUTO 起步 low、末次修复 high），不再套全局 ThreadLocal 覆盖；
            // 旧链路仍需要它，所以只在回退分支里设置。
            if (animationEnabled && animation != null)
                return animation.generate(task, owner, boardId, sceneId, regenerate,
                        normalizePolicy(effort), idempotencyKey);
            return com.link.linkagent.llm.DeepSeekThinkingOptionsFactory.withReasoningEffort(normalized,
                    () -> dispatch(task, owner, boardId, sceneId, regenerate, normalized));
        } finally {
            progress.finish(task, owner, boardId, sceneId);
            RUNNING.remove(slot);
        }
    }

    /** 页面上的档位原样传给运行引擎：没选就是 AUTO，选了 low/high/max 就固定该档，不静默改写。 */
    private static String normalizePolicy(String effort) {
        String normalized = com.link.linkagent.llm.DeepSeekThinkingProperties.normalizeReasoningEffort(effort);
        if (normalized == null) return "AUTO";
        return switch (normalized) {
            case "low" -> "FIXED_LOW";
            case "high" -> "FIXED_HIGH";
            default -> "FIXED_MAX";
        };
    }

    /** 重渲不走生成入口，但审片仍是付费调用：共用一个预算检查，避免另开一条绕过上限的路。 */
    public void requireBudget(String task, String owner) {
        runtime.requireTemplateBudget(task, owner);
    }

    private SceneTemplateService.Result dispatch(String task, String owner, String boardId, String sceneId,
            boolean regenerate, String effort) throws Exception {
        if (!agentEnabled) return service.generate(task, owner, boardId, sceneId, regenerate, effort);
        try {
            return agent.generate(task, owner, boardId, sceneId, regenerate);
        } catch (SceneTemplateAgent.NoCandidate noCandidate) {
            if (!fallbackToLoop) throw noCandidate;
            // 预算耗尽不是质量问题：再跑一套固定循环，就是在同一笔任务预算里第二次授权花钱。
            if (!noCandidate.fallbackAllowed()) {
                log.info("模板 Agent 因预算停止，不回退固定循环 任务={} 场景={} 原因={}", task, sceneId,
                        noCandidate.getMessage());
                throw new IllegalStateException(noCandidate.getMessage()
                        + "。可执行的动作：在设置页调高单幕动画的 token 预算，或换用更省的档位后再试");
            }
            log.info("模板 Agent 无合格版本，回退固定循环 任务={} 场景={} 原因={}", task, sceneId,
                    noCandidate.getMessage());
            progress.stage(task, owner, boardId, sceneId, TemplateProgressService.Stage.FALLBACK,
                    "Agent 没有合格版本，改为固定循环重写");
            return service.generate(task, owner, boardId, sceneId, true, effort);
        }
    }
}
