package com.link.linkagent.creator.creation.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.link.linkagent.creator.creation.storyboard.service.StoryboardTextGenerator;
import com.link.linkagent.creator.media.config.ObjectStorageProperties;
import com.link.linkagent.creator.media.storage.ObjectStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 让模型为一幕写渲染代码，再交给侧车确定性渲染。
 *
 * 分工是有意的：模板只负责画面，字幕由主渲染器按真实时间码叠加、音轨仍走现有混音。
 * 这样模板可以单独替换，不会牵动已对齐的时间轴。
 */
@Service
@ConditionalOnProperty(prefix = "creator.media", name = "enabled", havingValue = "true")
public class SceneTemplateService {
    private static final Logger log = LoggerFactory.getLogger(SceneTemplateService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_HTML_BYTES = 96 * 1024;
    private static final int MAX_ATTEMPTS = 2;

    /** 运行期禁止联网与本地文件访问：模板一旦能读外部资源，同一份代码就不再产出同样的像素。 */
    private static final List<Pattern> FORBIDDEN = List.of(
            Pattern.compile("https?://", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\bfetch\\s*\\(", Pattern.CASE_INSENSITIVE),
            Pattern.compile("XMLHttpRequest", Pattern.CASE_INSENSITIVE),
            Pattern.compile("<iframe", Pattern.CASE_INSENSITIVE),
            Pattern.compile("<object", Pattern.CASE_INSENSITIVE),
            Pattern.compile("<embed", Pattern.CASE_INSENSITIVE),
            Pattern.compile("file://", Pattern.CASE_INSENSITIVE),
            Pattern.compile("@import", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\bimport\\s*\\(", Pattern.CASE_INSENSITIVE));

    private final TemplateContractService contracts;
    private final TemplateRenderClient renderer;
    private final StoryboardTextGenerator generator;
    private final ObjectStorageService storage;
    private final ObjectStorageProperties properties;

    public SceneTemplateService(TemplateContractService contracts, TemplateRenderClient renderer,
            StoryboardTextGenerator generator, ObjectStorageService storage, ObjectStorageProperties properties) {
        this.contracts = contracts;
        this.renderer = renderer;
        this.generator = generator;
        this.storage = storage;
        this.properties = properties;
    }

    public record Result(String sceneId, String templateHash, String videoUrl, String expiresAt, long bytes,
            long elapsedMs, int attempts, List<String> notes) { }

    public Result generate(String task, String owner, String boardId, String sceneId) throws Exception {
        if (!renderer.available()) {
            throw new IllegalStateException("模板渲染服务未就绪，请先在部署环境启动 node-render");
        }
        JsonNode contract = contracts.contract(task, owner, boardId, sceneId);
        JsonNode scene = contract.path("scenes").path(0);
        if (!scene.isObject()) throw new IllegalStateException("故事板里没有这一幕");

        int width = contract.path("video").path("width").asInt(1280);
        int height = contract.path("video").path("height").asInt(720);
        int fps = contract.path("video").path("fps").asInt(30);
        long durationMs = scene.path("durationMs").asLong(0);
        if (durationMs < 1000) throw new IllegalStateException("这一幕时长不足 1 秒，无法生成动画");

        String system = systemPrompt();
        String input = userPrompt(contract, scene);
        List<String> notes = new ArrayList<>();
        String rejection = null;

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            String prompt = rejection == null ? input
                    : input + "\n\n上一次的模板被拒绝，原因：\n" + rejection + "\n请修正后重新给出完整 HTML。";
            var raw = generator.generate(system, prompt, 8000);
            String html = normalize(unwrap(raw.content()), width, height, fps,
                    scene.path("background").asText("#102030"), durationMs);
            List<String> violations = inspect(html);
            if (!violations.isEmpty()) {
                rejection = String.join("；", violations);
                notes.add("第 " + attempt + " 次生成未通过静态检查：" + rejection);
                continue;
            }
            String hash = digest(html);
            String job = "tpl" + hash.substring(0, 16);
            renderer.submit(job, html, width, height, fps, durationMs);
            try {
                Object rendered = renderer.render(job);
                if (rendered instanceof TemplateRenderClient.Failure failure) {
                    rejection = "渲染失败：" + failure.message();
                    notes.add("第 " + attempt + " 次渲染失败：" + failure.code());
                    continue;
                }
                var video = (TemplateRenderClient.Rendered) rendered;
                String key = "users/" + owner + "/tasks/" + task + "/templates/" + sceneId + "/" + hash.substring(0, 16) + ".mp4";
                storage.putObject(properties.getBucket(), key, video.video(), "video/mp4");
                var signed = storage.presignBrowserGetObject(properties.getBucket(), key, Duration.ofMinutes(30));
                return new Result(scene.path("id").asText(), hash, signed.url(), signed.expiresAt().toString(),
                        video.bytes(), video.elapsedMs(), attempt, notes);
            } finally {
                renderer.discard(job);
            }
        }
        throw new IllegalStateException("模板两次都没有通过检查：" + (rejection == null ? "未知原因" : rejection));
    }

    private String systemPrompt() {
        return """
                你是一名把知识内容做成动画的视频工程师。你要为一个已经写好旁白的场景写一段可确定性渲染的 HTML。

                硬性要求（任何一条不满足都会被打回）：
                1. 输出一个完整的 HTML 文档，只用 HTML/CSS/JS(SVG 或 canvas)。不要 Markdown 代码块，不要解释。
                2. 动画库只用本地文件：<script src="./vendor/gsap.min.js"></script>。禁止任何外部 URL、CDN、字体、图片链接。
                3. 禁止 fetch、XMLHttpRequest、WebSocket、iframe、@import、动态 import。渲染环境不联网。
                4. 时间轴必须暂停并由渲染器控制：在脚本末尾写
                   window.__timelines = window.__timelines || {}; window.__timelines.main = tl;
                   其中 tl = gsap.timeline({paused: true})，不要把 timeline 直接播放。
                5. 整段动画时长等于给定 durationMs；不要提前结束，也不要在结尾留静止超过 1 秒。
                6. 画面尺寸严格等于给定 width×height，页面无滚动条，body 之外不渲染内容。
                7. 不要画字幕。底部字幕区（y > safeArea.bottom）保持干净，不要放关键内容。
                8. 只用给定的配色与字号 token，不要引入新颜色。
                9. 字体只写通用族（sans-serif / monospace），不要写具体字体名，否则静态检查会判错。
                10. 元素不要互相覆盖：同一时刻同一位置只放一个文本块，避免渲染出来字叠字。
                11. 只动画 transform（gsap 的 x/y/scale/rotate）与 opacity；不要动画 left/top/width/height/
                    margin/padding，逐帧截图引擎下这类属性会抖动，静态检查会判错。
                """;
    }

    private String userPrompt(JsonNode contract, JsonNode scene) {
        var video = contract.path("video");
        var tokens = contract.path("tokens");
        StringBuilder prompt = new StringBuilder();
        prompt.append("场景标题：").append(scene.path("title").asText()).append('\n');
        var body = scene.path("body");
        if (body.isArray() && !body.isEmpty()) {
            prompt.append("场景要点：\n");
            for (var line : body) prompt.append("- ").append(line.asText()).append('\n');
        }
        long durationMs = scene.path("durationMs").asLong();
        prompt.append("画幅：").append(video.path("width").asInt()).append('×').append(video.path("height").asInt())
                .append("，帧率 ").append(video.path("fps").asInt())
                .append("，总时长 ").append(durationMs).append(" 毫秒（")
                .append(String.format(java.util.Locale.ROOT, "%.2f", durationMs / 1000.0))
                .append(" 秒）。时间轴必须正好填满这段时长，不要提前结束。\n");
        prompt.append("配色 token：").append(tokens.path("colors")).append('\n');
        prompt.append("字号 token：").append(tokens.path("fonts")).append('\n');
        prompt.append("安全区：").append(tokens.path("safeArea"))
                .append("；字幕从 y=").append(tokens.path("subtitleZoneTop").asInt(560))
                .append(" 开始，这以下不要放内容\n");
        prompt.append("\n旁白逐句时间码（相对本幕开始，单位毫秒）。动画事件必须卡在这些时间点上：\n");
        var sentences = scene.path("sentences");
        if (sentences.isArray()) {
            for (var sentence : sentences) {
                prompt.append("- ").append(sentence.path("startMs").asLong()).append("–")
                        .append(sentence.path("endMs").asLong()).append("ms：")
                        .append(sentence.path("text").asText()).append('\n');
            }
        }
        prompt.append("""

                设计目标：把这段话里的「机制」画出来，而不是把文字放大。可以用方块表示对象、
                用连线表示路径、用编号表示请求、用高亮表示命中。每一句旁白至少对应一个视觉事件。
                画面要一直在动：除了事件动画，还要有一条持续运动的元素（流光、扫描线、进度）。
                """);
        return prompt.toString();
    }

    /**
     * 画幅与时长不能交给模型决定：上一版它按竖屏排，渲出来是 1080×1920、14 秒。
     * 渲染器只认带 data-composition-id 的舞台元素，所以这里统一收口：清掉模型自带的
     * 画幅声明，把正文包进一个尺寸与时长都由我们给定的舞台。
     */
    static String normalize(String html, int width, int height, int fps, String background, long durationMs) {
        if (html == null || html.isBlank()) return html;
        String cleaned = html
                .replaceAll("(?i)\\sdata-(?:composition-id|start|duration|width|height|fps)=\"[^\"]*\"", "");
        String stage = "<div id=\"frame\" data-composition-id=\"main\" data-start=\"0\" data-duration=\""
                + String.format(java.util.Locale.ROOT, "%.3f", durationMs / 1000.0)
                + "\" data-width=\"" + width + "\" data-height=\"" + height + "\""
                + " style=\"position:relative;width:" + width + "px;height:" + height + "px;overflow:hidden;background:"
                + background + ";\">";
        String styled = injectStyle(cleaned, "html,body{margin:0;padding:0;overflow:hidden;background:" + background + ";}");
        java.util.regex.Matcher body = java.util.regex.Pattern.compile("(?is)<body[^>]*>").matcher(styled);
        if (body.find()) {
            String withStage = styled.substring(0, body.end()) + stage + styled.substring(body.end());
            int close = withStage.toLowerCase(java.util.Locale.ROOT).lastIndexOf("</body>");
            if (close < 0) return withStage + "</div>";
            return withStage.substring(0, close) + "</div>" + withStage.substring(close);
        }
        return injectStyle("<html><body>" + stage + styled + "</div></body></html>",
                "html,body{margin:0;padding:0;overflow:hidden;background:" + background + ";}");
    }

    private static String injectStyle(String html, String css) {
        String tag = "<style>" + css + "</style>";
        int head = html.toLowerCase(java.util.Locale.ROOT).indexOf("<head>");
        if (head >= 0) {
            int at = head + "<head>".length();
            return html.substring(0, at) + tag + html.substring(at);
        }
        return tag + html;
    }

    /**
     * 模型常在文档前后加一段说明或代码围栏。只截取真正的 HTML，
     * 否则那段话会被当成正文渲染进画面（实测就出现过画面顶部的说明文字）。
     */
    static String unwrap(String content) {
        if (content == null) return "";
        String text = content.strip();
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        int document = lower.indexOf("<!doctype");
        int html = lower.indexOf("<html");
        int begin = document >= 0 && (html < 0 || document < html) ? document : html;
        int close = lower.lastIndexOf("</html>");
        if (begin >= 0 && close > begin) return text.substring(begin, close + 7).strip();
        if (text.startsWith("```")) {
            int first = text.indexOf('\n');
            if (first > 0) text = text.substring(first + 1);
            if (text.endsWith("```")) text = text.substring(0, text.length() - 3);
        }
        return text.strip();
    }

    /** 静态检查先于渲染：省掉一次渲染，也让拒绝原因可解释。 */
    static List<String> inspect(String html) {
        List<String> violations = new ArrayList<>();
        if (html == null || html.isBlank()) {
            violations.add("模板为空");
            return violations;
        }
        if (html.getBytes(StandardCharsets.UTF_8).length > MAX_HTML_BYTES) violations.add("模板超过 96KB");
        if (!html.contains("__timelines")) violations.add("缺少 window.__timelines 注册，渲染器无法控制时间轴");
        // SVG / XHTML 的命名空间是标识符，不是网络请求；先剔除再判断 URL，否则每次都会误判。
        String withoutGsap = html.replace("./vendor/gsap.min.js", "")
                .replace("http://www.w3.org/2000/svg", "")
                .replace("http://www.w3.org/1999/xlink", "")
                .replace("http://www.w3.org/1999/xhtml", "");
        for (var pattern : FORBIDDEN) {
            var matcher = pattern.matcher(withoutGsap);
            if (matcher.find()) violations.add("包含被禁止的外部依赖或调用：" + matcher.group());
        }
        return violations;
    }

    private static String digest(String html) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(html.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new IllegalStateException("无法计算模板摘要", error);
        }
    }

    /** 供控制器判断侧车是否可用。 */
    public boolean rendererReady() {
        return renderer.available();
    }

    static ObjectNode error(String code, String message) {
        return JSON.createObjectNode().put("code", code).put("message", message);
    }
}
