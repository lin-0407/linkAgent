package com.link.linkagent.creator.creation.storyboard.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.Candidate;
import com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.Scene;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

/** 模型输出的契约与容错：schema 允许 null、占位值归一、时长按帧重排。 */
class StoryboardModelOutputTest {
    final ObjectMapper json = new ObjectMapper();

    @Test void schemaMakesOptionalSceneFieldsNullableAndNotRequired() throws Exception {
        String format = StoryboardModelOutput.format();
        JsonNode schema = json.readTree(format.substring(format.indexOf('{'), format.lastIndexOf('}') + 1));
        JsonNode scene = schema.path("properties").path("scenes").path("items");
        assertThat(scene.path("required").toString())
                .doesNotContain("sourceOutMs").doesNotContain("visualAssetId").doesNotContain("narrationAssetId")
                .contains("durationMs").contains("audioMode");
        assertThat(scene.path("properties").path("sourceOutMs").path("type").toString()).contains("null");
        assertThat(scene.path("properties").path("visualAssetId").path("type").toString()).contains("null");
        assertThat(schema.path("required").toString()).doesNotContain("draftSettings");
        assertThat(schema.path("properties").path("draftSettings").path("type").toString()).contains("null");
    }

    @Test void placeholderValuesBecomeNullBeforeStrictValidation() throws Exception {
        ObjectNode root = (ObjectNode) json.readTree("""
                {"scenes":[{"id":"s1","visualAssetId":"","narrationAssetId":"","visualPrompt":" ","sourceInMs":0,"sourceOutMs":0},
                           {"id":"s2","visualAssetId":"asset-1","sourceInMs":1000,"sourceOutMs":3000}],
                 "draftSettings":{"dialogueMode":"","targetDurationMs":90000}}
                """);
        StoryboardModelOutput.normalize(root);
        JsonNode first = root.path("scenes").get(0), second = root.path("scenes").get(1);
        assertThat(first.path("visualAssetId").isNull()).isTrue();
        assertThat(first.path("narrationAssetId").isNull()).isTrue();
        assertThat(first.path("visualPrompt").isNull()).isTrue();
        assertThat(first.path("sourceInMs").isNull()).isTrue();
        assertThat(first.path("sourceOutMs").isNull()).isTrue();
        assertThat(second.path("sourceInMs").asLong()).isEqualTo(1000);
        assertThat(second.path("sourceOutMs").asLong()).isEqualTo(3000);
        assertThat(root.path("draftSettings").isNull()).isTrue();
    }

    @Test void sourceRefsArePinnedToRealInputs() throws Exception {
        ObjectNode root = (ObjectNode) json.readTree("""
                {"scenes":[{"id":"s1","sourceRefs":["material:99","material:28"]},
                           {"id":"s2","sourceRefs":[]}]}
                """);
        StoryboardModelOutput.normalize(root, java.util.Set.of("brief:user", "material:28"), true);
        assertThat(root.path("scenes").get(0).path("sourceRefs").toString()).isEqualTo("[\"material:28\"]");
        assertThat(root.path("scenes").get(1).path("sourceRefs").toString()).isEqualTo("[\"brief:user\"]");
    }

    @Test void durationIsRealignedToTargetFrames() {
        var candidate = new Candidate(List.of(
                scene("s1", 28000, null, null), scene("s2", 28000, null, null), scene("s3", 28000, null, null)));
        var fitted = StoryboardModelOutput.fitDuration(candidate, 90000);
        assertThat(StoryboardModelOutput.framesOf(fitted)).isEqualTo(2700);
        assertThat(fitted.scenes()).allSatisfy(scene -> assertThat(scene.durationMs()).isEqualTo(30000));
    }

    @Test void videoScenesKeepTheirSourceRangeWhileOthersAbsorbTheDifference() {
        var video = scene("clip", 10000, 0L, 10000L);
        var still = scene("still", 20000, null, null);
        var fitted = StoryboardModelOutput.fitDuration(new Candidate(List.of(video, still)), 40000);
        assertThat(StoryboardModelOutput.framesOf(fitted)).isEqualTo(1200);
        assertThat(fitted.scenes().getFirst().durationMs()).isEqualTo(10000);
        assertThat(fitted.scenes().getFirst().sourceOutMs()).isEqualTo(10000L);
        assertThat(fitted.scenes().get(1).durationMs()).isEqualTo(30000);
    }

    @Test void impossibleTargetLeavesCandidateUntouchedForExplicitFailure() {
        var candidate = new Candidate(List.of(scene("s1", 2000, null, null)));
        assertThat(StoryboardModelOutput.fitDuration(candidate, 120000)).isSameAs(candidate);
    }

    private Scene scene(String id, long durationMs, Long sourceIn, Long sourceOut) {
        return new Scene(id, "TITLE_CARD", "标题", List.of(), "旁白", durationMs,
                null, sourceIn, sourceOut, "CONTAIN", "TTS", null, List.of(), List.of("brief:user"), null);
    }
}
