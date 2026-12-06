package com.link.linkagent.creator.task.service;

import com.link.linkagent.creator.feedback.model.CreatorFeedbackFetchJobResponse.Status;
import com.link.linkagent.creator.report.job.CreatorReviewJobResponse.Stage;
import com.link.linkagent.creator.task.mapper.CreatorProjectMapper;
import com.link.linkagent.creator.task.mapper.CreatorProjectMapper.Row;
import com.link.linkagent.creator.task.model.CreatorProjectPage;
import com.link.linkagent.creator.task.model.CreatorProjectPage.Project;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class CreatorProjectService {

    private final CreatorProjectMapper mapper;

    public CreatorProjectService(CreatorProjectMapper mapper) {
        this.mapper = mapper;
    }

    @Transactional(readOnly = true)
    public CreatorProjectPage list(String query, String phase, String legacyStatus, boolean ascending, int requestedPage, int size) {
        String keyword = query.strip();
        long total = mapper.countProjects(keyword, phase, legacyStatus);
        long lastPage = Math.max(1, (total + size - 1) / size);
        int page = (int) Math.min(requestedPage, lastPage);
        List<Project> items = total == 0 ? List.of() : mapper
                .listProjects(keyword, phase, legacyStatus, ascending, size, (page - 1L) * size)
                .stream().map(this::toProject).toList();
        return new CreatorProjectPage(items, total, page, size);
    }

    private Project toProject(Row row) {
        if (row.feedbackFetchStatus() != null && row.feedbackFetchStatus().isActive()) {
            String activity = switch (row.feedbackFetchStatus()) {
                case QUEUED -> "FEEDBACK_READ_QUEUED";
                case IMPORTING -> "FEEDBACK_SAVING";
                default -> "FEEDBACK_READING";
            };
            return project(row, activity, "feedback", null, null, true);
        }
        if (row.reviewStage() != null) {
            boolean queued = "QUEUED".equals(row.reviewStatus());
            if (row.reviewStage() == Stage.FEEDBACK) {
                return project(row, queued ? "FEEDBACK_ANALYSIS_QUEUED" : "FEEDBACK_ANALYZING",
                        "feedback", null, null, true);
            }
            return project(row, queued ? "OVERALL_QUEUED" : "OVERALL_GENERATING", "report", null, null, true);
        }
        return switch (row.phase()) {
            case "REPORT" -> project(row, switch (row.status()) {
                case "ANALYZED" -> "REVIEWED";
                case "ARCHIVED" -> "ARCHIVED";
                default -> "REPORT_PENDING";
            }, "report", null, null, false);
            case "FEEDBACK" -> {
                String activity = row.feedbackFetchStatus() == Status.FAILED ? "FEEDBACK_READ_FAILED"
                        : "FEEDBACK_COLLECTING".equals(row.status()) ? "FEEDBACK_PENDING" : "BOUND";
                yield project(row, activity, "feedback", null, null, false);
            }
            case "SCREENING" -> screening(row);
            default -> creation(row);
        };
    }

    private Project creation(Row row) {
        if ("DRAFT".equals(row.status()) && row.interactive()) {
            return switch (row.draftStatus()) {
                case "PREPARING" -> project(row, "DRAFT_PREPARING", "drafts", row.draftVersion(), null, true);
                case "EXECUTING" -> project(row, "DRAFT_RENDERING", "drafts", row.draftVersion(), null, true);
                case "CANCEL_REQUESTED" -> project(row, "DRAFT_STOPPING", "drafts", row.draftVersion(), null, true);
                case "WAITING_USER" -> project(row, "DRAFT_WAITING", "drafts", row.draftVersion(), null, false);
                case "COMPLETED" -> project(row, row.playable() ? "DRAFT_READY" : "DRAFT_UNAVAILABLE",
                        "drafts", row.draftVersion(), null, false);
                case "CANCELLED" -> project(row, "DRAFT_STOPPED", "drafts", row.draftVersion(), null, false);
                case null, default -> project(row, "IDEA", "drafts", null, null, false);
            };
        }
        if ("CONFIRMED".equals(row.planningStatus()) && row.planConfirmed()) {
            return project(row, "PLANNED", null, null, null, false);
        }
        if ("RUNNING".equals(row.planningStatus())) {
            return project(row, "PLANNING", null, null, null, true);
        }
        return project(row, "MATERIALS", null, null, null, false);
    }

    private Project screening(Row row) {
        if ("VERIFYING".equals(row.uploadStatus())) {
            return trial(row, "UPLOAD_VERIFYING", null, true);
        }
        if (row.uploadStatus() != null) {
            return trial(row, "UPLOAD_PENDING", null, false);
        }
        if (("UPLOADED".equals(row.mediaStatus()) || "PROBE_FAILED".equals(row.mediaStatus()))
                && ("QUEUED".equals(row.processingStatus()) || "RUNNING".equals(row.processingStatus()))) {
            return trial(row, "MEDIA_PREPARING", null, true);
        }
        return switch (row.mediaStatus()) {
            case "PROBING" -> trial(row, "PROBING", null, true);
            case "PROBE_FAILED", "UPLOAD_FAILED" -> trial(row, "MEDIA_FAILED", null, false);
            case "UPLOADED" -> trial(row, "PROBE_PENDING", null, false);
            case "READY_FOR_REVIEW" -> switch (row.processingStatus()) {
                case "QUEUED", "RUNNING" -> trial(row, "PROCESSING", row.processingPercent(), true);
                case "FAILED", "CANCELLED" -> trial(row, "PROCESSING_STOPPED", null, false);
                case "COMPLETED" -> switch (row.trialStatus()) {
                    case "QUEUED", "RUNNING", "RETRY_WAIT", "CANCEL_REQUESTED" -> trial(row, "TRIAL_RUNNING", row.trialPercent(), true);
                    case "FAILED", "CANCELLED" -> trial(row, "TRIAL_STOPPED", null, false);
                    case "COMPLETED" -> trial(row, row.bindingStatus() == null ? "TRIAL_DONE" : "BINDING_PENDING", null, false);
                    case null, default -> trial(row, "TRIAL_PENDING", null, false);
                };
                case null, default -> trial(row, "PROCESSING_PENDING", null, false);
            };
            case null, default -> trial(row, "MEDIA_PENDING", null, false);
        };
    }

    private Project trial(Row row, String activity, Integer percent, boolean running) {
        Integer progress = percent != null && percent > 0 && percent < 100 ? percent : null;
        return project(row, activity, "preflight", null, progress, running);
    }

    private Project project(Row row, String activity, String step, Integer version, Integer progress, boolean running) {
        return new Project(row.taskId(), row.taskName(), row.videoType(), row.phase(), activity, step,
                version == null ? null : row.draftId(), version, progress, running, row.activityAt());
    }
}
