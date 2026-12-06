package com.link.linkagent.creator.task.controller;

import com.link.linkagent.creator.task.model.CreatorProjectPage;
import com.link.linkagent.creator.task.service.CreatorProjectService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/creator/projects")
public class CreatorProjectController {

    private final CreatorProjectService projects;

    public CreatorProjectController(CreatorProjectService projects) {
        this.projects = projects;
    }

    @GetMapping
    public ResponseEntity<CreatorProjectPage> list(
            @RequestParam(defaultValue = "") @Size(max = 128, message = "搜索词长度不能超过128个字符") String query,
            @RequestParam(required = false) @Pattern(regexp = "CREATION|SCREENING|FEEDBACK|REPORT") String phase,
            @RequestParam(required = false)
            @Pattern(regexp = "DRAFT|PRE_PUBLISH_ANALYZED|FEEDBACK_COLLECTING|FEEDBACK_ANALYZED|COMPETITOR_ANALYZED|ANALYZED|ARCHIVED")
            String status,
            @RequestParam(defaultValue = "false") boolean ascending,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "16") @Min(1) @Max(50) int size) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(projects.list(query, phase, status, ascending, page, size));
    }
}
