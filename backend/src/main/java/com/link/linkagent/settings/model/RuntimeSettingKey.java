package com.link.linkagent.settings.model;

import java.util.Arrays;
import java.util.Optional;

/**
 * 运行期可写设置白名单。
 * 只有这里列出的 key 才允许通过设置面板修改，避免前端传任意配置键误伤启动期装配项。
 */
public enum RuntimeSettingKey {

    LLM_GUARD_ENABLED(
            "agent.llm.guard.enabled",
            "LLM 成本保护",
            "限制单次模型输入规模，避免演示环境成本失控"),
    SUMMARY_MEMORY_ENABLED(
            "agent.memory.summary.enabled",
            "摘要记忆",
            "对话过长时压缩历史消息，减少后续上下文长度"),
    AGENT_STRUCTURED_KERNEL_ENABLED(
            "agent.kernel.structured.enabled",
            "结构化 Agent 内核",
            "通用 Agent 每步使用 ReActStep 结构化输出，减少对文本格式提示词的依赖"),
    PRE_PUBLISH_AGENT_ENABLED(
            "creator.pre-publish.agent.enabled",
            "发布前优化 Agent",
            "发布前优化优先走 AgentExecutor.runTask，失败时保留旧直连链路回退能力"),
    KNOWLEDGE_RAG_RERANK_ENABLED(
            "knowledge.rag.rerank.enabled",
            "案例库 rerank 精排",
            "案例检索候选召回后调用 rerank 模型重新排序"),
    CREATOR_FEEDBACK_RAG_ENABLED(
            "creator.feedback.rag.enabled",
            "反馈追问 RAG",
            "评论弹幕追问优先使用向量证据检索，基础设施不可用时仍会降级 SQL"),
    DEEPSEEK_THINKING_ENABLED(
            "deepseek.thinking.enabled",
            "DeepSeek 深度思考",
            "DeepSeek Flash 调用发送 thinking.type=enabled，关闭后发送 disabled"),
    DEEPSEEK_REASONING_EFFORT(
            "deepseek.thinking.reasoning-effort",
            "DeepSeek 思考强度",
            "DeepSeek Flash 思考强度，仅允许 low、high、max"),
    CREATION_VOICE_ENABLED(
            "creator.creation.voice.enabled",
            "配音生成（TTS）",
            "只对作者选择 TTS 的镜头合成配音并转写对齐字幕；关闭后不再领取新的配音运行"),
    CREATION_VIDEO_ENABLED(
            "creator.creation.video.enabled",
            "AI 视频生成",
            "按镜头提交 AI 视频生成；关闭后不再领取新的视频运行，已提交任务仍会查询并结算"),
    CREATOR_TEMPLATE_AGENT_MAX_TOKENS(
            "creator.template.agent.max-tokens",
            "单幕动画 token 预算",
            "单幕代码动画一次生成可累计消耗的模型 token 上限，含思考消耗；超出后按已有最好一版收尾"),
    CREATION_MEDIA_ENABLED(
            "creator.media.enabled",
            "媒体付费分析",
            "ASR、视频理解、片段复核和观众试映的总闸门；关闭后暂停新的试映分析，上传与渲染基础设施仍由启动配置决定");

    private final String key;
    private final String name;
    private final String description;

    RuntimeSettingKey(String key, String name, String description) {
        this.key = key;
        this.name = name;
        this.description = description;
    }

    public String key() {
        return key;
    }

    public String displayName() {
        return name;
    }

    public String description() {
        return description;
    }

    public static Optional<RuntimeSettingKey> fromKey(String key) {
        return Arrays.stream(values())
                .filter(item -> item.key.equals(key))
                .findFirst();
    }
}
