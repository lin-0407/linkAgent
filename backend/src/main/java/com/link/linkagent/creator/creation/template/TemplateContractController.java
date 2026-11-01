package com.link.linkagent.creator.creation.template;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

/** 模板作者拿这份契约写动画，不需要接触配音、字幕与素材的内部结构。 */
@RestController
@Validated
@ConditionalOnProperty(prefix = "creator.media", name = "enabled", havingValue = "true")
@RequestMapping("/api/creator/tasks/{taskId}/creation")
public class TemplateContractController {

    private static final String ID = "[A-Za-z0-9_-]{1,64}";

    private final TemplateContractService service;

    public TemplateContractController(TemplateContractService service) {
        this.service = service;
    }

    @GetMapping("/storyboards/{boardId}/facts")
    public ResponseEntity<JsonNode> facts(@PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String boardId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.facts(taskId, "default", boardId));
    }

    @GetMapping("/storyboards/{boardId}/template-contract")
    public ResponseEntity<JsonNode> contract(@PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String boardId,
            @RequestParam(required = false) String sceneId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.contract(taskId, "default", boardId, sceneId));
    }
}
