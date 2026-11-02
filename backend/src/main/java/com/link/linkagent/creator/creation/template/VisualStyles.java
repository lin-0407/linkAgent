package com.link.linkagent.creator.creation.template;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 视觉风格预设。
 *
 * 只开放「皮肤」：底色、面板质感、圆角、网格、光晕、强调色。
 * 结构（面板、流程、状态语义、字幕安全区）不开放——那是视频能被看懂的前提。
 * 每个预设同时给一段提示词，告诉模型这套风格该做什么、不该做什么。
 */
public final class VisualStyles {

    public record Style(String id, String label, String summary, Map<String, String> vars, String prompt) {
        /** 自由模式：不注入固定皮肤，也不要求套 kit.css 的类。 */
        public boolean free() {
            return "free".equals(id);
        }
    }

    private static final String DEFAULT_ID = "free";

    private static final List<Style> ALL = List.of(
            new Style("free", "自由发挥", "不套固定皮肤，画面由这一条内容决定（默认，最不容易同质化）",
                    Map.of(), """
                            风格：由你决定。不要套用固定的深色卡片模板，也不要每条都长成「左边一个框、右边一个框」。
                            根据这一段讲的东西，自己选构图：可以是时间轴、分层堆叠、单点放大、代码块与执行结果并排、
                            数据流从一处流向另一处、状态机、对照表……选能让人一眼看懂机制的那种。
                            配色自定，但要保证文字对比度足够、画面不花。"""),
            new Style("tech-dark", "深色玻璃", "深色底 + 玻璃面板 + 暖金强调，默认风格",
                    Map.of(), """
                            风格：深色技术演示。深蓝黑底、玻璃质感面板、暖金强调色。
                            可以有柔和光晕与极淡网格，但都不许盖过内容。"""),

            new Style("blueprint", "工程蓝图", "深蓝底 + 细线框 + 可见网格，像系统架构图",
                    vars(b -> {
                        b.put("--kit-ground", "#081626");
                        b.put("--kit-panel", "#0d2136");
                        b.put("--kit-ink", "#e9f2ff");
                        b.put("--kit-muted", "#a9c1de");
                        b.put("--kit-accent", "#6db3f2");
                        b.put("--kit-ok", "#7fe0b0");
                        b.put("--kit-radius", "8px");
                        b.put("--kit-tint", "109, 179, 242");
                        b.put("--kit-grid-color", "rgba(109, 179, 242, 0.10)");
                        b.put("--kit-panel-bg", "linear-gradient(180deg, rgba(13, 33, 54, 0.94), rgba(9, 22, 37, 0.94))");
                        b.put("--kit-panel-border", "rgba(109, 179, 242, 0.30)");
                        b.put("--kit-panel-shadow", "inset 0 0 0 1px rgba(109, 179, 242, 0.10)");
                        b.put("--kit-panel-sheen", "rgba(109, 179, 242, 0.05)");
                        b.put("--kit-glow-a", "rgba(109, 179, 242, 0.10)");
                        b.put("--kit-glow-b", "rgba(109, 179, 242, 0.04)");
                        b.put("--kit-wire", "rgba(109, 179, 242, 0.35)");
                    }), """
                            风格：工程蓝图。深蓝底、可见网格、面板是细线框而不是卡片。
                            不要投影、不要柔光、不要大圆角；靠线条、角标、等宽数字表达「这是系统结构图」。
                            网格可以比其它风格更明显一点，但文字区域要留出干净的底。"""),

            new Style("light-doc", "浅色文档", "白底卡片 + 深色字，像产品文档里的插图",
                    vars(b -> {
                        b.put("--kit-ground", "#f3f5f9");
                        b.put("--kit-panel", "#ffffff");
                        b.put("--kit-ink", "#10151c");
                        b.put("--kit-muted", "#55606f");
                        b.put("--kit-accent", "#a8631a");
                        // 芯片字号小，强调色要再深一档才能过 AA。
                        b.put("--kit-accent-strong", "#7a4410");
                        b.put("--kit-ok", "#1d7a52");
                        b.put("--kit-radius", "12px");
                        b.put("--kit-tint", "16, 21, 28");
                        b.put("--kit-grid-color", "rgba(16, 21, 28, 0.05)");
                        b.put("--kit-panel-bg", "#ffffff");
                        b.put("--kit-panel-border", "rgba(16, 21, 28, 0.12)");
                        b.put("--kit-panel-shadow", "0 16px 38px rgba(16, 21, 28, 0.10), inset 0 1px 0 #ffffff");
                        b.put("--kit-panel-sheen", "rgba(16, 21, 28, 0.02)");
                        b.put("--kit-glow-a", "rgba(214, 162, 84, 0.12)");
                        b.put("--kit-glow-b", "rgba(96, 148, 210, 0.10)");
                        b.put("--kit-wire", "rgba(16, 21, 28, 0.25)");
                    }), """
                            风格：浅色文档。白底卡片、深色字、轻阴影，像产品文档里的一张示意图。
                            不要发光、不要霓虹、不要深色蒙版；强调色只用于当前状态。
                            适合需要投屏或打印的场景，对比度优先于氛围。"""),

            new Style("terminal", "终端绿", "近黑底 + 单色绿 + 方角，像 TUI 录屏",
                    vars(b -> {
                        b.put("--kit-ground", "#05080a");
                        b.put("--kit-panel", "#080d11");
                        b.put("--kit-ink", "#dff7e6");
                        b.put("--kit-muted", "#86b79a");
                        b.put("--kit-accent", "#79e0a8");
                        b.put("--kit-ok", "#79e0a8");
                        b.put("--kit-radius", "4px");
                        b.put("--kit-tint", "121, 224, 168");
                        b.put("--kit-grid-color", "rgba(121, 224, 168, 0.05)");
                        b.put("--kit-panel-bg", "#080d11");
                        b.put("--kit-panel-border", "rgba(121, 224, 168, 0.18)");
                        b.put("--kit-panel-shadow", "none");
                        b.put("--kit-panel-sheen", "rgba(121, 224, 168, 0.03)");
                        b.put("--kit-glow-a", "rgba(121, 224, 168, 0.06)");
                        b.put("--kit-glow-b", "rgba(121, 224, 168, 0.02)");
                        b.put("--kit-wire", "rgba(121, 224, 168, 0.30)");
                    }), """
                            风格：终端。近黑底、单色绿、方角、等宽数字。
                            像一段 TUI 操作的录屏，不要彩色渐变、不要圆润卡片、不要装饰图形。"""),

            new Style("editorial", "编辑排版", "去边框去阴影，用留白与细线组织",
                    vars(b -> {
                        b.put("--kit-ground", "#14161a");
                        b.put("--kit-panel", "#14161a");
                        b.put("--kit-ink", "#f3f4f6");
                        b.put("--kit-muted", "#a6acb8");
                        b.put("--kit-accent", "#e0b25e");
                        b.put("--kit-ok", "#8ed8b0");
                        b.put("--kit-radius", "2px");
                        b.put("--kit-tint", "255, 255, 255");
                        b.put("--kit-grid-color", "transparent");
                        b.put("--kit-panel-bg", "transparent");
                        b.put("--kit-panel-border", "transparent");
                        b.put("--kit-panel-shadow", "inset 0 -1px 0 rgba(255, 255, 255, 0.12)");
                        b.put("--kit-panel-sheen", "transparent");
                        b.put("--kit-glow-a", "rgba(224, 178, 94, 0.05)");
                        b.put("--kit-glow-b", "transparent");
                        b.put("--kit-wire", "rgba(255, 255, 255, 0.20)");
                        // 这套风格没有边框，焦点改用底部粗线，避免又长出一条描边。
                        b.put("--kit-focus-border", "transparent");
                        b.put("--kit-focus-ring", "inset 0 -2px 0 rgba(224, 178, 94, 0.85)");
                    }), """
                            风格：编辑排版。没有边框、没有阴影、没有网格，用留白和一条细分割线组织内容。
                            像杂志插页：克制到只剩文字、编号与线。画面靠位置关系而不是装饰建立秩序。""")
    );

    private VisualStyles() { }

    public static List<Style> all() {
        return ALL;
    }

    public static String defaultId() {
        return DEFAULT_ID;
    }

    /** 未知风格回落默认，避免旧数据或拼写错误让生成直接失败。 */
    public static Style resolve(String id) {
        if (id == null || id.isBlank()) return ALL.get(0);
        return ALL.stream().filter(style -> style.id().equals(id)).findFirst().orElse(ALL.get(0));
    }

    private static Map<String, String> vars(java.util.function.Consumer<Map<String, String>> customizer) {
        Map<String, String> map = new LinkedHashMap<>();
        customizer.accept(map);
        return Map.copyOf(map);
    }
}
