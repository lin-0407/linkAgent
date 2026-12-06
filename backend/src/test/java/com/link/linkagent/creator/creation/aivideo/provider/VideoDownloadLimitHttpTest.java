package com.link.linkagent.creator.creation.aivideo.provider;

import com.link.linkagent.creator.creation.aivideo.service.CreationVideoProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

class VideoDownloadLimitHttpTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sixHundredMiBResponseIsRejectedWithin512MiBHeap(boolean chunked) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/video", exchange -> {
            try {
                exchange.sendResponseHeaders(200, chunked ? 0 : 600L * 1024 * 1024);
                byte[] block = new byte[8192];
                for (int i = 0; i < 600 * 128; i++) exchange.getResponseBody().write(block);
            } catch (IOException ignored) {
                // 达到限额后客户端关闭连接，测试源不再继续发送超限内容。
            } finally {
                exchange.close();
            }
        });
        Path log = Files.createTempFile("video-limit-test-", ".log");
        Path arguments = Files.createTempFile("video-limit-test-", ".args");
        Process process = null;
        server.start();
        try {
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            // Windows 的完整测试 classpath 超过命令行长度上限，交给 JVM 参数文件读取。
            Files.writeString(arguments, "-Xmx512m\n-cp\n\"" + System.getProperty("java.class.path").replace('\\', '/')
                    + "\"\n" + DownloadProbe.class.getName() + "\nhttp://127.0.0.1:" + server.getAddress().getPort() + "/video\n");
            process = new ProcessBuilder(java, "@" + arguments)
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(Files.readString(log)).isZero();
            assertThat(Files.readString(log)).contains("EXPECTED_REJECTION").doesNotContain("OutOfMemoryError");
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
            server.stop(0);
            Files.deleteIfExists(log);
            Files.deleteIfExists(arguments);
        }
    }

    public static class DownloadProbe {
        public static void main(String[] args) {
            var provider = new CompatibleVideoProvider(new CreationVideoProperties());
            try {
                provider.download(args[0], 256L * 1024 * 1024);
                throw new AssertionError("超限响应未被拒绝");
            } catch (VideoGenerationProvider.VideoProviderException expected) {
                System.out.println("EXPECTED_REJECTION");
            }
        }
    }
}
