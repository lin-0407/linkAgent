package com.link.linkagent.creator.creation.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 模板渲染侧车的客户端。
 *
 * 契约很简单：调用方把 index.html 与 meta.json 放进共享卷里的任务目录，侧车只回
 * 「渲染好了没有、文件多大、失败原因」。这样后端不依赖浏览器，浏览器升级与后端解耦。
 */
@Component
public class TemplateRenderClient {
    private static final Logger log = LoggerFactory.getLogger(TemplateRenderClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final String baseUrl;
    private final Path workRoot;
    private final Duration timeout;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private volatile Status cached = null;
    private volatile long cachedAt = 0;

    public TemplateRenderClient(
            @Value("${creator.template.render-url:http://node-render:8099}") String baseUrl,
            @Value("${creator.template.work-root:/var/lib/linkagent-template-work}") String workRoot,
            @Value("${creator.template.render-timeout-seconds:300}") long timeoutSeconds) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.workRoot = Path.of(workRoot);
        this.timeout = Duration.ofSeconds(timeoutSeconds);
    }

    public record Rendered(Path video, long bytes, long elapsedMs, List<Path> frames, String checkJson) { }
    public record Failure(String code, String message, String checkJson) { }
    /**
     * 结构化检查结论：checked 表示真的拿到了报告，passed 表示没有 hard error。
     * warning 保留但不阻断——把 warning 当失败会让正常模板永远过不了。
     */
    public record Check(boolean checked, boolean passed, String code, String raw, List<JsonNode> findings,
            long elapsedMs) {
        static Check unavailable(String code) { return new Check(false, false, code, null, List.of(), 0); }
    }
    /** 抽帧产物：ref 是相对任务目录的受控引用，不把 base64 放进主会话。 */
    public record Frame(String ref, Path file, long timeMs, int width, int height, long bytes, String sha256) { }
    public record Preview(boolean ok, String code, String raw, List<Frame> frames, long elapsedMs) {
        static Preview failed(String code) { return new Preview(false, code, null, List.of(), 0); }
    }
    /** 侧车自报的版本与依赖哈希：渲染规格摘要必须包含它，否则换镜像后旧模板会被当成同一份产物。 */
    public record Status(boolean ready, String version, String kitHash, int running, int queued) {
        static Status down() { return new Status(false, "unknown", "unknown", 0, 0); }
    }

    public boolean available() {
        return status().ready();
    }

    /** 短缓存：检查链路每次编译都会问一次，但没必要每次都打网络。 */
    public Status status() {
        long now = System.currentTimeMillis();
        Status current = cached;
        if (current != null && now - cachedAt < 15_000) return current;
        Status probed = probe();
        cached = probed;
        cachedAt = now;
        return probed;
    }

    private Status probe() {
        try {
            var response = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/health"))
                    .timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) return Status.down();
            var body = JSON.readTree(response.body());
            return new Status(body.path("ok").asBoolean(false), body.path("version").asText("unknown"),
                    body.path("kitHash").asText("unknown"), body.path("running").asInt(0), body.path("queued").asInt(0));
        } catch (IOException | InterruptedException error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            return Status.down();
        }
    }

    /** 只允许单层目录名，防止模板名影响工作卷里其它任务。 */
    public boolean validJob(String job) {
        return job != null && job.matches("[0-9a-zA-Z_-]{8,64}");
    }

    public Path jobDir(String job) {
        if (!validJob(job)) throw new IllegalArgumentException("渲染任务名不合法");
        return workRoot.resolve(job);
    }

    /** 抽帧的稳定目录：任务目录会被清理，审片与复盘要用的图不能放在里面。 */
    public Path framesRoot() {
        return workRoot.resolve("frames");
    }

    public void submit(String job, String html, int width, int height, int fps, long durationMs) throws IOException {
        var dir = jobDir(job);
        var vendor = dir.resolve("vendor");
        Files.createDirectories(vendor);
        // 侧车以非 root 运行：共享卷里的任务目录必须让它可写，否则复制 gsap 就会失败。
        relax(dir);
        relax(vendor);
        Files.writeString(dir.resolve("index.html"), html, StandardCharsets.UTF_8);
        ObjectNode meta = JSON.createObjectNode().put("width", width).put("height", height)
                .put("fps", fps).put("durationMs", durationMs);
        Files.writeString(dir.resolve("meta.json"), JSON.writeValueAsString(meta), StandardCharsets.UTF_8);
        // hyperframes 需要有工程配置才会把当前目录当成一个合成项目。
        ObjectNode project = JSON.createObjectNode();
        project.putObject("paths").put("blocks", "compositions")
                .put("components", "compositions/components").put("assets", "assets");
        project.putObject("media").put("autoProxy", false);
        Files.writeString(dir.resolve("hyperframes.json"), JSON.writeValueAsString(project), StandardCharsets.UTF_8);
    }

    /** 成功返回成片路径；失败返回带原因的 Failure，由调用方决定回退还是重写模板。 */
    public Object render(String job) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(baseUrl + "/render"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(JSON.createObjectNode().put("job", job))))
                .build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        var body = JSON.readTree(response.body());
        // 检查失败时侧车把逐条问题放在 check 里，供回灌重写与落库复盘，不是只给一句「渲染失败」。
        String checkJson = body.has("check") ? JSON.writeValueAsString(body.path("check")) : null;
        if (response.statusCode() != 200 || !body.path("ok").asBoolean(false)) {
            var failure = new Failure(body.path("code").asText("RENDER_FAILED"), body.path("message").asText(""), checkJson);
            log.info("模板渲染失败 任务={} 原因={}", job, failure.code());
            return failure;
        }
        var video = jobDir(job).resolve("out.mp4");
        if (!Files.isRegularFile(video)) return new Failure("RENDER_FAILED", "侧车没有产出文件", checkJson);
        List<Path> frames = new ArrayList<>();
        for (var item : body.path("frames")) {
            var frame = jobDir(job).resolve(item.asText(""));
            if (Files.isRegularFile(frame)) frames.add(frame);
        }
        return new Rendered(video, body.path("bytes").asLong(Files.size(video)),
                body.path("elapsedMs").asLong(0), frames, checkJson);
    }

    /**
     * 只检查、不出片。返回结构化结论，不写 MP4、不上传、不产生模型费用。
     *
     * <p>调用方必须区分「检查过但没通过」与「没检查成」：前者可以回灌给模型定向修，
     * 后者只能报基础设施问题，不能当成质量结论。
     */
    public Check check(String job, List<Long> timesMs) throws IOException, InterruptedException {
        ObjectNode body = JSON.createObjectNode().put("job", job);
        var times = body.putArray("timesMs");
        if (timesMs != null) for (Long time : timesMs) if (time != null) times.add(time);
        var response = post("/check", body);
        if (response == null) return Check.unavailable("CHECK_UNAVAILABLE");
        var node = JSON.readTree(response.body());
        List<JsonNode> findings = new ArrayList<>();
        for (JsonNode finding : node.path("findings")) findings.add(finding);
        boolean checked = node.path("checked").asBoolean(false);
        return new Check(checked, checked && node.path("passed").asBoolean(false),
                node.path("code").asText("CHECK_UNAVAILABLE"), response.body(), List.copyOf(findings),
                node.path("elapsedMs").asLong(0));
    }

    /** 只出指定时刻的静帧：确定性 seek，不先渲整片。 */
    public Preview preview(String job, List<Long> timesMs) throws IOException, InterruptedException {
        ObjectNode body = JSON.createObjectNode().put("job", job);
        var times = body.putArray("timesMs");
        if (timesMs != null) for (Long time : timesMs) if (time != null) times.add(time);
        var response = post("/preview", body);
        if (response == null) return Preview.failed("PREVIEW_UNAVAILABLE");
        var node = JSON.readTree(response.body());
        if (!node.path("ok").asBoolean(false))
            return new Preview(false, node.path("code").asText("PREVIEW_FAILED"), response.body(), List.of(),
                    node.path("elapsedMs").asLong(0));
        List<Frame> frames = new ArrayList<>();
        var dir = jobDir(job);
        for (JsonNode item : node.path("frames")) {
            String ref = item.path("file").asText("");
            Path file = dir.resolve(ref);
            // 只接受任务目录内的相对引用：侧车回传的路径不能变成任意文件读取入口。
            if (!file.normalize().startsWith(dir.normalize()) || !Files.isRegularFile(file)) continue;
            frames.add(new Frame(ref, file, item.path("timeMs").asLong(0), item.path("width").asInt(0),
                    item.path("height").asInt(0), item.path("bytes").asLong(0), item.path("sha256").asText("")));
        }
        return new Preview(!frames.isEmpty(), "OK", response.body(), List.copyOf(frames),
                node.path("elapsedMs").asLong(0));
    }

    private HttpResponse<String> post(String path, ObjectNode body) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /**
     * 把抽帧从会被清理的任务目录里搬到稳定的产物目录。
     * 预览图片要按任务私有资源的生命周期保留，返回即删会让复核与复盘都看不到当时的画面。
     */
    public List<Frame> preserve(String job, String key, List<Frame> frames) throws IOException {
        Path target = workRoot.resolve("frames").resolve(key);
        Files.createDirectories(target);
        List<Frame> saved = new ArrayList<>();
        for (Frame frame : frames) {
            Path copy = target.resolve(frame.file().getFileName().toString());
            Files.copy(frame.file(), copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            saved.add(new Frame(key + "/" + copy.getFileName(), copy, frame.timeMs(), frame.width(),
                    frame.height(), frame.bytes(), frame.sha256()));
        }
        return List.copyOf(saved);
    }

    /** 共享卷上的目录需要跨用户可写；这里只放宽我们自己创建的临时任务目录。 */
    private static void relax(Path dir) {        try {
            Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 POSIX 文件系统（例如本机 Windows 调试）不需要放宽。
        }
    }

    public void discard(String job) {
        try {
            var dir = jobDir(job);
            if (!Files.isDirectory(dir)) return;
            try (var paths = Files.walk(dir)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (IOException ignored) { /* 清理失败不影响结果 */ }
                });
            }
        } catch (IOException | IllegalArgumentException error) {
            log.info("渲染任务目录清理失败 任务={} 类型={}", job, error.getClass().getSimpleName());
        }
    }
}
