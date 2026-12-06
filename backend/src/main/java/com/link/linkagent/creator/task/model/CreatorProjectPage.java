package com.link.linkagent.creator.task.model;

import java.time.LocalDateTime;
import java.util.List;

public record CreatorProjectPage(List<Project> items, long total, int page, int size) {

    public record Project(
            String taskId,
            String taskName,
            String videoType,
            String phase,
            String activity,
            String entryStep,
            String draftId,
            Integer draftVersion,
            Integer progressPercent,
            boolean running,
            LocalDateTime updatedAt
    ) {
    }
}
