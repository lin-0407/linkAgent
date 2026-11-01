package com.link.linkagent.creator.creation.template;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 事实闸门：屏幕上的数字必须能追溯到用户给的材料。
 *
 * <p>白名单只从「简报 + 素材 + 旁白稿」派生——这三样是用户能看见、能改的内容。
 * 分镜标题与正文是模型写的，不参与白名单，否则模型编一次就自我背书。
 *
 * <p>判定完全由代码完成：同一输入永远同一结论，可单测、零调用成本。
 */
public final class FactGuard {

    private FactGuard() { }

    /** 带单位的数字才算事实；裸数字先收集，再由上下文判断是不是序号。 */
    private static final Pattern NUMBER = Pattern.compile(
            "[0-9０-９]+(?:[.,][0-9０-９]+)?\\s*(?:%|％|‰|个百分点|倍|万元|亿元|元|万|亿|"
                    + "秒|毫秒|分钟|小时|天|周|个月|年|GB|MB|KB|TB|fps|px|张|条|次|人|步)?");
    /** 标识符：版本号、编解码器、分辨率、端口、色值——不是事实，不参与判定。 */
    private static final Pattern IDENTIFIER = Pattern.compile(
            "#?[0-9a-fA-F]{6}\\b|\\b\\d+[xX×]\\d+\\b|\\b[Hh]\\.[0-9]{3}\\b|\\b[vV]\\d+(?:\\.\\d+)*\\b"
                    + "|\\b\\d{2,5}p\\b|\\b\\d+(?:\\.\\d+)?%?\\s*(?:fps|px)\\b");
    /** 中文数字：仅处理「八十三个百分点」这类可确定数值，模糊量（十几、几百）跳过。 */
    private static final Pattern CHINESE_NUMBER = Pattern.compile(
            "[零一二两三四五六七八九十百千万亿]{1,8}\\s*(?:%|％|个百分点|倍|万元|亿元|元|万|亿|"
                    + "秒|分钟|小时|天|周|个月|年)?");
    private static final String CN_DIGITS = "零一二三四五六七八九";
    private static final String FUZZY = "十几几百万几";

    /** 抽取到的一个事实片段。source 记录它从哪来，便于在错误提示里指路。 */
    public record Token(String raw, String normalized, String source) { }

    /** 校验结果：白名单、越界项。越界项直接给可读文案。 */
    public record Report(Set<String> allowlist, List<String> violations) {
        public boolean passed() { return violations.isEmpty(); }
    }

    /**
     * @param briefDocument 简报正文（topic/coreMessage/constraints 等）
     * @param briefSource   简报来源（materials 原文）
     * @param scenes        已保存的候选场景；title/body/旁白都是待校验对象
     */
    public static Report check(JsonNode briefDocument, JsonNode briefSource, List<SceneText> scenes) {
        Set<String> allowed = new LinkedHashSet<>();
        collectBrief(briefDocument, allowed);
        collectMaterials(briefSource, allowed);

        // 旁白一样由模型起草，不能既当选手又当裁判——它也被校验，只有简报与素材才算出处。
        List<String> violations = new ArrayList<>();
        for (int index = 0; index < scenes.size(); index++) {
            var scene = scenes.get(index);
            collectViolations(scene.narration(), index, "旁白", allowed, violations);
            collectViolations(scene.title(), index, "标题", allowed, violations);
            var body = scene.body() == null ? List.<String>of() : scene.body();
            for (var line : body) collectViolations(line, index, "正文", allowed, violations);
        }
        return new Report(allowed, violations);
    }

    /** 场景的可校验视图：narration 只作白名单来源，title/body 才被判定。 */
    public record SceneText(String id, String title, List<String> body, String narration) { }

    /** 直接吃故事板候选：旁白取字幕原文拼接，标题与正文进入校验。 */
    public static Report check(JsonNode briefDocument, JsonNode briefSource,
            com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.Candidate candidate) {
        var scenes = new ArrayList<SceneText>();
        if (candidate != null && candidate.scenes() != null) {
            for (var scene : candidate.scenes()) {
                // 文稿与字幕都要扫：用户改的是 narration，字幕可能还停在上一版。
                var narration = new StringBuilder();
                if (scene.narration() != null) narration.append(scene.narration()).append('\n');
                if (scene.cues() != null) {
                    for (var cue : scene.cues()) {
                        if (cue != null && cue.text() != null) narration.append(cue.text()).append('\n');
                    }
                }
                scenes.add(new SceneText(scene.id(), scene.title(),
                        scene.body() == null ? List.of() : scene.body(), narration.toString()));
            }
        }
        return check(briefDocument, briefSource, scenes);
    }

    private static void collectBrief(JsonNode document, Set<String> into) {
        if (document == null) return;
        for (var field : List.of("topic", "coreMessage", "audience", "constraints", "tone")) {
            var value = document.path(field);
            if (value.isTextual()) collect(value.asText(), "简报", into);
        }
        // 视频自身参数（目标时长）不算编造：旁白说「60 秒」与简报的 60 秒是同一个事实。
        var target = document.path("targetDurationMs").asLong(0);
        if (target >= 1000) into.add(Math.round(target / 1000.0) + "秒");
    }

    private static void collectMaterials(JsonNode source, Set<String> into) {
        if (source == null) return;
        for (var material : source.path("materials")) {
            var content = material.path("content");
            if (content.isTextual()) collect(content.asText(), "素材", into);
        }
    }

    private static void collect(String text, String source, Set<String> into) {
        if (text == null || text.isBlank()) return;
        for (var token : extract(text, source)) into.add(token.normalized());
    }

    private static void collectViolations(String text, int index, String where, Set<String> allowed,
            List<String> violations) {
        if (text == null || text.isBlank()) return;
        for (var token : extract(text, where)) {
            if (allowed.contains(token.normalized())) continue;
            var origin = "旁白".equals(where) ? "简报与素材里都没有" : "简报、素材与旁白里都没有";
            violations.add("第" + (index + 1) + "幕" + where + "含「" + token.raw() + "」，" + origin);
        }
    }

    /** 抽取一段文本里的事实片段；序号、标识符、模糊量都不算。 */
    public static List<Token> extract(String text, String source) {
        var result = new ArrayList<Token>();
        var identifier = IDENTIFIER.matcher(text);
        var masked = new StringBuilder(text);
        while (identifier.find()) {
            for (int i = identifier.start(); i < identifier.end(); i++) masked.setCharAt(i, ' ');
        }
        var working = masked.toString();

        var number = NUMBER.matcher(working);
        while (number.find()) {
            var raw = number.group().trim();
            if (raw.isEmpty()) continue;
            var normalized = normalizeArabic(raw);
            if (normalized == null || isWeakNumber(normalized)) continue;
            result.add(new Token(raw, normalized, source));
        }

        var chinese = CHINESE_NUMBER.matcher(working);
        while (chinese.find()) {
            var raw = chinese.group().trim();
            if (raw.isEmpty() || isFuzzy(raw)) continue;
            var value = chineseValue(raw);
            // 没有单位的「一」「两」多半是「唯一」「两个」这类词的一部分，不当作事实。
            var unit = trailingUnit(raw);
            if (value == null || unit == null) continue;
            result.add(new Token(raw, value + unit, source));
        }
        return result;
    }

    /**
     * 一位/两位且没有单位的数字不判定：序号、步骤数、版本序都长这样，判了全是误报。
     * 代价是"3 个步骤"这类计数不会被校验，换取的是一条规则都不误伤。
     */
    private static boolean isWeakNumber(String normalized) {
        var matcher = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)(.*)").matcher(normalized);
        if (!matcher.matches()) return true;
        var digits = matcher.group(1).replace(".", "");
        return matcher.group(2).isEmpty() && digits.length() <= 2;
    }

    private static boolean isFuzzy(String raw) {
        return raw.contains("几") || raw.contains("多") || raw.contains("数");
    }

    private static String normalizeArabic(String raw) {
        var builder = new StringBuilder();
        for (char c : raw.toCharArray()) {
            if (c >= '０' && c <= '９') builder.append((char) ('0' + (c - '０')));
            else builder.append(c);
        }
        var value = builder.toString().replace(",", "").replace("，", "").replace(" ", "").strip();
        var matcher = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)(.*)").matcher(value);
        if (!matcher.matches()) return null;
        var number = matcher.group(1);
        if (number.contains(".")) number = number.replaceAll("0+$", "").replaceAll("\\.$", "");
        else number = number.replaceFirst("^0+(?=\\d)", "");
        return normalizeUnit(number + unitOf(matcher.group(2)));
    }

    /** 只认已知单位；返回归一后的单位，没有则 null。 */
    private static String trailingUnit(String raw) {
        for (var unit : List.of("个百分点", "万元", "亿元", "分钟", "个月", "毫秒", "小时",
                "%", "‰", "倍", "元", "万", "亿", "秒", "ms", "min", "h", "天", "周", "month",
                "年", "GB", "MB", "KB", "TB", "fps", "px", "张", "条", "次", "人", "步")) {
            if (raw.endsWith(unit)) return unitOf(unit);
        }
        return null;
    }

    private static String unitOf(String tail) {
        if (tail == null) return "";
        var unit = tail.replace("％", "%").replace("个百分点", "%").replace("毫秒", "ms")
                .replace("分钟", "min").replace("小时", "h").replace("个月", "month")
                .replace("万元", "万").replace("亿元", "亿").strip();
        return unit;
    }

    private static String normalizeUnit(String value) {
        return value.replace("％", "%").replace(" ", "").strip();
    }

    /** 中文数字转数值；只处理可确定的情况，超出能力返回 null。 */
    static Integer chineseValue(String raw) {
        var text = raw.replaceAll("[^零一二两三四五六七八九十百千万亿]", "");
        if (text.isEmpty()) return null;
        int total = 0, section = 0, number = 0;
        for (char c : text.toCharArray()) {
            int digit = CN_DIGITS.indexOf(c);
            if (c == '两') digit = 2;
            if (digit >= 0) {
                number = digit;
            } else if (c == '十' || c == '百' || c == '千') {
                int unit = c == '十' ? 10 : c == '百' ? 100 : 1000;
                section += (number == 0 ? 1 : number) * unit;
                number = 0;
            } else if (c == '万' || c == '亿') {
                int unit = c == '万' ? 10000 : 100000000;
                total += (section + number) * unit;
                section = 0;
                number = 0;
            }
        }
        int value = total + section + number;
        return value == 0 && !text.contains("零") ? null : value;
    }
}
