package com.link.linkagent.creator.creation.storyboard.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.link.linkagent.creator.creation.storyboard.agent.StoryboardAgent.OutlineScene;
import com.link.linkagent.creator.creation.storyboard.service.StoryboardCodec;
import org.junit.jupiter.api.Test;

import jakarta.validation.Validation;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class StoryboardAgentParseTest {

    private final ObjectMapper json = new ObjectMapper();
    private final StoryboardAgent agent = new StoryboardAgent(
            new StoryboardCodec(json, Validation.buildDefaultValidatorFactory().getValidator()),
            null, null, json, null, 24, 2, 32, new java.math.BigDecimal("0.05"), 1800);

    private ObjectNode brief() {
        return json.createObjectNode().put("contentKind", "USER_PROVIDED").put("dialogueMode", "TTS");
    }

    @Test
    void coercesModelShapesIntoAContractCompliantScene() {
        String content = """
                {"id":"scene1_hook","layout":"TITLE_CARD","title":"一个接口被调了两次会怎样？",
                 "body":"看起来一样\\n其实不一样","narration":"先看一个最常见的场景。",
                 "durationMs":5000,"visualAssetId":"","sourceInMs":0,"sourceOutMs":0,
                 "fit":"contain","audioMode":"TTS","narrationAssetId":"","cues":[],
                 "sourceRefs":["brief:user"],"visualPrompt":null}
                """;
        var outline = new OutlineScene("scene1_hook", "开场", "TITLE_CARD", 5000L, "TTS", "抓住注意");
        var scene = agent.parseScene(content, Set.of("brief:user"), brief(), outline);
        assertThat(scene.id()).isEqualTo("scene1_hook");
        assertThat(scene.layout()).isEqualTo("TITLE_CARD");
        assertThat(scene.body()).containsExactly("看起来一样", "其实不一样");
        assertThat(scene.fit()).isEqualTo("CONTAIN");
        assertThat(scene.cues()).isEmpty();
        assertThat(scene.sourceInMs()).isNull();
        assertThat(scene.sourceOutMs()).isNull();
        assertThat(scene.durationMs()).isEqualTo(5000);
    }

    @Test
    void truncatesOverlongFieldsInsteadOfFailing() {
        String title = "标".repeat(80);
        String content = "{\"layout\":\"TITLE_CARD\",\"title\":\"" + title + "\",\"body\":[\""
                + "正".repeat(120) + "\"],\"narration\":\"旁白\",\"fit\":\"COVER\","
                + "\"audioMode\":\"TTS\",\"cues\":[],\"sourceRefs\":[\"brief:user\"]}";
        var outline = new OutlineScene("s1", "标题", "TITLE_CARD", 4000L, "TTS", "职责");
        var scene = agent.parseScene(content, Set.of("brief:user"), brief(), outline);
        assertThat(scene.title()).hasSize(60);
        assertThat(scene.body().getFirst()).hasSize(90);
    }

    @Test
    void videoSceneKeepsRangeAlignedToOutlineDuration() {
        String content = """
                {"layout":"VIDEO_CLIP","title":"真实片段","body":[],"narration":"",
                 "visualAssetId":"asset1","sourceInMs":1200,"sourceOutMs":9999,"fit":"CONTAIN",
                 "audioMode":"ORIGINAL","cues":[],"sourceRefs":["brief:user"]}
                """;
        var outline = new OutlineScene("s2", "片段", "VIDEO_CLIP", 4000L, "ORIGINAL", "证据");
        var scene = agent.parseScene(content, Set.of("brief:user"), brief(), outline);
        assertThat(scene.sourceInMs()).isEqualTo(1200);
        assertThat(scene.sourceOutMs()).isEqualTo(5200);
    }
}
