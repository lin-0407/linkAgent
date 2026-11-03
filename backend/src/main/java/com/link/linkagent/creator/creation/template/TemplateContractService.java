package com.link.linkagent.creator.creation.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.link.linkagent.creator.creation.storyboard.mapper.StoryboardMapper;
import com.link.linkagent.creator.creation.storyboard.service.StoryboardCodec;
import com.link.linkagent.creator.creation.storyboard.service.StoryboardCompiler;
import com.link.linkagent.creator.creation.storyboard.service.StoryboardPersistence;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 把故事板翻译成「渲染模板契约」：模板作者只需要照着时间码画，不需要理解配音与字幕是怎么来的。
 *
 * <p>关键约束：本类只读已保存的候选故事板，不重新调用模型、不改动任何数据。
 * 所有毫秒值都以 30fps 量化后的场景帧长为准，与 {@link StoryboardCompiler} 的渲染工程保持同一套数字。
 */
@Service
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        prefix = "creator.media", name = "enabled", havingValue = "true")
public class TemplateContractService {

    static final int WIDTH = 1280;
    static final int HEIGHT = 720;
    static final int FPS = 30;
    /** 先按句末标点切；中文朗读里一句常带 60 字以上，再按逗号细分才有卡点价值。 */
    private static final String SENTENCE_END = "。！？!?；;\n";
    private static final String CLAUSE_END = "，,、：:";
    private static final int MIN_SENTENCE_MS = 600;
    private static final int MAX_SENTENCE_CHARS = 24;

    private final StoryboardMapper boards;
    private final StoryboardPersistence persistence;
    private final StoryboardCodec codec;
    private final ObjectMapper json;
    private final com.link.linkagent.creator.creation.service.CreationRuntimeService runtime;

    public TemplateContractService(StoryboardMapper boards, StoryboardPersistence persistence,
            StoryboardCodec codec, ObjectMapper json,
            @org.springframework.context.annotation.Lazy
            com.link.linkagent.creator.creation.service.CreationRuntimeService runtime) {
        this.boards = boards;
        this.persistence = persistence;
        this.codec = codec;
        this.json = json;
        this.runtime = runtime;
    }

    /** sceneId 为空时返回整片，便于模板作者一次看到全部场景的节奏。 */
    public JsonNode contract(String task, String owner, String boardId, String sceneId) {
        var board = boards.board(task, owner, boardId)
                .orElseThrow(() -> StoryboardCodec.conflict("故事板不属于本任务"));
        var brief = persistence.brief(task, owner, board.briefId());
        var briefDocument = codec.read(brief.documentJson());
        var candidate = codec.candidate(codec.read(board.documentJson()).path("candidate"));

        ObjectNode root = json.createObjectNode();
        root.put("storyboardId", board.storyboardId()).put("revision", board.revision())
                .put("targetDurationMs", briefDocument.path("targetDurationMs").asLong());
        // 字幕字号是渲染设置（工作区），不是简报；契约必须给模板作者真实生效的值。
        int subtitleSize = runtime.subtitleSize(task, owner);
        root.set("video", json.createObjectNode().put("width", WIDTH).put("height", HEIGHT)
                .put("fps", FPS).put("subtitleFontSize", subtitleSize));
        root.set("tokens", tokens(subtitleSize));
        // 模板作者需要知道这一版用什么皮肤，否则会按写死的深色去配色。
        var style = runtime.visualStyle(task, owner);
        root.set("style", json.createObjectNode().put("id", style.id())
                .put("label", style.label()).put("summary", style.summary())
                .put("prompt", runtime.visualStylePrompt(task, owner)));

        ArrayNode scenes = root.putArray("scenes");
        int frameCursor = 0;
        int position = 0;
        for (var scene : candidate.scenes()) {
            int frames = (int) Math.round(scene.durationMs() * (double) FPS / 1000);
            int startFrame = frameCursor;
            frameCursor += frames;
            if (sceneId != null && !sceneId.isBlank() && !sceneId.equals(scene.id())) {
                position++;
                continue;
            }
            ObjectNode node = scenes.addObject();
            node.put("id", scene.id()).put("layout", scene.layout())
                    .put("title", scene.title())
                    // 模板作者要知道这一幕的声音归谁：原声场景不能换画面，配音场景只换画面不换声。
                    .put("audioMode", scene.audioMode())
                    .put("startMs", Math.round(startFrame * 1000.0 / FPS))
                    .put("endMs", Math.round(frameCursor * 1000.0 / FPS))
                    .put("durationMs", Math.round(frames * 1000.0 / FPS))
                    .put("startFrame", startFrame).put("endFrame", frameCursor)
                    .put("background", StoryboardCompiler.background(scene.layout(), position));
            node.set("body", json.valueToTree(scene.body()));
            node.set("cues", cues(scene, startFrame));
            node.set("sentences", sentences(scene, startFrame));
            position++;
        }
        return root;
    }

    /** 事实白名单与越界项：给模板生成与前端审阅共用，避免两个口径。 */
    public JsonNode facts(String task, String owner, String boardId) {
        var board = boards.board(task, owner, boardId)
                .orElseThrow(() -> StoryboardCodec.conflict("故事板不属于本任务"));
        var brief = persistence.brief(task, owner, board.briefId());
        var candidate = codec.candidate(codec.read(board.documentJson()).path("candidate"));
        var report = FactGuard.check(codec.read(brief.documentJson()), codec.read(brief.sourceJson()), candidate);
        ObjectNode root = json.createObjectNode();
        root.put("passed", report.passed()).put("storyboardId", board.storyboardId());
        var allowlist = root.putArray("allowlist");
        report.allowlist().forEach(allowlist::add);
        var violations = root.putArray("violations");
        report.violations().forEach(violations::add);
        return root;
    }

    /** 字幕原始分段：来自真实音频转写，可能一条覆盖整幕。 */
    private ArrayNode cues(com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.Scene scene,
            int sceneStartFrame) {
        ArrayNode rows = json.createArrayNode();
        if (scene.cues() == null) return rows;
        int index = 0;
        for (var cue : scene.cues()) {
            if (cue == null) continue;
            rows.addObject().put("id", scene.id() + "-c" + (++index))
                    .put("text", cue.text())
                    .put("startMs", cue.startMs()).put("endMs", cue.endMs())
                    .put("startFrame", sceneStartFrame + (int) Math.round(cue.startMs() * (double) FPS / 1000))
                    .put("endFrame", sceneStartFrame + (int) Math.round(cue.endMs() * (double) FPS / 1000));
        }
        return rows;
    }

    /**
     * 句级时间轴：ASR 往往只给到段，模板要卡点就必须有句子。
     * 这里按标点切句、按字数比例分配窗口，并显式标记 estimated，避免把估算当事实。
     */
    private ArrayNode sentences(com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.Scene scene,
            int sceneStartFrame) {
        ArrayNode rows = json.createArrayNode();
        if (scene.cues() == null || scene.cues().isEmpty()) return rows;
        int index = 0;
        for (var cue : scene.cues()) {
            if (cue == null) continue;
            List<String> parts = split(cue.text());
            int total = parts.stream().mapToInt(TemplateContractService::chars).sum();
            if (total <= 0) continue;
            long window = Math.max(1, cue.endMs() - cue.startMs());
            long cursor = cue.startMs();
            for (int i = 0; i < parts.size(); i++) {
                int weight = chars(parts.get(i));
                long span = i == parts.size() - 1 ? cue.endMs() - cursor
                        : Math.max(MIN_SENTENCE_MS, Math.round(window * (double) weight / total));
                long end = Math.min(cue.endMs(), cursor + Math.max(MIN_SENTENCE_MS, span));
                if (end <= cursor) break;
                rows.addObject().put("id", scene.id() + "-s" + (++index))
                        .put("text", parts.get(i)).put("chars", weight).put("estimated", true)
                        .put("startMs", cursor).put("endMs", end)
                        .put("startFrame", sceneStartFrame + (int) Math.round(cursor * (double) FPS / 1000))
                        .put("endFrame", sceneStartFrame + (int) Math.round(end * (double) FPS / 1000));
                cursor = end;
            }
        }
        return rows;
    }

    private static List<String> split(String text) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (char c : text.toCharArray()) {
            current.append(c);
            if (SENTENCE_END.indexOf(c) >= 0) {
                String sentence = current.toString().strip();
                if (!sentence.isBlank()) parts.add(sentence);
                current.setLength(0);
            }
        }
        String tail = current.toString().strip();
        if (!tail.isBlank()) parts.add(tail);

        List<String> result = new ArrayList<>();
        for (String sentence : parts) result.addAll(clauses(sentence));
        return result;
    }

    /** 过长的句子按逗号再切，单片控制在 MAX_SENTENCE_CHARS 以内，时长按字数比例分摊。 */
    private static List<String> clauses(String sentence) {
        if (chars(sentence) <= MAX_SENTENCE_CHARS) return List.of(sentence);
        List<String> pieces = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (char c : sentence.toCharArray()) {
            current.append(c);
            if (CLAUSE_END.indexOf(c) >= 0 && chars(current.toString()) >= MAX_SENTENCE_CHARS / 2) {
                pieces.add(current.toString().strip());
                current.setLength(0);
            }
        }
        if (!current.toString().isBlank()) pieces.add(current.toString().strip());
        return pieces.isEmpty() ? List.of(sentence) : pieces;
    }

    private static int chars(String value) {
        return value.codePointCount(0, value.length());
    }

    /** 与渲染器 contract.py 及现有视觉规范保持一致，避免模板各写一套。 */
    private ObjectNode tokens(int subtitleSize) {
        ObjectNode tokens = json.createObjectNode();
        tokens.set("colors", json.createObjectNode()
                .put("ink", "#f4f7fb").put("muted", "#8fa3b8").put("accent", "#f0c56d")
                .put("panel", "#182536").put("ground", "#102030"));
        tokens.set("fonts", json.createObjectNode().put("family", "Noto Sans CJK SC")
                .put("title", 48).put("display", 64).put("body", 30).put("label", 20).put("subtitle", subtitleSize));
        tokens.set("safeArea", json.createObjectNode().put("left", 80).put("right", 1200)
                .put("top", 92).put("bottom", 582));
        tokens.put("subtitleZoneTop", 560);
        return tokens;
    }
}
