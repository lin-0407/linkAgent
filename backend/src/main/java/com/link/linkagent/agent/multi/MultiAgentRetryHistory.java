package com.link.linkagent.agent.multi;

import com.link.linkagent.memory.ConversationSessionMapper;
import com.link.linkagent.memory.ShortTermMemory;
import com.link.linkagent.memory.model.ConversationMessageRecord;
import com.link.linkagent.common.util.TextUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;

/** 将用户主动重试及新结果写回所属会话，不把缓存命中的节点伪装成新的工具调用。 */
@Service
public class MultiAgentRetryHistory {
    public static final String RETRY_MESSAGE = "重试未完成的节点";
    private static final Logger log = LoggerFactory.getLogger(MultiAgentRetryHistory.class);
    private final ConversationSessionMapper conversations;
    private final MultiAgentRetrySessionMapper sessions;
    private final ShortTermMemory memory;
    private final TransactionTemplate transactions;

    public MultiAgentRetryHistory(ConversationSessionMapper conversations, MultiAgentRetrySessionMapper sessions, ShortTermMemory memory,
                                  PlatformTransactionManager transactionManager) {
        this.conversations = conversations;
        this.sessions = sessions;
        this.memory = memory;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    public boolean append(String sessionId, String answer) {
        if (!TextUtil.hasText(answer)) return false;
        try {
            List<ConversationMessageRecord> saved = transactions.execute(status -> {
                String userId = sessions.findUserId(sessionId)
                        .orElseThrow(() -> new IllegalStateException("会话不存在"));
                ConversationMessageRecord request = message(sessionId, userId, "user", RETRY_MESSAGE);
                ConversationMessageRecord response = message(sessionId, userId, "assistant", answer);
                conversations.insertMessage(request);
                conversations.insertMessage(response);
                return List.of(request, response);
            });
            if (saved == null) return false;
            memory.append(sessionId, "Human", RETRY_MESSAGE, saved.get(0).getId());
            memory.append(sessionId, "AI", answer, saved.get(1).getId());
            return true;
        } catch (RuntimeException error) {
            // 任务检查点已经保存；会话写入失败不能触发第二次节点执行。
            log.warn("多 Agent 重试结果未能写入会话，sessionId={}，错误类型={}", sessionId, error.getClass().getSimpleName());
            return false;
        }
    }

    private ConversationMessageRecord message(String session, String user, String role, String content) {
        ConversationMessageRecord value = new ConversationMessageRecord();
        value.setSessionId(session); value.setUserId(user); value.setRole(role); value.setContent(content);
        value.setTokenCount(0); value.setCreateTime(LocalDateTime.now());
        return value;
    }
}
