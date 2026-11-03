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
 * 只重渲一幕：复用已有版本与环境，不重新调用模型。
 *
 * <p>三种模式，区别只在「花不花钱」：
 * <ul>
 *   <li>REUSE：当前版本仍与这一幕对得上，直接返回，不渲染；</li>
 *   <li>REBUILD：拿版本里冻结的 HTML 重新渲染，不调用模型；只有依赖或渲染器变了才有意义；</li>
 *   <li>REGENERATE：让 Agent 重新写一版，会花钱，也会重新过质量门与审片。</li>
 * </ul>
 *
 * <p>REBUILD 与 REGENERATE 都走同一条产物校验与质量门；「只重渲一幕」不代表可以跳过检查。
 * 整片最终质量门仍在整片渲染时执行，这里不会替它下结论。
 */
@Service
@ConditionalOnProperty(prefix = "creator.media", name = "enabled", havingValue = "true")
public class SceneRerenderService {
    private final SceneTemplateService templates;
    private final SceneTemplateGenerator generator;
    private final TemplateRegistry registry;
    private final CreationAgentRunMapper usage;

    public SceneRerenderService(SceneTemplateService templates, SceneTemplateGenerator generator,
            TemplateRegistry registry, CreationAgentRunMapper usage) {
        this.templates = templates;
        this.generator = generator;
        this.registry = registry;
        this.usage = usage;
    }

    public enum Mode { AUTO, REUSE, REBUILD, REGENERATE }

    public record Result(String sceneId, String mode, String templateId, String status, boolean bound,
            boolean reused, String videoUrl, String expiresAt, BigDecimal costCny, int attempts, long elapsedMs,
            String note) { }

    public record SceneCost(String sceneId, int versions, int promptTokens, int completionTokens,
            BigDecimal costCny, long elapsedMs) { }

    public Result rerender(String task, String owner, String boardId, String sceneId, String requestedMode)
            throws Exception {
        Mode mode = parse(requestedMode);
        var preparation = templates.prepare(task, owner, boardId, sceneId);
        var current = current(task, owner, boardId, sceneId, preparation.frames());
        if (mode == Mode.REUSE || (mode == Mode.AUTO && current != null))
            return reuse(task, owner, sceneId, current);
        if (mode == Mode.REBUILD) {
            var snapshot = latestWithHtml(task, owner, boardId, sceneId, preparation.frames());
            if (snapshot == null) return regenerate(task, owner, boardId, sceneId,
                    "没有可复用的历史版本，改为重新生成");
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
            var outcome = templates.render(preparation, snapshot.getHtml(), 1, started, null, "LOOP", 0, 0);
            if (!outcome.usable())
                throw new IllegalStateException("重渲未通过检查：" + outcome.feedback());
            promote(boardId, sceneId, outcome.template());
            var result = templates.resultOf(task, owner, sceneId,
                    registry.require(task, owner, outcome.template().getTemplateId()), List.of(), outcome.reused());
            return new Result(result.sceneId(), mode.name(), result.templateId(), result.status(), result.bound(),
                    outcome.reused(), result.videoUrl(), result.expiresAt(), BigDecimal.ZERO, 1,
                    System.currentTimeMillis() - started, "按冻结 HTML 重渲，未调用模型");
        }
        return regenerate(task, owner, boardId, sceneId, null);
    }

    private Result regenerate(String task, String owner, String boardId, String sceneId, String note) throws Exception {
        var result = generator.generate(task, owner, boardId, sceneId, true);
        return new Result(result.sceneId(), Mode.REGENERATE.name(), result.templateId(), result.status(),
                result.bound(), result.reused(), result.videoUrl(), result.expiresAt(), result.costCny(),
                result.attempts(), result.elapsedMs(), note == null ? "重新生成，已重新过质量门与审片" : note);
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

    private CreationTemplate current(String task, String owner, String boardId, String sceneId, int frames) {
        return registry.byBoard(task, owner, boardId).stream()
                .filter(row -> sceneId.equals(row.getSceneId()))
                .filter(CreationTemplate::bindable)
                .filter(row -> row.getVideoAssetId() != null && frames == row.getFrameCount())
                .findFirst().orElse(null);
    }

    private CreationTemplate latestWithHtml(String task, String owner, String boardId, String sceneId, int frames) {
        return registry.byBoard(task, owner, boardId).stream()
                .filter(row -> sceneId.equals(row.getSceneId()))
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
        for (SceneUsage row : usage.agentUsage(task, owner)) {
            // 只统计这个故事的幕：agent 步骤没有 storyboard_id，用模板行里出现过的 scene 过滤。
            if (!counters.containsKey(row.sceneId())) continue;
            var value = counters.get(row.sceneId());
            value[1] += row.promptTokens();
            value[2] += row.completionTokens();
            value[4] += row.elapsedMs();
            money.merge(row.sceneId(), row.costCny(), BigDecimal::add);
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
