package com.link.linkagent.creator.creation.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.creator.creation.render.FixedProjectRendererProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 侧车交付的 MP4 必须先量过再用。
 *
 * 为什么不能只看「文件存在、字节数大于 0」：整片按固定帧长拼这一幕，少一帧就会在
 * 主渲染器里判 CLIP_FRAMES_MISSING 直接失败；编码或画幅不对，则要等到整片渲完才发现。
 * 所以这里在登记素材之前就把编码、画幅、帧率、帧数和时长一次核对完。
 */
@Component
public class TemplateArtifactVerifier {
    private static final Logger log = LoggerFactory.getLogger(TemplateArtifactVerifier.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_OUTPUT = 256 * 1024;
    private static final Set<String> SYSTEM_ENV = Set.of("PATH", "SYSTEMROOT", "WINDIR", "TEMP", "TMP", "LANG", "LD_LIBRARY_PATH");
    /** 兼容 mov/mp4 的解复用器白名单，避免把本地路径读成播放列表。 */
    private static final List<String> MOVEFORMAT = List.of("-protocol_whitelist", "file,pipe", "-f", "mov");

    private final FixedProjectRendererProperties properties;

    public TemplateArtifactVerifier(FixedProjectRendererProperties properties) {
        this.properties = properties;
    }

    public record Probe(long durationMs, int width, int height, double fps, int frames, String codec) { }

    public record Quality(boolean checked, boolean passed, List<String> issues, String note) {
        static Quality skipped(String note) { return new Quality(false, false, List.of(), note); }
    }

    /** 失败时抛出带受控原因的异常，调用方据此把模板记为 FAILED，不会留下可接入的素材。 */
    public static final class ArtifactException extends RuntimeException {
        private final String code;

        ArtifactException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() { return code; }
    }

    /** 编码、画幅、帧率、帧数、时长必须与契约完全一致；少一帧都不行。 */
    public Probe verify(Path video, int width, int height, int fps, int expectedFrames, long timeoutSeconds) {
        if (video == null || !Files.isRegularFile(video)) throw new ArtifactException("ARTIFACT_MISSING", "侧车没有产出可用的视频文件");
        JsonNode probe = probe(video, timeoutSeconds);
        JsonNode streams = probe.path("streams");
        List<JsonNode> videos = new ArrayList<>(), audios = new ArrayList<>();
        for (JsonNode stream : streams) {
            if ("video".equals(stream.path("codec_type").asText())) videos.add(stream);
            if ("audio".equals(stream.path("codec_type").asText())) audios.add(stream);
        }
        if (videos.size() != 1) throw new ArtifactException("ARTIFACT_STREAM_INVALID", "模板产物必须只有一条画面流");
        if (!audios.isEmpty()) throw new ArtifactException("ARTIFACT_AUDIO_PRESENT", "模板产物不应带音轨，音轨由主渲染器负责");
        JsonNode stream = videos.get(0);
        String codec = stream.path("codec_name").asText("");
        if (!"h264".equals(codec)) throw new ArtifactException("ARTIFACT_CODEC_INVALID", "模板产物需要 h264 编码，实际为 " + codec);
        if (stream.path("width").asInt() != width || stream.path("height").asInt() != height)
            throw new ArtifactException("ARTIFACT_SIZE_INVALID", "模板产物画幅与契约不一致："
                    + stream.path("width").asInt() + "×" + stream.path("height").asInt());
        double rate = rate(stream.path("avg_frame_rate").asText(""));
        if (Math.abs(rate - fps) > 0.001) throw new ArtifactException("ARTIFACT_FPS_INVALID", "模板产物帧率与契约不一致");
        double start = stream.path("start_time").asDouble(0);
        if (Math.abs(start) > 0.001) throw new ArtifactException("ARTIFACT_OFFSET_INVALID", "模板产物时间轴起点不为 0");
        int frames = frames(stream, rate);
        if (frames != expectedFrames)
            throw new ArtifactException("ARTIFACT_FRAMES_MISMATCH",
                    "模板产物帧数与场景不一致：期望 " + expectedFrames + " 帧，实际 " + frames + " 帧");
        long durationMs = Math.round(stream.path("duration").asDouble(0) * 1000);
        long expectedMs = Math.round(expectedFrames * 1000.0 / fps);
        // 帧数对但时长短，主渲染器仍会按区间截不到帧；留 1 帧的量化余量。
        if (durationMs + 1000L / fps < expectedMs)
            throw new ArtifactException("ARTIFACT_DURATION_MISMATCH",
                    "模板产物时长短于场景：" + durationMs + "ms < " + expectedMs + "ms");
        return new Probe(durationMs, stream.path("width").asInt(), stream.path("height").asInt(), rate, frames, codec);
    }

    /**
     * 复用渲染器已有的质量门，只跑适用于单幕的规则。
     *
     * 字幕字号与句子语速这两条在这里没有意义（模板不画字幕，句子时间码归整片），
     * 所以传入空场景与 0 号字幕，让质量门只判「能不能解码」「开头有没有变化」「有没有长时间静止」。
     * 检查环境不可用时返回未检查，而不是假装通过。
     */
    public Quality quality(Path video, int height) {
        Path contract = null;
        try {
            Path module = moduleRoot();
            Path python = Path.of(properties.getPythonPath());
            if (!Files.isRegularFile(module.resolve("linkagent_renderer/quality.py")))
                return Quality.skipped("渲染模块未安装，质量门未执行");
            Path dir = Files.createTempDirectory("tpl-quality-");
            contract = dir.resolve("contract.json");
            // 空场景 + 0 号字幕：质量门只检查画面本身，不判模板不负责的字幕规则。
            var document = JSON.createObjectNode();
            document.putObject("video").put("height", height).put("subtitleFontSize", 0);
            document.putObject("tokens").putObject("fonts").put("subtitle", 0);
            document.putArray("scenes");
            Files.writeString(contract, JSON.writeValueAsString(document), StandardCharsets.UTF_8);
            var result = run(List.of(python.toString(), "-m", "linkagent_renderer.quality",
                    video.toAbsolutePath().toString(), contract.toAbsolutePath().toString(),
                    "--ffmpeg", properties.getFfmpegPath()), module, qualityTimeout());
            JsonNode report = lastJson(result.output());
            if (report == null || !report.has("passed"))
                return Quality.skipped("质量门没有给出可解析的结论");
            List<String> issues = new ArrayList<>();
            for (JsonNode issue : report.path("issues")) {
                issues.add(issue.path("severity").asText("warn") + ":" + issue.path("code").asText("") + " "
                        + issue.path("message").asText(""));
            }
            return new Quality(true, report.path("passed").asBoolean(false), issues, null);
        } catch (IOException | RuntimeException error) {
            log.info("单幕质量门未执行 原因={}", error.getClass().getSimpleName());
            return Quality.skipped("质量门运行环境不可用");
        } finally {
            if (contract != null) {
                try {
                    Files.deleteIfExists(contract);
                    Files.deleteIfExists(contract.getParent());
                } catch (IOException ignored) {
                    // 临时目录清理失败不影响结论。
                }
            }
        }
    }

    private JsonNode probe(Path video, long timeoutSeconds) {
        var result = run(List.of(properties.getFfprobePath(), "-v", "error",
                "-protocol_whitelist", "file,pipe", "-f", "mov",
                "-show_entries",
                "stream=codec_type,codec_name,width,height,avg_frame_rate,nb_frames,duration,start_time,sample_aspect_ratio:format=duration",
                "-of", "json", video.toAbsolutePath().toString()),
                Path.of("."), Duration.ofSeconds(Math.max(5, timeoutSeconds)));
        JsonNode parsed = lastJson(result.output());
        if (result.exitCode() != 0 || parsed == null)
            throw new ArtifactException("ARTIFACT_UNREADABLE", "模板产物无法解码");
        return parsed;
    }

    private static int frames(JsonNode stream, double rate) {
        String raw = stream.path("nb_frames").asText("");
        if (raw.chars().allMatch(Character::isDigit) && !raw.isEmpty()) return Integer.parseInt(raw);
        // 少数容器不写 nb_frames，用实际时长回推，仍然要求整帧一致。
        return (int) Math.round(stream.path("duration").asDouble(0) * rate);
    }

    private static double rate(String value) {
        int slash = value.indexOf('/');
        try {
            if (slash > 0) {
                double denominator = Double.parseDouble(value.substring(slash + 1));
                return denominator == 0 ? 0 : Double.parseDouble(value.substring(0, slash)) / denominator;
            }
            return Double.parseDouble(value);
        } catch (NumberFormatException error) {
            return 0;
        }
    }

    /**
     * 从混着日志的输出里取第一个能解析的 JSON 对象。
     *
     * 必须从左往右试：ffprobe 的 format 段是最后一个对象，它的收尾 `}` 与最外层相同，
     * 从后往前找会先命中 format，解析「成功」但拿不到 streams。
     */
    static JsonNode lastJson(String output) {
        if (output == null) return null;
        int end = output.lastIndexOf('}');
        if (end < 0) return null;
        for (int start = output.indexOf('{'); start >= 0 && start < end; start = output.indexOf('{', start + 1)) {
            try {
                return JSON.readTree(output.substring(start, end + 1));
            } catch (IOException ignored) {
                // 这一段不是完整 JSON，继续往后找。
            }
        }
        return null;
    }

    private Path moduleRoot() {
        Path module = Path.of(properties.getModuleRoot());
        return module.toAbsolutePath().normalize();
    }

    private Duration qualityTimeout() {
        Duration configured = properties.getTimeout();
        // 单幕只有几十秒，质量门按 2fps 抽帧，不需要给整片时间的预算。
        Duration cap = Duration.ofSeconds(120);
        return configured == null || configured.isZero() || configured.isNegative() ? cap
                : (configured.compareTo(cap) > 0 ? cap : configured);
    }

    private record Output(int exitCode, String output) { }

    /** 有界执行：输出上限 + 超时 + 退出后确认没有遗留子进程。 */
    private Output run(List<String> command, Path cwd, Duration timeout) {
        Process process;
        try {
            ProcessBuilder builder = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true);
            Map<String, String> environment = builder.environment();
            environment.keySet().removeIf(key -> !SYSTEM_ENV.contains(key.toUpperCase(Locale.ROOT)));
            environment.put("PYTHONDONTWRITEBYTECODE", "1");
            environment.put("PYTHONNOUSERSITE", "1");
            environment.put("OPENBLAS_NUM_THREADS", "1");
            environment.put("OMP_NUM_THREADS", "1");
            process = builder.start();
        } catch (IOException error) {
            return new Output(-1, "");
        }
        try {
            process.getOutputStream().close();
        } catch (IOException ignored) {
            // 子进程可能已退出，关不上管道不影响结论。
        }
        StringBuilder capture = new StringBuilder();
        Thread reader = Thread.ofVirtual().name("tpl-verify-output").start(() -> {
            try (var stream = process.getInputStream()) {
                byte[] buffer = new byte[4096];
                int count;
                while ((count = stream.read(buffer)) != -1) {
                    if (capture.length() + count <= MAX_OUTPUT) capture.append(new String(buffer, 0, count, StandardCharsets.UTF_8));
                }
            } catch (IOException ignored) {
                // 读取中断按超时/取消处理，结论里不带底层异常。
            }
        });
        try {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                if (System.nanoTime() >= deadline) {
                    killTree(process);
                    return new Output(-1, capture.toString());
                }
            }
            reader.join(2000);
            return new Output(process.exitValue(), capture.toString());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            killTree(process);
            return new Output(-1, capture.toString());
        }
    }

    private static void killTree(Process process) {
        process.descendants().forEach(handle -> {
            try { handle.destroyForcibly(); } catch (RuntimeException ignored) { /* 已退出 */ }
        });
        process.destroyForcibly();
    }
}
