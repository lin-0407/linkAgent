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

    private final SceneTemplateService service;
    private final SceneTemplateAgent agent;
    private final boolean agentEnabled;
    private final boolean fallbackToLoop;

    public SceneTemplateGenerator(SceneTemplateService service, SceneTemplateAgent agent,
            @Value("${creator.template.agent.enabled:true}") boolean agentEnabled,
            @Value("${creator.template.agent.fallback-to-loop:true}") boolean fallbackToLoop) {
        this.service = service;
        this.agent = agent;
        this.agentEnabled = agentEnabled;
        this.fallbackToLoop = fallbackToLoop;
    }

    public SceneTemplateService.Result generate(String task, String owner, String boardId, String sceneId,
            boolean regenerate) throws Exception {
        return generate(task, owner, boardId, sceneId, regenerate, null);
    }

    /**
     * effort = low / high / max：只覆盖本次生成期间发出的模型请求，不改设置页的全局默认值。
     * Agent 与固定循环共用同一个覆盖，避免两条路径对同一档位给出不同结果。
     */
    public SceneTemplateService.Result generate(String task, String owner, String boardId, String sceneId,
            boolean regenerate, String effort) throws Exception {
        // 缺省也走思考（默认最高强度）：这条链路靠模型自检与重写，关掉推理降质明显。
        String normalized = java.util.Objects.requireNonNullElse(
                com.link.linkagent.llm.DeepSeekThinkingProperties.normalizeReasoningEffort(effort),
                com.link.linkagent.llm.DeepSeekThinkingProperties.DEFAULT_REASONING_EFFORT);
        return com.link.linkagent.llm.DeepSeekThinkingOptionsFactory.withReasoningEffort(normalized,
                () -> dispatch(task, owner, boardId, sceneId, regenerate, normalized));
    }

    private SceneTemplateService.Result dispatch(String task, String owner, String boardId, String sceneId,
            boolean regenerate, String effort) throws Exception {
        if (!agentEnabled) return service.generate(task, owner, boardId, sceneId, regenerate, effort);
        try {
            return agent.generate(task, owner, boardId, sceneId, regenerate);
        } catch (SceneTemplateAgent.NoCandidate noCandidate) {
            if (!fallbackToLoop) throw noCandidate;
            log.info("模板 Agent 无合格版本，回退固定循环 任务={} 场景={} 原因={}", task, sceneId,
                    noCandidate.getMessage());
            return service.generate(task, owner, boardId, sceneId, true, effort);
        }
    }
}
