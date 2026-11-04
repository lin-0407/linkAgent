package com.link.linkagent.creator.suggestion.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.creator.creation.template.FactGuard;
import com.link.linkagent.creator.suggestion.model.PrePublishEvidenceRef;
import com.link.linkagent.creator.task.model.CreatorMaterialRecord;
import com.link.linkagent.util.LlmJsonUtil;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 发布方案的生成后自检：先看「有没有该有的东西」，再看「有没有编造的东西」。
 *
 * <p>与独立审查器（{@code PrePublishSuggestionAuditor}）的分工：
 * 审查器判断方案整体是否可信；这里只做生成阶段必须闭合的硬条件——必填字段、标题与修改项
 * 至少各一条、引用的 evidenceId 必须真实存在。它不评价文风，也不替代审查器。
 *
 * <p>为什么放在生成循环里：等保存后再审查，用户看到的已经是一份缺字段或引用不存在证据的方案；
 * 这时再让他「重新生成」既浪费一次调用，也不利于模型自我修正。
 */
@Component
public class PrePublishSelfCheck {

    private final ObjectMapper json;

    public PrePublishSelfCheck(ObjectMapper json) {
        this.json = json;
    }

    public record Report(List<String> critical, List<String> warnings) {
        public boolean passed() { return critical.isEmpty(); }
    }

    public Report check(String rawOutput, List<PrePublishEvidenceRef> evidence, List<CreatorMaterialRecord> materials) {
        List<String> critical = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        JsonNode root;
        try {
            root = json.readTree(LlmJsonUtil.extractJsonObject(rawOutput));
        } catch (Exception error) {
            return new Report(List.of("输出不是可解析的 JSON 对象，字段必须完整且符合约定"), List.of());
        }
        if (root == null || !root.isObject())
            return new Report(List.of("输出不是 JSON 对象"), List.of());

        // 真正会让方案不可用的是「没有摘要、没有标题、没有动作」；其余叙述字段缺失是质量下降，
        // 记为提示并交给审查器判断，不因此把整份方案打回重写三次。
        if (root.path("contentSummary").asText("").isBlank()) critical.add("缺少必填字段 contentSummary");
        for (String field : List.of("creatorDilemma", "audienceProfile", "contentPositioning",
                "descriptionSuggestion")) {
            if (root.path(field).asText("").isBlank()) warnings.add("缺少字段 " + field + "，建议补全");
        }
        if (text(root, "audienceHook", "audienceHooks") == null) warnings.add("缺少字段 audienceHook，建议补全");

        Set<String> known = new HashSet<>();
        if (evidence != null) for (PrePublishEvidenceRef ref : evidence) if (ref != null) known.add(ref.evidenceId());

        JsonNode titles = root.path("titleSuggestions");
        if (!titles.isArray() || titles.isEmpty()) critical.add("至少需要一条标题建议");
        else {
            int index = 0;
            for (JsonNode item : titles) {
                index++;
                String title = item.isTextual() ? item.asText() : text(item, "title", "text");
                if (title == null || title.isBlank()) critical.add("第 " + index + " 条标题为空");
                if (item.isObject()) checkEvidence(item, "第 " + index + " 条标题", known, critical, false);
            }
        }

        JsonNode plan = root.path("actionableRevisionPlan");
        if (!plan.isArray() || plan.isEmpty()) critical.add("至少需要一条可执行修改");
        else {
            int index = 0;
            for (JsonNode item : plan) {
                index++;
                String action = text(item, "action", "description", "content", "step");
                if (action == null || action.isBlank()) critical.add("第 " + index + " 条修改没有具体动作");
                boolean high = "HIGH".equalsIgnoreCase(item.path("priority").asText(""));
                if (item.isObject()) checkEvidence(item, "第 " + index + " 条修改", known, critical, high);
            }
        }

        JsonNode tags = root.path("tagSuggestions");
        if (!tags.isArray() || tags.isEmpty()) warnings.add("没有给出标签建议");

        // 事实一致性：标题与简介里的数字必须能在材料或证据里找到出处；不判模糊量，避免误伤正常表达。
        String materialText = materials == null ? "" : materials.stream()
                .map(CreatorMaterialRecord::getContent).filter(value -> value != null && !value.isBlank())
                .collect(java.util.stream.Collectors.joining("\n"));
        var source = json.createObjectNode();
        var sourceMaterials = source.putArray("materials");
        if (!materialText.isBlank()) sourceMaterials.addObject().put("content", materialText);
        if (evidence != null) for (PrePublishEvidenceRef ref : evidence) {
            if (ref == null) continue;
            String quote = (ref.quote() == null ? "" : ref.quote()) + "\n" + (ref.summary() == null ? "" : ref.summary());
            if (!quote.isBlank()) sourceMaterials.addObject().put("content", quote);
        }
        // 白名单只放用户材料与证据，不放模型自己写的摘要——否则模型编一个数字进摘要，
        // 再在标题里复用，就会被自己的输出「背书」。
        var brief = json.createObjectNode();
        List<FactGuard.SceneText> texts = new ArrayList<>();
        String description = root.path("descriptionSuggestion").asText("");
        if (!description.isBlank()) texts.add(new FactGuard.SceneText("description", "", List.of(description), ""));
        for (JsonNode item : titles) {
            String title = item.isTextual() ? item.asText() : text(item, "title", "text");
            if (title != null && !title.isBlank()) texts.add(new FactGuard.SceneText("title", "", List.of(title), ""));
        }
        FactGuard.Report facts = FactGuard.check(brief, source, texts);
        // 数字是发布方案里最容易编造的事实；自检要求「可追溯」，不能只提示后照常保存。
        critical.addAll(facts.violations());

        return new Report(List.copyOf(critical), List.copyOf(warnings));
    }

    private void checkEvidence(JsonNode item, String where, Set<String> known, List<String> critical,
            boolean required) {
        JsonNode ids = item.path("evidenceIds");
        if (!ids.isArray()) {
            if (required) critical.add(where + "为高优先级修改，但没有 evidenceIds 字段");
            return;
        }
        if (ids.isEmpty()) {
            if (required) critical.add(where + "高优先级修改没有引用证据");
            return;
        }
        for (JsonNode id : ids) {
            String value = id.asText("");
            if (!value.isBlank() && !known.contains(value))
                critical.add(where + "引用了不存在的证据 " + value);
        }
    }

    private String text(JsonNode node, String... fields) {
        for (String field : fields) {
            String value = node.path(field).asText("");
            if (!value.isBlank()) return value;
        }
        return null;
    }
}
