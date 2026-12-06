package com.link.linkagent.evaluation;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

/** 目标服务只接收历史和问题，拒收标准答案与证据标注，防止评测答案泄漏。 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record MemoryEvaluationRequest(
        @NotBlank @Size(max = 100) String runId,
        @NotBlank @Size(max = 100) String caseId,
        // long_term=生产长期记忆链路；summary=只测摘要压缩（不读写长期记忆）；
        // summary_original=摘要对照，把原文全文按同一套回答提示词交给 reader；full_history=旧完整历史对照。
        @NotBlank @Pattern(regexp = "long_term|summary|summary_original|full_history") String strategy,
        @NotBlank @Size(max = 500000) String question,
        @NotBlank @Size(max = 80) String questionDate,
        @NotNull @Size(max = 1000) List<@Valid Session> sessions,
        // 探针会话：new=全新会话（只考长期记忆）；last=最后一个历史会话（短期与摘要记忆也在上下文中）。
        @Pattern(regexp = "new|last") String probeSession
) {
    public MemoryEvaluationRequest {
        sessions = sessions == null ? null : List.copyOf(sessions);
        probeSession = probeSession == null ? "new" : probeSession;
    }

    @JsonAnySetter
    public void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("评测请求不接受额外字段：" + name);
    }

    public record Session(
            @NotBlank @Size(max = 150) String id,
            @NotBlank @Size(max = 80) String date,
            @NotNull @Size(max = 10000) List<@Valid Turn> turns
    ) {
        public Session {
            turns = turns == null ? null : List.copyOf(turns);
        }

        @JsonAnySetter
        public void rejectUnknown(String name, Object value) {
            throw new IllegalArgumentException("历史会话不接受额外字段：" + name);
        }
    }

    /**
     * 历史会话里的一条消息，结构与生产会话历史一致：
     * <ul>
     *   <li>user：用户原话；</li>
     *   <li>assistant + tool_call_id：原生协议的工具调用消息（content 可为空，参数在 tool_arguments）；</li>
     *   <li>tool：工具调用结果，tool_call_id 与前面的 assistant 调用配对；</li>
     *   <li>assistant（不带 tool_call_id）：助手最终回答。</li>
     * </ul>
     */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Turn(
            @NotBlank @Pattern(regexp = "user|assistant|tool") String role,
            @Size(max = 500000) String content,
            @Size(max = 64) String toolCallId,
            @Size(max = 64) String toolName,
            @Size(max = 2000) String toolArguments
    ) {
        public Turn {
            content = content == null ? "" : content;
            toolCallId = trimToNull(toolCallId);
            toolName = trimToNull(toolName);
            toolArguments = trimToNull(toolArguments);
            boolean assistantToolCall = "assistant".equals(role) && toolCallId != null;
            // 非工具调用的消息必须有正文：用户话、助手最终回答、工具结果都不能是空的。
            if (!assistantToolCall && content.isBlank()) {
                throw new IllegalArgumentException("历史消息正文不能为空（assistant 工具调用消息除外）");
            }
            if (assistantToolCall && toolName == null) {
                throw new IllegalArgumentException("assistant 工具调用消息必须提供 tool_name");
            }
            if ("tool".equals(role) && toolCallId == null) {
                throw new IllegalArgumentException("tool 结果消息必须提供 tool_call_id");
            }
            if ("user".equals(role) && (toolCallId != null || toolName != null || toolArguments != null)) {
                throw new IllegalArgumentException("user 消息不能带工具调用字段");
            }
        }

        /** 兼容旧调用点与不带工具字段的历史消息。 */
        public Turn(String role, String content) {
            this(role, content, null, null, null);
        }

        private static String trimToNull(String value) {
            return value == null || value.isBlank() ? null : value.trim();
        }

        @JsonAnySetter
        public void rejectUnknown(String name, Object value) {
            throw new IllegalArgumentException("历史消息不接受答案或证据标注：" + name);
        }
    }
}
