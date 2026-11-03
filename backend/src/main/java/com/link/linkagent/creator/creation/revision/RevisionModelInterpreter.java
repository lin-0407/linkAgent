package com.link.linkagent.creator.creation.revision;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.link.linkagent.creator.creation.asset.model.CreationAsset;
import com.link.linkagent.creator.creation.revision.RevisionModels.Change;
import com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.Scene;
import com.link.linkagent.llm.LLMService;
import com.link.linkagent.llm.StructuredCallResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 自然语言修订的模型兜底。
 *
 * <p>规则解释器覆盖固定写法，命中不了时不再直接让用户重写，而是让模型把整句翻成结构化修改。
 * 但模型不直接改数据：产出先过 {@link RevisionSchema} 与素材/场景存在性校验，
 * 失败把具体错误喂回去重试，最多两次；仍不合法就当没听懂，返回澄清而不是猜一个近似的修改。
 *
 * <p>为什么不让模型逐条执行工具：修订必须「整句全中或全不中」。中途执行一半会造成
 * 用户看到「部分生效但不知道哪部分生效」，比直接说没听懂更难收拾。
 */
@Component
public class RevisionModelInterpreter {
    private static final Logger log = LoggerFactory.getLogger(RevisionModelInterpreter.class);
    private static final int MAX_ATTEMPTS = 3;

    private final LLMService llm;
    private final ObjectMapper json;
    private final boolean enabled;

    public RevisionModelInterpreter(LLMService llm, ObjectMapper json,
            @Value("${creator.revision.model-interpret-enabled:true}") boolean enabled) {
        this.llm = llm;
        this.json = json;
        this.enabled = enabled;
    }

    public boolean enabled() { return enabled && llm != null; }

    /** 模型输出的中间结构：一个字段对应一种操作，避免让模型手写 JsonNode。 */
    public record ModelChange(String operation, String sceneId, String text, String assetFile,
            String audioMode, String fit, BigDecimal startSeconds, BigDecimal endSeconds,
            Integer position, Integer subtitleSize, BigDecimal bgmGainDb, Boolean clearBgm) { }

    public record ModelDraft(List<ModelChange> changes, List<String> clarifications) { }

    public record Result(List<Change> changes, List<String> clarifications) {
        public boolean usable() { return changes != null && !changes.isEmpty(); }
    }

    /**
     * @param instruction 用户原话
     * @param scenes      当前故事板场景（用于存在性、布局与时长校验）
     * @param assets      可用素材（用于文件名解析，避免模型编造标识）
     * @param brief       当前简报（背景音乐等整片级状态）
     * @param previous    规则解释器的澄清文案，作为「哪里没懂」的输入
     */
    public Result interpret(String instruction, List<Scene> scenes, List<CreationAsset> assets, JsonNode brief,
                            List<String> previous) {
        if (!enabled()) return new Result(List.of(), previous);
        String system = systemPrompt();
        String base = userPrompt(instruction, scenes, assets, brief, previous);
        String errors = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            String input = errors == null ? base
                    : base + "\n\n上一次输出未通过校验，必须修正以下问题后重新给出完整 JSON：\n" + errors;
            ModelDraft draft;
            try {
                StructuredCallResult<ModelDraft> call = llm.chatStructuredWithUsage(system, input, ModelDraft.class, true, 2000);
                draft = call.entity();
            } catch (RuntimeException error) {
                // 模型不可用不是用户的错，也不能把一次解析失败升级成 500；返回规则解释器的澄清即可。
                log.info("修订模型兜底不可用，按原文要求澄清 原因={}", error.getClass().getSimpleName());
                return new Result(List.of(), previous);
            }
            if (draft == null) return new Result(List.of(), previous);
            List<String> clarifications = draft.clarifications() == null ? List.of() : draft.clarifications().stream()
                    .filter(value -> value != null && !value.isBlank()).toList();
            if (draft.changes() == null || draft.changes().isEmpty()) {
                return new Result(List.of(), clarifications.isEmpty() ? previous : clarifications);
            }
            List<String> violations = new ArrayList<>();
            List<Change> changes = convert(draft.changes(), scenes, assets, brief, violations);
            if (!violations.isEmpty()) {
                errors = String.join("\n", violations);
                continue;
            }
            var schema = RevisionSchema.validate(changes, scenes);
            if (!schema.passed()) {
                errors = String.join("\n", schema.violations());
                continue;
            }
            return new Result(changes, List.of());
        }
        return new Result(List.of(), List.of("这条修改没能可靠地转成具体操作，请换成固定写法，或在场景卡里直接编辑。"));
    }

    private List<Change> convert(List<ModelChange> source, List<Scene> scenes, List<CreationAsset> assets,
            JsonNode brief, List<String> violations) {
        List<Change> result = new ArrayList<>();
        for (ModelChange item : source) {
            if (item == null || item.operation() == null) {
                violations.add("存在缺少 operation 的修改项");
                continue;
            }
            Scene scene = item.sceneId() == null ? null : scenes.stream()
                    .filter(value -> value.id().equals(item.sceneId())).findFirst().orElse(null);
            if (!SetHolder.GLOBAL.contains(item.operation()) && scene == null) {
                violations.add("场景标识 " + item.sceneId() + " 不在当前故事板里");
                continue;
            }
            switch (item.operation()) {
                case "SET_NARRATION" -> {
                    if (scene != null && !"TTS".equals(scene.audioMode())) {
                        violations.add("第 " + label(scenes, scene) + " 幕不是 AI 配音，不能只改配音文稿");
                        continue;
                    }
                    result.add(new Change("SET_NARRATION", item.sceneId(), json.getNodeFactory().textNode(
                            item.text() == null ? "" : item.text().strip())));
                }
                case "SET_VISUAL" -> {
                    Optional<CreationAsset> asset = find(assets, item.assetFile(), List.of("IMAGE", "VIDEO_CLIP"));
                    if (asset.isEmpty()) {
                        violations.add("素材「" + item.assetFile() + "」不在可用列表里，请使用列表中的完整文件名");
                        continue;
                    }
                    result.add(new Change("SET_VISUAL", item.sceneId(), json.getNodeFactory().textNode(asset.get().getAssetId())));
                }
                case "SET_CLIP_RANGE" -> {
                    if (scene == null || !List.of("VIDEO_CLIP", "AI_VIDEO").contains(scene.layout())) {
                        violations.add("只有视频场景可以截取片段");
                        continue;
                    }
                    if (item.startSeconds() == null || item.endSeconds() == null) {
                        violations.add("截取区间必须给出起止秒数");
                        continue;
                    }
                    ObjectNode value = json.createObjectNode()
                            .put("startMs", item.startSeconds().movePointRight(3).longValueExact())
                            .put("endMs", item.endSeconds().movePointRight(3).longValueExact());
                    result.add(new Change("SET_CLIP_RANGE", item.sceneId(), value));
                }
                case "SET_AUDIO" -> {
                    ObjectNode value = json.createObjectNode().put("mode", item.audioMode());
                    if ("NARRATION".equals(item.audioMode())) {
                        Optional<CreationAsset> asset = find(assets, item.assetFile(), List.of("NARRATION"));
                        if (asset.isEmpty()) {
                            violations.add("录音素材「" + item.assetFile() + "」不可用，请使用列表中的完整文件名");
                            continue;
                        }
                        value.put("assetId", asset.get().getAssetId());
                    }
                    result.add(new Change("SET_AUDIO", item.sceneId(), value));
                }
                case "SET_BGM" -> {
                    if (Boolean.TRUE.equals(item.clearBgm())) {
                        result.add(new Change("SET_BGM", null, json.nullNode()));
                        continue;
                    }
                    Optional<CreationAsset> asset = find(assets, item.assetFile(), List.of("MUSIC"));
                    if (item.assetFile() != null && !item.assetFile().isBlank() && asset.isEmpty()) {
                        violations.add("音乐素材「" + item.assetFile() + "」不可用");
                        continue;
                    }
                    ObjectNode bed = brief.path("backgroundMusic").isObject()
                            ? (ObjectNode) brief.path("backgroundMusic").deepCopy() : null;
                    if (bed == null && asset.isEmpty()) {
                        violations.add("当前没有背景音乐，请说明要使用的音乐文件");
                        continue;
                    }
                    if (bed == null) {
                        bed = json.createObjectNode().put("sourceInMs", 0)
                                .put("sourceOutMs", brief.path("targetDurationMs").asLong())
                                .put("gainDb", -18).put("fadeInMs", 200).put("fadeOutMs", 200).put("ducking", true);
                    }
                    if (asset.isPresent()) bed.put("assetId", asset.get().getAssetId());
                    if (item.bgmGainDb() != null) bed.put("gainDb", item.bgmGainDb());
                    result.add(new Change("SET_BGM", null, bed));
                }
                case "SET_SUBTITLE_SIZE" -> result.add(new Change("SET_SUBTITLE_SIZE", null,
                        json.getNodeFactory().numberNode(item.subtitleSize() == null ? 0 : item.subtitleSize())));
                case "MOVE_SCENE" -> {
                    if (item.position() == null) {
                        violations.add("移动场景必须给出目标位置");
                        continue;
                    }
                    result.add(new Change("MOVE_SCENE", item.sceneId(),
                            json.getNodeFactory().numberNode(Math.max(0, item.position() - 1))));
                }
                case "SET_FIT" -> result.add(new Change("SET_FIT", item.sceneId(),
                        json.getNodeFactory().textNode(item.fit() == null ? "" : item.fit())));
                default -> violations.add("不支持的操作：" + item.operation());
            }
        }
        return result;
    }

    /** GLOBAL 与场景级操作的分界线；与 RevisionSchema 保持一致。 */
    private static final class SetHolder {
        private static final java.util.Set<String> GLOBAL = java.util.Set.of("SET_BGM", "SET_SUBTITLE_SIZE");
    }

    private static int label(List<Scene> scenes, Scene target) {
        for (int index = 0; index < scenes.size(); index++) if (scenes.get(index) == target) return index + 1;
        return 0;
    }

    private static Optional<CreationAsset> find(List<CreationAsset> assets, String fileName, List<String> kinds) {
        if (fileName == null || fileName.isBlank()) return Optional.empty();
        return assets.stream().filter(asset -> "READY".equals(asset.getStatus()) && kinds.contains(asset.getKind())
                && fileName.equals(asset.getFileName())).findFirst();
    }

    private String systemPrompt() {
        return """
                你把用户的中文修改要求翻译成一份结构化的故事板修改清单。只输出 JSON，不解释。

                可用操作（operation 只能取这些值）：
                - SET_NARRATION：改某一幕的 AI 配音文稿。填 sceneId、text。只适用于 AI 配音场景。
                - SET_VISUAL：换某一幕的画面素材。填 sceneId、assetFile（素材列表里的完整文件名）。
                - SET_CLIP_RANGE：截取视频片段。填 sceneId、startSeconds、endSeconds（秒，可带小数）。
                - SET_AUDIO：改声音方案。填 sceneId、audioMode（TTS/NARRATION/ORIGINAL/NO_DIALOGUE）；
                  选 NARRATION 时填 assetFile（录音文件名）。
                - SET_BGM：换背景音乐或调音量。assetFile 换曲、bgmGainDb 调音量、clearBgm=true 取消。sceneId 留空。
                - SET_SUBTITLE_SIZE：整片字幕字号。fill subtitleSize，24 至 60 的整数。sceneId 留空。
                - MOVE_SCENE：把某一幕移到指定位置。填 sceneId、position（从 1 开始的新位置）。
                - SET_FIT：画面适配。填 sceneId、fit（CONTAIN 或 COVER）。

                规则：
                1. 只翻译用户明确说出的修改，不顺手优化别的内容。
                2. 用户说的每一句都要落到一项修改上；有任意一句无法对应到上面操作时，changes 留空，
                   在 clarifications 里逐条说明哪一句做不到、可以怎么写。
                3. 素材只能用素材列表里出现的文件名，不能编造；用户说「换成 xxx.png」但列表里没有时，
                   在 clarifications 说明没有这个素材。
                4. 场景用列表里的序号或标识定位；用户说「第三幕」就填第 3 个场景的 id。
                5. 不要一次改超过 32 项。
                6. 字段与操作无关时留空，不要填占位值。
                """;
    }

    private String userPrompt(String instruction, List<Scene> scenes, List<CreationAsset> assets, JsonNode brief,
            List<String> previous) {
        StringBuilder builder = new StringBuilder("用户原话：\n").append(instruction).append("\n\n当前场景：\n");
        for (int index = 0; index < scenes.size(); index++) {
            Scene scene = scenes.get(index);
            builder.append(index + 1).append(". id=").append(scene.id())
                    .append(" 布局=").append(scene.layout())
                    .append(" 时长=").append(scene.durationMs()).append("ms")
                    .append(" 声音=").append(scene.audioMode())
                    .append(" 标题=").append(scene.title() == null ? "" : scene.title())
                    .append('\n');
        }
        builder.append("\n可用素材：\n");
        if (assets.isEmpty()) builder.append("（没有可用素材）\n");
        for (CreationAsset asset : assets) {
            if (!"READY".equals(asset.getStatus())) continue;
            builder.append("- ").append(asset.getFileName()).append(" 类型=").append(asset.getKind()).append('\n');
        }
        JsonNode music = brief.path("backgroundMusic");
        builder.append("\n当前背景音乐：");
        if (music.isObject()) {
            builder.append("assetId=").append(music.path("assetId").asText(""))
                    .append(" 音量=").append(music.path("gainDb").asText("")).append("dB\n");
        } else builder.append("无\n");
        if (previous != null && !previous.isEmpty()) {
            builder.append("\n上一轮固定写法没能理解的地方：\n");
            for (String line : previous) builder.append("- ").append(line).append('\n');
        }
        return builder.toString();
    }
}
