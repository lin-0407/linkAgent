package com.link.linkagent.agent.multi;

/** 检查点不可用时不得回退为可能重复调用工具的另一条执行链。 */
public class MultiAgentJournalException extends RuntimeException {
    public MultiAgentJournalException(String message) { super(message); }
    public MultiAgentJournalException(String message, Throwable cause) { super(message, cause); }
}
