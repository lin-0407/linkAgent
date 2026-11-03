package com.link.linkagent.creator.workflow.service;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 文稿草稿的生成后自检。
 *
 * <p>只拦「拿不出手」的硬伤：空稿、Markdown 围栏、占位符、AI 开场白、整段重复。
 * 不评价文风、不规定结构——那属于创作，不属于校验。
 *
 * <p>为什么必须拦在保存前：草稿会写成 MANUSCRIPT 材料，后续发布方案与制作都读它。
 * 一份带「在此处补充」的稿子一旦入库，后面每一步都会把它当成用户已确认的内容。
 */
@Component
public class ManuscriptDraftValidator {

    private static final Pattern FENCE = Pattern.compile("```|~~~");
    private static final Pattern PLACEHOLDER = Pattern.compile(
            "在此处|此处省略|待补充|待完善|TODO|TBD|\\[\\.\\.\\.\\]|【待补】|……略");
    private static final Pattern META_OPENING = Pattern.compile(
            "^(好的[，,。]?|当然[，,。]?|以下是|这是为你|下面是|希望能帮|作为(一个)?AI)");
    private static final Pattern TRAILING_META = Pattern.compile(
            "(希望(这份|以上)[^\\n]*|如需(调整|修改)[^\\n]*|你可以根据[^\\n]*|以上是(全部|草稿)[^\\n]*"
                    + "|字数[:：]\\s*\\d+)\\s*$");

    public record Report(List<String> critical, List<String> warnings) {
        public boolean passed() { return critical.isEmpty(); }
    }

    public Report check(String content) {
        List<String> critical = new ArrayList<>(), warnings = new ArrayList<>();
        if (content == null || content.isBlank()) return new Report(List.of("文稿为空"), List.of());
        String text = content.strip();
        if (text.length() < 80) critical.add("文稿太短（" + text.length() + " 字），不足以支撑一次口播");
        if (FENCE.matcher(text).find()) critical.add("文稿包含 Markdown 代码围栏");
        var placeholder = PLACEHOLDER.matcher(text);
        if (placeholder.find()) critical.add("文稿包含占位内容「" + placeholder.group() + "」");
        if (META_OPENING.matcher(text).find()) critical.add("文稿以 AI 开场白开头，应直接进入正文");
        if (TRAILING_META.matcher(text).find()) warnings.add("文稿结尾带有助手口吻的说明，建议删除");
        if (text.length() > 12000) warnings.add("文稿超过 12000 字，保存时会被截断");

        // 重复句检测：同一句出现三次以上，基本都是模型在凑长度。
        Map<String, Integer> sentences = new HashMap<>();
        for (String sentence : text.split("[。！？!?\\n]")) {
            String normalized = sentence.strip();
            if (normalized.length() < 8) continue;
            if (sentences.merge(normalized, 1, Integer::sum) == 3) {
                warnings.add("有句子重复出现三次以上：「" + abbreviate(normalized) + "」");
                break;
            }
        }
        return new Report(List.copyOf(critical), List.copyOf(warnings));
    }

    private static String abbreviate(String value) {
        return value.length() <= 24 ? value : value.substring(0, 24) + "…";
    }
}
