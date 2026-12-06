package com.link.linkagent.creator.report.job;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.agent.multi.MultiAgentExecutionContext;
import com.link.linkagent.common.util.TextUtil;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackAnalyzeRequest;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackReportResponse;
import com.link.linkagent.creator.feedback.service.CreatorFeedbackService;
import com.link.linkagent.creator.report.job.CreatorReviewJobMapper.Job;
import com.link.linkagent.creator.report.job.CreatorReviewJobResponse.Stage;
import com.link.linkagent.creator.report.job.CreatorReviewJobResponse.Status;
import com.link.linkagent.creator.report.model.CreatorReportAnalyzeRequest;
import com.link.linkagent.creator.report.model.CreatorReportResponse;
import com.link.linkagent.creator.report.service.CreatorReportService;
import com.link.linkagent.creator.task.mapper.CreatorTaskMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

@Service
public class CreatorReviewJobService {
    private static final Logger log = LoggerFactory.getLogger(CreatorReviewJobService.class);
    private static final Duration EXECUTION_LIMIT = Duration.ofMinutes(8);
    private final CreatorReviewJobMapper mapper;
    private final CreatorTaskMapper taskMapper;
    private final CreatorFeedbackService feedback;
    private final CreatorReportService reports;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final ScheduledExecutorService leases = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "creator-review-lease");
        thread.setDaemon(true);
        return thread;
    });

    public CreatorReviewJobService(CreatorReviewJobMapper mapper, CreatorTaskMapper taskMapper,
                                   CreatorFeedbackService feedback, CreatorReportService reports,
                                   ObjectMapper objectMapper, TransactionTemplate transactionTemplate) {
        this.mapper = mapper;
        this.taskMapper = taskMapper;
        this.feedback = feedback;
        this.reports = reports;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
    }

    public CreatorReviewJobResponse enqueueFeedback(String taskId, String key, CreatorFeedbackAnalyzeRequest request) {
        return start(taskId, Stage.FEEDBACK, key, request, false).response();
    }

    public CreatorReviewJobResponse enqueueReport(String taskId, String key, CreatorReportAnalyzeRequest request) {
        return start(taskId, Stage.OVERALL, key, request, false).response();
    }

    public List<CreatorReviewJobResponse> current(String taskId) {
        String id = taskId.trim();
        if (taskMapper.findTaskByTaskId(id).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "创作任务不存在");
        }
        return mapper.listCurrent(id).stream().map(Job::response).toList();
    }

    public CreatorFeedbackReportResponse analyzeFeedbackNow(String taskId, CreatorFeedbackAnalyzeRequest request) {
        Job job = start(taskId, Stage.FEEDBACK, UUID.randomUUID().toString(), request, true);
        return execute(job, false, () -> analyzeFeedback(job, request));
    }

    public CreatorReportResponse analyzeReportNow(String taskId, CreatorReportAnalyzeRequest request) {
        Job job = start(taskId, Stage.OVERALL, UUID.randomUUID().toString(), request, true);
        return execute(job, false, () -> analyzeReport(job, request));
    }

    private Job start(String taskId, Stage stage, String key, Object request, boolean runNow) {
        String id = taskId.trim();
        String requestKey = key.trim();
        String inputJson = writeInput(request);
        return transactionTemplate.execute(status -> {
            taskMapper.lockTaskForDeletion(id)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "创作任务不存在"));
            var previous = mapper.findByRequest(id, stage, requestKey);
            if (previous.isPresent()) {
                Job job = previous.get();
                if (!request.equals(readInput(job.inputJson(), request.getClass()))) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "生成要求有变化，请重新提交");
                }
                return job;
            }
            if (mapper.listCurrent(id).stream().anyMatch(job -> job.status().isActive())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "此项目已有生成任务，可查看当前进度");
            }
            String inputKey = stage == Stage.FEEDBACK ? feedback.currentAnalysisSource(id) : reports.currentAnalysisSource(id);
            Job job = new Job(UUID.randomUUID().toString(), id, stage, requestKey, inputKey, inputJson,
                    Status.QUEUED, null, null, null);
            // 总体复盘依赖反馈分析，同一个项目同一时间只受理一次模型生成。
            mapper.dismiss(id, stage);
            mapper.enqueue(job);
            if (runNow && mapper.claim(job.jobId()) != 1) throw inactiveJob();
            return job;
        });
    }

    void runQueued(Job job) {
        if (mapper.claim(job.jobId()) != 1) return;
        execute(job, true, () -> switch (job.stage()) {
            case FEEDBACK -> analyzeFeedback(job, readInput(job.inputJson(), CreatorFeedbackAnalyzeRequest.class));
            case OVERALL -> analyzeReport(job, readInput(job.inputJson(), CreatorReportAnalyzeRequest.class));
        });
    }

    private CreatorFeedbackReportResponse analyzeFeedback(Job job, CreatorFeedbackAnalyzeRequest request) {
        return feedback.analyze(job.taskId(), request, job.inputKey(), reportId -> complete(job, reportId));
    }

    private CreatorReportResponse analyzeReport(Job job, CreatorReportAnalyzeRequest request) {
        return reports.analyze(job.taskId(), request, job.inputKey(), reportId -> complete(job, reportId));
    }

    private void complete(Job job, String reportId) {
        // 回执随报告一起提交。失联后才返回的模型结果会触发整笔写入回滚。
        if (mapper.complete(job.jobId(), reportId) != 1) throw inactiveJob();
    }

    private <T> T execute(Job job, boolean background, Supplier<T> action) {
        if (!mapper.isRunning(job.jobId())) throw inactiveJob();
        Thread runner = Thread.currentThread();
        AtomicBoolean stopped = new AtomicBoolean();
        AtomicBoolean finished = new AtomicBoolean();
        long deadline = System.nanoTime() + EXECUTION_LIMIT.toNanos();
        var heartbeat = leases.scheduleWithFixedDelay(() -> {
            try {
                boolean timedOut = System.nanoTime() >= deadline;
                if (timedOut) mapper.fail(job.jobId(), Status.FAILED, "生成耗时过长，可以重新生成。");
                if (timedOut || mapper.renew(job.jobId()) != 1) {
                    synchronized (finished) {
                        if (!finished.get()) {
                            stopped.set(true);
                            runner.interrupt();
                        }
                    }
                }
            } catch (RuntimeException exception) {
                log.warn("生成任务 {} 续期失败", job.jobId());
            }
        }, 10, 10, TimeUnit.SECONDS);
        // 后台生成复用带超时的模型请求，明确失败后由创作者决定何时再发起一次。
        try (var ignored = MultiAgentExecutionContext.open(background ? stopped : MultiAgentExecutionContext.current())) {
            return action.get();
        } catch (ResponseStatusException exception) {
            int code = exception.getStatusCode().value();
            Status status = code == 400 || code == 404 || code == 409 ? Status.SUPERSEDED : Status.FAILED;
            mapper.fail(job.jobId(), status, TextUtil.abbreviateWithSuffix(
                    TextUtil.trimToDefault(exception.getReason(), "这次生成未完成，可以重新生成。"), 500, "…"));
            throw exception;
        } catch (RuntimeException exception) {
            mapper.fail(job.jobId(), Status.FAILED, "这次生成未完成，可以重新生成。");
            throw exception;
        } finally {
            synchronized (finished) {
                finished.set(true);
                if (stopped.get()) Thread.interrupted();
            }
            heartbeat.cancel(false);
        }
    }

    private ResponseStatusException inactiveJob() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "此次生成已结束，请查看当前结果");
    }

    private String writeInput(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("无法保存生成要求", exception);
        }
    }

    private <T> T readInput(String json, Class<T> type) {
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("无法读取生成要求", exception);
        }
    }

    @PreDestroy
    public void close() {
        leases.shutdownNow();
    }
}
