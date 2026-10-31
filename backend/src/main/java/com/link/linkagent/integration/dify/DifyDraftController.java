package com.link.linkagent.integration.dify;

import com.link.linkagent.creator.creation.draft.DraftModels.Start;
import com.link.linkagent.creator.creation.draft.DraftModels.View;
import com.link.linkagent.creator.creation.draft.DraftModels.Workspace;
import com.link.linkagent.creator.creation.draft.DraftService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

/** 复用初稿服务的授权、幂等和持久任务，集成请求不另起一套制作调度。 */
@RestController
@Validated
@ConditionalOnProperty(name = {"linkagent.integrations.dify.enabled", "creator.media.enabled"}, havingValue = "true")
@RequestMapping("/api/integrations/dify/tasks/{taskId}/drafts")
public class DifyDraftController {
    private static final String ID = "[A-Za-z0-9_-]{1,64}";
    private final DraftService service;

    public DifyDraftController(DraftService service) { this.service = service; }

    @GetMapping
    public ResponseEntity<Workspace> workspace(@PathVariable @Pattern(regexp = ID) String taskId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.workspace(taskId, "default"));
    }

    @PostMapping
    public ResponseEntity<View> start(@PathVariable @Pattern(regexp = ID) String taskId,
            @RequestHeader(value = "Idempotency-Key", required = false) @NotBlank @Size(max = 128) String key,
            @RequestBody @Valid Start input) {
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(service.start(taskId, "default", key, input));
    }

    @GetMapping("/{draftId}")
    public ResponseEntity<View> get(@PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String draftId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.get(taskId, "default", draftId));
    }

    @PostMapping("/{draftId}:cancel")
    public ResponseEntity<View> cancel(@PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String draftId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.cancel(taskId, "default", draftId));
    }
}
