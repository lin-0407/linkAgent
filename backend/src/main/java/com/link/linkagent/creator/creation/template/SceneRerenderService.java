package com.link.linkagent.creator.creation.template;

import com.link.linkagent.creator.creation.agent.CreationAgentModels.SceneUsage;
import com.link.linkagent.creator.creation.agent.CreationAgentRunMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 只重渲一幕：复用已有版本与环境，不重新写代码。
 *
 * <p>四种模式，区别只在「花不花钱」：
 * <ul>
 *   <li>REUSE：当前版本只要对得上这一幕就直接返回，连规格都不比；</li>
 *   <li>AUTO：先比规格（HTML + 依赖 + 渲染器 + 画幅帧长 + 当前风格），匹配就复用，
 *       不匹配就按冻结 HTML 重渲；没有历史版本才交给 Agent 重新生成。</li>
 *   <li>REBUILD：等价于 AUTO 的「不比当前版本、直接按冻结 HTML 重渲」；</li>
 *   <li>REGENERATE：让 Agent 重新写一版，会花钱，也会重新过质量门与审片。</li>
 * </ul>
 *
 * <p>AUTO / REBUILD / REGENERATE 都走同一条产物校验与质量门；「只重渲一幕」不代表可以跳过检查。
 * 注意 REBUILD 不重新生成代码，但审片仍是真实的多模态调用，费用按这一版的实际用量回传，不能说成零。
 * 整片最终质量门仍在整片渲染时执行，这里不会替它下结论。
 */
@Service
@ConditionalOnProperty(prefix = "creator.media", name = "enabled", havingValue = "true")
public class SceneRerenderService {
    private final SceneTemplateService templates;
    private final SceneTemplateGenerator generator;
    private final TemplateRegistry registry;
    private final CreationAgentRunMapper usage;
    private final TemplateProgressService progress;
    /** 整片动画链路的按幕费用；测试与旧装配可以为空，此时只显示旧来源。 */
    private final com.link.linkagent.creator.creation.template.animation.AnimationMapper animation;

    public SceneRerenderService(SceneTemplateService templates, SceneTemplateGenerator generator,
            TemplateRegistry registry, CreationAgentRunMapper usage, TemplateProgressService progress) {
        this(templates, generator, registry, usage, progress, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SceneRerenderService(SceneTemplateService templates, SceneTemplateGenerator generator,
            TemplateRegistry registry, CreationAgentRunMapper usage, TemplateProgressService progress,
            com.link.linkagent.creator.creation.template.animation.AnimationMapper animation) {
        this.templates = templates;
        this.generator = generator;
        this.registry = registry;
        this.usage = usage;
        this.progress = progress;
        this.animation = animation;
    }

    public enum Mode { AUTO, REUSE, REBUILD, REGENERATE }

    public record Result(String sceneId, String mode, String templateId, String status, boolean bound,
            boolean reused, String videoUrl, String expiresAt, BigDecimal costCny, int attempts, long elapsedMs,
            String note) { }

    public record SceneCost(String sceneId, int versions, int promptTokens, int completionTokens,
            BigDecimal costCny, long elapsedMs) { }

    public Result rerender(String task, String owner, String boardId, String sceneId, String requestedMode)
            throws Exception {
        return rerender(task, owner, boardId, sceneId, requestedMode, null);
    }

    /** effort 只影响「重新生成」这一路；复用与按冻结 HTML 重渲不调用模型。 */
    public Result rerender(String task, String owner, String boardId, String sceneId, String requestedMode,
            String effort) throws Exception {
        // 重渲同样是一段几分钟没有响应的同步调用，进度要和「补齐缺失幕」看到的一样。
        progress.start(task, owner, boardId, sceneId);
        try {
            return rerenderWithProgress(task, owner, boardId, sceneId, requestedMode, effort);
        } finally {
            progress.finish(task, owner, boardId, sceneId);
        }
    }

    private Result rerenderWithProgress(String task, String owner, String boardId, String sceneId,
            String requestedMode, String effort) throws Exception {
        progress.stage(task, owner, boardId, sceneId, TemplateProgressService.Stage.PREPARE,
                "比对本幕当前版本能否直接复用");
        Mode mode = parse(requestedMode);
        var preparation = templates.prepare(task, owner, boardId, sceneId);
        var current = current(task, owner, boardId, sceneId, preparation.revision(), preparation.frames());
        // 只有明确要求 REUSE 才无条件返回。AUTO 必须走一遍规格比较：
        // 「有当前版本」不等于「当前版本还符合现在的风格与依赖」，否则按钮点了等于没点。
        if (mode == Mode.REUSE) {
            if (current == null) throw new IllegalStateException("当前没有可复用的版本，请先重新生成");
            return reuse(task, owner, sceneId, current);
        }
        if (mode == Mode.REBUILD || mode == Mode.AUTO) {
            var snapshot = latestWithHtml(task, owner, boardId, sceneId, preparation.revision(), preparation.frames());
            if (snapshot == null) return regenerate(task, owner, boardId, sceneId,
                    "没有可复用的历史版本，改为重新生成", effort);
            // 必须用「按当前风格重新归一化后」的 HTML 算规格：只比原始 HTML 会漏掉风格覆盖，
            // 用户换了强调色却得到「无需重渲」，等于什么都没发生。
            String normalized = templates.normalizeFor(preparation, snapshot.getHtml());
            String spec = TemplateSpecs.specHash(normalized, preparation.width(), preparation.height(),
                    preparation.fps(), preparation.durationMs(), preparation.frames(),
                    preparation.renderer().kitHash(), preparation.renderer().version());
            if (spec.equals(snapshot.getRenderSpecHash()))
                return reuse(task, owner, sceneId, snapshot,
                        "依赖与渲染器都没有变化，现有片段仍然有效，未重复渲染");
            long started = System.currentTimeMillis();
            // 不重新写代码，但仍要过质量门与审片：审片是多模态模型调用，费用按这一版实际用量回传。
            generator.requireBudget(task, owner);
            var outcome = templates.render(preparation, snapshot.getHtml(), 1, started, null, "LOOP", 0, 0);
            if (!outcome.usable())
                throw new IllegalStateException("重渲未通过检查：" + outcome.feedback());
            promote(boardId, sceneId, outcome.template());
            var result = templates.resultOf(task, owner, sceneId,
                    registry.require(task, owner, outcome.template().getTemplateId()), List.of(), outcome.reused());
            return new Result(result.sceneId(), mode.name(), result.templateId(), result.status(), result.bound(),
                    outcome.reused(), result.videoUrl(), result.expiresAt(), result.costCny(), 1,
                    System.currentTimeMillis() - started, "按冻结 HTML 重渲，未重新生成代码；质量门与审片仍会调用模型");
        }
        return regenerate(task, owner, boardId, sceneId, null, effort);
    }

    private Result regenerate(String task, String owner, String boardId, String sceneId, String note,
            String effort) throws Exception {
        var result = generator.generate(task, owner, boardId, sceneId, true, effort);
        // mode 必须描述「实际发生了什么」：Agent 命中同一份输入的冻结版本时会直接复用，
        // 这时报 REGENERATE 会让界面显示「重新生成」，与「没花钱、没渲染」的事实相反。
        String actualMode = result.reused() ? Mode.REUSE.name() : Mode.REGENERATE.name();
        String actualNote = note != null ? note
                : result.reused() ? "同一批输入的动画已经存在，直接复用，未调用模型"
                : "重新生成，已重新过质量门与审片";
        return new Result(result.sceneId(), actualMode, result.templateId(), result.status(),
                result.bound(), result.reused(), result.videoUrl(), result.expiresAt(), result.costCny(),
                result.attempts(), result.elapsedMs(), actualNote);
    }

    private Result reuse(String task, String owner, String sceneId, CreationTemplate row) {
        return reuse(task, owner, sceneId, row, "当前版本仍然有效，未重新渲染");
    }

    private Result reuse(String task, String owner, String sceneId, CreationTemplate row, String note) {
        var result = templates.resultOf(task, owner, sceneId, row, List.of(), true);
        return new Result(result.sceneId(), Mode.REUSE.name(), result.templateId(), result.status(), result.bound(),
                true, result.videoUrl(), result.expiresAt(), BigDecimal.ZERO, result.attempts(),
                result.elapsedMs(), note);
    }

    /** 只有真正通过全部检查的新版本才替换当前版本；待确认版本不能把已接入的版本顶掉。 */
    private void promote(String storyboardId, String sceneId, CreationTemplate row) {
        if (CreationTemplate.ACCEPTED.equals(row.getStatus()) || row.isConfirmed())
            registry.supersede(storyboardId, sceneId, row.getTemplateId());
    }

    private CreationTemplate current(String task, String owner, String boardId, String sceneId, long revision,
            int frames) {
        return registry.byBoard(task, owner, boardId).stream()
                .filter(row -> sceneId.equals(row.getSceneId()))
                // 故事板一改，旧修订的模板就不再是这一幕的当前版本，即使帧长刚好相同。
                .filter(row -> row.getStoryboardRevision() == revision)
                .filter(CreationTemplate::bindable)
                .filter(row -> row.getVideoAssetId() != null && frames == row.getFrameCount())
                .findFirst().orElse(null);
    }

    private CreationTemplate latestWithHtml(String task, String owner, String boardId, String sceneId, long revision,
            int frames) {
        return registry.byBoard(task, owner, boardId).stream()
                .filter(row -> sceneId.equals(row.getSceneId()))
                .filter(row -> row.getStoryboardRevision() == revision)
                .filter(row -> row.getHtml() != null && !row.getHtml().isBlank())
                .filter(row -> frames == row.getFrameCount())
                .filter(row -> !CreationTemplate.FAILED.equals(row.getStatus()))
                .findFirst().orElse(null);
    }

    /**
     * 按幕记账：模板行的 token（固定循环）与 Agent 步骤的 token（自主决策）相加。
     * 两边都记同一笔会翻倍，所以 Agent 模式下模板行只记状态，不重复记 token。
     */
    public List<SceneCost> costs(String task, String owner, String boardId) {
        Map<String, long[]> counters = new LinkedHashMap<>();
        Map<String, BigDecimal> money = new LinkedHashMap<>();
        for (SceneUsage row : usage.templateUsage(task, owner, boardId)) {
            var value = counters.computeIfAbsent(row.sceneId(), key -> new long[5]);
            value[0] += row.versions();
            value[1] += row.promptTokens();
            value[2] += row.completionTokens();
            value[4] += row.elapsedMs();
            money.merge(row.sceneId(), row.costCny(), BigDecimal::add);
        }
        List<SceneUsage> runs;
        try {
            runs = usage.agentUsage(task, owner, boardId);
        } catch (RuntimeException error) {
            // 读不到按幕运行费用不该把整个面板打空：先显示模板行能算出来的部分。
            runs = List.of();
        }
        for (SceneUsage row : runs) {
            // 只算本故事板登记的运行，避免同名 sceneId 串到别的版本。
            // 没有模板行的失败运行也在这里：钱已经花了，不能因为没产出就当没发生。
            var value = counters.computeIfAbsent(row.sceneId(), key -> new long[5]);
            value[1] += row.promptTokens();
            value[2] += row.completionTokens();
            // 耗时不再相加：模板行的 elapsed 已经是整轮墙钟（含渲染），再加一次模型耗时会翻倍。
            money.merge(row.sceneId(), row.costCny(), BigDecimal::add);
        }
        // 新链路的钱在 animation_call，模板行被显式排除在预算之外；这里按幕合并，口径与任务余额一致。
        if (animation != null) {
            try {
                for (var row : animation.sceneCosts(task, owner, boardId)) {
                    var value = counters.computeIfAbsent(row.sceneId(), key -> new long[5]);
                    value[1] += row.promptTokens();
                    value[2] += row.completionTokens();
                    money.merge(row.sceneId(), row.costCny(), BigDecimal::add);
                }
            } catch (RuntimeException error) {
                // 账本读不到不影响已有数字：页面少一行，比整个面板报错好。
            }
        }
        List<SceneCost> result = new ArrayList<>();
        counters.forEach((sceneId, value) -> result.add(new SceneCost(sceneId, (int) value[0], (int) value[1],
                (int) value[2], money.getOrDefault(sceneId, BigDecimal.ZERO), value[4])));
        return result;
    }

    private static Mode parse(String value) {
        if (value == null || value.isBlank()) return Mode.AUTO;
        try {
            return Mode.valueOf(value.strip().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("重渲模式只能是 AUTO / REUSE / REBUILD / REGENERATE");
        }
    }
}
