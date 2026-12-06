package com.link.linkagent.creator.creation.template.animation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * 工具协议：system 固定文本、阶段事件、动作解析。
 *
 * <p>首版有意使用「应用层 JSON 工具协议」而不是原生 Function Calling：assistant 正文是一个受限 JSON，
 * 服务端解析后真实执行工具，再把真实结果作为 user 消息追加。这样不依赖 SDK 对 reasoning_content 的回传能力，
 * 也不会被通用结构化客户端的隐藏重试放大费用。工具是服务端真执行的能力，不是提示词里的动作名称。
 *
 * <p>system 里不放轮次、时间戳、剩余金额与 sceneId：它们属于尾消息。固定前缀越稳定，说明缓存下降时越好解释。
 */
public final class AnimationProtocol {
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final String VERSION = "anim-tools-1";

    private AnimationProtocol() { }

    /** 固定系统消息：运行时契约 + 工具参数规则 + 质量门 + 禁止事项 + 技能 core。 */
    public static String system(AnimationResourceCatalog catalog) {
        StringBuilder builder = new StringBuilder();
        builder.append("""
                你是 LinkAgent 的整片动画作者。你在同一个视频任务里按分镜顺序工作，每一幕产出一份可渲染的
                HTML/CSS/JS（GSAP）画面代码。声音与字幕不由你负责，你只做画面。

                ## 输出协议
                每次回复只输出一个 JSON 对象，不要 Markdown 围栏，不要解释文字：
                {"action":"工具名","args":{...},"note":"一句话说明这一步在改什么"}
                服务端会真实执行工具并把结果回给你。没有执行结果之前，不要假设代码已经生效。

                ## 可用工具
                1. read_video_context  args: {"sceneIds":["…"],"includeNeighbors":true}
                   读整片目标、有序分镜、逐句时间码、视觉规范、已有版本目录、邻幕首尾状态。
                2. read_skill  args: {"skillId":"explainer-story|gsap-motion|visual-review","sectionId":"core|…"}
                   读固定版本的本地技能。同一个 section 在同一上下文代次里只需读一次。
                3. search_components  args: {"intent":"…","tags":["…"],"limit":3}
                   搜已核验的本地组件，返回编号、用途与参数，不返回源码。
                4. read_component  args: {"componentId":"…","version":"…"}
                   读组件源码与参数定义。只能用目录里存在的组件，不能自己指定网上的组件名。
                5. read_scene  args: {"sceneId":"…","revisionId":"…"}
                   读某一幕的完整源码与版本状态。默认读当前正在修改的版本。
                6. write_scene  args: {"sceneId":"…","html":"完整 HTML","visualEvents":[…],"componentRefs":[…]}
                   仅用于这一幕还没有任何版本时创建完整代码。
                7. patch_scene  args: {"sceneId":"…","baseRevisionId":"…","baseSourceHash":"…","edits":[{"old":"…","new":"…"}]}
                   修改已有版本。old 必须在基准源码里精确出现一次；一次最多 12 段，总替换体积不超过 64 KiB。

                视觉事件格式（用于按旁白抽帧验证，不是质量证据）：
                [{"id":"evt-1","sentenceIndex":0,"timeMs":1200,"targetSelector":"#packet","expectedChange":"开始右移"}]

                ## 硬性要求
                1. 完整 HTML，只用 HTML/CSS/JS 与 SVG。只允许 ./vendor/gsap.min.js 与 ./vendor/kit.css 两个本地依赖；
                   禁止任何外部 URL、CDN、字体文件、图片链接，禁止 fetch / XMLHttpRequest / WebSocket / iframe / @import / 动态 import。
                2. 时间轴必须暂停并由渲染器驱动：gsap.timeline({paused:true})，结尾写
                   window.__timelines = window.__timelines || {}; window.__timelines.main = tl;
                3. 只动画 transform（x/y/scale/rotation/opacity）。动画 left/top/width/height 会抖动，检查会判错。
                4. 不要画字幕。y≥字幕区起点的位置只放极淡背景，任何文字、卡片、编号都不能越过去。
                5. 不得改变旁白、时间码、总时长、素材来源与费用授权；这些不是你能修改的字段。
                6. 已有问题反馈时只做定向修改，不要为了「更漂亮」整篇重写；已经通过检查的版本不要再动。
                7. 不要输出多段动作、不要一次改多幕、不要在 args 里塞脚本或函数。

                """);
        builder.append("## 技能 core（固定版本 ").append(catalog.bundleVersion()).append("）\n");
        for (String skillId : List.of("explainer-story", "gsap-motion", "visual-review")) {
            catalog.skill(skillId, "core").ifPresent(section ->
                    builder.append("\n### ").append(skillId).append('\n').append(section.body()).append('\n'));
        }
        builder.append("\n协议版本：").append(VERSION).append('\n');
        return builder.toString();
    }

    /** 第一条 user：冻结的整片 brief、有序分镜与原有产物目录。之后只追加事件，不重写这一段。 */
    public static String brief(JsonNode contract, String styleId, String sceneDirectory) {
        StringBuilder builder = new StringBuilder("## 整片冻结输入（不可修改）\n");
        builder.append("故事板：").append(contract.path("storyboardId").asText()).append(" 修订号 ")
                .append(contract.path("revision").asLong()).append('\n');
        var video = contract.path("video");
        builder.append("画幅 ").append(video.path("width").asInt()).append('×').append(video.path("height").asInt())
                .append("，帧率 ").append(video.path("fps").asInt()).append("，风格 ").append(styleId).append('\n');
        builder.append("配色 token：").append(contract.path("tokens").path("colors")).append('\n');
        builder.append("安全区：").append(contract.path("tokens").path("safeArea"))
                .append("；字幕区从 y=").append(contract.path("tokens").path("subtitleZoneTop").asInt(560))
                .append(" 开始\n");
        builder.append("\n## 有序分镜\n");
        ArrayNode scenes = (ArrayNode) contract.path("scenes");
        int index = 1;
        for (JsonNode scene : scenes) {
            builder.append(index++).append(". ").append(scene.path("id").asText())
                    .append(" 时长 ").append(scene.path("durationMs").asLong()).append("ms  《")
                    .append(scene.path("title").asText()).append("》");
            if ("ORIGINAL".equals(scene.path("audioMode").asText())) builder.append("（保留原声，不可替换）");
            builder.append('\n');
            for (JsonNode sentence : scene.path("sentences")) {
                builder.append("   - ").append(sentence.path("startMs").asLong()).append("–")
                        .append(sentence.path("endMs").asLong()).append("ms：")
                        .append(sentence.path("text").asText()).append('\n');
            }
        }
        builder.append("\n## 已有产物目录\n").append(sceneDirectory).append('\n');
        builder.append("""
                
                ## 工作方式
                服务端会为每一幕追加一条「阶段」消息，说明当前阶段（AUTHOR / REPAIR / VERIFY 后回报）与允许的动作。
                你只能做当前阶段允许的动作；其余动作会被服务端拒绝并计入尝试次数。
                """);
        return builder.toString();
    }

    /** 阶段事件：每幕开始、修复请求、检查结论都通过这条固定格式追加，避免每轮重写历史。 */
    public static String stage(String phase, String sceneId, String detail, String allowed) {
        ObjectNode node = JSON.createObjectNode();
        node.put("type", "stage");
        node.put("phase", phase);
        node.put("sceneId", sceneId);
        if (detail != null) node.put("detail", detail);
        node.put("allowed", allowed);
        return node.toString();
    }

    /** 工具结果：固定序列化，原样回放；不含供应商原文与密钥。 */
    public static String toolResult(String tool, String actionId, boolean ok, String code, String sceneId,
            String revisionId, String sourceHash, String message, JsonNode data) {
        ObjectNode node = JSON.createObjectNode();
        node.put("type", "tool_result");
        node.put("actionId", actionId);
        node.put("tool", tool);
        node.put("ok", ok);
        if (code != null) node.put("code", code);
        if (sceneId != null) node.put("sceneId", sceneId);
        if (revisionId != null) node.put("revisionId", revisionId);
        if (sourceHash != null) node.put("sourceHash", sourceHash);
        if (message != null) node.put("message", message);
        if (data != null) node.set("data", data);
        return node.toString();
    }

    /** 一条 OpenAI 兼容消息；历史回放时角色与正文都不改写。 */
    public static ObjectNode message(String role, String content) {
        ObjectNode node = JSON.createObjectNode();
        node.put("role", role);
        node.put("content", content);
        return node;
    }

    /** 多模态消息：图片只出现在这一次请求里，不进会话正文，也不把 base64 写进历史。 */
    public static ObjectNode userWithImages(String text, List<String> dataUrls) {
        ObjectNode node = JSON.createObjectNode();
        node.put("role", "user");
        ArrayNode content = node.putArray("content");
        content.addObject().put("type", "text").put("text", text);
        for (String url : dataUrls) {
            ObjectNode image = content.addObject().put("type", "image_url");
            image.putObject("image_url").put("url", url).put("detail", "high");
        }
        return node;
    }

    /** 一次决策。字段可空，由 action 决定哪些必填。 */
    public record Decision(String action, JsonNode args, String note, String raw) { }

    /**
     * 解析一次决策。JSON 只解析一次：不通过切换 response_format 再偷偷发一次请求。
     * 截断、空正文、非法 JSON 一律返回 null，由调用方按失败处理（这次尝试照样记账）。
     */
    public static Decision parse(String content) {
        if (content == null || content.isBlank()) return null;
        String text = content.strip();
        int begin = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (begin < 0 || end <= begin) return null;
        try {
            JsonNode node = JSON.readTree(text.substring(begin, end + 1));
            String action = node.path("action").asText("").strip();
            if (action.isEmpty()) return null;
            return new Decision(action, node.path("args"), node.path("note").asText(null), text);
        } catch (Exception error) {
            return null;
        }
    }

    /** 把报告收敛成给模型看的最小集合：最多 30 条，保留定位字段，明确告知省略了多少。 */
    public static ObjectNode findings(List<JsonNode> findings, int limit) {
        ObjectNode node = JSON.createObjectNode();
        ArrayNode items = node.putArray("findings");
        int taken = 0, omitted = 0;
        for (JsonNode finding : findings) {
            if (taken >= limit) {
                omitted++;
                continue;
            }
            ObjectNode item = items.addObject();
            item.put("severity", finding.path("severity").asText("error"));
            item.put("category", finding.path("category").asText(""));
            item.put("code", finding.path("code").asText(""));
            item.put("message", finding.path("message").asText(""));
            if (finding.hasNonNull("timeMs")) item.put("timeMs", finding.path("timeMs").asLong());
            if (finding.hasNonNull("selector")) item.put("selector", finding.path("selector").asText());
            if (finding.hasNonNull("bbox")) item.set("bbox", finding.path("bbox"));
            if (finding.hasNonNull("suggestedFix")) item.put("suggestedFix", finding.path("suggestedFix").asText());
            taken++;
        }
        node.put("count", taken);
        node.put("omittedCount", omitted);
        return node;
    }
}
