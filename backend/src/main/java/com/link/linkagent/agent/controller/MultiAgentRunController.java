package com.link.linkagent.agent.controller;

import com.link.linkagent.agent.multi.MultiAgentJournal;
import com.link.linkagent.agent.multi.MultiAgentOrchestrator;
import com.link.linkagent.agent.multi.MultiAgentRetryHistory;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/** 多 Agent 的检查点只供所属会话查看，重试必须由用户主动触发。 */
@RestController
@RequestMapping("/api/agent/multi-runs")
public class MultiAgentRunController {
    private final MultiAgentJournal journal;
    private final MultiAgentOrchestrator orchestrator;
    private final MultiAgentRetryHistory history;

    public MultiAgentRunController(MultiAgentJournal journal, MultiAgentOrchestrator orchestrator,
                                   MultiAgentRetryHistory history) {
        this.journal = journal;
        this.orchestrator = orchestrator;
        this.history = history;
    }

    @GetMapping
    public List<MultiAgentJournal.RunView> list(@RequestParam String sessionId) {
        try { return journal.list(sessionId); }
        catch (IllegalArgumentException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage()); }
    }

    public record RetryRequest(@NotBlank String sessionId) { }
    public record RetryResponse(MultiAgentJournal.RunView run, boolean historyRecorded) { }

    @PostMapping("/{runId}/retry")
    public RetryResponse retry(@PathVariable String runId, @Valid @RequestBody RetryRequest request) {
        try {
            var result = orchestrator.retry(request.sessionId(), runId);
            boolean saved = history.append(request.sessionId(), result.finalAnswer());
            var run = journal.list(request.sessionId()).stream().filter(value -> value.runId().equals(runId))
                    .findFirst().orElseThrow(() -> new IllegalStateException("重试结果未找到"));
            return new RetryResponse(run, saved);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }
}
