package com.link.linkagent.creator.creation.template.animation;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 协议解析与档位映射：一次决策只解析一次 JSON，非法/截断内容不产生动作。
 */
class AnimationProtocolTest {

    @Test
    void parsesSingleActionWithArgs() {
        var decision = AnimationProtocol.parse("""
                {"action":"patch_scene","args":{"sceneId":"scene-02","baseRevisionId":"rev-004",
                 "baseSourceHash":"sha256:abc","edits":[{"old":"left: 620px;","new":"left: 580px;"}]},
                 "note":"修 4.2 秒处遮挡"}
                """);
        assertNotNull(decision);
        assertEquals("patch_scene", decision.action());
        assertEquals("scene-02", decision.args().path("sceneId").asText());
        assertEquals(1, decision.args().path("edits").size());
        assertEquals("修 4.2 秒处遮挡", decision.note());
    }

    @Test
    void toleratesCodeFenceAndLeadingText() {
        var decision = AnimationProtocol.parse("好的，下面是动作：\n```json\n{\"action\":\"write_scene\"}\n```");
        assertNotNull(decision);
        assertEquals("write_scene", decision.action());
    }

    @Test
    void rejectsTruncatedJson() {
        assertNull(AnimationProtocol.parse("{\"action\":\"write_scene\",\"args\":{\"html\":\"<html>"));
        assertNull(AnimationProtocol.parse("{\"args\":{}}"));
        assertNull(AnimationProtocol.parse(""));
        assertNull(AnimationProtocol.parse(null));
    }

    @Test
    void toolResultSerializationIsStable() throws Exception {
        var first = AnimationProtocol.toolResult("patch_scene", "act-1", true, "OK", "scene-02", "rev-005",
                "sha256:def", null, new ObjectMapper().createObjectNode().put("applied", 1));
        var second = AnimationProtocol.toolResult("patch_scene", "act-1", true, "OK", "scene-02", "rev-005",
                "sha256:def", null, new ObjectMapper().createObjectNode().put("applied", 1));
        // 固定序列化：同一份结果两次生成的字符串必须一致，否则回放会破坏缓存前缀。
        assertEquals(first, second);
        assertTrue(first.contains("\"type\":\"tool_result\""));
    }

    @Test
    void stageEventCarriesAllowedActions() {
        String stage = AnimationProtocol.stage("AUTHOR", "scene-01", "第一版", "write_scene, read_scene");
        assertTrue(stage.contains("\"phase\":\"AUTHOR\""));
        assertTrue(stage.contains("write_scene"));
    }

    @Test
    void effortPolicyMapsToPerPhaseLevels() {
        assertEquals("low", AnimationOrchestrator.effortFor("AUTO", "AUTHOR", false));
        assertEquals("low", AnimationOrchestrator.effortFor("AUTO", "REPAIR", false));
        assertEquals("high", AnimationOrchestrator.effortFor("AUTO", "REPAIR", true));
        assertEquals("high", AnimationOrchestrator.effortFor("FIXED_HIGH", "AUTHOR", false));
        assertEquals("max", AnimationOrchestrator.effortFor("FIXED_MAX", "AUTHOR", false));
        assertEquals("low", AnimationOrchestrator.effortFor("FIXED_LOW", "REPAIR", true));
    }

    @Test
    void completionsUriDoesNotDuplicateVersionSegment() {
        assertEquals("https://api.deepseek.com/v1/chat/completions",
                AnimationModelClient.completionsUri("https://api.deepseek.com"));
        assertEquals("https://api.deepseek.com/v1/chat/completions",
                AnimationModelClient.completionsUri("https://api.deepseek.com/v1/"));
        assertEquals("https://gw.example.com/openai/v1/chat/completions",
                AnimationModelClient.completionsUri("https://gw.example.com/openai"));
        assertEquals("https://api.deepseek.com/chat/completions",
                AnimationModelClient.completionsUri("https://api.deepseek.com/chat/completions"));
    }

    @Test
    void catalogLoadsFixedVersionResourcesAndVerifiesHashes() {
        var catalog = new AnimationResourceCatalog();
        assertEquals("2026-11-11.1", catalog.bundleVersion());
        assertEquals(3, catalog.skillIds().size());
        var section = catalog.skill("gsap-motion", "core").orElseThrow();
        assertTrue(section.verified(), "技能正文与 manifest 摘要必须一致");
        assertTrue(section.body().contains("__timelines"));
        var component = catalog.search("请求传递 流程", List.of(), 3);
        assertEquals("flow-packet", component.get(0).componentId());
        var source = catalog.component("code-diff", "1.0.0").orElseThrow();
        assertTrue(source.verified());
        assertTrue(source.code().contains("__timelines"));
    }
}
