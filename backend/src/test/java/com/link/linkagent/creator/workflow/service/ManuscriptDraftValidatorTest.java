package com.link.linkagent.creator.workflow.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ManuscriptDraftValidatorTest {

    private final ManuscriptDraftValidator validator = new ManuscriptDraftValidator();

    @Test
    void acceptsNormalDraft() {
        String draft = "很多人第一次做视频，会把所有信息塞进开头三十秒，结果观众什么都没记住。"
                + "这一期我们只讲一件事：先让观众知道你要解决什么问题，再给出证据。"
                + "如果你正在准备第一期视频，可以从一个具体场景开始，把结论放在前三句里。";
        var report = validator.check(draft);
        assertThat(report.passed()).isTrue();
    }

    @Test
    void rejectsEmptyAndTooShort() {
        assertThat(validator.check("").passed()).isFalse();
        assertThat(validator.check("太短了").passed()).isFalse();
    }

    @Test
    void rejectsMarkdownFenceAndPlaceholder() {
        String fenced = "```text\n" + "这是一段足够长的文稿内容，用来验证围栏会被拦下。".repeat(3) + "\n```";
        assertThat(validator.check(fenced).critical()).anyMatch(message -> message.contains("代码围栏"));
        String placeholder = "开头先讲结论，然后在此处补充三个案例，最后给出行动建议。".repeat(3);
        assertThat(validator.check(placeholder).critical()).anyMatch(message -> message.contains("占位内容"));
    }

    @Test
    void rejectsAssistantOpening() {
        String draft = "好的，以下是为你生成的文稿草稿：" + "我们从一个真实问题开始，把每一步讲清楚。".repeat(4);
        assertThat(validator.check(draft).critical()).anyMatch(message -> message.contains("AI 开场白"));
    }

    @Test
    void warnsRepeatedSentenceAndTrailingMeta() {
        String repeated = "这句话会重复出现很多次用来凑长度。" + "正常内容继续往下讲，给出另一个具体的例子。".repeat(4)
                + "这句话会重复出现很多次用来凑长度。" + "这句话会重复出现很多次用来凑长度。"
                + "\n希望这份草稿对你有帮助";
        var report = validator.check(repeated);
        assertThat(report.passed()).isTrue();
        assertThat(report.warnings()).anyMatch(message -> message.contains("重复"));
        assertThat(report.warnings()).anyMatch(message -> message.contains("助手口吻"));
    }
}
