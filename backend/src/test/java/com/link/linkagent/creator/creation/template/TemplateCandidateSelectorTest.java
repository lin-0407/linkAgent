package com.link.linkagent.creator.creation.template;

import com.link.linkagent.creator.creation.template.TemplateCandidateSelector.Candidate;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TemplateCandidateSelectorTest {

    private static CreationTemplate row(String status, int frames) {
        CreationTemplate template = new CreationTemplate();
        template.setStatus(status);
        template.setFrameCount(frames);
        return template;
    }

    @Test
    void acceptedWinsEvenWhenAgentPrefersAnother() {
        var selection = TemplateCandidateSelector.select(List.of(
                new Candidate(1, row(CreationTemplate.WARNING, 90), List.of("对比度不足")),
                new Candidate(2, row(CreationTemplate.ACCEPTED, 90), List.of())
        ), 1);
        assertThat(selection.best().index()).isEqualTo(2);
        assertThat(selection.agentAgreed()).isFalse();
        assertThat(selection.reason()).contains("模型建议第 1 版但规则优先");
    }

    @Test
    void fewerIssuesBreakTieBetweenWarnings() {
        var selection = TemplateCandidateSelector.select(List.of(
                new Candidate(1, row(CreationTemplate.WARNING, 90), List.of("a", "b")),
                new Candidate(2, row(CreationTemplate.WARNING, 90), List.of("a"))
        ), null);
        assertThat(selection.best().index()).isEqualTo(2);
    }

    @Test
    void earlierVersionWinsWhenQualityIsSame() {
        var selection = TemplateCandidateSelector.select(List.of(
                new Candidate(1, row(CreationTemplate.ACCEPTED, 90), List.of()),
                new Candidate(2, row(CreationTemplate.ACCEPTED, 90), List.of())
        ), 2);
        assertThat(selection.best().index()).isEqualTo(1);
        assertThat(selection.reason()).contains("模型建议第 2 版");
    }

    @Test
    void noCandidateReturnsNull() {
        assertThat(TemplateCandidateSelector.select(List.of(), 1).best()).isNull();
    }
}
