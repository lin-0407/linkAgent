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
    private final SceneTemplateGenerator generator;
    private final SceneRerenderService rerender;
    private final TemplateRegistry registry;
    private final TemplateProgressService progress;

    public TemplateContractController(TemplateContractService service, SceneTemplateService templates,
            SceneTemplateGenerator generator, SceneRerenderService rerender, TemplateRegistry registry,
            TemplateProgressService progress) {
        this.service = service;
        this.templates = templates;
        this.generator = generator;
        this.rerender = rerender;
        this.registry = registry;
        this.progress = progress;
    }

    /** effort 只对「重新生成」有效，可选值 low / high / max。 */
    public record SceneRerenderRequest(String mode,
            @jakarta.validation.constraints.Pattern(regexp = "(?i)low|high|max") String effort) { }

    /** regenerate=true 时忽略已有产物重新生成；默认复用同一批输入的冻结版本。 */
    public record SceneTemplateRequest(@jakarta.validation.constraints.NotBlank String sceneId, Boolean regenerate,
            @jakarta.validation.constraints.Pattern(regexp = "(?i)low|high|max") String effort) { }

    /**
     * 生成一幕的代码动画并登记成模板版本。
     * 只有 ACCEPTED 自动接入整片；WARNING 与未检查状态要显式确认。
     */
    @PostMapping("/storyboards/{boardId}/scene-templates")
    public ResponseEntity<Object> sceneTemplate(@PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String boardId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody @jakarta.validation.Valid SceneTemplateRequest request) throws Exception {
        try {
            var result = generator.generate(taskId, "default", boardId, request.sceneId(),
                    Boolean.TRUE.equals(request.regenerate()), request.effort(), key);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .header("Idempotency-Key", key == null ? "" : key).body(result);
        } catch (com.link.linkagent.creator.creation.template.animation.AnimationCompatAdapter.InFlight inFlight) {
            // 兼容入口不能无限等：仍在跑就返回 202 + runId，调用方改查持久状态，不重新提交、不二次计费。
            var payload = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                    .put("code", "RUN_IN_PROGRESS").put("runId", inFlight.runId())
                    .put("sessionId", inFlight.sessionId()).put("status", inFlight.status())
                    .put("pollUrl", "/api/creator/tasks/" + taskId + "/creation/animation-runs/" + inFlight.runId());
            return ResponseEntity.accepted().cacheControl(CacheControl.noStore())
                    .header("Idempotency-Key", key == null ? "" : key).body(payload);
        } catch (IllegalStateException error) {
            return ResponseEntity.unprocessableEntity().cacheControl(CacheControl.noStore())
                    .body(SceneTemplateService.error("SCENE_TEMPLATE_FAILED", error.getMessage()));
        } catch (org.springframework.web.server.ResponseStatusException error) {
            return ResponseEntity.status(error.getStatusCode()).cacheControl(CacheControl.noStore())
                    .body(SceneTemplateService.error("SCENE_TEMPLATE_REJECTED",
                            error.getReason() == null ? "请求未通过校验" : error.getReason()));
        }
    }

    /**
     * 只重渲一幕：默认 AUTO（有可用版本就复用，否则重新生成）。
     * 模式只影响花不花钱，不改变质量门——重渲同样要过产物校验、质量门与审片。
     */
    @PostMapping("/storyboards/{boardId}/scenes/{sceneId}:rerender")
    public ResponseEntity<Object> rerenderScene(@PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String boardId,
            @PathVariable @Pattern(regexp = ID) String sceneId,
            @RequestBody(required = false) SceneRerenderRequest request) {
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(rerender.rerender(taskId, "default", boardId, sceneId,
                            request == null ? null : request.mode(),
                            request == null ? null : request.effort()));
        } catch (IllegalArgumentException | IllegalStateException error) {
            return ResponseEntity.unprocessableEntity().cacheControl(CacheControl.noStore())
                    .body(SceneTemplateService.error("SCENE_RERENDER_FAILED", error.getMessage()));
        } catch (Exception error) {
            return ResponseEntity.internalServerError().cacheControl(CacheControl.noStore())
                    .body(SceneTemplateService.error("SCENE_RERENDER_FAILED", "重渲失败，请稍后重试"));
        }
    }

    /** 按幕费用与耗时：模板版本与 Agent 步骤合并统计，界面据此显示「这一幕花了多少」。 */
    @GetMapping("/storyboards/{boardId}/scenes:usage")
    public ResponseEntity<java.util.List<SceneRerenderService.SceneCost>> sceneUsage(
            @PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String boardId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(rerender.costs(taskId, "default", boardId));
    }

    /** 每一幕的模板状态与原因，界面据此显示「可用 / 待确认 / 已停用 / 失败」。 */
    @GetMapping("/storyboards/{boardId}/scene-templates")
    public ResponseEntity<java.util.List<TemplateRegistry.SceneTemplateView>> list(
            @PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String boardId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(registry.view(taskId, "default", boardId));
    }

    /** 整片画面覆盖：控制台据此提示「这一片有几幕真的用了 AI 画面」。 */
    @GetMapping("/storyboards/{boardId}/scene-templates:coverage")
    public ResponseEntity<TemplateRegistry.Coverage> coverage(@PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String boardId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(registry.coverage(taskId, "default", boardId));
    }

    /**
     * 正在生成的幕与所处阶段：界面在等待同步生成接口时轮询这里，把「卡在 1/18」变成真实阶段。
     * 只读进程内状态，不查库，可以按秒调用。
     */
    @GetMapping("/storyboards/{boardId}/scene-templates:progress")
    public ResponseEntity<java.util.List<TemplateProgressService.Active>> sceneProgress(
            @PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String boardId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(progress.active(taskId, "default", boardId));
    }

    @PostMapping("/storyboards/{boardId}/scene-templates/{templateId}:confirm")
    public ResponseEntity<TemplateRegistry.SceneTemplateView> confirm(@PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String boardId,
            @PathVariable @Pattern(regexp = ID) String templateId) {
        registry.confirm(taskId, "default", templateId);
        return one(taskId, boardId, templateId);
    }

    @PostMapping("/storyboards/{boardId}/scene-templates/{templateId}:disable")
    public ResponseEntity<TemplateRegistry.SceneTemplateView> disable(@PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String boardId,
            @PathVariable @Pattern(regexp = ID) String templateId) {
        registry.disable(taskId, "default", templateId);
        return one(taskId, boardId, templateId);
    }

    @PostMapping("/storyboards/{boardId}/scene-templates/{templateId}:enable")
    public ResponseEntity<TemplateRegistry.SceneTemplateView> enable(@PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String boardId,
            @PathVariable @Pattern(regexp = ID) String templateId) {
        registry.enable(taskId, "default", templateId);
        return one(taskId, boardId, templateId);
    }

    private ResponseEntity<TemplateRegistry.SceneTemplateView> one(String taskId, String boardId, String templateId) {
        return registry.view(taskId, "default", boardId).stream()
                .filter(view -> templateId.equals(view.templateId()))
                .findFirst()
                .map(view -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(view))
                .orElseGet(() -> ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build());
    }

    @GetMapping("/scene-templates:status")
    public ResponseEntity<JsonNode> templateStatus() {
        var node = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("rendererReady", templates.rendererReady())
                .put("rendererVersion", templates.rendererVersion())
                .put("kitHash", templates.rendererKitHash());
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
