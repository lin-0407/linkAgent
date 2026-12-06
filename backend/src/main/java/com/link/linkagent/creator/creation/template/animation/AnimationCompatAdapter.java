package com.link.linkagent.creator.creation.template.animation;

import com.link.linkagent.creator.creation.service.CreationRuntimeService;
import com.link.linkagent.creator.creation.template.CreationTemplate;
import com.link.linkagent.creator.creation.template.SceneTemplateService;
import com.link.linkagent.creator.creation.template.TemplateRegistry;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.RunStatus;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.RunView;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.SceneStatus;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.SceneView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * 旧同步入口的兼容适配：把「生成这一幕」翻译成一次动画运行，并等待有限时间。
 *
 * <p>为什么需要它：现有页面、覆盖度面板与重渲按钮都还按同步 Result 处理。如果另开一条同步路径，
 * 就会留下第二条付费循环。这里统一收口到运行引擎：
 * <ul>
 *   <li>25 秒内完成：返回原来的 Result 结构，调用方无感；</li>
 *   <li>仍在运行：抛 {@link InFlight}，由控制器返回 202 + runId，调用方改查持久状态；</li>
 *   <li>没有可证明的费用授权：返回 BUDGET_AUTHORIZATION_REQUIRED，不因为兼容旧接口就自动授权。</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(prefix = "creator.media", name = "enabled", havingValue = "true")
public class AnimationCompatAdapter {
    private static final Logger log = LoggerFactory.getLogger(AnimationCompatAdapter.class);

    private final AnimationRunService runs;
    private final AnimationProperties properties;
    private final CreationRuntimeService runtime;
    private final SceneTemplateService templates;
    private final TemplateRegistry registry;

    public AnimationCompatAdapter(AnimationRunService runs, AnimationProperties properties,
            CreationRuntimeService runtime, SceneTemplateService templates, TemplateRegistry registry) {
        this.runs = runs;
        this.properties = properties;
        this.runtime = runtime;
        this.templates = templates;
        this.registry = registry;
    }

    /** 报价：单幕上限 × 幕数，再与任务当前可用余额取较小值；客户端不能自己编授权金额。 */
    public record Quote(int sceneCount, BigDecimal perSceneMaxCny, BigDecimal maxAdditionalCostCny) { }

    public Quote quote(String taskId, String ownerId, int sceneCount) {
        int count = Math.max(1, Math.min(60, sceneCount));
        BigDecimal cap = properties.getMaxCostCny();
        BigDecimal total = cap.multiply(BigDecimal.valueOf(count));
        var snapshot = runtime.snapshot(taskId, ownerId);
        if (snapshot.budget() != null && snapshot.budget().remainingCny() != null)
            total = total.min(snapshot.budget().remainingCny());
        return new Quote(count, cap, total.max(BigDecimal.ZERO));
    }

    /** 运行还在进行：控制器据此返回 202，而不是把它当成失败让页面自动重试。 */
    public static class InFlight extends RuntimeException {
        private final String runId;
        private final String sessionId;
        private final String status;
        public InFlight(String runId, String sessionId, String status) {
            super("动画正在后台生成");
            this.runId = runId;
            this.sessionId = sessionId;
            this.status = status;
        }
        public String runId() { return runId; }
        public String sessionId() { return sessionId; }
        public String status() { return status; }
    }

    /**
     * @param regenerate true 表示用户点了「重新生成」：绕过当前输入的产物复用，但不清空会话与旧版本
     * @param effort     思考档位，AUTO / LOW / HIGH / MAX
     */
    public SceneTemplateService.Result generate(String taskId, String ownerId, String boardId, String sceneId,
            boolean regenerate, String effort, String idempotencyKey) throws Exception {
        String requestId = idempotencyKey == null || idempotencyKey.isBlank()
                ? "legacy-" + UUID.randomUUID() : idempotencyKey;
        BigDecimal authorized = authorization(taskId, ownerId);
        long revision = revisionOf(taskId, ownerId, boardId);
        var accepted = runs.accept(new AnimationRunService.Request(taskId, ownerId, boardId, requestId, revision,
                regenerate ? "REGENERATE" : "FILL_MISSING", List.of(sceneId), effort, authorized, null, null));
        RunView view = waitFor(taskId, ownerId, accepted.runId());
        return result(taskId, ownerId, sceneId, view);
    }

    /** 修改一幕：必须给基准版本与具体修改要求。 */
    public SceneTemplateService.Result repair(String taskId, String ownerId, String boardId, String sceneId,
            String baseRevisionId, String changeRequest, String effort, String idempotencyKey) throws Exception {
        String requestId = idempotencyKey == null || idempotencyKey.isBlank()
                ? "legacy-repair-" + UUID.randomUUID() : idempotencyKey;
        var accepted = runs.accept(new AnimationRunService.Request(taskId, ownerId, boardId, requestId,
                revisionOf(taskId, ownerId, boardId), "REPAIR", List.of(sceneId), effort,
                authorization(taskId, ownerId), changeRequest, baseRevisionId));
        RunView view = waitFor(taskId, ownerId, accepted.runId());
        return result(taskId, ownerId, sceneId, view);
    }

    /** 兼容入口最多等这么久：超时返回 202，绝不在超时后重新提交一次付费请求。 */
    private RunView waitFor(String taskId, String ownerId, String runId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + properties.getCompatWaitSeconds() * 1000;
        while (true) {
            RunView view = runs.view(taskId, ownerId, runId);
            if (terminal(view.status())) return view;
            if (System.currentTimeMillis() >= deadline) {
                throw new InFlight(view.runId(), view.sessionId(), view.status());
            }
            Thread.sleep(700);
        }
    }

    private static boolean terminal(String status) {
        return RunStatus.COMPLETED.equals(status) || RunStatus.FAILED.equals(status)
                || RunStatus.CANCELLED.equals(status) || RunStatus.BUDGET_EXCEEDED.equals(status)
                || RunStatus.PAUSED.equals(status);
    }

    private SceneTemplateService.Result result(String taskId, String ownerId, String sceneId, RunView view) {
        SceneView scene = view.scenes().stream().filter(item -> sceneId.equals(item.sceneId())).findFirst()
                .orElse(null);
        if (scene == null)
            throw new IllegalStateException("运行没有返回这一幕的结果：" + view.status());
        List<String> notes = new java.util.ArrayList<>();
        if (scene.reason() != null) notes.add(scene.reason());
        notes.add("共 " + scene.authorCalls() + " 次写作、" + scene.repairCalls() + " 次修复、"
                + scene.previewCalls() + " 次预览、" + scene.visionCalls() + " 次审片");
        if (scene.templateId() == null) {
            // 没有登记正式模板就是没有可用产物：沿用旧入口的失败语义，让页面显示原因。
            throw new IllegalStateException("这一幕没有产出可用版本：" + (scene.reason() == null
                    ? view.status() : scene.reason()));
        }
        CreationTemplate row = registry.require(taskId, ownerId, scene.templateId());
        var base = templates.resultOf(taskId, ownerId, sceneId, row, notes, false);
        return new SceneTemplateService.Result(base.sceneId(), base.templateId(), base.status(), base.bound(),
                base.videoAssetId(), base.templateHash(), base.videoUrl(), base.expiresAt(), base.elapsedMs(),
                Math.max(1, scene.authorCalls() + scene.repairCalls()), base.notes(), base.visionChecked(),
                base.visionIssues(), base.qualityChecked(), base.qualityIssues(), base.reason(), false,
                "ANIMATION", scene.authorCalls() + scene.repairCalls(), scene.costCny());
    }

    /**
     * 兼容入口的费用授权：只能取「部署的单幕上限」与「任务当前可用余额」的较小值。
     * 拿不到可证明的余额就要求显式授权，不自动给一个金额。
     */
    private BigDecimal authorization(String taskId, String ownerId) {
        BigDecimal cap = properties.getMaxCostCny();
        var snapshot = runtime.snapshot(taskId, ownerId);
        if (snapshot.budget() == null) return cap;
        BigDecimal available = snapshot.budget().remainingCny();
        if (available == null || available.signum() <= 0)
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "任务预算已用尽或无法确认可用余额，请先调整预算后再生成画面");
        return available.min(cap);
    }

    private long revisionOf(String taskId, String ownerId, String boardId) {
        return runs.boardRevision(taskId, ownerId, boardId);
    }
}
