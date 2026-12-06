package com.link.linkagent.creator.report.job;

import java.time.LocalDateTime;

public record CreatorReviewJobResponse(String jobId, Stage stage, Status status, String reportId,
                                       String errorMessage, LocalDateTime finishedAt) {
    public enum Stage {
        FEEDBACK, OVERALL
    }

    public enum Status {
        QUEUED, RUNNING, COMPLETED, FAILED, SUPERSEDED;

        public boolean isActive() {
            return this == QUEUED || this == RUNNING;
        }
    }
}
