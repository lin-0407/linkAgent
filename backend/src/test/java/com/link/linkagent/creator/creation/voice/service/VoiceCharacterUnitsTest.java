package com.link.linkagent.creator.creation.voice.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 口径来自真实调用：同一句 33 字的文稿，DashScope 返回 usage.characters = 63。
 * 若这里回退成字符数，配音预留会只有实际扣费的一半，实际扣费会冲破本次预留。
 */
class VoiceCharacterUnitsTest {

    @Test
    void chineseCountsAsTwoUnitsAndPunctuationAsOne() {
        String text = "你有没有遇到过，用户连续点击两次提交订单，结果生成了两个重复订单？";
        assertThat(text.codePointCount(0, text.length())).isEqualTo(33);
        assertThat(VoiceCharacterUnits.billed(text)).isEqualTo(63);
    }

    @Test
    void emptyAndAsciiTextAreCountedAsInput() {
        assertThat(VoiceCharacterUnits.billed(null)).isZero();
        assertThat(VoiceCharacterUnits.billed("")).isZero();
        assertThat(VoiceCharacterUnits.billed("hello")).isEqualTo(5);
    }
}
