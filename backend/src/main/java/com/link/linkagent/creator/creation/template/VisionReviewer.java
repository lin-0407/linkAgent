package com.link.linkagent.creator.creation.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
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
import java.util.Base64;
import java.util.List;

/**
 * 画面审片：把渲染出来的帧交给多模态模型看一遍。
 *
 * 静态检查只能发现"重叠/裁切"这类可测量的问题，看不出"这画面到底讲没讲清楚"。
 * 这里补上"眼睛"：同一幕取几帧，让模型回答「有没有遮挡、字够不够大、主体空不空、机制能不能看懂」。
 *
 * 直接走 OpenAI 兼容的 chat/completions：需要带 thinking=disabled，
 * 否则推理 token 会吃满输出预算，返回 content 为空（实测踩过）。
 */
@Component
public class VisionReviewer {
    private static final Logger log = LoggerFactory.getLogger(VisionReviewer.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_FRAMES = 3;

    private final boolean enabled;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final Duration timeout;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();

    public VisionReviewer(
            @Value("${creator.template.vision.enabled:true}") boolean enabled,
            @Value("${creator.template.vision.base-url:${LLM_BASE_URL:https://api.deepseek.com}}") String baseUrl,
            @Value("${creator.template.vision.api-key:${LLM_API_KEY:}}") String apiKey,
            @Value("${creator.template.vision.model:${VISION_MODEL:${LLM_MODEL:deepseek-flash}}}") String model,
            @Value("${creator.template.vision.timeout-seconds:60}") long timeoutSeconds) {
        this.enabled = enabled;
        this.baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        this.apiKey = apiKey == null ? "" : apiKey;
        this.model = model;
        this.timeout = Duration.ofSeconds(timeoutSeconds);
    }

    /** usage 一并带回：审片也是真花钱的模型调用，账本不能只记「没调用」。 */
    public record Verdict(boolean checked, boolean passed, List<String> issues, String raw,
            int promptTokens, int completionTokens) {
        /** 没有用量信息时按 0 记：离线构造与旧调用点不必关心计费字段。 */
        public Verdict(boolean checked, boolean passed, List<String> issues, String raw) {
            this(checked, passed, issues, raw, 0, 0);
        }

        static Verdict skipped(String why) {
            return new Verdict(false, true, List.of(), why, 0, 0);
        }
    }

    public boolean available() {
        return enabled && !apiKey.isBlank() && !baseUrl.isBlank();
    }

    /** 传入同一幕的若干帧（按时间顺序），返回模型认为的问题清单。 */
    public Verdict review(List<Path> frames, String sceneTitle) {
        if (!available()) return Verdict.skipped("未配置多模态审片");
        var usable = frames.stream().filter(Files::isRegularFile).limit(MAX_FRAMES).toList();
        if (usable.isEmpty()) return Verdict.skipped("没有可用的抽帧");

        try {
            ObjectNode body = JSON.createObjectNode();
            body.put("model", model).put("max_tokens", 600).put("temperature", 0);
            // 关键：不关思考，输出预算会被推理吃光，content 直接空。
            body.putObject("thinking").put("type", "disabled");
            ArrayNode messages = body.putArray("messages");
            ObjectNode user = messages.addObject().put("role", "user");
            ArrayNode content = user.putArray("content");
            content.addObject().put("type", "text").put("text", prompt(sceneTitle, usable.size()));
            for (var frame : usable) {
                String data = "data:image/png;base64," + Base64.getEncoder().encodeToString(Files.readAllBytes(frame));
                ObjectNode image = content.addObject().put("type", "image_url");
                image.putObject("image_url").put("url", data).put("detail", "high");
            }

            var request = HttpRequest.newBuilder(URI.create(baseUrl + "/chat/completions"))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                log.info("审片请求失败 状态={}", response.statusCode());
                return Verdict.skipped("审片请求失败：" + response.statusCode());
            }
            String text = JSON.readTree(response.body()).path("choices").path(0).path("message").path("content").asText("");
            var usage = JSON.readTree(response.body()).path("usage");
            return parse(text, usage.path("prompt_tokens").asInt(0), usage.path("completion_tokens").asInt(0));
        } catch (IOException | InterruptedException error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            log.info("审片调用异常 类型={}", error.getClass().getSimpleName());
            return Verdict.skipped("审片调用异常");
        }
    }

    private String prompt(String sceneTitle, int count) {
        return """
                你是视频画面审片员。下面是同一幕动画按时间顺序的 %d 帧，场景主题：%s。

                只判断这四件事，不要评价创意：
                1. 有没有文字被遮挡、压住、裁切，或者两块文字叠在一起；
                2. 正文是否小到看不清（720p 下小于 24px）；
                3. 画面是否过空——主体内容有没有占住中间区域；
                4. 不看旁白，能不能大致看懂这里在讲什么机制。

                只输出 JSON，不要解释：{"ok": true/false, "issues": ["具体问题，最多三条"]}
                没有问题时 issues 为空数组。
                """.formatted(count, sceneTitle == null || sceneTitle.isBlank() ? "（未命名）" : sceneTitle);
    }

    Verdict parse(String text) {
        return parse(text, 0, 0);
    }

    Verdict parse(String text, int promptTokens, int completionTokens) {
        if (text == null || text.isBlank()) return Verdict.skipped("审片返回为空");
        int begin = text.indexOf('{'), end = text.lastIndexOf('}');
        if (begin < 0 || end <= begin) return Verdict.skipped("审片结论不是 JSON");
        try {
            JsonNode node = JSON.readTree(text.substring(begin, end + 1));
            // 缺少字段、字段类型不对都视为「没检查」：不能把无法解释的模型输出当成通过。
            if (!node.path("ok").isBoolean() || !node.path("issues").isArray())
                return Verdict.skipped("审片结论缺少 ok/issues 字段");
            boolean ok = node.path("ok").asBoolean(false);
            List<String> issues = new ArrayList<>();
            for (var item : node.path("issues")) {
                String value = item.asText("").strip();
                if (!value.isEmpty()) issues.add(value);
            }
            return new Verdict(true, ok && issues.isEmpty(), List.copyOf(issues), text.trim(),
                    Math.max(0, promptTokens), Math.max(0, completionTokens));
        } catch (IOException error) {
            return Verdict.skipped("审片结论 JSON 无法解析");
        }
    }
}
