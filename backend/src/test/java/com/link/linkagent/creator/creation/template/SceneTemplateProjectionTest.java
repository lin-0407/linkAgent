package com.link.linkagent.creator.creation.template;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.link.linkagent.creator.creation.asset.mapper.CreationAssetMapper;
import com.link.linkagent.creator.creation.asset.model.CreationAsset;
import com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.*;
import com.link.linkagent.creator.creation.storyboard.service.StoryboardCodec;
import com.link.linkagent.creator.creation.storyboard.service.StoryboardCompiler;
import com.link.linkagent.creator.media.storage.ObjectStorageService;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 模板接进整片的核心契约：只换画面、不动声音与字幕时间，任何不确定都退回原场景。
 *
 * 这些断言对着「混合整片」这个验收项写：整片里只有目标幕是代码动画，
 * 其余幕仍按原布局渲染，旁白与字幕时间码不变。
 */
class SceneTemplateProjectionTest {

    final ObjectMapper json = new ObjectMapper();

    @Test void onlyTargetSceneBecomesClipWhileVoiceAndSubtitleTimingStayUntouched() {
        var candidate = twoScenes();
        var assets = new ArrayList<Asset>();
        assets.add(ttsVoice("v1", "第一幕讲背景", 2.0));
        assets.add(ttsVoice("v2", "第二幕讲机制", 3.0));

        var templateAsset = templateVideo("tplVideo", 3.0);
        TemplateProjector projector = (boardId, input, supplied) -> {
            var scenes = new ArrayList<Scene>();
            var extended = new ArrayList<>(supplied);
            extended.add(templateAsset);
            for (Scene scene : input.scenes()) {
                scenes.add("s2".equals(scene.id()) ? TemplateRegistry.projection(scene, "tplVideo", 90) : scene);
            }
            return new TemplateProjector.Projection(new Candidate(scenes), extended);
        };

        var document = new StoryboardCompiler(json, projector)
                .compile("board", brief(5000), candidate, assets, "run", "attempt");

        var first = document.path("scenes").get(0);
        assertThat(first.path("layout").asText()).isEqualTo("TITLE_CARD");
        assertThat(first.path("clip").isMissingNode()).isTrue();
        assertThat(first.path("voice").path("assetId").asText()).isEqualTo("v1");

        var second = document.path("scenes").get(1);
        assertThat(second.path("layout").asText()).isEqualTo("VIDEO_CLIP");
        assertThat(second.path("body")).isEmpty();
        assertThat(second.path("clip").path("assetId").asText()).isEqualTo("tplVideo");
        assertThat(second.path("clip").path("sourceStartMs").asLong()).isZero();
        assertThat(second.path("clip").path("sourceEndMs").asLong()).isEqualTo(3000);
        assertThat(second.path("clip").path("fit").asText()).isEqualTo("CONTAIN");
        // 片段本身静音，旁白仍由主渲染器叠加：声音归整片，画面才归模板。
        assertThat(second.path("clip").path("audioMode").asText()).isEqualTo("MUTE");
        assertThat(second.path("voice").path("assetId").asText()).isEqualTo("v2");

        // 字幕时间码是全局的：第二幕从 2000ms 开始，模板不能改变它。
        assertThat(document.path("subtitles")).hasSize(2);
        assertThat(document.path("subtitles").get(1).path("sceneId").asText()).isEqualTo("s2");
        assertThat(document.path("subtitles").get(1).path("startMs").asLong()).isEqualTo(2000);
        assertThat(document.path("assets")).extracting(node -> node.path("id").asText())
                .contains("v1", "v2", "tplVideo");
    }

    @Test void contentHashChangesSoAuthorizationCannotSilentlyCoverANewPicture() {
        var candidate = twoScenes();
        var assets = List.of(ttsVoice("v1", "第一幕讲背景", 2.0), ttsVoice("v2", "第二幕讲机制", 3.0));
        var plain = new StoryboardCompiler(json).check("board", brief(5000), candidate, assets, 30);
        var projector = (TemplateProjector) (boardId, input, supplied) -> {
            var scenes = new ArrayList<Scene>();
            for (Scene scene : input.scenes()) {
                scenes.add("s2".equals(scene.id()) ? TemplateRegistry.projection(scene, "tplVideo", 90) : scene);
            }
            var extended = new ArrayList<>(supplied);
            extended.add(templateVideo("tplVideo", 3.0));
            return new TemplateProjector.Projection(new Candidate(scenes), extended);
        };
        var projected = new StoryboardCompiler(json, projector).check("board", brief(5000), candidate, assets, 30);
        assertThat(projected.renderable()).isTrue();
        assertThat(projected.renderContentHash()).isNotEqualTo(plain.renderContentHash());
    }

    @Test void projectionFallsBackWhenFramesDoNotMatchTheFrozenArtifact() {
        var row = row(CreationTemplate.ACCEPTED, true, 60);   // 冻结时是 60 帧
        var registry = registry(List.of(row), templateVideo("tplVideo", 3.0));
        // 场景现在 3000ms（90 帧），与冻结的 60 帧不一致：旧片段不能硬凑这一幕。
        var applied = registry.project("board", twoScenes(), List.of());
        assertThat(applied.candidate().scenes().get(1).layout()).isEqualTo("TITLE_CARD");
        assertThat(applied.assets()).noneMatch(asset -> "tplVideo".equals(asset.assetId()));
    }

    @Test void projectionFallsBackWhenArtifactAssetIsGone() {
        var registry = registry(List.of(row(CreationTemplate.ACCEPTED, true, 90)), null);
        var applied = registry.project("board", twoScenes(), List.of());
        assertThat(applied.candidate().scenes().get(1).layout()).isEqualTo("TITLE_CARD");
    }

    @Test void projectionUsesFrozenArtifactWhenFramesMatch() {
        var registry = registry(List.of(row(CreationTemplate.ACCEPTED, true, 90)), templateVideo("tplVideo", 3.0));
        var applied = registry.project("board", twoScenes(), List.of());
        assertThat(applied.candidate().scenes().get(1).layout()).isEqualTo("VIDEO_CLIP");
        assertThat(applied.assets()).anyMatch(asset -> "tplVideo".equals(asset.assetId()));
    }

    @Test void warningAndUncheckedStatesNeedExplicitConfirmation() {
        assertThat(row(CreationTemplate.ACCEPTED, false, 90).bindable()).isTrue();
        assertThat(row(CreationTemplate.WARNING, false, 90).bindable()).isFalse();
        assertThat(row(CreationTemplate.WARNING, true, 90).bindable()).isTrue();
        assertThat(row(CreationTemplate.GENERATED, false, 90).bindable()).isFalse();
        assertThat(row(CreationTemplate.GENERATED, true, 90).bindable()).isTrue();
        assertThat(row(CreationTemplate.FAILED, true, 90).bindable()).isFalse();
        assertThat(row(CreationTemplate.DISABLED, true, 90).bindable()).isFalse();
        assertThat(row(CreationTemplate.GENERATING, true, 90).bindable()).isFalse();
    }

    @Test void renderSpecHashTracksHtmlDependencyAndRendererVersion() {
        var base = TemplateSpecs.specHash("<html>a</html>", 1280, 720, 30, 3000, 90, "kit1", "v1");
        assertThat(TemplateSpecs.specHash("<html>a</html>", 1280, 720, 30, 3000, 90, "kit1", "v1")).isEqualTo(base);
        assertThat(TemplateSpecs.specHash("<html>b</html>", 1280, 720, 30, 3000, 90, "kit1", "v1")).isNotEqualTo(base);
        assertThat(TemplateSpecs.specHash("<html>a</html>", 1280, 720, 30, 3000, 90, "kit2", "v1")).isNotEqualTo(base);
        assertThat(TemplateSpecs.specHash("<html>a</html>", 1280, 720, 30, 3000, 90, "kit1", "v2")).isNotEqualTo(base);
        assertThat(TemplateSpecs.specHash("<html>a</html>", 1280, 720, 30, 3000, 60, "kit1", "v1")).isNotEqualTo(base);
    }

    @Test void cacheKeyIgnoresModelOutputButTracksStyleAndModel() {
        var first = TemplateSpecs.cacheKey("board", 8, "{\"scene\":1}", "{\"colors\":1}", "free", "", "model-a");
        assertThat(first).isEqualTo(TemplateSpecs.cacheKey("board", 8, "{\"scene\":1}", "{\"colors\":1}", "free", "", "model-a"));
        assertThat(first).isNotEqualTo(TemplateSpecs.cacheKey("board", 9, "{\"scene\":1}", "{\"colors\":1}", "free", "", "model-a"));
        assertThat(first).isNotEqualTo(TemplateSpecs.cacheKey("board", 8, "{\"scene\":2}", "{\"colors\":1}", "free", "", "model-a"));
        assertThat(first).isNotEqualTo(TemplateSpecs.cacheKey("board", 8, "{\"scene\":1}", "{\"colors\":1}", "blueprint", "", "model-a"));
        assertThat(first).isNotEqualTo(TemplateSpecs.cacheKey("board", 8, "{\"scene\":1}", "{\"colors\":1}", "free", "", "model-b"));
        assertThat(first).isNotEqualTo(TemplateSpecs.cacheKey("board", 8, "{\"scene\":1}", "{\"colors\":1}", "free", "更亮一点", "model-a"));
    }

    @Test void projectionSurvivesMillisecondQuantization() {
        // 6730ms 在 30fps 下是 202 帧，契约存回 6733ms。两侧按帧比才认得出这是同一幕。
        var scene = new Scene("s2", "TITLE_CARD", "机制", List.of(), "第二幕讲机制", 6730,
                null, null, null, "CONTAIN", "TTS", "v2", List.of(new Cue(0, 6600, "第二幕讲机制")), List.of());
        var row = row(CreationTemplate.ACCEPTED, true, 202, scene);
        assertThat(row.getDurationMs()).isEqualTo(6733);
        var registry = registry(List.of(row), templateVideo("tplVideo", 7.0));

        var applied = registry.project("board", new Candidate(List.of(scene)), List.of());

        assertThat(applied.candidate().scenes().get(0).layout()).isEqualTo("VIDEO_CLIP");
    }

    @Test void userFootageIsNeverReplacedByAnOlderAnimation() {
        // 文本没变，但用户换成了自己的视频：旧动画不能盖回去。
        var scene = new Scene("s2", "VIDEO_CLIP", "机制", List.of(), "第二幕讲机制", 3000,
                "user-footage", 0L, 3000L, "CONTAIN", "TTS", "v2",
                List.of(new Cue(0, 2800, "第二幕讲机制")), List.of());
        var registry = registry(List.of(row(CreationTemplate.ACCEPTED, true, 90)), templateVideo("tplVideo", 3.0));

        var applied = registry.project("board", new Candidate(List.of(scene)), List.of());

        assertThat(applied.candidate().scenes().get(0).visualAssetId()).isEqualTo("user-footage");
    }

    @Test void originalAudioSceneKeepsItsPicture() {
        // 原声场景画面与声音一体，换成静音动画等于删掉声音。
        var row = row(CreationTemplate.ACCEPTED, true, 90);
        var scene = new Scene("s2", "TITLE_CARD", "机制", List.of(), "第二幕讲机制", 3000,
                null, null, null, "CONTAIN", "ORIGINAL", null,
                List.of(new Cue(0, 2800, "第二幕讲机制")), List.of());
        var registry = registry(List.of(row), templateVideo("tplVideo", 3.0));

        var applied = registry.project("board", new Candidate(List.of(scene)), List.of());

        assertThat(applied.candidate().scenes().get(0).layout()).isEqualTo("TITLE_CARD");
    }

    // ---------------------------------------------------------------- 夹具

    Candidate twoScenes() {
        return new Candidate(List.of(
                new Scene("s1", "TITLE_CARD", "开场", List.of(), "第一幕讲背景", 2000,
                        null, null, null, "CONTAIN", "TTS", "v1", List.of(new Cue(0, 1800, "第一幕讲背景")), List.of()),
                new Scene("s2", "TITLE_CARD", "机制", List.of(), "第二幕讲机制", 3000,
                        null, null, null, "CONTAIN", "TTS", "v2", List.of(new Cue(0, 2800, "第二幕讲机制")), List.of())));
    }

    ObjectNode brief(long duration) {
        return json.createObjectNode().put("targetDurationMs", duration).put("dialogueMode", "TTS");
    }

    Asset ttsVoice(String id, String text, double seconds) {
        ObjectNode metadata = json.createObjectNode();
        var normalized = metadata.putObject("normalized");
        normalized.putObject("format").put("duration", seconds);
        normalized.putArray("streams").addObject().put("codec_type", "audio").put("codec_name", "pcm_s16le")
                .put("sample_rate", "48000").put("channels", 2).put("duration", seconds);
        metadata.putObject("generated").put("kind", "TTS").put("provider", "test")
                .put("textSha256", StoryboardCodec.digest(text));
        return new Asset(id, "NARRATION", "private-historical", "normalized/" + id + ".wav", "a".repeat(64),
                1000, "audio/wav", metadata);
    }

    Asset templateVideo(String id, double seconds) {
        ObjectNode metadata = json.createObjectNode();
        metadata.putObject("normalized").putArray("streams").addObject().put("codec_type", "video")
                .put("codec_name", "h264").put("width", 1280).put("height", 720)
                .put("duration", seconds).put("start_time", 0).putObject("disposition").put("attached_pic", 0);
        metadata.putObject("generated").put("kind", "SCENE_TEMPLATE").put("templateId", "t1");
        return new Asset(id, "VIDEO_CLIP", "private-historical", "normalized/" + id + ".mp4", "b".repeat(64),
                3000, "video/mp4", metadata);
    }

    CreationTemplate row(String status, boolean confirmed, int frames) {
        return row(status, confirmed, frames, twoScenes().scenes().get(1));
    }

    CreationTemplate row(String status, boolean confirmed, int frames, Scene scene) {
        var row = new CreationTemplate();
        row.setTemplateId("t1");
        row.setTaskId("task");
        row.setOwnerId("default");
        row.setStoryboardId("board");
        row.setStoryboardRevision(8);
        row.setSceneId(scene.id());
        row.setStatus(status);
        row.setConfirmed(confirmed);
        row.setVideoAssetId("tplVideo");
        row.setDurationMs(Math.round(frames * 1000.0 / 30));
        row.setFrameCount(frames);
        // 契约存的是 30fps 量化后的场景快照；投影按它逐字段比对当前场景。
        row.setOriginalSceneJson(snapshot(scene, row.getDurationMs()));
        return row;
    }

    /** 与 TemplateContractService 一致：毫秒取量化值，body / cues 原样。 */
    String snapshot(Scene scene, long durationMs) {
        var node = json.createObjectNode().put("id", scene.id()).put("layout", scene.layout())
                .put("title", scene.title()).put("audioMode", scene.audioMode()).put("durationMs", durationMs);
        var body = node.putArray("body");
        scene.body().forEach(body::add);
        var cues = node.putArray("cues");
        scene.cues().forEach(cue -> cues.addObject().put("startMs", cue.startMs()).put("endMs", cue.endMs())
                .put("text", cue.text()));
        return node.toString();
    }

    /** 只装配投影需要的三个依赖：绑定查询、素材查询、事务模板不参与只读投影。 */
    TemplateRegistry registry(List<CreationTemplate> rows, Asset asset) {
        var templates = mock(CreationTemplateMapper.class);
        when(templates.projectable(anyString())).thenReturn(rows);
        when(templates.bindable(anyString())).thenReturn(rows);
        var assets = mock(CreationAssetMapper.class);
        if (asset == null) {
            when(assets.find(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        } else {
            var stored = new CreationAsset();
            stored.setAssetId(asset.assetId());
            stored.setTaskId("task");
            stored.setOwnerId("default");
            stored.setKind("VIDEO_CLIP");
            stored.setStatus("READY");
            stored.setBucketName(asset.bucketName());
            stored.setObjectsJson("[{\"role\":\"NORMALIZED\",\"objectKey\":\"normalized/tplVideo.mp4\","
                    + "\"contentType\":\"video/mp4\",\"bytes\":3000,\"sha256\":\"" + "b".repeat(64) + "\"}]");
            stored.setMetadataJson(asset.metadata().toString());
            when(assets.find(anyString(), anyString(), anyString())).thenReturn(Optional.of(stored));
        }
        return new TemplateRegistry(templates, assets, json,
                mock(ObjectStorageService.class), mock(PlatformTransactionManager.class));
    }
}
