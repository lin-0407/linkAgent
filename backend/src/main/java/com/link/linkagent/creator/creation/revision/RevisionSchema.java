package com.link.linkagent.creator.creation.revision;

import com.fasterxml.jackson.databind.JsonNode;
import com.link.linkagent.creator.creation.revision.RevisionModels.Change;
import com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.Scene;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 修订指令的结构校验。
 *
 * <p>为什么在「执行修改」之前再独立校验一次：自然语言解释与模型兜底都会产出 Change，
 * 而 {@code RevisionService} 里的逐项应用是「遇到第一条非法就抛错」——这意味着前几条已经
 * 改在内存副本上，调用方却只看到一句 409。把校验前移，才能做到「要么整条指令生效，要么
 * 带着具体原因要求澄清」。
 *
 * <p>规则只描述结构，不复述业务语义；语义仍由 {@code RevisionService.applyChange} 负责。
 */
public final class RevisionSchema {
    private RevisionSchema() { }

    private static final Set<String> GLOBAL = Set.of("SET_BGM", "SET_SUBTITLE_SIZE");
    private static final Set<String> OPERATIONS = Set.of("SET_NARRATION", "SET_VISUAL", "SET_CLIP_RANGE",
            "SET_AUDIO", "SET_BGM", "SET_SUBTITLE_SIZE", "MOVE_SCENE", "SET_FIT");
    private static final Set<String> AUDIO_MODES = Set.of("TTS", "NARRATION", "ORIGINAL", "NO_DIALOGUE");
    private static final Set<String> FITS = Set.of("CONTAIN", "COVER");

    /** 校验结果：violations 为空才允许继续；错误文案要能直接拼进「请这样改」的提示里。 */
    public record Result(List<String> violations) {
        public boolean passed() { return violations.isEmpty(); }
    }

    public static Result validate(List<Change> changes, List<Scene> scenes) {
        List<String> problems = new ArrayList<>();
        if (changes == null || changes.isEmpty()) problems.add("没有任何修改项");
        if (changes != null && changes.size() > 32) problems.add("一次最多提交 32 项修改");
        if (changes == null) return new Result(List.copyOf(problems));

        Set<String> sceneIds = new HashSet<>();
        if (scenes != null) for (Scene scene : scenes) if (scene != null && scene.id() != null) sceneIds.add(scene.id());

        for (int index = 0; index < changes.size(); index++) {
            Change change = changes.get(index);
            String at = "第" + (index + 1) + "项修改";
            if (change == null) {
                problems.add(at + "为空");
                continue;
            }
            String operation = change.operation();
            if (operation == null || !OPERATIONS.contains(operation)) {
                problems.add(at + "使用了不支持的操作：" + operation);
                continue;
            }
            if (!GLOBAL.contains(operation)) {
                if (change.sceneId() == null || change.sceneId().isBlank()) {
                    problems.add(at + "（" + operation + "）必须指定场景");
                } else if (!sceneIds.isEmpty() && !sceneIds.contains(change.sceneId())) {
                    problems.add(at + "指向的场景不属于当前故事板：" + change.sceneId());
                }
            }
            JsonNode value = change.value();
            switch (operation) {
                case "SET_NARRATION" -> {
                    if (text(value) == null || text(value).isBlank() || text(value).length() > 1000)
                        problems.add(at + "的旁白不能为空且不超过 1000 字");
                }
                case "SET_VISUAL" -> {
                    if (text(value) == null || text(value).isBlank() || text(value).length() > 64)
                        problems.add(at + "必须给出一个素材标识");
                }
                case "SET_CLIP_RANGE" -> {
                    if (value == null || !value.isObject() || !value.path("startMs").isIntegralNumber()
                            || !value.path("endMs").isIntegralNumber())
                        problems.add(at + "的截取区间必须是整数毫秒");
                    else {
                        long start = value.path("startMs").asLong(), end = value.path("endMs").asLong();
                        if (start < 0 || end <= start || end - start > 30000)
                            problems.add(at + "的截取区间须为不超过 30 秒的有效范围");
                        else if (end - start < 1000)
                            problems.add(at + "的截取区间不足 1 秒");
                    }
                }
                case "SET_AUDIO" -> {
                    if (value == null || !value.isObject() || !AUDIO_MODES.contains(value.path("mode").asText()))
                        problems.add(at + "的声音方案无效");
                    else if ("NARRATION".equals(value.path("mode").asText())
                            && (value.path("assetId").asText("").isBlank()))
                        problems.add(at + "选择自己的录音时必须给出录音素材");
                }
                case "SET_BGM" -> {
                    if (value != null && !value.isNull() && !value.isObject())
                        problems.add(at + "的背景音乐必须是对象或 null");
                    else if (value != null && value.isObject()) {
                        if (value.path("assetId").asText("").isBlank() && !value.has("gainDb"))
                            problems.add(at + "换背景音乐必须给出素材标识");
                        if (value.has("gainDb") && (!value.path("gainDb").isNumber()
                                || value.path("gainDb").decimalValue().abs().compareTo(new java.math.BigDecimal("60")) > 0))
                            problems.add(at + "的背景音乐音量须在 ±60dB 内");
                    }
                }
                case "SET_SUBTITLE_SIZE" -> {
                    if (value == null || !value.isIntegralNumber() || value.asInt() < 24 || value.asInt() > 60)
                        problems.add(at + "的字幕字号须为 24 至 60 的整数");
                }
                case "MOVE_SCENE" -> {
                    int size = scenes == null ? 0 : scenes.size();
                    if (value == null || !value.isIntegralNumber() || value.asInt() < 0
                            || (size > 0 && value.asInt() >= size))
                        problems.add(at + "的新位置不在场景范围内");
                }
                case "SET_FIT" -> {
                    if (value == null || !FITS.contains(value.asText()))
                        problems.add(at + "的画面适配只能是 CONTAIN 或 COVER");
                }
                default -> problems.add(at + "使用了不支持的操作：" + operation);
            }
        }
        return new Result(List.copyOf(problems));
    }

    private static String text(JsonNode value) {
        return value != null && value.isTextual() ? value.asText() : null;
    }
}
