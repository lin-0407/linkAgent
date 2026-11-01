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
    private final SceneTemplateService templates;

    public TemplateContractController(TemplateContractService service, SceneTemplateService templates) {
        this.service = service;
        this.templates = templates;
    }

    public record SceneTemplateRequest(@jakarta.validation.constraints.NotBlank String sceneId) { }

    /** 先只做「看一眼」：生成一幕的代码动画并返回可播放地址，不写库、不改故事板。 */
    @PostMapping("/storyboards/{boardId}/scene-templates")
    public ResponseEntity<Object> sceneTemplate(@PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String boardId,
            @RequestBody @jakarta.validation.Valid SceneTemplateRequest request) throws Exception {
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(templates.generate(taskId, "default", boardId, request.sceneId()));
        } catch (IllegalStateException error) {
            return ResponseEntity.unprocessableEntity().cacheControl(CacheControl.noStore())
                    .body(SceneTemplateService.error("SCENE_TEMPLATE_FAILED", error.getMessage()));
        }
    }

    @GetMapping("/scene-templates:status")
    public ResponseEntity<JsonNode> templateStatus() {
        var node = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("rendererReady", templates.rendererReady());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(node);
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
