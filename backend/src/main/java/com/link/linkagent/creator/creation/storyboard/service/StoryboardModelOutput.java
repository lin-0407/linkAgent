package com.link.linkagent.creator.creation.storyboard.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.Candidate;
import com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.Scene;
import org.springframework.ai.converter.BeanOutputConverter;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * 模型输出的契约与容错，挡在 {@link StoryboardCodec} 的严格校验之前。
 * <p>
 * 自动生成的 JSON Schema 会把 record 的每个组件都标成 required，且包装类型也只给
 * {@code type: string} / {@code type: integer}，模型没有任何合法方式表达「没有」，
 * 只能填 {@code ""} 或 {@code 0}；而业务注解（{@code @Min(1)}、{@code @Pattern}）只接受
 * {@code null} 或缺省。所以这里做两件事：
 * <ul>
 *   <li>发出去的契约里，语义可空的字段允许 null 且不强制必填；</li>
 *   <li>收回来以后，把模型惯用的占位值归一成 null，再交给严格校验。</li>
 * </ul>
 */
public final class StoryboardModelOutput {

    private StoryboardModelOutput() {
    }

    static final int FPS = 30;
    private static final long MIN_SCENE_FRAMES = FPS;
    private static final long MAX_SCENE_FRAMES = FPS * 30L;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 语义可空、但自动 schema 会错标成必填的字段；命名在故事板契约里唯一。 */
    private static final Set<String> NULLABLE = Set.of(
            "visualAssetId", "narrationAssetId", "sourceInMs", "sourceOutMs", "visualPrompt",
            "draftSettings", "creativeChoices", "reviewNotes", "backgroundMusic", "ambience");

    private static final String TEMPLATE = """
            Your response should be in JSON format.
            Do not include any explanations, only provide a RFC8259 compliant JSON response following this format without deviation.
            Do not include markdown code blocks in your response.
            Remove the ```json markdown from the output.
            Here is the JSON Schema instance your output must adhere to:
            ```%s```""";

    /** 与 BeanOutputConverter 同样的提示语，但可选字段允许 null 且可以省略。 */
    public static String format() {
        try {
            JsonNode schema = JSON.valueToTree(new BeanOutputConverter<>(Candidate.class).getJsonSchemaMap());
            relax(schema);
            return TEMPLATE.formatted(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(schema));
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException("故事板输出契约生成失败", exception);
        }
    }

    private static void relax(JsonNode node) {
        if (node.isArray()) {
            node.forEach(StoryboardModelOutput::relax);
            return;
        }
        if (!node.isObject()) {
            return;
        }
        ObjectNode object = (ObjectNode) node;
        JsonNode properties = object.get("properties");
        if (properties != null && properties.isObject()) {
            JsonNode required = object.get("required");
            for (Iterator<String> names = properties.fieldNames(); names.hasNext(); ) {
                String name = names.next();
                if (!NULLABLE.contains(name)) {
                    continue;
                }
                if (required instanceof ArrayNode array) {
                    for (int index = array.size() - 1; index >= 0; index--) {
                        if (name.equals(array.get(index).asText())) {
                            array.remove(index);
                        }
                    }
                }
                allowNull(properties.get(name));
            }
            if (required instanceof ArrayNode array && array.isEmpty()) {
                object.remove("required");
            }
        }
        List<JsonNode> children = new ArrayList<>();
        object.elements().forEachRemaining(children::add);
        children.forEach(StoryboardModelOutput::relax);
    }

    private static void allowNull(JsonNode property) {
        if (!(property instanceof ObjectNode object) || object.has("$ref")) {
            return;
        }
        JsonNode type = object.get("type");
        if (type == null || type.isArray()) {
            return;
        }
        String text = type.asText();
        if (!Set.of("string", "integer", "object", "array").contains(text)) {
            return;
        }
        ArrayNode union = object.putArray("type");
        union.add(text);
        union.add("null");
    }

    /**
     * 把模型惯用的占位值归一成 null：空字符串和 0 在业务里都不是「没有」。
     * 只处理场景级可空字段，不动必填的时长、布局和声音选择。
     */
    public static void normalize(JsonNode root) {
        normalize(root, Set.of(), false);
    }

    /**
     * 同上，并把来源引用收敛到本次真实存在的 {@code sourceRefs}。
     * 模型拿不到可用 ID 清单时会写空数组或编一个 material 编号，导致“事实场景缺少真实来源”整单失败；
     * 属于用户提供的真实内容至少可以引用 {@code brief:user}，这是不补造事实的最小合法集合。
     */
    public static void normalize(JsonNode root, Set<String> allowedSources, boolean userProvided) {
        if (!(root instanceof ObjectNode object)) {
            return;
        }
        for (JsonNode item : object.path("scenes")) {
            if (!(item instanceof ObjectNode scene)) {
                continue;
            }
            for (String field : List.of("visualAssetId", "narrationAssetId", "visualPrompt")) {
                JsonNode value = scene.get(field);
                if (value != null && value.isTextual() && value.asText().isBlank()) {
                    scene.putNull(field);
                }
            }
            JsonNode end = scene.get("sourceOutMs");
            boolean usable = end != null && end.isIntegralNumber() && end.asLong() > 0;
            if (!usable) {
                scene.putNull("sourceOutMs");
                JsonNode start = scene.get("sourceInMs");
                if (start == null || !start.isIntegralNumber() || start.asLong() == 0) {
                    scene.putNull("sourceInMs");
                }
            } else if (!scene.path("sourceInMs").isIntegralNumber()) {
                scene.put("sourceInMs", 0);
            }
            scene.set("sourceRefs", resolvedSources(scene.path("sourceRefs"), allowedSources, userProvided));
        }
        JsonNode settings = object.get("draftSettings");
        if (settings != null && settings.isObject() && settings.path("dialogueMode").asText("").isBlank()) {
            object.putNull("draftSettings");
        }
    }

    private static ArrayNode resolvedSources(JsonNode declared, Set<String> allowed, boolean userProvided) {
        List<String> kept = new ArrayList<>();
        for (JsonNode item : declared) {
            if (item.isTextual() && allowed.contains(item.asText()) && !kept.contains(item.asText())) {
                kept.add(item.asText());
            }
        }
        if (userProvided && kept.isEmpty() && allowed.contains("brief:user")) {
            kept.add("brief:user");
        }
        ArrayNode result = JSON.createArrayNode();
        kept.forEach(result::add);
        return result;
    }

    /**
     * 场景总时长必须落在用户目标上，否则渲染阶段必然报 TARGET_DURATION_MISMATCH。
     * 按帧重排：有源区间的镜头保持原样（区间与时长绑定），其余镜头按比例分配剩余帧数。
     * 无法在 1~30 秒的镜头约束内完成时原样返回，让上层给出明确失败原因，而不是悄悄改内容。
     */
    public static Candidate fitDuration(Candidate candidate, long targetMs) {
        if (candidate == null || candidate.scenes() == null || candidate.scenes().isEmpty()) {
            return candidate;
        }
        List<Scene> scenes = candidate.scenes();
        long targetFrames = Math.round(targetMs * (double) FPS / 1000);
        long[] frames = new long[scenes.size()];
        List<Integer> flexible = new ArrayList<>();
        long fixedFrames = 0;
        for (int index = 0; index < scenes.size(); index++) {
            frames[index] = Math.max(MIN_SCENE_FRAMES, Math.round(scenes.get(index).durationMs() * (double) FPS / 1000));
            if (scenes.get(index).sourceOutMs() == null) {
                flexible.add(index);
            } else {
                fixedFrames += frames[index];
            }
        }
        if (flexible.isEmpty() || fixedFrames + (long) flexible.size() * MIN_SCENE_FRAMES > targetFrames
                || fixedFrames + (long) flexible.size() * MAX_SCENE_FRAMES < targetFrames) {
            return candidate;
        }
        long remaining = targetFrames - fixedFrames;
        long flexTotal = 0;
        for (int index : flexible) {
            flexTotal += frames[index];
        }
        double[] ideal = new double[scenes.size()];
        long assigned = 0;
        for (int index : flexible) {
            ideal[index] = remaining * (flexTotal == 0 ? 1.0 / flexible.size() : frames[index] / (double) flexTotal);
            frames[index] = clamp((long) Math.floor(ideal[index]));
            assigned += frames[index];
        }
        List<Integer> order = new ArrayList<>(flexible);
        order.sort(Comparator.comparingDouble((Integer index) -> ideal[index] - Math.floor(ideal[index])).reversed());
        long delta = remaining - assigned;
        for (int step = 0; delta != 0 && step < flexible.size() * (int) MAX_SCENE_FRAMES; step++) {
            boolean grew = false;
            for (int index : order) {
                if (delta > 0 && frames[index] < MAX_SCENE_FRAMES) {
                    frames[index]++;
                    delta--;
                    grew = true;
                } else if (delta < 0 && frames[index] > MIN_SCENE_FRAMES) {
                    frames[index]--;
                    delta++;
                    grew = true;
                }
                if (delta == 0) {
                    break;
                }
            }
            if (!grew) {
                break;
            }
        }
        return delta == 0 ? replace(candidate, scenes, frames) : candidate;
    }

    private static long clamp(long frames) {
        return Math.max(MIN_SCENE_FRAMES, Math.min(MAX_SCENE_FRAMES, frames));
    }

    private static Candidate replace(Candidate candidate, List<Scene> scenes, long[] frames) {
        List<Scene> resized = new ArrayList<>(scenes.size());
        for (int index = 0; index < scenes.size(); index++) {
            Scene scene = scenes.get(index);
            long millis = Math.round(frames[index] * 1000.0 / FPS);
            if (millis == scene.durationMs() && scene.sourceOutMs() == null) {
                resized.add(scene);
                continue;
            }
            Long out = scene.sourceOutMs();
            if (out != null && scene.sourceInMs() != null) {
                // 区间长度必须与量化后的场景时长一致，不能只改时长留下悬殊的切片范围。
                out = scene.sourceInMs() + millis;
            }
            resized.add(new Scene(scene.id(), scene.layout(), scene.title(), scene.body(), scene.narration(), millis,
                    scene.visualAssetId(), scene.sourceInMs(), out, scene.fit(), scene.audioMode(),
                    scene.narrationAssetId(), scene.cues(), scene.sourceRefs(), scene.visualPrompt()));
        }
        return new Candidate(resized, candidate.creativeChoices(), candidate.reviewNotes(), candidate.draftSettings());
    }

    /** 场景总帧数，供上层核对是否仍然需要失败重试。 */
    public static long framesOf(Candidate candidate) {
        return candidate == null || candidate.scenes() == null ? 0
                : candidate.scenes().stream().mapToLong(scene -> Math.round(scene.durationMs() * (double) FPS / 1000)).sum();
    }
}
