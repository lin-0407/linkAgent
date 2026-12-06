package com.link.linkagent.creator.creation.template;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.creator.creation.agent.CreationAgentRunMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 故事板改版后，旧修订的冻结 HTML 不能被当成这一幕的当前版本。 */
class SceneRerenderRevisionTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void autoDoesNotReuseTemplateFromAnOlderStoryboardRevision() throws Exception {
        var templates = mock(SceneTemplateService.class);
        var generator = mock(SceneTemplateGenerator.class);
        var registry = mock(TemplateRegistry.class);
        var usage = mock(CreationAgentRunMapper.class);
        var scene = json.createObjectNode().put("id", "s1").put("title", "机制").put("durationMs", 3000)
                .put("background", "#102030").put("audioMode", "NO_DIALOGUE");
        var preparation = new SceneTemplateService.Preparation("task", "default", "board", "s1",
                json.createObjectNode(), scene, 1280, 720, 30, 90, 3000, 8,
                VisualStyles.resolve("free"), null, VisualStyleOverrides.NONE,
                new TemplateRenderClient.Status(true, "v1", "kit", 0, 0), "cache");
        when(templates.prepare("task", "default", "board", "s1")).thenReturn(preparation);

        var old = oldRow();
        when(registry.byBoard("task", "default", "board")).thenReturn(List.of(old));
        when(templates.normalizeFor(preparation, "<html>old</html>")).thenReturn("<html>old</html>");
        when(generator.generate("task", "default", "board", "s1", true, null))
                .thenThrow(new IllegalStateException("REGENERATED"));

        var service = new SceneRerenderService(templates, generator, registry, usage,
                new TemplateProgressService());
        assertThatThrownBy(() -> service.rerender("task", "default", "board", "s1", "AUTO"))
                .hasMessage("REGENERATED");
        verify(generator).generate("task", "default", "board", "s1", true, null);
    }

    private CreationTemplate oldRow() {
        var row = new CreationTemplate();
        row.setTemplateId("old");
        row.setTaskId("task");
        row.setOwnerId("default");
        row.setStoryboardId("board");
        row.setStoryboardRevision(7);
        row.setSceneId("s1");
        row.setStatus(CreationTemplate.ACCEPTED);
        row.setVideoAssetId("v1");
        row.setFrameCount(90);
        row.setDurationMs(3000);
        row.setHtml("<html>old</html>");
        row.setRenderSpecHash(TemplateSpecs.specHash("<html>old</html>", 1280, 720, 30, 3000, 90, "kit", "v1"));
        return row;
    }
}
