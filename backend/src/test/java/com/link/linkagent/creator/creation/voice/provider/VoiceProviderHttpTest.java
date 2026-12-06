package com.link.linkagent.creator.creation.voice.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.creator.creation.voice.service.CreationVoiceProperties;
import com.link.linkagent.creator.media.config.CreatorMediaProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.*;

class VoiceProviderHttpTest {
    private static final String PATH = "/api/v1/services/audio/tts/SpeechSynthesizer";

    @ParameterizedTest
    @ValueSource(strings = {"missing", "base64", "empty", "oversized", "chunked"})
    void artifactFailureKeepsRequestIdAndKnownCharacters(String kind) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext(PATH, exchange -> {
            exchange.getRequestBody().readAllBytes();
            String audio = "base64".equals(kind) ? "\"data\":\"not-base64!\"" : "\"url\":\"" + base + "/audio\"";
            byte[] body = ("{\"request_id\":\"known-charged-id\",\"usage\":{\"characters\":12},\"output\":{\"audio\":{" + audio + "}}}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/audio", exchange -> {
            try {
                if ("missing".equals(kind)) exchange.sendResponseHeaders(404, -1);
                else if ("empty".equals(kind)) exchange.sendResponseHeaders(200, -1);
                else {
                    exchange.sendResponseHeaders(200, "chunked".equals(kind) ? 0 : 40L * 1024 * 1024);
                    byte[] block = new byte[8192];
                    for (int i = 0; i < 40 * 128; i++) exchange.getResponseBody().write(block);
                }
            } catch (IOException ignored) {
                // 客户端限长后会主动关闭流，服务端不必继续发送测试数据。
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            assertThatThrownBy(() -> provider(base, 2000, 2000).synthesize("第一句文稿"))
                    .isInstanceOfSatisfying(DashScopeCosyVoiceProvider.SynthesisArtifactException.class, failure -> {
                        assertThat(failure.requestId()).isEqualTo("known-charged-id");
                        assertThat(failure.billedCharacters()).isEqualTo(12);
                    });
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @CsvSource({"2000,100,false,true", "100,2000,false,false", "2000,100,true,true", "100,2000,true,false"})
    void voiceTimeoutControlsSynthesisAndDownloadIndependentlyOfPreflight(int voiceTimeout, int preflightTimeout,
                                                                        boolean delayDownload, boolean succeeds) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(executor);
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            server.createContext("/", exchange -> {
                try {
                    boolean download = "/audio".equals(exchange.getRequestURI().getPath());
                    exchange.getRequestBody().readAllBytes();
                    if (download == delayDownload) Thread.sleep(350);
                    byte[] response = download ? new byte[]{1, 2, 3} : ("{\"request_id\":\"timeout\",\"usage\":{\"characters\":3},\"output\":{\"audio\":{\"url\":\"" + base + "/audio\"}}}").getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", download ? "audio/wav" : "application/json");
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                } catch (IOException ignored) {
                    // 短超时的客户端会先断开，这是本用例要验证的传输行为。
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    exchange.close();
                }
            });
            server.start();
            try {
                var provider = provider(base, voiceTimeout, preflightTimeout);
                if (succeeds) assertThat(provider.synthesize("文稿").bytes()).hasSize(3);
                else assertThatThrownBy(() -> provider.synthesize("文稿"))
                        .isInstanceOf(DashScopeCosyVoiceProvider.SpeechSynthesisException.class);
            } finally {
                server.stop(0);
            }
        }
    }

    private DashScopeCosyVoiceProvider provider(String base, int voiceTimeout, int preflightTimeout) {
        var voice = new CreationVoiceProperties();
        voice.setRequestTimeout(Duration.ofMillis(voiceTimeout));
        var media = new CreatorMediaProperties();
        media.getPreflight().setDashScopeBaseUrl(base);
        media.getPreflight().setDashScopeApiKey("local-only");
        media.getPreflight().setReadTimeout(Duration.ofMillis(preflightTimeout));
        return new DashScopeCosyVoiceProvider(voice, media, new ObjectMapper());
    }
}
