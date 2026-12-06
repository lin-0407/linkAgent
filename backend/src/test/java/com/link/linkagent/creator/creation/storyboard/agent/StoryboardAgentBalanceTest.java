package com.link.linkagent.creator.creation.storyboard.agent;

import com.link.linkagent.creator.creation.storyboard.agent.StoryboardAgent.OutlineScene;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class StoryboardAgentBalanceTest {

    private static OutlineScene scene(String id, long durationMs) {
        return new OutlineScene(id, "标题", "TITLE_CARD", durationMs, "TTS", "职责");
    }

    private static long frames(List<OutlineScene> scenes) {
        return scenes.stream().mapToLong(scene -> Math.round(scene.durationMs() * 30.0 / 1000)).sum();
    }

    @Test
    void balancesSumToTargetFrames() {
        List<OutlineScene> scenes = new ArrayList<>(List.of(scene("s1", 4000), scene("s2", 6000), scene("s3", 3000)));
        StoryboardAgent.balance(scenes, 24000);
        assertThat(frames(scenes)).isEqualTo(720);
        assertThat(scenes).allSatisfy(item -> assertThat(item.durationMs()).isBetween(1000L, 12000L));
    }

    @Test
    void keepsRelativePacingInsteadOfAveragingEverything() {
        List<OutlineScene> scenes = new ArrayList<>(List.of(scene("s1", 2000), scene("s2", 5000)));
        StoryboardAgent.balance(scenes, 14000);
        assertThat(frames(scenes)).isEqualTo(420);
        assertThat(scenes.get(1).durationMs()).isGreaterThan(scenes.get(0).durationMs());
    }

    @Test
    void clampsToPerSceneLimits() {
        List<OutlineScene> scenes = new ArrayList<>(List.of(scene("s1", 60000), scene("s2", 60000)));
        StoryboardAgent.balance(scenes, 10000);
        assertThat(frames(scenes)).isEqualTo(300);
        assertThat(scenes).allSatisfy(item -> assertThat(item.durationMs()).isEqualTo(5000L));
    }

    @Test
    void keepsIdsAndAudioModesWhenRebalancing() {
        List<OutlineScene> scenes = new ArrayList<>(List.of(
                new OutlineScene("scene1_hook", "开场", "TITLE_CARD", 3000L, "NO_DIALOGUE", "抓住注意")));
        StoryboardAgent.balance(scenes, 8000);
        assertThat(scenes.getFirst().id()).isEqualTo("scene1_hook");
        assertThat(scenes.getFirst().audioMode()).isEqualTo("NO_DIALOGUE");
        assertThat(scenes.getFirst().durationMs()).isEqualTo(8000);
    }
}
