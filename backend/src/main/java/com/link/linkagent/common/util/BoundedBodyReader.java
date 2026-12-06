package com.link.linkagent.common.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/** 下载先以固定缓冲写临时文件，确认大小后才分配结果数组，避免超限响应耗尽共享堆。 */
public final class BoundedBodyReader {
    private BoundedBodyReader() { }

    public static byte[] read(InputStream input, long contentLength, long maxBytes) throws IOException {
        if (maxBytes < 1 || maxBytes > Integer.MAX_VALUE - 8L) {
            throw new IllegalArgumentException("下载大小上限无效");
        }
        if (contentLength > maxBytes) throw new IOException("下载内容超过允许的大小");
        Path temporary = Files.createTempFile("linkagent-download-", ".part");
        try {
            long total = 0;
            try (var output = Files.newOutputStream(temporary)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer, 0, (int) Math.min(buffer.length, maxBytes - total + 1))) != -1) {
                    total += count;
                    if (total > maxBytes) throw new IOException("下载内容超过允许的大小");
                    output.write(buffer, 0, count);
                }
            }
            if (total == 0) throw new IOException("下载内容为空");
            return Files.readAllBytes(temporary);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
