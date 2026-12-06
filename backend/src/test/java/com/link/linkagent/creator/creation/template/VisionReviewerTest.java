package com.link.linkagent.creator.creation.template;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 审片输出不可解释时必须回到「未检查」，不能放行。 */
class VisionReviewerTest {

    private final VisionReviewer reviewer = new VisionReviewer(false, "", "", "test", 1);

    @Test
    void malformedOrIncompleteOutputIsNotTreatedAsPassed() {
        assertThat(reviewer.parse("画面看起来不错").checked()).isFalse();
        assertThat(reviewer.parse("{broken").checked()).isFalse();
        assertThat(reviewer.parse("{\"issues\":[]}").checked()).isFalse();
        assertThat(reviewer.parse("{\"ok\":true}").checked()).isFalse();
        assertThat(reviewer.parse("{\"ok\":\"true\",\"issues\":[]}").checked()).isFalse();
    }

    @Test
    void explicitResultKeepsItsMeaning() {
        assertThat(reviewer.parse("{\"ok\":true,\"issues\":[]}").checked()).isTrue();
        assertThat(reviewer.parse("{\"ok\":true,\"issues\":[]}").passed()).isTrue();
        assertThat(reviewer.parse("{\"ok\":false,\"issues\":[\"文字被遮挡\"]}").passed()).isFalse();
    }
}
