package com.link.linkagent.creator.report.job;

import com.link.linkagent.creator.feedback.model.CreatorFeedbackAnalyzeRequest;
import com.link.linkagent.creator.report.model.CreatorReportAnalyzeRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@Validated
@RestController
@RequestMapping("/api/creator/tasks/{taskId}/review-jobs")
public class CreatorReviewJobController {
    private final CreatorReviewJobService service;

    public CreatorReviewJobController(CreatorReviewJobService service) {
        this.service = service;
    }

    @PostMapping("/feedback")
    public ResponseEntity<CreatorReviewJobResponse> enqueueFeedback(
            @PathVariable @NotBlank @Size(max = 64) String taskId,
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 128) String key,
            @Valid @RequestBody CreatorFeedbackAnalyzeRequest request) {
        return receipt(service.enqueueFeedback(taskId, key, request));
    }

    @PostMapping("/overall")
    public ResponseEntity<CreatorReviewJobResponse> enqueueReport(
            @PathVariable @NotBlank @Size(max = 64) String taskId,
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 128) String key,
            @Valid @RequestBody CreatorReportAnalyzeRequest request) {
        return receipt(service.enqueueReport(taskId, key, request));
    }

    @GetMapping("/current")
    public ResponseEntity<List<CreatorReviewJobResponse>> current(
            @PathVariable @NotBlank @Size(max = 64) String taskId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.current(taskId));
    }

    private ResponseEntity<CreatorReviewJobResponse> receipt(CreatorReviewJobResponse job) {
        return job.status().isActive() ? ResponseEntity.accepted().body(job) : ResponseEntity.ok(job);
    }
}
