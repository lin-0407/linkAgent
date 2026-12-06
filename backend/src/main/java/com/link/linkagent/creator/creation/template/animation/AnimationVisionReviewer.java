package com.link.linkagent.creator.creation.template.animation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.link.linkagent.creator.creation.template.TemplateRenderClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * 审片：把按事件抽出的帧交给多模态模型，看「讲清楚没有」，而不是猜像素。
 *
 * <p>与旧的 {@code VisionReviewer} 的区别有三点，都是这次必须补的：
 * <ol>
 *   <li>输入包含逐句时间码与作者声明的视觉事件，模型能判断「第 4.2 秒那句话对应的事有没有发生」；</li>
 *   <li>每次调用都经 {@link AnimationCallLedger}，预留/结算/未知和其他物理调用同一套账；</li>
 *   <li>输出按 P1/P2 分级并绑定到具体帧，供编排器转成定向补丁。</li>
 * </ol>
 *
 * <p>精确像素、字号、对比度与 DOM 遮挡以运行时测量为准；这里只判语义、焦点、时间对应与可读性，
 * 不拿截图断言 23px/24px 这种精确值。
 */
@Component
public class AnimationVisionReviewer {
    private static final Logger log = LoggerFactory.getLogger(AnimationVisionReviewer.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final boolean enabled;
    private final AnimationCallLedger ledger;
    private final AnimationProperties properties;

    public AnimationVisionReviewer(@Value("${creator.template.vision.enabled:true}") boolean enabled,
            AnimationCallLedger ledger, AnimationProperties properties) {
        this.enabled = enabled;
        this.ledger = ledger;
        this.properties = properties;
    }

    /** 一条审片问题；suggestedChange 直接作为补丁意图，preserve 列出不许动的部分。 */
    public record Issue(String severity, Long timeMs, String target, String problem, String suggestedChange,
            List<String> preserve, String evidenceFrameRef) { }

    /** costCny 是这一次审片的真实结算金额；未执行时为 0，由调用方累加到本幕费用。 */
    public record Verdict(boolean checked, boolean passed, List<Issue> issues, long promptTokens,
            long completionTokens, String raw, java.math.BigDecimal costCny) {
        static Verdict skipped(String reason) {
            return new Verdict(false, false, List.of(), 0, 0, reason, java.math.BigDecimal.ZERO);
        }

        Verdict withCost(java.math.BigDecimal amount) {
            return new Verdict(checked, passed, issues, promptTokens, completionTokens, raw,
                    amount == null ? java.math.BigDecimal.ZERO : amount);
        }

        public boolean blocking() {
            return issues.stream().anyMatch(issue -> "P1".equalsIgnoreCase(issue.severity()));
        }

        /** 写进模板 vision_json 的稳定形状：与旧结构兼容（checked/passed/issues 字符串数组）。 */
        public String json() {
            ObjectNode node = JSON.createObjectNode().put("checked", checked).put("passed", passed);
            ArrayNode list = node.putArray("issues");
            for (Issue issue : issues) {
                list.add((issue.severity() == null ? "" : issue.severity() + "：") + issue.problem()
                        + (issue.suggestedChange() == null ? "" : "；建议：" + issue.suggestedChange()));
            }
            ArrayNode structured = node.putArray("structured");
            for (Issue issue : issues) {
                ObjectNode item = structured.addObject();
                item.put("severity", issue.severity());
                if (issue.timeMs() != null) item.put("timeMs", issue.timeMs());
                item.put("target", issue.target());
                item.put("problem", issue.problem());
                item.put("suggestedChange", issue.suggestedChange());
                ArrayNode preserve = item.putArray("preserve");
                issue.preserve().forEach(preserve::add);
            }
            if (!checked) node.put("note", raw);
            return node.toString();
        }
    }

    public boolean available() {
        return enabled;
    }

    /**
     * 审一次。frames 已按时间排序，且与 revision 的源码摘要绑定；
     * 同一份源码只审一次，改了代码旧结论全部失效。
     */
    public Verdict review(AnimationCallLedger.CallRequest base, List<TemplateRenderClient.Frame> frames,
            String sceneTitle, List<String> sentences, List<AnimationFramePlanner.VisualEvent> events) {
        if (!enabled) return Verdict.skipped("未配置多模态审片");
        List<TemplateRenderClient.Frame> usable = new ArrayList<>();
        for (TemplateRenderClient.Frame frame : frames) {
            if (usable.size() >= Math.min(properties.getMaxVisionFrames(), 8)) break;
            if (frame != null && frame.file() != null && Files.isRegularFile(frame.file())) usable.add(frame);
        }
        if (usable.isEmpty()) return Verdict.skipped("没有可用的抽帧");
        List<String> urls = new ArrayList<>();
        try {
            for (TemplateRenderClient.Frame frame : usable) {
                urls.add("data:image/png;base64," + Base64.getEncoder().encodeToString(Files.readAllBytes(frame.file())));
            }
        } catch (IOException error) {
            return Verdict.skipped("抽帧读取失败");
        }
        List<JsonNode> messages = List.of(AnimationProtocol.userWithImages(
                prompt(sceneTitle, sentences, events, usable), urls));
        AnimationCallLedger.Outcome outcome;
        try {
            outcome = ledger.call(new AnimationCallLedger.CallRequest(base.sessionId(), base.runId(), base.taskId(),
                    base.ownerId(), base.boardId(), base.sceneId(), AnimationModels.CallKind.VISION,
                    base.attemptNo(), properties.getVisionMaxTokens(), base.estimatedInputTokens(), null, messages,
                    false, base.authorizedCny(), Math.min(base.timeoutSeconds(), properties.getModelTimeoutSeconds())));
        } catch (AnimationCallLedger.BudgetStop stop) {
            return Verdict.skipped("审片未执行：" + stop.getMessage());
        }
        var response = outcome.response();
        if (!response.usable()) {
            log.info("审片没有可用结论 场景={} 原因={}", base.sceneId(), response.code());
            return Verdict.skipped("审片调用失败：" + response.code());
        }
        return parse(response.content(), response.promptTokens(), response.completionTokens())
                .withCost(outcome.amount());
    }

    private String prompt(String sceneTitle, List<String> sentences, List<AnimationFramePlanner.VisualEvent> events,
            List<TemplateRenderClient.Frame> frames) {
        StringBuilder builder = new StringBuilder();
        builder.append("你是视频画面审片员。下面是同一幕动画按时间顺序的 ")
                .append(frames.size()).append(" 帧。场景主题：")
                .append(sceneTitle == null || sceneTitle.isBlank() ? "（未命名）" : sceneTitle).append("\n\n");
        builder.append("## 这一幕的旁白时间码\n");
        for (int index = 0; index < sentences.size(); index++)
            builder.append("- 第 ").append(index + 1).append(" 句：").append(sentences.get(index)).append('\n');
        builder.append("\n## 作者声明的视觉事件\n");
        for (AnimationFramePlanner.VisualEvent event : events) {
            builder.append("- ").append(event.id()).append(" 在 ").append(event.timeMs()).append("ms 作用于 ")
                    .append(event.targetSelector()).append("，预期：").append(event.expectedChange()).append('\n');
        }
        builder.append("\n## 帧对应的时刻\n");
        for (TemplateRenderClient.Frame frame : frames)
            builder.append("- ").append(frame.timeMs()).append("ms（").append(frame.ref()).append("）\n");
        builder.append("""
                
                ## 只看这几件事
                1. 有没有文字被遮挡、压住、裁切，或者两块文字叠在一起；
                2. 旁白说到的时候，画面对应位置的状态有没有真的变（时间对应）；
                3. 不看旁白，能不能大致看懂这里在讲什么机制；焦点是不是明确；
                4. 相邻帧之间有没有跳变、残留、明显的时间漂移。
                不要评价创意，不要猜精确字号与像素值——那些由运行时测量负责。

                只输出 JSON：
                {"checked":true,"passed":true/false,
                 "coverage":{"framesReviewed":N,"eventsReviewed":["evt-1"]},
                 "issues":[{"severity":"P1|P2","timeMs":4200,"target":"#selector","problem":"…",
                            "suggestedChange":"…","preserve":["配色","标题位置"],"evidenceFrameId":"frame-…"}]}
                P1 表示必须修（遮挡、错位、状态没变），P2 表示建议（焦点、留白）。没问题时 issues 为空数组。
                """);
        return builder.toString();
    }

    Verdict parse(String text, Integer promptTokens, Integer completionTokens) {
        if (text == null || text.isBlank()) return Verdict.skipped("审片返回为空");
        int begin = text.indexOf('{'), end = text.lastIndexOf('}');
        if (begin < 0 || end <= begin) return Verdict.skipped("审片结论不是 JSON");
        try {
            JsonNode node = JSON.readTree(text.substring(begin, end + 1));
            // 字段缺失或类型不对都算「没检查」：不能把无法解释的模型输出当成通过。
            if (!node.path("checked").isBoolean() || !node.path("passed").isBoolean())
                return Verdict.skipped("审片结论缺少 checked/passed 字段");
            List<Issue> issues = new ArrayList<>();
            for (JsonNode item : node.path("issues")) {
                String problem = item.path("problem").asText("").strip();
                if (problem.isEmpty()) continue;
                List<String> preserve = new ArrayList<>();
                for (JsonNode value : item.path("preserve")) preserve.add(value.asText(""));
                issues.add(new Issue(item.path("severity").asText("P1"),
                        item.hasNonNull("timeMs") ? item.path("timeMs").asLong() : null,
                        item.path("target").asText(null), problem, item.path("suggestedChange").asText(null),
                        List.copyOf(preserve), item.path("evidenceFrameId").asText(null)));
            }
            boolean checked = node.path("checked").asBoolean(false);
            boolean passed = checked && node.path("passed").asBoolean(false) && issues.isEmpty();
            return new Verdict(checked, passed, List.copyOf(issues),
                    promptTokens == null ? 0 : promptTokens, completionTokens == null ? 0 : completionTokens, text,
                    java.math.BigDecimal.ZERO);
        } catch (Exception error) {
            return Verdict.skipped("审片结论 JSON 无法解析");
        }
    }
}
