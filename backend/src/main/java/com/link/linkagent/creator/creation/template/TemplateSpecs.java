package com.link.linkagent.creator.creation.template;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * 三个标识分开算，各管一件事，混用会让「复用」和「失效」变成一笔糊涂账：
 *
 * <ul>
 *   <li>cacheKey：生成输入（故事板版本、场景契约、风格、模型与提示词版本）→ 重复点击时能不能直接复用；</li>
 *   <li>specHash：规范化 HTML + 依赖哈希 + 渲染器版本 + 画幅/帧率/帧长 → 同一份代码在环境里是否还是同一份产物；</li>
 *   <li>artifactSha256：MP4 文件本身的完整性，不等同于渲染规格。</li>
 * </ul>
 */
final class TemplateSpecs {

    private TemplateSpecs() { }

    /** 渲染规格摘要：只要 HTML、依赖或环境任一变化，就不再是同一个冻结产物。 */
    static String specHash(String html, int width, int height, int fps, long durationMs, int frames,
            String kitHash, String rendererVersion) {
        return sha256(new StringBuilder("spec.v1")
                .append('|').append(width).append('x').append(height).append('@').append(fps)
                .append('|').append(durationMs).append('|').append(frames)
                .append('|').append(kitHash)
                .append('|').append(rendererVersion)
                .append('|').append(sha256(html == null ? "" : html))
                .toString());
    }

    /**
     * 生成缓存键。刻意不含模型输出，才能在调用模型之前判断「这一批输入是不是已经生成过」。
     * 风格提示与模型版本必须进来：换了皮肤或换了模型，旧产物不能算同一版。
     */
    static String cacheKey(String storyboardId, long revision, String sceneJson, String tokensJson,
            String styleId, String stylePrompt, String modelVersion) {
        return sha256(new StringBuilder("cache.v1")
                .append('|').append(storyboardId).append('@').append(revision)
                .append('|').append(sha256(sceneJson == null ? "" : sceneJson))
                .append('|').append(sha256(tokensJson == null ? "" : tokensJson))
                .append('|').append(styleId)
                .append('|').append(sha256(stylePrompt == null ? "" : stylePrompt))
                .append('|').append(modelVersion == null ? "" : modelVersion)
                .toString());
    }

    static String sha256(String value) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new IllegalStateException("无法计算摘要", error);
        }
    }
}
