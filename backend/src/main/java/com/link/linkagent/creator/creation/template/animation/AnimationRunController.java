package com.link.linkagent.creator.creation.template.animation;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;

/**
 * 整片动画的异步运行入口。
 *
 * <p>为什么改成异步：单幕可能写代码、渲染、审片几分钟到半小时，浏览器同步等待一旦超时就变成「页面报失败、
 * 后台还在花钱」。这里一次 POST 只受理，之后靠持久状态查询；刷新页面不会重复付费。
 */
@RestController
@Validated
@ConditionalOnProperty(prefix = "creator.media", name = "enabled", havingValue = "true")
@RequestMapping("/api/creator/tasks/{taskId}/creation")
public class AnimationRunController {
    private static final String ID = "[A-Za-z0-9_-]{1,64}";
    private static final String KEY = "[A-Za-z0-9._:-]{8,96}";

    private final AnimationRunService runs;
    private final AnimationCompatAdapter adapter;

    public AnimationRunController(AnimationRunService runs, AnimationCompatAdapter adapter) {
        this.runs = runs;
        this.adapter = adapter;
    }

    /** 一次点击对应一个稳定幂等键；同键同内容返回原运行，同键不同内容返回冲突。 */
    public record StartRequest(
            // 0 表示调用方不校验修订号（例如刚创建的板）；正数必须与当前修订一致。
            @jakarta.validation.constraints.Min(value = 0, message = "故事板修订号不能为负")
            long expectedStoryboardRevision,
            @Pattern(regexp = "(?i)FILL_MISSING|REGENERATE|REPAIR", message = "模式只能是 FILL_MISSING / REGENERATE / REPAIR")
            String mode,
            @Size(max = 60, message = "一次最多提交 60 幕") List<@Pattern(regexp = ID) String> sceneIds,
            @Pattern(regexp = "(?i)AUTO|LOW|HIGH|MAX", message = "思考档位只能是 AUTO / LOW / HIGH / MAX") String effortPolicy,
            @NotNull(message = "必须给出本次运行的费用授权") @Positive(message = "费用授权必须为正")
            BigDecimal maxAdditionalCostCny,
            @Size(max = 2000, message = "修改要求最长 2000 字") String changeRequest,
            @Pattern(regexp = ID) String baseRevisionId) { }

    @PostMapping("/storyboards/{boardId}/animation-runs")
    public ResponseEntity<AnimationModels.RunView> start(
            @PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String boardId,
            @RequestHeader(value = "Idempotency-Key", required = false) @Pattern(regexp = KEY) String key,
            @RequestBody @Valid StartRequest request) {
        // 没有 key 就服务端生成一个：调用方拿不到它就无法证明「同一次点击」，这里至少保证这一次只创建一个运行。
        String requestId = key == null || key.isBlank() ? "srv-" + java.util.UUID.randomUUID() : key;
        var accepted = runs.accept(new AnimationRunService.Request(taskId, "default", boardId, requestId,
                request.expectedStoryboardRevision(), request.mode(), request.sceneIds(), request.effortPolicy(),
                request.maxAdditionalCostCny(), request.changeRequest(), request.baseRevisionId()));
        var view = runs.view(taskId, "default", accepted.runId());
        return ResponseEntity.status(HttpStatus.ACCEPTED).cacheControl(CacheControl.noStore())
                .header("Idempotency-Key", requestId).body(view);
    }

    /** 批量补齐前先报价：页面显示并提交这个金额，服务端再按单幕与运行双重上限收紧。 */
    @GetMapping("/storyboards/{boardId}/animation-runs:quote")
    public ResponseEntity<AnimationCompatAdapter.Quote> quote(@PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String boardId,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "1") int sceneCount) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(adapter.quote(taskId, "default", sceneCount));
    }

    @GetMapping("/animation-runs/{runId}")
    public ResponseEntity<AnimationModels.RunView> one(@PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String runId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(runs.view(taskId, "default", runId));
    }

    /** 刷新页面用：当前故事板下正在跑或刚暂停的运行。 */
    @GetMapping("/storyboards/{boardId}/animation-runs/active")
    public ResponseEntity<AnimationModels.RunView> active(@PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String boardId) {
        return runs.active(taskId, "default")
                .map(view -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(view))
                .orElseGet(() -> ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build());
    }

    /** 定向修改前读基准版本：页面不用猜 revisionId 才能提交 REPAIR。没有版本时返回 204。 */
    @GetMapping("/storyboards/{boardId}/scenes/{sceneId}/animation-revision")
    public ResponseEntity<?> revision(@PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String boardId,
            @PathVariable @Pattern(regexp = ID) String sceneId) {
        // 用 200 + null 表示「还没有版本」：204 没有响应体，前端拿不到可判定的值。
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(runs.latestRevision(taskId, "default", boardId, sceneId).orElse(null));
    }

    @PostMapping("/animation-runs/{runId}:cancel")
    public ResponseEntity<AnimationModels.RunView> cancel(@PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String runId) {
        runs.cancel(taskId, "default", runId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(runs.view(taskId, "default", runId));
    }

    /** 只继续未发或纯本地步骤；费用未知与输入变更要先处理，不能被继续按钮绕过。 */
    /** 确认待核实费用；charged=true 按预留上限计入，false 表示确认供应商未计费。 */
    @PostMapping("/animation-runs/{runId}:confirm-cost")
    public ResponseEntity<AnimationRunService.CostConfirmation> confirmCost(
            @PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String runId,
            @RequestBody(required = false) ConfirmCost request) {
        boolean charged = request == null || request.charged() == null || request.charged();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(runs.confirmCost(taskId, "default", runId, charged));
    }

    /** 缺省按「确实计费」处理：宁可按上限多记一笔，也不要把真实花费当成 0。 */
    public record ConfirmCost(Boolean charged) { }

    @PostMapping("/animation-runs/{runId}:resume")
    public ResponseEntity<AnimationModels.RunView> resume(@PathVariable @Pattern(regexp = ID) String taskId,
            @PathVariable @Pattern(regexp = ID) String runId) {
        runs.resume(taskId, "default", runId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(runs.view(taskId, "default", runId));
    }
}
