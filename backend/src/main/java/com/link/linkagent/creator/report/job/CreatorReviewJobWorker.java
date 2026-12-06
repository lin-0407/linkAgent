package com.link.linkagent.creator.report.job;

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
public class CreatorReviewJobWorker {
    private static final Logger log = LoggerFactory.getLogger(CreatorReviewJobWorker.class);
    private final CreatorReviewJobMapper mapper;
    private final CreatorReviewJobService service;
    private final AtomicBoolean busy = new AtomicBoolean();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "creator-review-worker");
        thread.setDaemon(true);
        return thread;
    });

    public CreatorReviewJobWorker(CreatorReviewJobMapper mapper, CreatorReviewJobService service) {
        this.mapper = mapper;
        this.service = service;
    }

    @Scheduled(fixedDelay = 1500)
    public void poll() {
        mapper.expireRunning();
        if (!busy.compareAndSet(false, true)) return;
        executor.submit(() -> {
            try {
                mapper.findNextQueued().ifPresent(service::runQueued);
            } catch (ResponseStatusException exception) {
                log.debug("项目生成未完成（{}）", exception.getStatusCode().value());
            } catch (RuntimeException exception) {
                log.warn("项目生成作业失败", exception);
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
