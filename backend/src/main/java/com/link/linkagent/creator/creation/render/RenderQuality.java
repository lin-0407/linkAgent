package com.link.linkagent.creator.creation.render;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;

/**
 * 从产物清单里取出质量门结论。
 * 判定在渲染现场完成（渲染器 quality.py），后端只负责搬运与展示，
 * 避免同一份成片在两处各判一次、结论不一致。
 */
public final class RenderQuality {
    private static final Logger log = LoggerFactory.getLogger(RenderQuality.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private RenderQuality() { }

    /** 没有质量段（旧渲染器产物）返回 null，不编造通过结论。 */
    public static String read(RenderArtifacts artifacts) {
        var manifest = artifacts == null ? null : artifacts.files().get("manifest.json");
        if (manifest == null) return null;
        try {
            var root = JSON.readTree(manifest.path().toFile());
            var quality = root.path("quality");
            if (!quality.isObject()) return null;
            ObjectNode compact = (ObjectNode) quality;
            compact.remove("video");
            return JSON.writeValueAsString(compact);
        } catch (IOException | RuntimeException error) {
            log.info("产物清单里的质量结论无法读取，类型={}", error.getClass().getSimpleName());
            return null;
        }
    }
}
