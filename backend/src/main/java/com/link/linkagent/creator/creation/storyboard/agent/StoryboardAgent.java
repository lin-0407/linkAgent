package com.link.linkagent.creator.creation.storyboard.agent;
import static com.link.linkagent.creator.creation.CreationLimits.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.link.linkagent.creator.creation.agent.CreationAgentJournal;
import com.link.linkagent.creator.creation.agent.CreationAgentModels;
import com.link.linkagent.creator.creation.agent.CreationAgentModels.Budget;
import com.link.linkagent.creator.creation.agent.CreationAgentModels.Usage;
import com.link.linkagent.creator.creation.storyboard.draft.StoryboardDraftMapper;
import com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.*;
import com.link.linkagent.creator.creation.storyboard.service.StoryboardCodec;
import com.link.linkagent.creator.creation.storyboard.service.StoryboardCompiler;
import com.link.linkagent.creator.creation.storyboard.service.StoryboardModelOutput;
import com.link.linkagent.creator.creation.storyboard.service.StoryboardTextGenerator;
import com.link.linkagent.util.LlmJsonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.*;

/**
 * 故事板生成 Agent：先出大纲，再逐幕写，最后整片检查。
 *
 * <p>为什么要拆开：一次性生成 9 幕时，任何一幕违约都会让整单作废，用户拿不到任何可编辑内容。
 * 逐幕后，违规只修那一幕，已完成的幕落库可续跑；代价是调用次数变多，所以每一步都受预算约束。
 *
 * <p>边界：
 * <ul>
 *   <li>大纲负责幕数、顺序、时长与每幕职责；时长由代码按帧对齐，不让模型算总账。</li>
 *   <li>逐幕只允许改这一幕的内容，不允许改 id、时长与声音方案。</li>
 *   <li>最后必须过整片检查；语音/视频素材缺失属于「待准备」，文字、布局、时长、事实问题必须修掉。</li>
 * </ul>
 */
@Service
public class StoryboardAgent {
    private static final Logger log = LoggerFactory.getLogger(StoryboardAgent.class);
    private static final int FPS = 30;
    private static final Set<String> LAYOUTS = Set.of("TITLE_CARD", "IMAGE_CARD", "SPLIT_CARD", "COMPARE_CARD",
            "VIDEO_CLIP", "AI_VIDEO");
    private static final Set<String> VOICE_CODES = Set.of("TTS_AUDIO_MISSING", "TTS_TEXT_MISMATCH", "TTS_CUES_MISSING");
    private static final Set<String> VIDEO_CODES = Set.of("AI_VIDEO_ASSET_MISSING", "AI_VIDEO_PROMPT_MISMATCH");
    private static final Set<String> SCENE_FIELDS = Set.of("id", "layout", "title", "body", "narration", "durationMs",
            "visualAssetId", "sourceInMs", "sourceOutMs", "fit", "audioMode", "narrationAssetId", "cues",
            "sourceRefs", "visualPrompt");

    private final StoryboardCodec codec;
    private final StoryboardCompiler compiler;
    private final StoryboardDraftMapper drafts;
    private final ObjectMapper json;
    private final CreationAgentJournal journal;
    private final int maxScenes;
    private final int maxRepairRounds;
    private final int maxCalls;
    private final BigDecimal maxCostCny;
    private final long maxWallSeconds;

    public StoryboardAgent(StoryboardCodec codec, StoryboardCompiler compiler, StoryboardDraftMapper drafts,
            ObjectMapper json, CreationAgentJournal journal,
            @Value("${creator.creation.storyboard.agent.max-scenes:2000}") int maxScenes,
            @Value("${creator.creation.storyboard.agent.max-repair-rounds:2}") int maxRepairRounds,
            @Value("${creator.creation.storyboard.agent.max-calls:10000}") int maxCalls,
            @Value("${creator.creation.storyboard.agent.cost-per-call-cny:0.05}") BigDecimal maxCostCny,
            @Value("${creator.creation.storyboard.agent.max-wall-seconds:14400}") long maxWallSeconds) {
        this.codec = codec;
        this.compiler = compiler;
        this.drafts = drafts;
        this.json = json;
        this.journal = journal;
        this.maxScenes = maxScenes;
        this.maxRepairRounds = maxRepairRounds;
        this.maxCalls = maxCalls;
        this.maxCostCny = maxCostCny;
        this.maxWallSeconds = maxWallSeconds;
    }

    /** 一次模型调用的出口；计费与日志由调用方包住，Agent 只关心拿到什么。 */
    @FunctionalInterface
    public interface Caller {
        StoryboardTextGenerator.Raw call(String system, String input, int maxOutputTokens);
    }

    public record Limits(int maxScenes, int maxRepairRounds, int maxCalls) {
        public int reserveCalls() { return maxCalls + 1; }
    }

    public Limits limits() {
        return new Limits(maxScenes, maxRepairRounds, maxCalls);
    }

    public record OutlineScene(String id, String title, String layout, Long durationMs, String audioMode,
            String purpose) { }

    public record Outline(List<OutlineScene> scenes, String dialogueMode, String contentKind, Long targetDurationMs,
            String backgroundMusicAssetId, String ambienceAssetId, List<String> creativeChoices,
            List<String> reviewNotes) { }

    /**
     * 生成整片候选。context 与一次性生成完全一致，这样两种模式可以复用同一份输入与授权。
     *
     * @return 候选与「哪些问题属于待准备」的说明；后者由调用方决定怎么写进审阅提示
     */
    public Candidate generate(String task, String owner, String runId, JsonNode context, List<Asset> assets,
            int authorizedCalls, Caller caller) {
        int callBudget = Math.max(4, Math.min(maxCalls, authorizedCalls));
        var brief = context.path("brief");
        var draft = context.path("sources").path("draft");
        boolean draftMode = draft.isObject();
        long briefTarget = brief.path("targetDurationMs").asLong(30000);
        String briefDialogue = brief.path("dialogueMode").asText("NO_DIALOGUE");
        String briefContentKind = brief.path("contentKind").asText("USER_PROVIDED");
        Set<String> allowedSources = allowedSources(context);
        Map<String, Asset> catalog = new HashMap<>();
        for (Asset asset : assets) if (asset != null) catalog.put(asset.assetId(), asset);

        Budget budget = new Budget(callBudget, Math.max(20000, callBudget * 6000),
                maxCostCny.multiply(BigDecimal.valueOf(callBudget)), maxWallSeconds * 1000);
        var session = journal.open(task, owner, CreationAgentModels.Subject.STORYBOARD, runId, null, "AGENT", budget);
        var state = new State();
        try {
            // 续跑：同一运行已经写过的幕直接复用，不再重新调模型。
            List<StoryboardDraftMapper.Draft> existing = drafts.byRun(runId);
            for (var row : existing) state.resumed.add(row.sceneId());

            // 续跑时优先复用上次的大纲：重写大纲既花钱，也可能换一套幕序，让已写好的草稿对不上。
            Outline outline = resumeOutline(session.state());
            boolean resumedOutline = outline != null;
            if (outline == null)
                outline = outline(session, caller, context, briefTarget, briefDialogue, briefContentKind,
                        assets, draftMode);
            long target = draftMode && outline.targetDurationMs() != null && outline.targetDurationMs() >= 1000
                    ? Math.min(MAX_DURATION_MS, outline.targetDurationMs()) : briefTarget;
            if (!resumedOutline) balance(outline.scenes(), target);
            state.outline = outline;
            if (!resumedOutline) session.checkpoint(json.valueToTree(Map.of(
                    "targetDurationMs", target,
                    "outline", outline,
                    "scenes", outline.scenes().stream().map(OutlineScene::id).toList(),
                    "resumed", state.resumed)).toString());

            List<Scene> scenes = new ArrayList<>();
            for (int index = 0; index < outline.scenes().size(); index++) {
                OutlineScene item = outline.scenes().get(index);
                var saved = drafts.find(runId, item.id());
                if (saved.isPresent() && !"REJECTED".equals(saved.get().status())) {
                    try {
                        Scene scene = codec.decode(codec.read(saved.get().documentJson()), Scene.class);
                        codec.valid(scene);
                        scenes.add(scene);
                        continue;
                    } catch (RuntimeException ignored) {
                        // 草稿损坏不阻断整片，按未生成处理；原记录会被下一次写入覆盖。
                    }
                }
                Scene scene = writeScene(session, caller, context, outline, index, allowedSources, catalog, assets,
                        brief, target);
                drafts.upsert(new StoryboardDraftMapper.Draft(runId, task, owner, brief.path("briefId").asText(""),
                        index, scene.id(), "DRAFTED", codec.write(scene), session.round(), null, null, null));
                state.resumed.add(scene.id());
                scenes.add(scene);
            }

            Candidate candidate = new Candidate(scenes, safe(outline.creativeChoices()),
                    safe(outline.reviewNotes()), settings(outline, draftMode, target, catalog, briefContentKind,
                            briefDialogue, briefTarget));
            candidate = StoryboardModelOutput.fitDuration(candidate, target);
            candidate = repair(session, caller, task, owner, brief.path("briefId").asText(""), context, outline,
                    candidate, assets, allowedSources, brief, target);
            session.finish(CreationAgentModels.Status.COMPLETED, "COMPLETED",
                    json.valueToTree(Map.of("scenes", candidate.scenes().size(), "target", target)).toString());
            return candidate;
        } catch (CreationAgentJournal.BudgetExceeded exceeded) {
            session.finish(CreationAgentModels.Status.BUDGET_EXCEEDED, "BUDGET_EXCEEDED");
            throw new IllegalStateException("故事板生成达到预算上限，已保留 " + state.resumed.size()
                    + " 幕草稿可续跑：" + exceeded.getMessage(), exceeded);
        } catch (CreationAgentJournal.Cancelled cancelled) {
            session.finish(CreationAgentModels.Status.CANCELLED, "CANCELLED");
            throw cancelled;
        } catch (RuntimeException error) {
            session.finish(CreationAgentModels.Status.FAILED, error.getClass().getSimpleName());
            throw error;
        }
    }

    /** 从账本状态恢复大纲；解析不出来就当没有，不影响正常生成。 */
    private Outline resumeOutline(String stateJson) {
        if (stateJson == null || stateJson.isBlank()) return null;
        try {
            JsonNode node = json.readTree(stateJson).path("outline");
            if (!node.isObject()) return null;
            Outline outline = json.convertValue(node, Outline.class);
            return outline.scenes() == null || outline.scenes().isEmpty() ? null
                    : new Outline(new ArrayList<>(outline.scenes()), outline.dialogueMode(), outline.contentKind(),
                            outline.targetDurationMs(), outline.backgroundMusicAssetId(),
                            outline.ambienceAssetId(), outline.creativeChoices(), outline.reviewNotes());
        } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException error) {
            return null;
        }
    }

    private static final class State {
        private Outline outline;
        private final Set<String> resumed = new LinkedHashSet<>();
    }

    // ------------------------------------------------------------------ 大纲

    private Outline outline(CreationAgentJournal.Session session, Caller caller, JsonNode context, long briefTarget, String briefDialogue,
            String briefContentKind, List<Asset> assets, boolean draftMode) {
        String system = outlineSystem();
        String base = outlineUser(context, briefTarget, briefDialogue, briefContentKind, assets, draftMode);
        String errors = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            session.nextRound();
            String input = errors == null ? base
                    : base + "\n\n上一次大纲未通过校验，请修正后重新输出完整 JSON：\n" + errors;
            var raw = caller.call(system, input, 2400);
            Usage usage = session.usage(raw.inputTokens(), raw.outputTokens(), 0);
            try {
                Outline outline = parseOutline(raw.content());
                long target = draftMode && outline.targetDurationMs() != null && outline.targetDurationMs() >= 1000
                        ? Math.min(MAX_DURATION_MS, outline.targetDurationMs()) : briefTarget;
                // 时长由代码按帧收口，模型不需要算总账；布局先降到本次真能用的集合，再校验。
                balance(outline.scenes(), target);
                List<String> adjustments = normalizeLayouts(outline, assets);
                List<String> problems = validateOutline(outline, briefTarget, briefDialogue, assets, draftMode);
                if (!problems.isEmpty()) {
                    session.step(CreationAgentModels.Action.WRITE_SCENE, "REJECTED",
                            "大纲未通过校验：" + String.join("；", problems), Map.of("errors", problems), usage);
                    errors = String.join("\n", problems);
                    continue;
                }
                session.step(CreationAgentModels.Action.WRITE_SCENE, "OK",
                        "大纲已定：" + outline.scenes().size() + " 幕"
                                + (adjustments.isEmpty() ? "" : "；已调整：" + String.join("；", adjustments)),
                        Map.of("scenes", outline.scenes().stream().map(OutlineScene::id).toList(),
                                "adjustments", adjustments), usage);
                return outline;
            } catch (RuntimeException error) {
                session.step(CreationAgentModels.Action.WRITE_SCENE, "FAILED", "大纲无法解析", null, usage);
                errors = "输出不是可解析的 JSON 对象，字段与类型必须符合要求";
            }
        }
        throw new IllegalStateException("故事板大纲连续两次未通过校验，未生成任何幕");
    }

    private Outline parseOutline(String content) {
        JsonNode root;
        try {
            root = json.readTree(LlmJsonUtil.extractJsonObject(content));
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalArgumentException("大纲不是有效 JSON", error);
        }
        Outline outline = json.convertValue(root, Outline.class);
        if (outline == null || outline.scenes() == null || outline.scenes().isEmpty())
            throw new IllegalArgumentException("大纲没有场景");
        return new Outline(new ArrayList<>(outline.scenes()), outline.dialogueMode(), outline.contentKind(),
                outline.targetDurationMs(), outline.backgroundMusicAssetId(), outline.ambienceAssetId(),
                outline.creativeChoices(), outline.reviewNotes());
    }

    private List<String> validateOutline(Outline outline, long briefTarget, String briefDialogue,
            List<Asset> assets, boolean draftMode) {
        List<String> problems = new ArrayList<>();
        List<OutlineScene> scenes = outline.scenes();
        long target = draftMode && outline.targetDurationMs() != null && outline.targetDurationMs() >= 1000
                ? Math.min(MAX_DURATION_MS, outline.targetDurationMs()) : briefTarget;
        // 单幕最长 8 秒：幕数不够时总时长一定凑不齐，先在这里拦，比逐幕写完后整片检查失败便宜。
        int minimum = Math.max(3, (int) Math.ceil(target / 8000.0));
        if (scenes.size() < minimum) problems.add("至少需要 " + minimum + " 幕（目标时长 " + target + "ms）");
        if (scenes.size() > maxScenes) problems.add("最多 " + maxScenes + " 幕");
        Set<String> ids = new HashSet<>();
        for (int index = 0; index < scenes.size(); index++) {
            OutlineScene scene = scenes.get(index);
            if (scene == null) { problems.add("第 " + (index + 1) + " 幕为空"); continue; }
            if (scene.id() == null || !scene.id().matches("[A-Za-z0-9_-]{1,64}"))
                problems.add("第 " + (index + 1) + " 幕的 id 不合法");
            else if (!ids.add(scene.id())) problems.add("场景 id 重复：" + scene.id());
            if (!LAYOUTS.contains(Objects.toString(scene.layout(), "")))
                problems.add("第 " + (index + 1) + " 幕的布局不受支持");
            if (scene.durationMs() == null || scene.durationMs() < 1000 || scene.durationMs() > 12000)
                problems.add("第 " + (index + 1) + " 幕时长须在 1 至 12 秒");
            String mode = Objects.toString(scene.audioMode(), "");
            if (!Set.of("NO_DIALOGUE", "TTS", "NARRATION", "ORIGINAL").contains(mode))
                problems.add("第 " + (index + 1) + " 幕的声音方案无效");
            String expectedMode = draftMode && Set.of("TTS", "USER_NARRATION", "SOURCE", "NO_DIALOGUE", "MIXED")
                    .contains(outline.dialogueMode()) ? outline.dialogueMode() : briefDialogue;
            if (!"MIXED".equals(expectedMode) && !Objects.equals(requiredMode(expectedMode), mode))
                problems.add("第 " + (index + 1) + " 幕声音方案与整片选择不一致");
        }
        for (int index = 1; index < scenes.size(); index++) {
            if (Objects.equals(scenes.get(index - 1).layout(), scenes.get(index).layout()))
                problems.add("相邻幕不能使用同一个布局：" + (index) + " 与 " + (index + 1));
        }
        // 有足够多可用布局时，4 幕以上不能只靠两种卡片交替；没有图片/视频时只要求可用的那几种。
        Set<String> usable = new HashSet<>(Set.of("TITLE_CARD", "COMPARE_CARD"));
        if (assets.stream().anyMatch(asset -> "IMAGE".equals(asset.kind())))
            usable.addAll(Set.of("IMAGE_CARD", "SPLIT_CARD"));
        if (assets.stream().anyMatch(asset -> "VIDEO_CLIP".equals(asset.kind())))
            usable.add("VIDEO_CLIP");
        if (scenes.size() >= 4 && usable.size() >= 3) {
            long distinct = scenes.stream().map(OutlineScene::layout).filter(usable::contains).distinct().count();
            if (distinct < 3) problems.add("4 幕以上至少需要 3 种可用布局，当前只有 " + distinct + " 种");
        }
        // 布局引用了图片/视频，但素材目录里没有对应类型：让大纲先降级，比逐幕失败便宜。
        for (int index = 0; index < scenes.size(); index++) {
            String layout = Objects.toString(scenes.get(index).layout(), "");
            if (("IMAGE_CARD".equals(layout) || "SPLIT_CARD".equals(layout))
                    && assets.stream().noneMatch(a -> "IMAGE".equals(a.kind())))
                problems.add("第 " + (index + 1) + " 幕需要图片素材，但本次没有可用图片");
            if ("VIDEO_CLIP".equals(layout) && assets.stream().noneMatch(a -> "VIDEO_CLIP".equals(a.kind())))
                problems.add("第 " + (index + 1) + " 幕需要现成视频，但本次没有可用视频");
        }
        return problems;
    }

    /**
     * 把大纲布局收敛到本次真实可用的集合：没有图片就退回文字卡，相邻重复就交替。
     * 这是「模型给方案、代码保底」的一部分——布局不可用时重试一次成本很高，直接降级更稳。
     */
    private List<String> normalizeLayouts(Outline outline, List<Asset> assets) {
        boolean hasImage = assets.stream().anyMatch(asset -> "IMAGE".equals(asset.kind()));
        boolean hasVideo = assets.stream().anyMatch(asset -> "VIDEO_CLIP".equals(asset.kind()));
        List<String> adjustments = new ArrayList<>();
        for (int index = 0; index < outline.scenes().size(); index++) {
            OutlineScene scene = outline.scenes().get(index);
            String layout = Objects.toString(scene.layout(), "TITLE_CARD");
            boolean allowed = switch (layout) {
                case "IMAGE_CARD", "SPLIT_CARD" -> hasImage;
                case "VIDEO_CLIP" -> hasVideo;
                case "AI_VIDEO" -> false;
                default -> true;
            };
            if (!allowed) {
                String downgraded = index > 0 && "TITLE_CARD".equals(outline.scenes().get(index - 1).layout())
                        ? "COMPARE_CARD" : "TITLE_CARD";
                adjustments.add("第 " + (index + 1) + " 幕 " + layout + " → " + downgraded);
                layout = downgraded;
            }
            if (index > 0 && layout.equals(outline.scenes().get(index - 1).layout())) {
                String alternate = "TITLE_CARD".equals(layout) ? "COMPARE_CARD" : "TITLE_CARD";
                adjustments.add("第 " + (index + 1) + " 幕与上一幕重复 → " + alternate);
                layout = alternate;
            }
            outline.scenes().set(index, new OutlineScene(scene.id(), scene.title(), layout, scene.durationMs(),
                    scene.audioMode(), scene.purpose()));
        }
        return adjustments;
    }

    /** 按帧把大纲时长掰到目标上：模型不需要擅长算术，代码负责总账。 */
    static void balance(List<OutlineScene> scenes, long targetMs) {
        int count = scenes.size();
        if (count == 0) return;
        long targetFrames = Math.round(targetMs * (double) FPS / 1000);
        long minFrames = FPS, maxFrames = FPS * 8L;
        long[] frames = new long[count];
        double[] ideal = new double[count];
        long sum = 0;
        for (int index = 0; index < count; index++) {
            Long duration = scenes.get(index).durationMs();
            frames[index] = clamp(duration == null ? FPS * 4L : Math.round(duration * (double) FPS / 1000),
                    minFrames, maxFrames);
            sum += frames[index];
        }
        if (sum == targetFrames) return;
        long assigned = 0;
        for (int index = 0; index < count; index++) {
            ideal[index] = frames[index] * (double) targetFrames / sum;
            frames[index] = clamp((long) Math.floor(ideal[index]), minFrames, maxFrames);
            assigned += frames[index];
        }
        List<Integer> order = new ArrayList<>();
        for (int index = 0; index < count; index++) order.add(index);
        // 先补小数部分大的镜头，保持模型给的相对节奏，而不是平均分配。
        order.sort(java.util.Comparator.comparingDouble((Integer index) -> ideal[index] - Math.floor(ideal[index]))
                .reversed());
        long delta = targetFrames - assigned;
        for (int step = 0; delta != 0 && step < count * (int) (maxFrames - minFrames) * 2; step++) {
            boolean moved = false;
            for (int index : order) {
                if (delta > 0 && frames[index] < maxFrames) { frames[index]++; delta--; moved = true; }
                else if (delta < 0 && frames[index] > minFrames) { frames[index]--; delta++; moved = true; }
                if (delta == 0) break;
            }
            if (!moved) break;
        }
        for (int index = 0; index < count; index++) {
            OutlineScene scene = scenes.get(index);
            long millis = Math.round(frames[index] * 1000.0 / FPS);
            scenes.set(index, new OutlineScene(scene.id(), scene.title(), scene.layout(), millis,
                    scene.audioMode(), scene.purpose()));
        }
    }

    private static long clamp(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    // ------------------------------------------------------------------ 逐幕

    private Scene writeScene(CreationAgentJournal.Session session, Caller caller, JsonNode context, Outline outline, int index,
            Set<String> allowedSources, Map<String, Asset> catalog, List<Asset> assets, JsonNode brief,
            long target) {
        OutlineScene item = outline.scenes().get(index);
        String system = sceneSystem();
        String base = sceneUser(context, outline, index, assets);
        String errors = null;
        int attempts = 1 + maxRepairRounds;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            session.nextRound();
            String input = errors == null ? base
                    : base + "\n\n上一版这一幕未通过检查，请修正后重新输出完整 Scene JSON：\n" + errors;
            var raw = caller.call(system, input, 4096);
            Usage usage = session.usage(raw.inputTokens(), raw.outputTokens(), 0);
            try {
                Scene scene = parseScene(raw.content(), allowedSources, brief, item);
                List<String> problems = validateScene(scene, item, brief, catalog, allowedSources);
                if (!problems.isEmpty()) {
                    session.step(CreationAgentModels.Action.WRITE_SCENE, "REJECTED",
                            "第 " + (index + 1) + " 幕未通过：" + String.join("；", problems),
                            Map.of("sceneId", item.id(), "errors", problems), usage);
                    errors = String.join("\n", problems);
                    continue;
                }
                session.step(CreationAgentModels.Action.WRITE_SCENE, "OK",
                        "第 " + (index + 1) + " 幕已写：" + scene.title(),
                        Map.of("sceneId", item.id(), "layout", scene.layout(), "durationMs", scene.durationMs()),
                        usage);
                return scene;
            } catch (RuntimeException error) {
                // 失败时留一小段原文，只用于定位字段形状问题；完整内容不落库。
                session.step(CreationAgentModels.Action.WRITE_SCENE, "FAILED",
                        "第 " + (index + 1) + " 幕无法解析：" + safeMessage(error),
                        Map.of("raw", shorten(raw.content(), 800)), usage);
                errors = "输出必须是单个 Scene JSON 对象，字段类型符合要求：" + safeMessage(error);
            }
        }
        throw new IllegalStateException("第 " + (index + 1) + " 幕连续 " + attempts + " 次未通过检查");
    }

    Scene parseScene(String content, Set<String> allowedSources, JsonNode brief, OutlineScene outline) {
        JsonNode root;
        try {
            root = json.readTree(LlmJsonUtil.extractJsonObject(content));
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalArgumentException("这一幕不是有效 JSON", error);
        }
        JsonNode node = root.has("scene") ? root.path("scene") : root;
        if (!node.isObject()) throw new IllegalArgumentException("输出的不是 Scene 对象");
        ObjectNode cleaned = json.createObjectNode();
        for (String field : SCENE_FIELDS) if (node.has(field)) cleaned.set(field, node.get(field));
        // 模型经常把 body 写成一段话、把 cues/sourceRefs 省略；先归一成契约要求的形状，
        // 让重试只发生在「内容真的不合格」时，而不是每个字段形状都打回一次。
        if (!cleaned.path("body").isArray()) {
            String text = cleaned.path("body").asText("");
            var body = cleaned.putArray("body");
            for (String line : text.split("[\\n；;]")) {
                String value = line.strip();
                if (!value.isEmpty() && body.size() < 4) body.add(value.length() > 90 ? value.substring(0, 90) : value);
            }
        }
        if (!cleaned.path("cues").isArray()) cleaned.putArray("cues");
        if (!cleaned.path("sourceRefs").isArray()) {
            var refs = cleaned.putArray("sourceRefs");
            refs.add("brief:user");
        }
        if (!cleaned.hasNonNull("title") || cleaned.path("title").asText("").isBlank())
            cleaned.put("title", outline.title() == null || outline.title().isBlank() ? "这一幕" : outline.title());
        String layout = cleaned.path("layout").asText(outline.layout()).strip()
                .toUpperCase(java.util.Locale.ROOT);
        cleaned.put("layout", LAYOUTS.contains(layout) ? layout : outline.layout());
        if (!cleaned.hasNonNull("narration")) cleaned.put("narration", "");
        String fit = cleaned.path("fit").asText("CONTAIN").strip().toUpperCase(java.util.Locale.ROOT);
        cleaned.put("fit", Set.of("CONTAIN", "COVER").contains(fit) ? fit : "CONTAIN");
        // 字段越界属于「形状」而不是「内容」：截到契约上限，避免一个 61 字的标题让整幕重写三次。
        cleaned.put("title", shorten(cleaned.path("title").asText(""), 60));
        JsonNode rawBody = cleaned.path("body");
        var normalizedBody = cleaned.putArray("body");
        for (JsonNode item : rawBody) {
            String value = item.asText("").strip();
            if (!value.isEmpty() && normalizedBody.size() < 4) normalizedBody.add(shorten(value, 90));
        }
        cleaned.put("narration", shorten(cleaned.path("narration").asText(""), 1000));
        if (cleaned.hasNonNull("visualPrompt"))
            cleaned.put("visualPrompt", shorten(cleaned.path("visualPrompt").asText(""), 600));
        JsonNode rawRefs = cleaned.path("sourceRefs");
        var normalizedRefs = cleaned.putArray("sourceRefs");
        for (JsonNode item : rawRefs) {
            String value = item.asText("").strip();
            if (!value.isEmpty() && normalizedRefs.size() < 16) normalizedRefs.add(shorten(value, 128));
        }
        // 生成阶段不可能有真实字幕时间；保留模型写的 cues 只会在后面被整片编译拒绝。
        cleaned.putArray("cues");
        // 身份、时长与声音方案由大纲决定，模型改不了；这保证「整片总账」不会被单幕悄悄改掉。
        cleaned.put("id", outline.id());
        cleaned.put("durationMs", outline.durationMs());
        cleaned.put("audioMode", outline.audioMode());
        String shape = cleaned.path("layout").asText("");
        boolean videoShape = Set.of("VIDEO_CLIP", "AI_VIDEO").contains(shape);
        boolean imageShape = Set.of("IMAGE_CARD", "SPLIT_CARD").contains(shape);
        if (!videoShape) {
            cleaned.putNull("sourceInMs");
            cleaned.putNull("sourceOutMs");
        } else if (!cleaned.path("sourceInMs").isIntegralNumber()) {
            cleaned.put("sourceInMs", 0);
        }
        if (!videoShape && !imageShape) cleaned.putNull("visualAssetId");
        // 视频区间与场景时长绑定：模型填的区间长度经常差几十毫秒，这里按大纲时长收口，
        // 否则整片编译会以 CLIP_DURATION_INVALID 拒绝，而单幕校验又看不出来。
        if (Set.of("VIDEO_CLIP", "AI_VIDEO").contains(shape) && cleaned.path("sourceInMs").isIntegralNumber())
            cleaned.put("sourceOutMs", cleaned.path("sourceInMs").asLong() + outline.durationMs());
        ObjectNode wrapper = json.createObjectNode();
        ArrayNode scenes = wrapper.putArray("scenes");
        scenes.add(cleaned);
        boolean userProvided = "USER_PROVIDED".equals(brief.path("contentKind").asText("USER_PROVIDED"));
        StoryboardModelOutput.normalize(wrapper, allowedSources, userProvided);
        Scene scene = codec.decode(wrapper.path("scenes").get(0), Scene.class);
        codec.valid(scene);
        return scene;
    }

    private List<String> validateScene(Scene scene, OutlineScene outline, JsonNode brief,
            Map<String, Asset> catalog, Set<String> allowedSources) {
        List<String> problems = new ArrayList<>();
        if (!outline.layout().equals(scene.layout())) {
            // 大纲已经确认过素材可用性；擅自换布局会让「相邻不重复」失效。
            problems.add("布局必须保持大纲指定的 " + outline.layout());
        }
        if (scene.body() == null) problems.add("正文不能为空值");
        if (!Set.of("CONTAIN", "COVER").contains(scene.fit())) problems.add("画幅适配只能是 CONTAIN 或 COVER");
        if (scene.cues() != null && !scene.cues().isEmpty()) problems.add("生成阶段不能写字幕时间，cues 必须为空数组");
        boolean userProvided = "USER_PROVIDED".equals(brief.path("contentKind").asText("USER_PROVIDED"));
        if (userProvided && (scene.sourceRefs() == null || scene.sourceRefs().isEmpty()))
            problems.add("事实内容每个场景必须引用真实来源");
        if (scene.sourceRefs() != null && !allowedSources.containsAll(scene.sourceRefs()))
            problems.add("引用了本次输入里不存在的来源");
        String layout = Objects.toString(scene.layout(), "");
        boolean video = "VIDEO_CLIP".equals(layout) || "AI_VIDEO".equals(layout);
        boolean image = "IMAGE_CARD".equals(layout) || "SPLIT_CARD".equals(layout);
        if (image) {
            Asset asset = catalog.get(scene.visualAssetId());
            if (asset == null || !"IMAGE".equals(asset.kind()))
                problems.add("这个布局需要引用一张可用图片；没有就改用 TITLE_CARD");
            if (scene.body() != null && !scene.body().isEmpty()) problems.add("全图场景不能叠加正文");
            if (scene.sourceInMs() != null || scene.sourceOutMs() != null) problems.add("图文场景不能带视频区间");
        } else if (video) {
            Asset asset = catalog.get(scene.visualAssetId());
            if (asset == null || !"VIDEO_CLIP".equals(asset.kind()))
                problems.add("这个布局需要引用一段可用视频；没有就改用 TITLE_CARD");
            if (scene.body() != null && !scene.body().isEmpty()) problems.add("视频场景不能叠加正文");
            if (scene.sourceOutMs() == null) problems.add("视频场景必须给出截取区间");
            else if (scene.sourceInMs() == null || scene.sourceOutMs() <= scene.sourceInMs()
                    || Math.abs((scene.sourceOutMs() - scene.sourceInMs()) - scene.durationMs()) > 1.000001)
                problems.add("视频截取区间必须与场景时长一致");
            else {
                double available = videoDuration(asset);
                if (available > 0 && scene.sourceOutMs() > Math.round(available * 1000) + 1)
                    problems.add("截取区间超过素材实际时长（" + Math.round(available * 1000) + "ms）");
            }
        } else {
            if (scene.visualAssetId() != null) problems.add("文字布局不接受画面素材");
            if (scene.sourceInMs() != null || scene.sourceOutMs() != null) problems.add("文字布局不接受视频区间");
        }
        if ("COMPARE_CARD".equals(layout) && (scene.body() == null || scene.body().size() != 2))
            problems.add("对比布局需要正好两条正文");
        if ("TITLE_CARD".equals(layout) && (scene.body() == null || scene.body().isEmpty())
                && (scene.title() == null || scene.title().length() < 12))
            problems.add("文字卡需要至少两条正文，或标题不少于 12 个字");
        if ("TTS".equals(scene.audioMode()) && (scene.narration() == null || scene.narration().isBlank()))
            problems.add("配音场景需要旁白文稿");
        if ("NARRATION".equals(scene.audioMode()) && scene.narrationAssetId() == null)
            problems.add("自有录音场景需要绑定录音素材");
        if ("ORIGINAL".equals(scene.audioMode()) && !video) problems.add("原声只能用于真实视频场景");
        if (scene.narrationAssetId() != null && !"NARRATION".equals(scene.audioMode())
                && !"TTS".equals(scene.audioMode())) problems.add("当前声音方案不接受旁白素材");
        if (scene.durationMs() != outline.durationMs()) problems.add("时长必须等于大纲给定的 " + outline.durationMs() + "ms");
        for (String text : List.of(Objects.toString(scene.title(), ""), Objects.toString(scene.narration(), ""),
                Objects.toString(scene.visualPrompt(), "")))
            if (text.codePoints().anyMatch(c -> c < 32 && c != '\n')) problems.add("文字包含不支持的控制字符");
        return problems;
    }

    // ------------------------------------------------------------------ 整片检查

    private Candidate repair(CreationAgentJournal.Session session, Caller caller, String task, String owner, String briefId, JsonNode context, Outline outline, Candidate candidate,
            List<Asset> assets, Set<String> allowedSources, JsonNode brief, long target) {
        Candidate current = candidate;
        for (int round = 1; round <= maxRepairRounds + 1; round++) {
            var check = compiler.check(boardCheckId(candidate), brief, current, assets);
            List<Problem> blocking = new ArrayList<>();
            for (Problem problem : check.problems()) {
                if (VOICE_CODES.contains(problem.code()) || VIDEO_CODES.contains(problem.code())) continue;
                blocking.add(problem);
            }
            if (blocking.isEmpty()) return current;
            if (round > maxRepairRounds)
                throw new IllegalStateException("整片检查仍有 " + blocking.size() + " 个问题："
                        + blocking.getFirst().message());
            // 没有场景归属的问题（总时长、素材总量）重写某一幕解决不了，先按帧重排一次。
            boolean global = blocking.stream().anyMatch(problem -> problem.sceneId() == null);
            if (global) {
                Candidate fitted = StoryboardModelOutput.fitDuration(current, target);
                if (StoryboardModelOutput.framesOf(fitted) == StoryboardModelOutput.framesOf(current)
                        && fitted.scenes().equals(current.scenes()))
                    throw new IllegalStateException("整片检查失败且无法通过重排时长修复："
                            + blocking.getFirst().message());
                current = fitted;
                continue;
            }
            Set<String> dirty = new LinkedHashSet<>();
            Map<String, List<Problem>> byScene = new HashMap<>();
            for (Problem problem : blocking) {
                dirty.add(problem.sceneId());
                byScene.computeIfAbsent(problem.sceneId(), key -> new ArrayList<>()).add(problem);
            }
            session.step(CreationAgentModels.Action.CHECK, "REJECTED",
                    "整片检查发现 " + blocking.size() + " 个问题，修复 " + dirty.size() + " 幕",
                    Map.of("scenes", dirty, "codes", blocking.stream().map(Problem::code).distinct().toList()),
                    Usage.zero());
            List<Scene> repaired = new ArrayList<>(current.scenes());
            for (int index = 0; index < outline.scenes().size(); index++) {
                OutlineScene item = outline.scenes().get(index);
                if (!dirty.contains(item.id())) continue;
                String problems = byScene.getOrDefault(item.id(), List.of()).stream()
                        .map(problem -> "- " + problem.message() + "（" + problem.code() + "）")
                        .collect(java.util.stream.Collectors.joining("\n"));
                Scene original = repaired.get(index);
                Scene fixed = repairScene(session, caller, task, owner, briefId, context, outline, index, original,
                        problems, allowedSources, assets, brief);
                repaired.set(index, fixed);
                drafts.upsert(new StoryboardDraftMapper.Draft(session.runId(), task, owner, briefId, index,
                        item.id(), "CHECKED", codec.write(fixed), session.round(), null, null, null));
            }
            current = new Candidate(repaired, current.creativeChoices(), current.reviewNotes(), current.draftSettings());
        }
        return current;
    }

    private Scene repairScene(CreationAgentJournal.Session session, Caller caller, String task, String owner, String briefId, JsonNode context, Outline outline, int index,
            Scene original, String problems, Set<String> allowedSources, List<Asset> assets, JsonNode brief) {
        Map<String, Asset> catalog = new HashMap<>();
        for (Asset asset : assets) if (asset != null) catalog.put(asset.assetId(), asset);
        String system = sceneSystem();
        String base = sceneUser(context, outline, index, assets)
                + "\n\n当前这一版（需要在此基础上修复，不要推翻重写）：\n" + codec.write(original)
                + "\n\n整片检查发现的问题：\n" + problems;
        String errors = null;
        for (int attempt = 1; attempt <= 1 + maxRepairRounds; attempt++) {
            session.nextRound();
            var raw = caller.call(system, errors == null ? base : base + "\n\n上一次修复仍未通过：\n" + errors, 4096);
            Usage usage = session.usage(raw.inputTokens(), raw.outputTokens(), 0);
            try {
                Scene scene = parseScene(raw.content(), allowedSources, brief, outline.scenes().get(index));
                List<String> remaining = validateScene(scene, outline.scenes().get(index), brief, catalog,
                        allowedSources);
                if (!remaining.isEmpty()) {
                    session.step(CreationAgentModels.Action.CHECK, "REJECTED",
                            "第 " + (index + 1) + " 幕修复未通过", Map.of("errors", remaining), usage);
                    errors = String.join("\n", remaining);
                    continue;
                }
                session.step(CreationAgentModels.Action.CHECK, "OK", "第 " + (index + 1) + " 幕已修复",
                        Map.of("sceneId", scene.id()), usage);
                return scene;
            } catch (RuntimeException error) {
                session.step(CreationAgentModels.Action.CHECK, "FAILED",
                        "修复输出无法解析：" + safeMessage(error), Map.of("raw", shorten(raw.content(), 800)), usage);
                errors = "输出必须是单个 Scene JSON 对象：" + safeMessage(error);
            }
        }
        throw new IllegalStateException("第 " + (index + 1) + " 幕修复失败");
    }

    /** 素材的可用画面时长；元数据缺失时返回 0，交给整片编译兜底。 */
    private static double videoDuration(Asset asset) {
        if (asset == null || asset.metadata() == null) return 0;
        for (JsonNode stream : asset.metadata().path("normalized").path("streams")) {
            if ("video".equals(stream.path("codec_type").asText())) {
                double duration = stream.path("duration").asDouble(0);
                if (duration <= 0) {
                    String rate = stream.path("avg_frame_rate").asText("0/1");
                    double fps = 0;
                    try {
                        String[] parts = rate.split("/");
                        fps = parts.length == 2 ? Double.parseDouble(parts[0]) / Double.parseDouble(parts[1])
                                : Double.parseDouble(rate);
                    } catch (NumberFormatException ignored) { }
                    long frames = stream.path("nb_frames").asLong(0);
                    if (fps > 0 && frames > 0) duration = frames / fps;
                }
                return duration;
            }
        }
        return asset.metadata().path("normalized").path("format").path("duration").asDouble(0);
    }

    // ------------------------------------------------------------------ 组装

    private DraftSettings settings(Outline outline, boolean draftMode, long target, Map<String, Asset> catalog,
            String contentKind, String dialogueMode, long briefTarget) {
        if (!draftMode) return null;
        String mode = Set.of("TTS", "USER_NARRATION", "SOURCE", "NO_DIALOGUE", "MIXED").contains(outline.dialogueMode())
                ? outline.dialogueMode() : dialogueMode;
        String kind = Set.of("USER_PROVIDED", "FICTION").contains(outline.contentKind())
                ? outline.contentKind() : contentKind;
        return new DraftSettings(mode, kind, target, bed(outline.backgroundMusicAssetId(), catalog, target),
                ambience(outline.ambienceAssetId(), catalog, target));
    }

    private BackgroundMusic bed(String assetId, Map<String, Asset> catalog, long target) {
        if (assetId == null || assetId.isBlank()) return null;
        Asset asset = catalog.get(assetId);
        if (asset == null || !"MUSIC".equals(asset.kind())) return null;
        double duration = asset.metadata() == null ? 0 : asset.metadata().path("normalized").path("format")
                .path("duration").asDouble(0);
        // 区间必须正好等于全片时长；素材更短就不放配乐，而不是提交一个会被整片检查驳回的短区间。
        if (duration * 1000 < target) return null;
        return new BackgroundMusic(assetId, 0, Math.max(1, target), new BigDecimal("-18"), 200, 200, true);
    }

    private Ambience ambience(String assetId, Map<String, Asset> catalog, long target) {
        if (assetId == null || assetId.isBlank()) return null;
        Asset asset = catalog.get(assetId);
        if (asset == null || !"MUSIC".equals(asset.kind())) return null;
        double duration = asset.metadata() == null ? 0 : asset.metadata().path("normalized").path("format")
                .path("duration").asDouble(0);
        if (duration * 1000 < target) return null;
        return new Ambience(assetId, 0, target, new BigDecimal("-24"), 200, 200);
    }

    private static List<String> safe(List<String> values) {
        if (values == null) return List.of();
        return values.stream().filter(value -> value != null && !value.isBlank()).limit(8).toList();
    }

    private static String requiredMode(String dialogueMode) {
        return switch (dialogueMode) {
            case "USER_NARRATION" -> "NARRATION";
            case "SOURCE" -> "ORIGINAL";
            case "TTS" -> "TTS";
            default -> "NO_DIALOGUE";
        };
    }

    private static Set<String> allowedSources(JsonNode context) {
        Set<String> ids = new LinkedHashSet<>();
        ids.add("brief:user");
        for (String field : List.of("materials", "revisions")) {
            for (JsonNode item : context.path("sources").path(field)) {
                String id = item.path("sourceId").asText("");
                if (!id.isBlank()) ids.add(id);
            }
        }
        return ids;
    }

    private static String boardCheckId(Candidate candidate) {
        return "agent-draft";
    }

    private static String shorten(String value, int limit) {
        if (value == null) return "";
        return value.length() <= limit ? value : value.substring(0, limit);
    }

    private static String safeMessage(RuntimeException error) {
        String message = error.getMessage();
        if (message == null || message.isBlank()) return "字段不完整";
        return message.length() > 160 ? message.substring(0, 160) : message;
    }

    // ------------------------------------------------------------------ 提示词

    private String outlineSystem() {
        return """
                你是视频分镜师。为一条已经确定主题与素材的视频排一份分镜大纲。只输出 JSON，不解释。

                输出结构：
                {
                  "scenes": [
                    {"id":"scene1_hook","title":"这一幕的标题","layout":"TITLE_CARD",
                     "durationMs":5000,"audioMode":"TTS","purpose":"这一幕负责什么"}
                  ],
                  "dialogueMode":"TTS",
                  "contentKind":"USER_PROVIDED",
                  "targetDurationMs":60000,
                  "backgroundMusicAssetId":null,
                  "ambienceAssetId":null,
                  "creativeChoices":["本版自行选择的处理"],
                  "reviewNotes":["可能需要改进的地方"]
                }

                规则：
                1. 3 至 %d 幕；每幕 1 至 8 秒；所有幕时长之和必须等于目标时长（按 30fps 对齐，允许 2 帧误差）。
                   目标时长超过 24 秒时，幕数不得少于 ceil(秒数/8)。
                2. 相邻幕不能使用同一个 layout；尽量使用不同布局，但不要为了凑布局编造素材。
                3. layout 只能从「本次可用布局」里选；可用布局在输入里给出。
                   IMAGE_CARD 与 SPLIT_CARD 必须真的有可用图片；VIDEO_CLIP 必须真的有现成视频；
                   没有素材时用 TITLE_CARD 与 COMPARE_CARD 交替。
                4. 不需要写旁白、正文、素材 id、视频区间与字幕时间——下一步逐幕才写。
                5. id 用稳定的英文标识，后续每一幕都以这个 id 为准，不能改。
                6. dialogueMode / contentKind / targetDurationMs / 配乐只能在本轮明确允许时填写；
                   不允许时保持与输入一致，配乐 id 留空。
                """.formatted(maxScenes);
    }

    private String outlineUser(JsonNode context, long target, String dialogueMode, String contentKind,
            List<Asset> assets, boolean draftMode) {
        StringBuilder builder = new StringBuilder();
        builder.append("## 简报\n").append(context.path("brief").toString()).append('\n');
        boolean images = assets.stream().anyMatch(asset -> "IMAGE".equals(asset.kind()));
        boolean videos = assets.stream().anyMatch(asset -> "VIDEO_CLIP".equals(asset.kind()));
        builder.append("\n## 本次可用布局\n");
        builder.append("- TITLE_CARD、COMPARE_CARD");
        if (images) builder.append("、IMAGE_CARD、SPLIT_CARD");
        if (videos) builder.append("、VIDEO_CLIP");
        builder.append("\n");
        builder.append("\n## 目标\n出声方式=").append(dialogueMode).append("；内容类型=").append(contentKind)
                .append("；目标时长=").append(target).append("ms；至少 ")
                .append(Math.max(3, (int) Math.ceil(target / 8000.0))).append(" 幕；")
                .append(draftMode ? "本版可以重新选择制作方式与时长。" : "不得改变简报的制作方式与时长。")
                .append('\n');
        builder.append("\n## 可用素材\n");
        if (assets.isEmpty()) builder.append("（没有素材，全部用文字卡）\n");
        for (Asset asset : assets) {
            builder.append("- ").append(asset.assetId()).append(" 类型=").append(asset.kind()).append('\n');
        }
        JsonNode draft = context.path("sources").path("draft");
        if (draft.isObject()) {
            builder.append("\n## 本版创作方向\n").append(draft.toString().length() > 4000
                    ? draft.toString().substring(0, 4000) : draft.toString()).append('\n');
        }
        return builder.toString();
    }

    private String sceneSystem() {
        return """
                你是分镜师兼编剧。现在只写一幕的完整 Scene JSON，不要输出数组或解释。

                Scene 字段（全部必填，未知用 null）：
                id, layout, title, body, narration, durationMs, visualAssetId, sourceInMs, sourceOutMs,
                fit, audioMode, narrationAssetId, cues, sourceRefs, visualPrompt

                规则：
                1. id / layout / durationMs / audioMode 由大纲给定，必须原样保留。
                2. title ≤20 字（渲染最多 2 行）；body 最多 3 条、每条 ≤20 字（渲染每条最多 3 行、整幕正文合计最多 5 行）；narration ≤1000 字，长旁白由系统自动拆成多条短字幕，不要自己拆。
                3. TITLE_CARD 至少 2 条正文或标题 ≥12 字；COMPARE_CARD 正好 2 条正文；
                   IMAGE_CARD / VIDEO_CLIP 的 body 必须为空数组。
                4. 只有真实存在且类型匹配的素材才能写进 visualAssetId / narrationAssetId；
                   没有素材就用 TITLE_CARD，不要编造 id。
                5. video 场景必须给 sourceInMs/sourceOutMs，区间长度等于 durationMs。
                6. cues 必须是空数组：字幕时间由后续音频对齐产生，不能凭空写。
                7. sourceRefs 必须引用输入里出现过的来源 id，至少一个。
                8. TTS 文稿按每秒约 3 至 4 个汉字控制长度，给声音留余量；不要把旁白原句抄进 title/body。
                9. body 是屏幕上的要点，不是旁白复述；每条 ≤20 字、整幕不超过 3 条，超长会在渲染期被 TEXT_OVERFLOW 拒绝。
                10. 不要 Markdown 围栏，不要前后解释，只输出一个 JSON 对象。
                """;
    }

    private String sceneUser(JsonNode context, Outline outline, int index, List<Asset> assets) {
        OutlineScene item = outline.scenes().get(index);
        StringBuilder builder = new StringBuilder();
        builder.append("## 全局约束\n");
        builder.append("- 总幕数：").append(outline.scenes().size()).append('\n');
        builder.append("- 简报：").append(context.path("brief").toString()).append('\n');
        builder.append("- 可用素材：");
        if (assets.isEmpty()) builder.append("无（只能用文字卡）");
        else for (Asset asset : assets) builder.append(asset.assetId()).append('(').append(asset.kind()).append(") ");
        builder.append("\n- 来源 id：");
        for (String id : allowedSources(context)) builder.append(id).append(' ');
        builder.append('\n');
        builder.append("\n## 本幕\n");
        builder.append("- 序号：").append(index + 1).append('/').append(outline.scenes().size()).append('\n');
        builder.append("- id：").append(item.id()).append('\n');
        builder.append("- 布局：").append(item.layout()).append('\n');
        builder.append("- 时长：").append(item.durationMs()).append("ms\n");
        builder.append("- 声音：").append(item.audioMode()).append('\n');
        builder.append("- 职责：").append(item.purpose() == null ? "" : item.purpose()).append('\n');
        builder.append("- 标题建议：").append(item.title() == null ? "" : item.title()).append('\n');
        if (index > 0) {
            OutlineScene previous = outline.scenes().get(index - 1);
            builder.append("- 上一幕：").append(previous.title()).append("（").append(previous.purpose()).append("）\n");
        }
        if (index + 1 < outline.scenes().size()) {
            OutlineScene next = outline.scenes().get(index + 1);
            builder.append("- 下一幕：").append(next.title()).append("（").append(next.purpose()).append("）\n");
        }
        builder.append("\n只输出这一幕的 Scene JSON。");
        return builder.toString();
    }
}
