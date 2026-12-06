package com.link.linkagent.creator.creation.draft;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@ConditionalOnProperty(prefix = "creator.media", name = "enabled", havingValue = "true")
@RequestMapping("/api/creator/tasks/{taskId}/creation/drafts")
public class DraftScreeningController {
    private static final String ID = "[A-Za-z0-9_-]{1,64}";
    private final DraftScreeningService service;

    public DraftScreeningController(DraftScreeningService service) {
        this.service = service;
    }

    public record SendToScreening(@NotNull @PositiveOrZero Long expectedWorkspaceRevision) {
    }

    @PostMapping("/{draftId}:send-to-screening")
    public ResponseEntity<DraftScreeningService.ScreeningVersion> sendToScreening(
            @PathVariable @Pattern(regexp = ID) String taskId, @PathVariable @Pattern(regexp = ID) String draftId,
            @RequestBody @Valid SendToScreening request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.sendToScreening(taskId, "default", draftId, request.expectedWorkspaceRevision()));
    }
}
