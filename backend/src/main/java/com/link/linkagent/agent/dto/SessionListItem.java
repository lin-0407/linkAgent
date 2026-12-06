package com.link.linkagent.agent.dto;

public record SessionListItem(
        String sessionId,
        String preview,
        long messageCount
) {
}
