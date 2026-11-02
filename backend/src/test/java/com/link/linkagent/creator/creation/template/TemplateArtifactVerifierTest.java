package com.link.linkagent.creator.creation.template;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 报告解析必须拿到最外层对象：拿错一层会让「检查通过」变成假的。 */
class TemplateArtifactVerifierTest {

    @Test void nestedFormatSectionDoesNotShadowStreams() {
        String output = """
                {
                    "programs": [],
                    "streams": [{"codec_type": "video", "codec_name": "h264", "nb_frames": "60"}],
                    "format": {"duration": "2.000000"}
                }
                """;
        var node = TemplateArtifactVerifier.lastJson(output);
        assertThat(node.path("streams")).hasSize(1);
        assertThat(node.path("streams").get(0).path("nb_frames").asText()).isEqualTo("60");
        assertThat(node.path("format").path("duration").asText()).isEqualTo("2.000000");
    }

    @Test void noiseBeforeTheReportIsIgnored() {
        var node = TemplateArtifactVerifier.lastJson("checking...\nwarn {not json}\n{\"lint\":{\"findings\":[]}}\n");
        assertThat(node.path("lint").path("findings")).isEmpty();
    }

    @Test void missingReportReturnsNullInsteadOfEmptyObject() {
        assertThat(TemplateArtifactVerifier.lastJson("")).isNull();
        assertThat(TemplateArtifactVerifier.lastJson("no json")).isNull();
        assertThat(TemplateArtifactVerifier.lastJson("{broken")).isNull();
        assertThat(TemplateArtifactVerifier.lastJson(null)).isNull();
    }

    @Test void derivedFileListMustBeAnArrayOtherwiseAssetsCannotBeRead() throws Exception {
        String objects = SceneTemplateService.objects("users/default/tasks/t/templates/s/a.mp4", 180872, "c".repeat(64));
        assertThat(objects).startsWith("[");
        assertThat(new com.fasterxml.jackson.databind.ObjectMapper()
                .readValue(objects, com.link.linkagent.creator.creation.asset.model.AssetRequests.StoredFile[].class))
                .singleElement().satisfies(file -> {
                    assertThat(file.role()).isEqualTo("NORMALIZED");
                    assertThat(file.objectKey()).endsWith("a.mp4");
                    assertThat(file.contentType()).isEqualTo("video/mp4");
                    assertThat(file.bytes()).isEqualTo(180872);
                });
    }
}
