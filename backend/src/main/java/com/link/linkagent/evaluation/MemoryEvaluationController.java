package com.link.linkagent.evaluation;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 只在显式启用的独立评测实例注册，普通创作部署不增加导入和删除入口。 */
@Validated
@RestController
@Profile("evaluation")
@ConditionalOnProperty(prefix = "agent.evaluation", name = "enabled", havingValue = "true")
@RequestMapping("/api/evaluation")
public class MemoryEvaluationController {
    private final MemoryEvaluationService service;

    public MemoryEvaluationController(MemoryEvaluationService service) {
        this.service = service;
    }

    @GetMapping("/capabilities")
    public Map<String, Object> capabilities() {
        return service.capabilities();
    }

    @PostMapping("/memory/cases")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> start(@Valid @RequestBody MemoryEvaluationRequest request) {
        return service.start(request);
    }

    @GetMapping("/memory/cases/{id}")
    public Map<String, Object> get(@PathVariable @NotBlank @Size(max = 100) String id) {
        return service.get(id);
    }

    @PostMapping("/memory/cases/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable @NotBlank @Size(max = 100) String id) {
        return service.cancel(id);
    }

    @DeleteMapping("/memory/cases/{id}")
    public Map<String, Object> delete(@PathVariable @NotBlank @Size(max = 100) String id) {
        return service.delete(id);
    }

    public record JudgeRequest(@NotBlank @Size(max = 1000000) String prompt) {
    }

    @PostMapping("/judge")
    public Map<String, Object> judge(@Valid @RequestBody JudgeRequest request) {
        return service.judge(request.prompt());
    }
}
