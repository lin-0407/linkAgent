package com.link.linkagent.creator.creation.template;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 风格覆盖项：强调色、圆角、网格强度。
 *
 * <p>只开放这三个维度是有意的：它们决定「看起来像哪一类东西」，但不会破坏结构。
 * 字号、间距、信息层级仍然由模板与设计系统决定——那些一旦被随手改，
 * 画面就从「风格不同」变成「读不清」。
 *
 * <p>覆盖值参与缓存键与渲染规格：改了风格就生成新模板，旧模板不会被静默复用。
 */
public record VisualStyleOverrides(String accent, Integer radius, BigDecimal grid) {

    public static final VisualStyleOverrides NONE = new VisualStyleOverrides(null, null, null);
    private static final Pattern HEX = Pattern.compile("^#[0-9a-fA-F]{6}$");
    private static final Pattern RGBA = Pattern.compile(
            "^rgba?\\(\\s*(\\d{1,3})\\s*,\\s*(\\d{1,3})\\s*,\\s*(\\d{1,3})(?:\\s*,\\s*([0-9.]+))?\\s*\\)$");

    /** 入参来自接口，必须先归一：非法值退回「跟随预设」，而不是把坏值写进渲染。 */
    public static VisualStyleOverrides of(String accent, Integer radius, BigDecimal grid) {
        String color = accent != null && HEX.matcher(accent.strip()).matches()
                ? accent.strip().toLowerCase(java.util.Locale.ROOT) : null;
        Integer corner = radius != null && radius >= 0 && radius <= 24 ? radius : null;
        BigDecimal opacity = grid != null && grid.signum() >= 0 && grid.compareTo(BigDecimal.ONE) <= 0
                ? grid.stripTrailingZeros() : null;
        return new VisualStyleOverrides(color, corner, opacity);
    }

    public boolean empty() {
        return accent == null && radius == null && grid == null;
    }

    /** 缓存键的一部分：空值也要有稳定表示，不能让 null 与 "none" 算出同一个键。 */
    public String signature() {
        if (empty()) return "none";
        return "accent=" + (accent == null ? "-" : accent)
                + "|radius=" + (radius == null ? "-" : radius)
                + "|grid=" + (grid == null ? "-" : grid.toPlainString());
    }

    /** 写进提示词的要求：自由模式不使用 kit 变量，只能靠文字约束。 */
    public String promptHint() {
        if (empty()) return "";
        StringBuilder builder = new StringBuilder();
        if (accent != null) builder.append("强调色固定使用 ").append(accent)
                .append("（只用于当前状态与关键数据，不要铺满整屏）；\n");
        if (radius != null) builder.append(radius == 0 ? "所有元素直角，不要圆角；\n"
                : "圆角统一控制在 " + radius + "px 以内；\n");
        if (grid != null) builder.append(grid.signum() == 0 ? "不要绘制网格或扫描线；\n"
                : "允许极淡网格，透明度约 " + grid.toPlainString() + "；\n");
        return builder.toString();
    }

    /**
     * 把覆盖值折算成 kit.css 的变量。网格颜色从预设值里取 RGB，只替换 alpha：
     * 直接写 rgba(255,255,255,x) 会在浅色风格上得到一条几乎看不见的白线。
     */
    public Map<String, String> apply(Map<String, String> vars) {
        Map<String, String> result = new LinkedHashMap<>(vars == null ? Map.of() : vars);
        if (accent != null) {
            result.put("--kit-accent", accent);
            String rgb = hexToRgb(accent);
            if (rgb != null) result.put("--kit-tint", rgb);
            // 芯片字号小，强调色压深一档才稳过对比度；用户选的颜色不能直接被判不合格。
            result.put("--kit-accent-strong", darken(accent, 0.22));
        }
        if (radius != null) result.put("--kit-radius", radius + "px");
        if (grid != null) {
            String base = result.getOrDefault("--kit-grid-color", "rgba(255,255,255,0.06)");
            result.put("--kit-grid-color", withAlpha(base, grid));
        }
        return result;
    }

    private static String withAlpha(String value, BigDecimal alpha) {
        if (value == null || "transparent".equalsIgnoreCase(value.strip()))
            return "rgba(255,255,255," + alpha.toPlainString() + ")";
        Matcher matcher = RGBA.matcher(value.strip());
        if (!matcher.matches()) return value;
        return "rgba(" + matcher.group(1) + "," + matcher.group(2) + "," + matcher.group(3) + ","
                + alpha.toPlainString() + ")";
    }

    private static String hexToRgb(String hex) {
        if (hex == null || !HEX.matcher(hex).matches()) return null;
        return Integer.parseInt(hex.substring(1, 3), 16) + ", "
                + Integer.parseInt(hex.substring(3, 5), 16) + ", "
                + Integer.parseInt(hex.substring(5, 7), 16);
    }

    private static String darken(String hex, double ratio) {
        if (hex == null || !HEX.matcher(hex).matches()) return hex;
        StringBuilder builder = new StringBuilder("#");
        for (int i = 0; i < 3; i++) {
            int value = Integer.parseInt(hex.substring(1 + i * 2, 3 + i * 2), 16);
            builder.append(String.format("%02x", Math.max(0, (int) Math.round(value * (1 - ratio)))));
        }
        return builder.toString();
    }
}
