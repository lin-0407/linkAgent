package com.link.linkagent.creator.feedback.model;

public record CreatorFeedbackItemFilter(String sourceType, String query, boolean includeNoise, boolean byLikes) {
}
