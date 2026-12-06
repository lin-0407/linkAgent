package com.link.linkagent.creator.feedback.controller;

import com.link.linkagent.creator.feedback.model.CreatorFeedbackAnalyzeRequest;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackChatRequest;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackChatResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackClassificationResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackDashboardResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackEvidenceIndexRequest;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackEvidenceIndexResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackEvidenceIndexStatusResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackFetchRequest;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackFetchJobResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackFetchResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackImportResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackItemFilter;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackItemsPage;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackReportResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackSaveRequest;
import com.link.linkagent.creator.feedback.service.CreatorFeedbackEvidenceIndexService;
import com.link.linkagent.creator.feedback.service.CreatorFeedbackService;
import com.link.linkagent.creator.report.job.CreatorReviewJobService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 评论弹幕反馈接口。
 * 围绕 taskId 挂载样例和分析报告，保证复盘阶段能复用同一条创作任务链路。
 */
@Validated
@RestController
@RequestMapping("/api/creator/tasks/{taskId}/feedback")
public class CreatorFeedbackController {

    private final CreatorFeedbackService creatorFeedbackService;
    // 索引/状态是独立于反馈 CRUD 的职责，直接注入索引服务，避免 CreatorFeedbackService 继续膨胀。
    private final CreatorFeedbackEvidenceIndexService creatorFeedbackEvidenceIndexService;
    private final CreatorReviewJobService reviewJobs;

    public CreatorFeedbackController(CreatorFeedbackService creatorFeedbackService,
                                     CreatorFeedbackEvidenceIndexService creatorFeedbackEvidenceIndexService,
                                     CreatorReviewJobService reviewJobs) {
        this.creatorFeedbackService = creatorFeedbackService;
        this.creatorFeedbackEvidenceIndexService = creatorFeedbackEvidenceIndexService;
        this.reviewJobs = reviewJobs;
    }

    @PostMapping
    public CreatorFeedbackResponse saveFeedback(
            @PathVariable
            @NotBlank(message = "任务ID不能为空")
            @Size(max = 64, message = "任务ID长度不能超过64个字符")
            String taskId,

            @Valid @RequestBody CreatorFeedbackSaveRequest request) {
        return creatorFeedbackService.saveFeedback(taskId, request);
    }

    @GetMapping
    public CreatorFeedbackResponse getFeedback(
            @PathVariable
            @NotBlank(message = "任务ID不能为空")
            @Size(max = 64, message = "任务ID长度不能超过64个字符")
            String taskId) {
        return creatorFeedbackService.getFeedback(taskId);
    }

    @PostMapping("/analyze")
    public CreatorFeedbackReportResponse analyze(
            @PathVariable
            @NotBlank(message = "任务ID不能为空")
            @Size(max = 64, message = "任务ID长度不能超过64个字符")
            String taskId,

            @Valid @RequestBody CreatorFeedbackAnalyzeRequest request) {
        return reviewJobs.analyzeFeedbackNow(taskId, request);
    }

    @GetMapping("/report")
    public CreatorFeedbackReportResponse getReport(
            @PathVariable
            @NotBlank(message = "任务ID不能为空")
            @Size(max = 64, message = "任务ID长度不能超过64个字符")
            String taskId) {
        return creatorFeedbackService.getReport(taskId);
    }

    @PostMapping(value = "/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public CreatorFeedbackImportResponse importFeedback(
            @PathVariable
            @NotBlank(message = "任务ID不能为空")
            @Size(max = 64, message = "任务ID长度不能超过64个字符")
            String taskId,

            @RequestParam("file")
            @NotNull(message = "导入文件不能为空")
            MultipartFile file) {
        return creatorFeedbackService.importFeedback(taskId, file);
    }

    @PostMapping("/fetch")
    public CreatorFeedbackFetchResponse fetchFeedback(
            @PathVariable
            @NotBlank(message = "任务ID不能为空")
            @Size(max = 64, message = "任务ID长度不能超过64个字符")
            String taskId,

            @Valid @RequestBody CreatorFeedbackFetchRequest request) {
        return creatorFeedbackService.fetchFeedback(taskId, request);
    }

    @PostMapping("/fetch-jobs")
    public ResponseEntity<CreatorFeedbackFetchJobResponse> enqueueFetch(
            @PathVariable @NotBlank @Size(max = 64) String taskId,
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 128) String requestKey,
            @Valid @RequestBody CreatorFeedbackFetchRequest request) {
        var job = creatorFeedbackService.enqueueFetch(taskId, requestKey, request);
        return job.status().isActive() ? ResponseEntity.accepted().body(job) : ResponseEntity.ok(job);
    }

    @GetMapping("/fetch-jobs/current")
    public ResponseEntity<CreatorFeedbackFetchJobResponse> getCurrentFetch(
            @PathVariable @NotBlank @Size(max = 64) String taskId) {
        return creatorFeedbackService.getCurrentFetch(taskId)
                .map(job -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(job))
                .orElseGet(() -> ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build());
    }

    @PostMapping("/fetch-jobs/{jobId}/cancel")
    public ResponseEntity<CreatorFeedbackFetchJobResponse> cancelFetch(
            @PathVariable @NotBlank @Size(max = 64) String taskId,
            @PathVariable @NotBlank @Size(max = 64) String jobId) {
        return ResponseEntity.of(creatorFeedbackService.cancelFetch(taskId, jobId));
    }

    @GetMapping("/dashboard")
    public CreatorFeedbackDashboardResponse getDashboard(
            @PathVariable
            @NotBlank(message = "任务ID不能为空")
            @Size(max = 64, message = "任务ID长度不能超过64个字符")
            String taskId) {
        return creatorFeedbackService.getDashboard(taskId);
    }

    @GetMapping("/classification")
    public ResponseEntity<CreatorFeedbackClassificationResponse> getClassification(
            @PathVariable @NotBlank @Size(max = 64) String taskId) {
        return creatorFeedbackService.getClassification(taskId)
                .map(status -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(status))
                .orElseGet(() -> ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build());
    }

    @PostMapping("/classification/retry")
    public ResponseEntity<CreatorFeedbackClassificationResponse> retryClassification(
            @PathVariable @NotBlank @Size(max = 64) String taskId) {
        return ResponseEntity.of(creatorFeedbackService.retryClassification(taskId));
    }

    @GetMapping("/items")
    public ResponseEntity<CreatorFeedbackItemsPage> listItems(
            @PathVariable @NotBlank @Size(max = 64) String taskId,
            @RequestParam(required = false) @Pattern(regexp = "COMMENT|DANMAKU") String sourceType,
            @RequestParam(required = false) @Size(max = 120) String query,
            @RequestParam(defaultValue = "true") boolean includeNoise,
            @RequestParam(defaultValue = "false") boolean byLikes,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(defaultValue = "12") @Min(1) @Max(50) int size) {
        var filter = new CreatorFeedbackItemFilter(sourceType, query == null || query.isBlank() ? null : query.strip(),
                includeNoise, byLikes);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(creatorFeedbackService.listItems(taskId, filter, page, size));
    }

    @PostMapping("/chat")
    public CreatorFeedbackChatResponse chat(
            @PathVariable
            @NotBlank(message = "任务ID不能为空")
            @Size(max = 64, message = "任务ID长度不能超过64个字符")
            String taskId,

            @Valid @RequestBody CreatorFeedbackChatRequest request) {
        return creatorFeedbackService.chat(taskId, request);
    }

    /**
     * 重建当前任务反馈证据索引。需要 RAG 业务开关与 Milvus 同时就绪，否则返回业务提示。
     */
    @PostMapping("/evidence-index/rebuild")
    public CreatorFeedbackEvidenceIndexResponse rebuildEvidenceIndex(
            @PathVariable
            @NotBlank(message = "任务ID不能为空")
            @Size(max = 64, message = "任务ID长度不能超过64个字符")
            String taskId,

            @Valid @RequestBody CreatorFeedbackEvidenceIndexRequest request) {
        return creatorFeedbackEvidenceIndexService.rebuild(taskId, request);
    }

    /**
     * 查询当前任务证据索引状态，供前端在反馈报告弹窗展示已索引/待索引/失败数量与当前检索模式。
     */
    @GetMapping("/evidence-index/status")
    public CreatorFeedbackEvidenceIndexStatusResponse getEvidenceIndexStatus(
            @PathVariable
            @NotBlank(message = "任务ID不能为空")
            @Size(max = 64, message = "任务ID长度不能超过64个字符")
            String taskId) {
        return creatorFeedbackEvidenceIndexService.status(taskId);
    }
}
