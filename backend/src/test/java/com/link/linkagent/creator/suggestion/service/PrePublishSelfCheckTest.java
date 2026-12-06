package com.link.linkagent.creator.suggestion.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.creator.suggestion.model.PrePublishEvidenceRef;
import com.link.linkagent.creator.task.model.CreatorMaterialRecord;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PrePublishSelfCheckTest {

    private final PrePublishSelfCheck check = new PrePublishSelfCheck(new ObjectMapper());

    private static CreatorMaterialRecord material(String content) {
        CreatorMaterialRecord record = new CreatorMaterialRecord();
        record.setContent(content);
        return record;
    }

    private static PrePublishEvidenceRef evidence(String id, String quote) {
        return new PrePublishEvidenceRef(id, "MATERIAL", "素材", "source", quote, "说明", 0.8);
    }

    private static String good() {
        return """
                {
                  "contentSummary":"讲清楚模板通道怎么把代码动画接进整片",
                  "creatorDilemma":"担心动画和字幕对不上",
                  "audienceProfile":"个人开发者",
                  "audienceHook":"一次讲清接入方式",
                  "contentPositioning":"工程视角拆解",
                  "descriptionSuggestion":"从冻结版本讲到编译期投影，给出可复现的步骤。",
                  "titleSuggestions":[{"title":"把代码动画接进整片","evidenceIds":["E1"]}],
                  "actionableRevisionPlan":[
                    {"action":"开头先给结论","priority":"HIGH","evidenceIds":["E1"]},
                    {"action":"补一张流程图"}
                  ],
                  "tagSuggestions":["视频制作","工程实践"],
                  "missingInfo":["缺少实测数据"]
                }
                """;
    }

    @Test
    void acceptsCompletePlanWithRealEvidence() {
        var report = check.check(good(), List.of(evidence("E1", "模板先冻结再投影")), List.of(material("模板先冻结再投影")));
        assertThat(report.passed()).isTrue();
    }

    @Test
    void rejectsMissingRequiredFieldsAndEmptyTitles() {
        var report = check.check("""
                {"contentSummary":"","titleSuggestions":[],"actionableRevisionPlan":[]}
                """, List.of(), List.of());
        assertThat(report.critical()).anyMatch(message -> message.contains("contentSummary"));
        assertThat(report.critical()).anyMatch(message -> message.contains("至少需要一条标题建议"));
        assertThat(report.critical()).anyMatch(message -> message.contains("至少需要一条可执行修改"));
    }

    @Test
    void rejectsInventedEvidenceId() {
        var report = check.check("""
                {"contentSummary":"摘要","creatorDilemma":"困境","audienceProfile":"受众",
                 "audienceHook":"钩子","contentPositioning":"定位","descriptionSuggestion":"简介",
                 "titleSuggestions":[{"title":"标题","evidenceIds":["E9"]}],
                 "actionableRevisionPlan":[{"action":"动作","evidenceIds":["E9"]}],
                 "tagSuggestions":["标签"]}
                """, List.of(evidence("E1", "真实证据")), List.of(material("材料")));
        assertThat(report.passed()).isFalse();
        assertThat(report.critical()).anyMatch(message -> message.contains("E9"));
    }

    @Test
    void flagsNumbersThatCannotBeTracedToMaterials() {
        var report = check.check("""
                {"contentSummary":"摘要","creatorDilemma":"困境","audienceProfile":"受众",
                 "audienceHook":"钩子","contentPositioning":"定位","descriptionSuggestion":"这套方法提升了 300% 的效率",
                 "titleSuggestions":[{"title":"效率提升 300%","evidenceIds":["E1"]}],
                 "actionableRevisionPlan":[{"action":"动作","evidenceIds":["E1"]}],
                 "tagSuggestions":["标签"]}
                """, List.of(evidence("E1", "没有数字")), List.of(material("没有数字")));
        assertThat(report.passed()).isFalse();
        assertThat(report.critical()).anyMatch(message -> message.contains("300%"));
    }

    @Test
    void highPriorityPlanWithoutEvidenceIsRejected() {
        var report = check.check("""
                {"contentSummary":"摘要","creatorDilemma":"困境","audienceProfile":"受众",
                 "audienceHook":"钩子","contentPositioning":"定位","descriptionSuggestion":"简介",
                 "titleSuggestions":["标题"],
                 "actionableRevisionPlan":[{"action":"动作","priority":"HIGH","evidenceIds":[]}],
                 "tagSuggestions":["标签"]}
                """, List.of(evidence("E1", "证据")), List.of(material("材料")));
        assertThat(report.critical()).anyMatch(message -> message.contains("高优先级修改没有引用证据"));
    }

    @Test
    void highPriorityPlanWithMissingEvidenceFieldIsRejected() {
        var report = check.check("""
                {"contentSummary":"摘要","creatorDilemma":"困境","audienceProfile":"受众",
                 "audienceHook":"钩子","contentPositioning":"定位","descriptionSuggestion":"简介",
                 "titleSuggestions":["标题"],
                 "actionableRevisionPlan":[{"action":"动作","priority":"HIGH"}],
                 "tagSuggestions":["标签"]}
                """, List.of(evidence("E1", "证据")), List.of(material("材料")));
        assertThat(report.passed()).isFalse();
        assertThat(report.critical()).anyMatch(message -> message.contains("没有 evidenceIds"));
    }

    @Test
    void malformedJsonIsRejectedImmediately() {
        assertThat(check.check("不是 JSON", List.of(), List.of()).passed()).isFalse();
    }
}
