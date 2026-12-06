package com.link.linkagent.creator.creation.template;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 模型偶尔会把同一个字段输出两次（实测见过 thought 在同一份 JSON 里出现两次）。
 * Decision 必须按「后者覆盖」消化掉，而不是让整次生成失败。
 */
class SceneTemplateDecisionParseTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void toleratesDuplicateFields() {
        String content = """
                {"action":"RENDER","thought":"先给一版","html":"<div class=\\"hf-stage\\"></div>",
                 "version":1,"note":"首版","thought":"重复的思考字段"}
                """;
        assertThatCode(() -> {
            var decision = json.readValue(content, SceneTemplateAgent.Decision.class);
            assertThat(decision.getAction()).isEqualTo("RENDER");
            assertThat(decision.getHtml()).contains("hf-stage");
            assertThat(decision.getVersion()).isEqualTo(1);
            // 重复键按后者覆盖，不报错。
            assertThat(decision.getThought()).isEqualTo("重复的思考字段");
        }).doesNotThrowAnyException();
    }

    @Test
    void ignoresUnknownFieldsFromModel() {
        String content = """
                {"action":"FINISH","thought":"够了","extraField":{"a":1},"another":"x"}
                """;
        assertThatCode(() -> {
            var decision = json.readValue(content, SceneTemplateAgent.Decision.class);
            assertThat(decision.getAction()).isEqualTo("FINISH");
        }).doesNotThrowAnyException();
    }

    @Test
    void keepsNullWhenFieldsAreAbsent() throws Exception {
        var decision = json.readValue("{\"action\":\"READ_CONTRACT\"}", SceneTemplateAgent.Decision.class);
        assertThat(decision.getHtml()).isNull();
        assertThat(decision.getVersion()).isNull();
    }
}
