package com.link.linkagent.creator.feedback.service;

import com.link.linkagent.creator.feedback.mapper.CreatorFeedbackFetchJobMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@ConditionalOnProperty(prefix = "creator.media", name = "enabled", havingValue = "true")
public class CreatorFeedbackFetchWorker {
    private static final Logger log = LoggerFactory.getLogger(CreatorFeedbackFetchWorker.class);

    private final CreatorFeedbackFetchJobMapper mapper;
    private final CreatorFeedbackService feedbackService;
    private final AtomicBoolean busy = new AtomicBoolean();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "feedback-fetch-worker");
        thread.setDaemon(true);
        return thread;
    });

    public CreatorFeedbackFetchWorker(CreatorFeedbackFetchJobMapper mapper, CreatorFeedbackService feedbackService) {
        this.mapper = mapper;
        this.feedbackService = feedbackService;
    }

    @Scheduled(fixedDelay = 1500)
    public void poll() {
        mapper.expireRunning();
        if (!busy.compareAndSet(false, true)) return;
        executor.submit(() -> {
            try {
                mapper.findNextQueued().ifPresent(job -> {
                    if (mapper.claim(job.jobId()) > 0) feedbackService.runFetchJob(job);
                });
            } catch (ResponseStatusException exception) {
                // 可预期的读取失败已经写入作业结果，由页面恢复和展示。
                log.debug("B 站反馈读取未完成（{}）", exception.getStatusCode().value());
            } catch (RuntimeException exception) {
                log.warn("B 站反馈读取作业执行失败", exception);
            } finally {
                busy.set(false);
            }
        });
    }

    @PreDestroy
    public void close() {
        executor.shutdownNow();
    }
}
