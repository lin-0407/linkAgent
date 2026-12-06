package com.link.linkagent.creator.task.model;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record CreatorTaskName(String taskId, String taskName) {
    public record Update(
            @NotBlank(message = "项目名称不能为空")
            @Size(max = 128, message = "项目名称长度不能超过128个字符")
            String taskName) {
        public Update {
            if (taskName != null) taskName = taskName.strip();
        }
    }
}
