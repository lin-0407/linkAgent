package com.link.linkagent.creator.feedback.model;

import java.time.LocalDateTime;

public record CreatorFeedbackFetchJobResponse(
        String jobId,
        String bvid,
        Status status,
        CreatorFeedbackFetchResponse result,
        String errorMessage,
        LocalDateTime finishedAt
) {
    public enum Status {
        QUEUED, RUNNING, IMPORTING, COMPLETED, FAILED, CANCELED;

        public boolean isActive() {
            return this == QUEUED || this == RUNNING || this == IMPORTING;
        }
    }
}
