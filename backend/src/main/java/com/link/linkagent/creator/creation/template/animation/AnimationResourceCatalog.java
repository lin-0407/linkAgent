package com.link.linkagent.creator.creation.template.animation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 固定版本的本地技能与组件目录。
 *
 * <p>只访问 classpath 里 {@code creator-animation/} 这一个命名空间：模型不能传任意路径、在线 URL，
 * 也不能触发 npm 安装或在线 catalog 更新。加载时按 manifest 记录的摘要逐个校验，
 * 摘要不符时把该资源标为未核验并打日志——降级要看得见，不能装作通过。
 *
 * <p>技能按 section 读取：core 是每次都要用到的底线规则，其余按需读，避免把全部正文塞进 system。
 */
@Component
public class AnimationResourceCatalog {
    private static final Logger log = LoggerFactory.getLogger(AnimationResourceCatalog.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ROOT = "creator-animation/";

    private final JsonNode manifest;
    private final Map<String, SkillSection> skills = new LinkedHashMap<>();
    private final Map<String, Component> components = new LinkedHashMap<>();

    public record SkillSection(String skillId, String version, String scope, String sectionId, String title,
            String body, String registryHash, String actualHash, boolean verified) { }

    public record Component(String componentId, String version, String purpose, List<String> tags,
            JsonNode schema, String previewRef, String file) { }

    public record ComponentSource(String componentId, String version, String code, JsonNode params,
            boolean verified) { }

    public AnimationResourceCatalog() {
        JsonNode loaded;
        try {
            loaded = JSON.readTree(read("manifest.json"));
        } catch (IOException error) {
            // 资源缺失不让应用起不来，但必须留下明确记录：此时 read_skill 会返回不可用。
            log.error("动画资源清单无法读取，技能与组件将不可用：{}", error.getMessage());
            loaded = JSON.createObjectNode();
        }
        this.manifest = loaded;
        for (JsonNode skill : manifest.path("skills")) {
            for (JsonNode section : skill.path("sections")) {
                String body = readQuietly(section.path("file").asText(""));
                String actual = body == null ? "" : sha256(body);
                String expected = section.path("localHash").asText("");
                boolean verified = !actual.isEmpty() && actual.equalsIgnoreCase(expected);
                if (!verified) log.warn("动画技能摘要不匹配 技能={} 段={}", skill.path("skillId").asText(),
                        section.path("sectionId").asText());
                SkillSection value = new SkillSection(skill.path("skillId").asText(""),
                        skill.path("version").asText("0"), skill.path("scope").asText("scene-authoring"),
                        section.path("sectionId").asText("core"), section.path("title").asText(""),
                        body == null ? "" : body, expected, actual, verified);
                skills.put(value.skillId() + "/" + value.sectionId(), value);
            }
        }
        for (JsonNode component : manifest.path("components")) {
            JsonNode schema = JSON.createObjectNode();
            try {
                schema = JSON.readTree(read(component.path("schema").asText("")));
            } catch (IOException error) {
                log.warn("动画组件参数定义无法读取 组件={}", component.path("componentId").asText());
            }
            List<String> tags = new ArrayList<>();
            for (JsonNode tag : component.path("tags")) tags.add(tag.asText(""));
            Component value = new Component(component.path("componentId").asText(""),
                    component.path("version").asText("0"), component.path("purpose").asText(""), List.copyOf(tags),
                    schema, component.path("previewRef").asText(""), component.path("file").asText(""));
            components.put(value.componentId() + "@" + value.version(), value);
        }
        log.info("动画资源加载完成 版本={} 技能段={} 组件={}", bundleVersion(), skills.size(), components.size());
    }

    public String bundleVersion() {
        return manifest.path("bundleVersion").asText("unknown");
    }

    public String protocolVersion() {
        return manifest.path("protocolVersion").asText("anim-tools-1");
    }

    public List<String> skillIds() {
        return skills.values().stream().map(SkillSection::skillId).distinct().toList();
    }

    public Optional<SkillSection> skill(String skillId, String sectionId) {
        return Optional.ofNullable(skills.get(skillId + "/" + (sectionId == null || sectionId.isBlank() ? "core" : sectionId)));
    }

    /** 按意图做关键字打分：首版用本地静态索引，不引入向量库。 */
    public List<Component> search(String intent, List<String> tags, int limit) {
        int max = Math.max(1, Math.min(5, limit));
        String text = normalize(intent) + " " + normalize(String.join(" ", tags == null ? List.of() : tags));
        List<Component> ranked = new ArrayList<>(components.values());
        ranked.sort((left, right) -> Integer.compare(score(right, text), score(left, text)));
        return ranked.subList(0, Math.min(max, ranked.size()));
    }

    private static int score(Component component, String text) {
        if (text.isBlank()) return 0;
        int total = 0;
        String haystack = normalize(component.purpose()) + " " + normalize(String.join(" ", component.tags()));
        for (String token : tokens(text)) {
            if (token.length() < 2) continue;
            if (haystack.contains(token)) total += token.length();
        }
        return total;
    }

    private static List<String> tokens(String text) {
        List<String> result = new ArrayList<>();
        for (String part : text.split("[^0-9a-zA-Z\\u4e00-\\u9fa5]+")) {
            if (!part.isBlank()) result.add(part);
        }
        // 中文没有空格：两字滑窗让「请求传递」这类查询能命中「请求」「传递」。
        for (String part : List.copyOf(result)) {
            for (int index = 0; index + 2 <= part.length(); index++) {
                result.add(part.substring(index, index + 2));
            }
        }
        return result;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.toLowerCase(java.util.Locale.ROOT);
    }

    public Optional<ComponentSource> component(String componentId, String version) {
        Component component = components.get(componentId + "@" + version);
        if (component == null) return Optional.empty();
        String code = readQuietly(component.file());
        JsonNode manifestRow = null;
        for (JsonNode row : manifest.path("components")) {
            if (componentId.equals(row.path("componentId").asText())) manifestRow = row;
        }
        boolean verified = code != null && manifestRow != null
                && sha256(code).equalsIgnoreCase(manifestRow.path("localHash").asText(""));
        return Optional.of(new ComponentSource(component.componentId(), component.version(), code, component.schema(),
                verified));
    }

    private static String read(String path) throws IOException {
        try (InputStream stream = new ClassPathResource(ROOT + path).getInputStream()) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String readQuietly(String path) {
        if (path == null || path.isBlank()) return null;
        try {
            return read(path);
        } catch (IOException error) {
            log.warn("动画资源缺失 路径={}", path);
            return null;
        }
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new IllegalStateException("运行环境不支持摘要", error);
        }
    }
}
