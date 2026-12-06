package com.link.linkagent.creator.creation.revision;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.link.linkagent.creator.creation.revision.RevisionModels.Change;
import com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.Scene;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RevisionSchemaTest {

    private final ObjectMapper json = new ObjectMapper();

    private static Scene scene(String id, String layout, String audio, long duration) {
        return new Scene(id, layout, "标题", List.of("一", "二"), "旁白", duration, null, null, null,
                "CONTAIN", audio, null, List.of(), List.of("brief:user"), null);
    }

    private List<Scene> scenes() {
        List<Scene> scenes = new ArrayList<>();
        scenes.add(scene("s1", "TITLE_CARD", "TTS", 4000));
        scenes.add(scene("s2", "VIDEO_CLIP", "ORIGINAL", 5000));
        return scenes;
    }

    @Test
    void acceptsWellFormedChanges() {
        ObjectNode clip = json.createObjectNode().put("startMs", 0).put("endMs", 5000);
        var result = RevisionSchema.validate(List.of(
                new Change("SET_NARRATION", "s1", json.getNodeFactory().textNode("新的旁白")),
                new Change("SET_CLIP_RANGE", "s2", clip),
                new Change("SET_SUBTITLE_SIZE", null, json.getNodeFactory().numberNode(32))
        ), scenes());
        assertThat(result.passed()).isTrue();
    }

    @Test
    void rejectsSceneThatDoesNotExist() {
        var result = RevisionSchema.validate(List.of(
                new Change("SET_NARRATION", "s9", json.getNodeFactory().textNode("新的旁白"))
        ), scenes());
        assertThat(result.violations()).anyMatch(message -> message.contains("不属于当前故事板"));
    }

    @Test
    void rejectsTooLongClipAndMissingSceneForSceneOperation() {
        ObjectNode clip = json.createObjectNode().put("startMs", 0).put("endMs", 31000);
        var result = RevisionSchema.validate(List.of(
                new Change("SET_CLIP_RANGE", "s2", clip),
                new Change("SET_VISUAL", null, json.getNodeFactory().textNode("x.png"))
        ), scenes());
        assertThat(result.violations()).anyMatch(message -> message.contains("不超过 30 秒"));
        assertThat(result.violations()).anyMatch(message -> message.contains("必须指定场景"));
    }

    @Test
    void rejectsInvalidEnumsAndRanges() {
        var result = RevisionSchema.validate(List.of(
                new Change("SET_FIT", "s1", json.getNodeFactory().textNode("FILL")),
                new Change("SET_SUBTITLE_SIZE", null, json.getNodeFactory().numberNode(99)),
                new Change("MOVE_SCENE", "s1", json.getNodeFactory().numberNode(9)),
                new Change("SET_AUDIO", "s1", json.createObjectNode().put("mode", "LOUD"))
        ), scenes());
        assertThat(result.violations()).hasSize(4);
    }

    @Test
    void emptyListIsRejected() {
        assertThat(RevisionSchema.validate(List.of(), scenes()).passed()).isFalse();
    }
}
