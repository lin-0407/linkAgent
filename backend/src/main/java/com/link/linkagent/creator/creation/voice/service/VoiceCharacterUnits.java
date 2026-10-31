package com.link.linkagent.creator.creation.voice.service;

/**
 * DashScope 语音合成按“语音单元”计费：一个汉字算 2 个单元，其余字符（含全角标点）算 1 个。
 * <p>
 * 实测：33 个汉字的文稿（30 汉字 + 3 个全角标点）返回 usage.characters = 63。
 * 若按字符串长度估算，预留只有实际扣费的一半左右，实际扣费会冲破本次预留并触发超支封禁。
 */
public final class VoiceCharacterUnits {
    private VoiceCharacterUnits() { }

    public static int billed(String text) {
        if (text == null) return 0;
        int units = 0;
        for (int index = 0; index < text.length(); ) {
            int codePoint = text.codePointAt(index);
            index += Character.charCount(codePoint);
            units += Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN ? 2 : 1;
        }
        return units;
    }
}
