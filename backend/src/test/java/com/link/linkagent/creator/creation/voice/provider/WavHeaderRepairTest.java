package com.link.linkagent.creator.creation.voice.provider;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实样本：286,604 字节的配音，RIFF 与 data 长度都写成 0x7FFFFFFF 占位。
 * 回填后必须能让 {@code -xerror -err_detect explode} 的规范化通过。
 */
class WavHeaderRepairTest {

    @Test
    void placeholderSizesAreFilledWithRealLength() {
        byte[] wav = streamingWav(1000);
        byte[] repaired = WavHeaderRepair.fitToLength(wav);
        assertThat(readInt(repaired, 4)).isEqualTo(repaired.length - 8);
        assertThat(readInt(repaired, 40)).isEqualTo(1000);
        // 采样数据保持原样。
        assertThat(Arrays.copyOfRange(repaired, 44, repaired.length))
                .isEqualTo(Arrays.copyOfRange(wav, 44, wav.length));
    }

    @Test
    void wellFormedHeaderIsLeftAlone() {
        byte[] wav = streamingWav(1000);
        writeInt(wav, 4, wav.length - 8);
        writeInt(wav, 40, 1000);
        byte[] repaired = WavHeaderRepair.fitToLength(wav);
        assertThat(repaired).isEqualTo(wav);
    }

    @Test
    void nonWavInputIsReturnedUntouched() {
        byte[] other = new byte[]{1, 2, 3, 4, 5};
        assertThat(WavHeaderRepair.fitToLength(other)).isEqualTo(other);
        assertThat(WavHeaderRepair.fitToLength(null)).isNull();
    }

    private static byte[] streamingWav(int dataBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes("RIFF".getBytes());
        out.writeBytes(int4(0x7FFFFFFF));
        out.writeBytes("WAVEfmt ".getBytes());
        out.writeBytes(int4(16));
        out.writeBytes(int4(1));
        out.writeBytes(int4(0x00010001));
        out.writeBytes(int4(24000));
        out.writeBytes(int4(48000));
        out.writeBytes(int4(0x00100002));
        out.writeBytes("data".getBytes());
        out.writeBytes(int4(0x7FFFFFFF));
        out.writeBytes(new byte[dataBytes]);
        return out.toByteArray();
    }

    private static byte[] int4(int value) {
        return new byte[]{(byte) value, (byte) (value >>> 8), (byte) (value >>> 16), (byte) (value >>> 24)};
    }

    private static int readInt(byte[] bytes, int offset) {
        return (bytes[offset] & 0xFF) | (bytes[offset + 1] & 0xFF) << 8
                | (bytes[offset + 2] & 0xFF) << 16 | (bytes[offset + 3] & 0xFF) << 24;
    }

    private static void writeInt(byte[] bytes, int offset, int value) {
        byte[] raw = int4(value);
        System.arraycopy(raw, 0, bytes, offset, 4);
    }
}
