package com.link.linkagent.creator.report.controller;

import com.link.linkagent.creator.report.model.CreatorReportAnalyzeRequest;
import com.link.linkagent.creator.report.model.CreatorReportResponse;
import com.link.linkagent.creator.report.model.CreatorReportHistoryPage;
import com.link.linkagent.creator.report.service.CreatorReportService;
import com.link.linkagent.creator.report.job.CreatorReviewJobService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 创作复盘报告接口。
 * 复盘报告挂在 taskId 下，是为了把发布后视频表现、观众反馈和后续偏好沉淀串成同一条业务链路。
 */
@Validated
@RestController
@RequestMapping("/api/creator/tasks/{taskId}/report")
public class CreatorReportController {

    private final CreatorReportService creatorReportService;
    private final CreatorReviewJobService reviewJobs;

    public CreatorReportController(CreatorReportService creatorReportService, CreatorReviewJobService reviewJobs) {
        this.creatorReportService = creatorReportService;
        this.reviewJobs = reviewJobs;
    }

    @PostMapping("/analyze")
    public CreatorReportResponse analyze(
            @PathVariable
            @NotBlank(message = "任务ID不能为空")
            @Size(max = 64, message = "任务ID长度不能超过64个字符")
            String taskId,

            @Valid @RequestBody CreatorReportAnalyzeRequest request) {
        return reviewJobs.analyzeReportNow(taskId, request);
    }

    @GetMapping
    public CreatorReportResponse getReport(
            @PathVariable
            @NotBlank(message = "任务ID不能为空")
            @Size(max = 64, message = "任务ID长度不能超过64个字符")
            String taskId) {
        return creatorReportService.getReport(taskId);
    }

    @GetMapping("/history")
    public CreatorReportHistoryPage listHistory(
            @PathVariable @NotBlank @Size(max = 64) String taskId,
            @RequestParam(defaultValue = "1") @Min(1) @Max(1000000) int page,
            @RequestParam(defaultValue = "10") @Min(1) @Max(100) int size) {
        return creatorReportService.listHistory(taskId, page, size);
    }

    @GetMapping("/history/{historyId}")
    public CreatorReportResponse getHistory(
            @PathVariable @NotBlank @Size(max = 64) String taskId,
            @PathVariable @NotBlank @Size(max = 64) String historyId) {
        return creatorReportService.getHistory(taskId, historyId);
    }

    @GetMapping(value = "/markdown", produces = "text/markdown;charset=UTF-8")
    public ResponseEntity<String> exportMarkdown(
            @PathVariable
            @NotBlank(message = "任务ID不能为空")
            @Size(max = 64, message = "任务ID长度不能超过64个字符")
            String taskId) {
        String normalizedTaskId = taskId.trim();
        String markdown = creatorReportService.exportMarkdown(normalizedTaskId);
        String fileName = "creator-report-%s.md".formatted(normalizedTaskId);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/markdown;charset=UTF-8"))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(fileName)
                        .build()
                        .toString())
                .body(markdown);
    }
}
