package com.link.linkagent.creator.feedback.model;

import java.util.List;

public record CreatorFeedbackItemsPage(List<CreatorFeedbackItemResponse> items, long total, int page, int size) {
}
