package com.link.linkagent.creator.creation.template;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SceneTemplateNormalizeTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void replacesPreviousInjectedStyleInsteadOfStackingIt() {
        String old = "<!doctype html><html><head>"
                + "<style>/*linkagent-base*/.x{color:#f0c56d}</style>"
                + "</head><body><div class=\"hf-stage\">内容</div></body></html>";
        String html = SceneTemplateService.normalize(old, 1280, 720, 30, "#102030", 5000,
                json.createObjectNode().set("colors", json.createObjectNode()
                        .put("ink", "#ffffff").put("muted", "#94a3b8")
                        .put("accent", "#f0c56d").put("panel", "#182536")),
                VisualStyles.resolve("free"),
                VisualStyleOverrides.of("#7fd1a8", 6, new java.math.BigDecimal("0.12")));
        assertThat(html).contains("--kit-accent:#7fd1a8");
        assertThat(html).doesNotContain("--kit-accent:#f0c56d;}.x");
        assertThat(html.split("linkagent-base", -1)).hasSize(2);
        assertThat(html).contains("data-composition-id=\"main\"");
    }

    @Test
    void skippedChecksMustNeverBeAccepted() {
        var skippedQuality = TemplateArtifactVerifier.Quality.skipped("质量门未执行");
        var skippedVision = VisionReviewer.Verdict.skipped("审片未配置");
        var passedQuality = new TemplateArtifactVerifier.Quality(true, true, List.of(), null);
        var passedVision = new VisionReviewer.Verdict(true, true, List.of(), "ok");

        assertThat(SceneTemplateService.describe(skippedQuality, skippedVision)).isEqualTo(CreationTemplate.GENERATED);
        assertThat(SceneTemplateService.describe(skippedQuality, passedVision)).isEqualTo(CreationTemplate.GENERATED);
        assertThat(SceneTemplateService.describe(passedQuality, skippedVision)).isEqualTo(CreationTemplate.GENERATED);
        assertThat(SceneTemplateService.describe(passedQuality, passedVision)).isEqualTo(CreationTemplate.ACCEPTED);
    }

    @Test
    void checkedFailureStillNeedsConfirmation() {
        var failedQuality = new TemplateArtifactVerifier.Quality(true, false, List.of("死镜头"), null);
        var passedVision = new VisionReviewer.Verdict(true, true, List.of(), "ok");
        assertThat(SceneTemplateService.describe(failedQuality, passedVision)).isEqualTo(CreationTemplate.WARNING);
    }
}
