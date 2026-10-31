package com.link.linkagent.creator.creation.voice.provider;

/**
 * 供应商下发的是流式 WAV：RIFF 与 data 两个长度字段按 0x7FFFFFFF 占位写入，与真实字节数不符。
 * <p>
 * 素材规范化用 ffmpeg 时开启了 {@code -xerror -err_detect explode}，声明的长度大于文件会被判成
 * {@code corrupt input packet} 并直接失败（实测 286 KB 的配音在 data 里声明了 2 GB）。
 * 这里只按真实字节数回填这两个长度字段，采样数据一个字节都不改。
 */
final class WavHeaderRepair {
    private static final int HEADER_BYTES = 12;

    private WavHeaderRepair() { }

    static byte[] fitToLength(byte[] bytes) {
        if (bytes == null || bytes.length < 44) return bytes;
        if (bytes[0] != 'R' || bytes[1] != 'I' || bytes[2] != 'F' || bytes[3] != 'F'
                || bytes[8] != 'W' || bytes[9] != 'A' || bytes[10] != 'V' || bytes[11] != 'E') return bytes;
        int index = HEADER_BYTES;
        while (index + 8 <= bytes.length) {
            long declared = readUnsignedInt(bytes, index + 4);
            if (bytes[index] == 'd' && bytes[index + 1] == 'a' && bytes[index + 2] == 't'
                    && bytes[index + 3] == 'a') {
                int actual = bytes.length - (index + 8);
                // 只在供应商写了更大的占位长度时回填；正常文件保持原样。
                if (declared > actual) {
                    writeInt(bytes, index + 4, actual);
                    if (readUnsignedInt(bytes, 4) != bytes.length - 8) writeInt(bytes, 4, bytes.length - 8);
                }
                return bytes;
            }
            long next = index + 8 + declared + (declared & 1);
            // 非 data 块的长度同样可能占位；越界就说明头不可信，原样返回交给后续校验报错。
            if (next <= index || next > bytes.length) return bytes;
            index = (int) next;
        }
        return bytes;
    }

    private static long readUnsignedInt(byte[] bytes, int offset) {
        return (bytes[offset] & 0xFFL) | (bytes[offset + 1] & 0xFFL) << 8
                | (bytes[offset + 2] & 0xFFL) << 16 | (bytes[offset + 3] & 0xFFL) << 24;
    }

    private static void writeInt(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) value;
        bytes[offset + 1] = (byte) (value >>> 8);
        bytes[offset + 2] = (byte) (value >>> 16);
        bytes[offset + 3] = (byte) (value >>> 24);
    }
}
