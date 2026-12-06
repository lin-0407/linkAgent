package com.link.linkagent.creator.feedback.model;

public record CreatorFeedbackClassificationResponse(
        String jobId,
        Status status,
        int classifiedCount,
        int totalCount
) {
    public enum Status {
        QUEUED, RUNNING, COMPLETED, USING_RULES
    }
}
