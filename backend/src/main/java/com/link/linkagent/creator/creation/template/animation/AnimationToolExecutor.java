package com.link.linkagent.creator.creation.template.animation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.link.linkagent.creator.creation.template.CreationTemplate;
import com.link.linkagent.creator.creation.template.SceneTemplateService;
import com.link.linkagent.creator.creation.template.TemplateRegistry;
import com.link.linkagent.creator.creation.template.TemplateRenderClient;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.Revision;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 工具执行器：模型只能通过这里做事，参数、阶段与归属都由服务端校验。
 *
 * <p>白名单是硬边界：工具名不存在、阶段不允许、sceneId 不属于本次运行、源码超限、补丁不唯一，
 * 都在这里被拒绝并返回受控 code。提示词里的「不要做 X」只是提示，真正拦住的是这一段代码。
 *
 * <p>本地工具不产生费用，也不写调用账本；只有模型请求才记账，避免把工具往返算成付费调用。
 */
@Service
@ConditionalOnProperty(prefix = "creator.media", name = "enabled", havingValue = "true")
public class AnimationToolExecutor {
    private static final Logger log = LoggerFactory.getLogger(AnimationToolExecutor.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final AnimationRevisionService revisions;
    private final AnimationResourceCatalog catalog;
    private final TemplateRenderClient renderer;
    private final SceneTemplateService templates;
    private final TemplateRegistry registry;
    private final AnimationProperties properties;

    public AnimationToolExecutor(AnimationRevisionService revisions, AnimationResourceCatalog catalog,
            TemplateRenderClient renderer, SceneTemplateService templates, TemplateRegistry registry,
            AnimationProperties properties) {
        this.revisions = revisions;
        this.catalog = catalog;
        this.renderer = renderer;
        this.templates = templates;
        this.registry = registry;
        this.properties = properties;
    }

    /** 一次执行的上下文：场景、准备结果与固定身份都由服务端提供，模型无法篡改。 */
    public record Context(String runId, String sessionId, String taskId, String ownerId, String boardId,
            long inputEpoch, long contextEpoch, String sceneId, SceneTemplateService.Preparation preparation) { }

    public record Outcome(boolean ok, String code, String message, JsonNode data, String revisionId,
            String sourceHash) {
        static Outcome fail(String code, String message) { return new Outcome(false, code, message, null, null, null); }
    }

    public record CheckReport(boolean checked, boolean passed, List<JsonNode> findings, String raw, long elapsedMs) { }

    public record PreviewReport(boolean ok, List<TemplateRenderClient.Frame> frames, String manifestJson,
            String code) { }

    // ------------------------------------------------------------ 模型动作

    /** 模型动作分发。阶段检查在编排器做，这里只做参数与归属校验。 */
    public Outcome execute(String action, JsonNode args, Context ctx) throws Exception {
        return switch (action) {
            case "read_video_context" -> readVideoContext(args, ctx);
            case "read_skill" -> readSkill(args);
            case "search_components" -> searchComponents(args);
            case "read_component" -> readComponent(args);
            case "read_scene" -> readScene(args, ctx);
            case "write_scene" -> writeScene(args, ctx);
            case "patch_scene" -> patchScene(args, ctx);
            default -> Outcome.fail("TOOL_NOT_ALLOWED", "不支持的动作：" + action);
        };
    }

    private Outcome readSkill(JsonNode args) {
        String skillId = args.path("skillId").asText("");
        String sectionId = args.path("sectionId").asText("core");
        var section = catalog.skill(skillId, sectionId);
        if (section.isEmpty()) {
            ObjectNode data = JSON.createObjectNode();
            ArrayNode ids = data.putArray("skills");
            catalog.skillIds().forEach(ids::add);
            data.put("hint", "只能用目录里的技能与段，不能传路径或 URL");
            return new Outcome(false, "SKILL_NOT_FOUND", "没有这个技能或段", data, null, null);
        }
        var value = section.get();
        ObjectNode data = JSON.createObjectNode();
        data.put("skillId", value.skillId()).put("version", value.version()).put("scope", value.scope())
                .put("sectionId", value.sectionId()).put("title", value.title())
                .put("verified", value.verified()).put("hash", value.actualHash());
        data.put("body", value.body());
        return new Outcome(true, "OK", null, data, null, null);
    }

    private Outcome searchComponents(JsonNode args) {
        int limit = args.path("limit").asInt(3);
        List<String> tags = new ArrayList<>();
        for (JsonNode tag : args.path("tags")) tags.add(tag.asText(""));
        var found = catalog.search(args.path("intent").asText(""), tags, limit);
        ObjectNode data = JSON.createObjectNode();
        ArrayNode items = data.putArray("components");
        for (var component : found) {
            ObjectNode item = items.addObject();
            item.put("componentId", component.componentId()).put("version", component.version())
                    .put("purpose", component.purpose()).put("previewRef", component.previewRef());
            ArrayNode tagArray = item.putArray("tags");
            component.tags().forEach(tagArray::add);
            ArrayNode params = item.putArray("params");
            for (JsonNode param : component.schema().path("params")) {
                params.addObject().put("name", param.path("name").asText(""))
                        .put("selector", param.path("selector").asText(""))
                        .put("kind", param.path("kind").asText(""));
            }
        }
        data.put("hint", "只能说 componentId + version；源码要用 read_component 读，不会自动安装");
        return new Outcome(true, "OK", null, data, null, null);
    }

    private Outcome readComponent(JsonNode args) {
        String componentId = args.path("componentId").asText("");
        String version = args.path("version").asText("");
        var source = catalog.component(componentId, version);
        if (source.isEmpty()) return Outcome.fail("COMPONENT_NOT_FOUND", "目录里没有这个组件的该版本");
        var value = source.get();
        ObjectNode data = JSON.createObjectNode();
        data.put("componentId", value.componentId()).put("version", value.version())
                .put("verified", value.verified());
        data.set("params", value.params());
        data.put("code", value.code());
        return new Outcome(true, "OK", null, data, null, null);
    }

    private Outcome readVideoContext(JsonNode args, Context ctx) {
        ObjectNode data = JSON.createObjectNode();
        data.set("contract", ctx.preparation().contract());
        data.put("styleId", ctx.preparation().style().id());
        data.put("width", ctx.preparation().width()).put("height", ctx.preparation().height())
                .put("fps", ctx.preparation().fps()).put("frames", ctx.preparation().frames())
                .put("durationMs", ctx.preparation().durationMs());
        data.set("scene", ctx.preparation().scene());
        ArrayNode directory = data.putArray("existingVersions");
        for (CreationTemplate row : registry.byBoard(ctx.taskId(), ctx.ownerId(), ctx.boardId())) {
            directory.addObject().put("sceneId", row.getSceneId()).put("templateId", row.getTemplateId())
                    .put("status", row.getStatus()).put("bindable", row.bindable())
                    .put("frameCount", row.getFrameCount());
        }
        boolean includeNeighbors = args.path("includeNeighbors").asBoolean(false);
        if (includeNeighbors) {
            ArrayNode neighbors = data.putArray("neighbors");
            var scenes = ctx.preparation().contract().path("scenes");
            for (int index = 0; index < scenes.size(); index++) {
                JsonNode scene = scenes.get(index);
                if (!ctx.sceneId().equals(scene.path("id").asText())) continue;
                if (index > 0) neighbors.add(neighbor(scenes.get(index - 1), "previous"));
                if (index + 1 < scenes.size()) neighbors.add(neighbor(scenes.get(index + 1), "next"));
            }
        }
        data.put("note", "旁白、时长、素材来源与费用授权不可修改；这里只提供上下文");
        return new Outcome(true, "OK", null, data, null, null);
    }

    private ObjectNode neighbor(JsonNode scene, String role) {
        ObjectNode node = JSON.createObjectNode();
        node.put("role", role).put("sceneId", scene.path("id").asText())
                .put("title", scene.path("title").asText())
                .put("durationMs", scene.path("durationMs").asLong());
        var sentences = scene.path("sentences");
        if (sentences.isArray() && !sentences.isEmpty()) {
            JsonNode first = sentences.get(0);
            JsonNode last = sentences.get(sentences.size() - 1);
            ObjectNode summary = node.putObject("summary");
            summary.put("firstStartMs", first.path("startMs").asLong())
                    .put("firstText", first.path("text").asText(""))
                    .put("lastEndMs", last.path("endMs").asLong())
                    .put("lastText", last.path("text").asText(""));
        }
        return node;
    }

    private Outcome readScene(JsonNode args, Context ctx) {
        String sceneId = args.path("sceneId").asText(ctx.sceneId());
        if (!ctx.sceneId().equals(sceneId))
            return Outcome.fail("SCENE_NOT_TARGET", "本次运行只能处理 " + ctx.sceneId() + "，不能读写其他幕");
        String revisionId = args.path("revisionId").asText(null);
        Optional<Revision> revision = revisionId == null || revisionId.isBlank()
                ? revisions.latest(ctx.sessionId(), sceneId) : revisions.byId(revisionId);
        if (revision.isEmpty()) return Outcome.fail("NO_REVISION", "这一幕还没有任何代码版本");
        var value = revision.get();
        if (!value.sessionId().equals(ctx.sessionId()))
            return Outcome.fail("REVISION_NOT_FOUND", "这个版本不属于当前会话");
        ObjectNode data = JSON.createObjectNode();
        data.put("sceneId", value.sceneId()).put("revisionId", value.revisionId())
                .put("sourceHash", value.sourceHash()).put("sourceFormat", value.sourceFormat())
                .put("parentRevisionId", value.parentRevisionId());
        data.put("draft", value.linkedTemplateId() == null);
        data.put("rendered", value.linkedTemplateId() != null);
        data.set("visualEvents", parseEvents(value.visualEventsJson()));
        data.put("source", value.sourceHtml());
        data.put("note", "这是草稿版本，不等于正式模板；最新不等于最好");
        return new Outcome(true, "OK", null, data, value.revisionId(), value.sourceHash());
    }

    private Outcome writeScene(JsonNode args, Context ctx) {
        String sceneId = args.path("sceneId").asText(ctx.sceneId());
        if (!ctx.sceneId().equals(sceneId))
            return Outcome.fail("SCENE_NOT_TARGET", "本次运行只能写 " + ctx.sceneId());
        String html = SceneTemplateService.unwrap(args.path("html").asText(""));
        String invalid = validate(html);
        if (invalid != null) return Outcome.fail("SOURCE_INVALID", invalid);
        String visualEvents = args.path("visualEvents").isArray() ? args.path("visualEvents").toString() : null;
        String actionId = "act-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        Revision revision = revisions.write(ctx.sessionId(), ctx.runId(), ctx.taskId(), ctx.ownerId(), ctx.boardId(),
                ctx.inputEpoch(), sceneId, null, html, "AUTHORING_HTML",
                AnimationSessionService.sha256(ctx.preparation().contract().toString()), ctx.preparation().renderer().version(),
                ctx.preparation().renderer().kitHash(), catalog.bundleVersion(), visualEvents, actionId);
        ObjectNode data = JSON.createObjectNode();
        data.put("attempt", "created");
        return new Outcome(true, "OK", null, data, revision.revisionId(), revision.sourceHash());
    }

    private Outcome patchScene(JsonNode args, Context ctx) {
        String sceneId = args.path("sceneId").asText(ctx.sceneId());
        if (!ctx.sceneId().equals(sceneId))
            return Outcome.fail("SCENE_NOT_TARGET", "本次运行只能改 " + ctx.sceneId());
        String baseId = args.path("baseRevisionId").asText("");
        String baseHash = args.path("baseSourceHash").asText("");
        if (baseId.isBlank() || baseHash.isBlank())
            return Outcome.fail("PATCH_INVALID", "patch_scene 必须同时给出 baseRevisionId 与 baseSourceHash");
        var base = revisions.byId(baseId);
        if (base.isEmpty() || !base.get().sessionId().equals(ctx.sessionId()))
            return Outcome.fail("VERSION_CONFLICT", "基准版本不存在或不属于当前会话");
        Revision value = base.get();
        // 只有最新一版才是允许编辑的基准：拿旧版本改会悄悄丢掉中间那次修复。
        var latest = revisions.latest(ctx.sessionId(), sceneId);
        if (latest.isEmpty() || !latest.get().revisionId().equals(value.revisionId()))
            return Outcome.fail("VERSION_CONFLICT", "基准版本不是当前最新版本，请先 read_scene 读最新源码");
        if (!value.sourceHash().equals(baseHash))
            return Outcome.fail("VERSION_CONFLICT", "baseSourceHash 与实际源码不一致，请重新读取");
        List<AnimationRevisionService.Edit> edits = new ArrayList<>();
        for (JsonNode edit : args.path("edits")) {
            edits.add(new AnimationRevisionService.Edit(edit.path("old").asText(null),
                    edit.path("new").asText("")));
        }
        var patched = AnimationRevisionService.apply(value.sourceHtml(), edits,
                properties.getMaxPatchEdits(), properties.getMaxPatchChars());
        if (!patched.ok()) return Outcome.fail(patched.code(), patched.message());
        String invalid = validate(patched.source());
        if (invalid != null) return Outcome.fail("PATCH_INVALID", invalid);
        String visualEvents = args.path("visualEvents").isArray() ? args.path("visualEvents").toString()
                : value.visualEventsJson();
        String actionId = "act-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        Revision revision = revisions.write(ctx.sessionId(), ctx.runId(), ctx.taskId(), ctx.ownerId(), ctx.boardId(),
                ctx.inputEpoch(), sceneId, value.revisionId(), patched.source(), "AUTHORING_HTML",
                value.contractHash(), value.rendererVersion(), value.kitHash(), value.bundleVersion(),
                visualEvents, actionId);
        ObjectNode data = JSON.createObjectNode();
        data.put("applied", patched.applied());
        data.put("note", "旧检查、预览、审片与接缝结论已失效，需要重新验证");
        return new Outcome(true, "OK", null, data, revision.revisionId(), revision.sourceHash());
    }

    /** 源码底线：大小、时间轴注册、外部依赖。归一化之后的画幅与时长由服务端统一收口。 */
    private String validate(String html) {
        if (html == null || html.isBlank()) return "源码为空";
        int bytes = html.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (bytes > properties.getMaxHtmlBytes())
            return "源码 " + bytes + " 字节，超过上限 " + properties.getMaxHtmlBytes();
        List<String> violations = SceneTemplateService.inspect(html);
        if (!violations.isEmpty()) return String.join("；", violations);
        return null;
    }

    // ------------------------------------------------------------ 主机动作（不消耗模型动作）

    /** 归一化后的渲染源码：检查、抽帧、渲染都用它，保证三处看到的是同一份代码。 */
    public String renderSource(Context ctx, Revision revision) {
        return templates.normalizeFor(ctx.preparation(), revision.sourceHtml());
    }

    /**
     * 检查：Java 静态检查 + 侧车结构化检查。两者都跑在归一化源码上，报告绑定渲染摘要。
     * 静态检查失败不浪费一次浏览器检查；两侧结论合并后按严重度排序。
     */
    public CheckReport check(Context ctx, Revision revision, List<Long> timesMs) throws Exception {
        String source = renderSource(ctx, revision);
        List<JsonNode> findings = new ArrayList<>();
        for (String violation : SceneTemplateService.inspect(source)) {
            ObjectNode finding = JSON.createObjectNode();
            finding.put("severity", "error").put("category", "static").put("code", "STATIC_CHECK")
                    .put("message", violation);
            findings.add(finding);
        }
        String raw = null;
        long elapsed = 0;
        boolean checked = true;
        if (findings.isEmpty()) {
            String job = newJob("chk");
            try {
                renderer.submit(job, source, ctx.preparation().width(), ctx.preparation().height(),
                        ctx.preparation().fps(), ctx.preparation().durationMs());
                var report = renderer.check(job, timesMs);
                checked = report.checked();
                raw = report.raw();
                elapsed = report.elapsedMs();
                findings.addAll(report.findings());
                if (!report.checked()) {
                    ObjectNode finding = JSON.createObjectNode();
                    finding.put("severity", "error").put("category", "check").put("code", report.code())
                            .put("message", "侧车没有给出可信检查结果：" + report.code());
                    findings.add(finding);
                    checked = false;
                }
            } finally {
                renderer.discard(job);
            }
        }
        boolean passed = checked && findings.stream()
                .noneMatch(finding -> "error".equalsIgnoreCase(finding.path("severity").asText("error")));
        ObjectNode report = JSON.createObjectNode();
        report.put("checked", checked).put("passed", passed)
                .put("sourceHash", AnimationSessionService.sha256(source));
        ArrayNode items = report.putArray("findings");
        findings.forEach(items::add);
        revisions.saveCheck(revision.revisionId(), AnimationSessionService.sha256(source), report.toString());
        return new CheckReport(checked, passed, List.copyOf(findings), raw == null ? report.toString() : raw, elapsed);
    }

    /**
     * 按事件抽帧：先算计划（首帧、句子起点、视觉事件、动作中点、末帧），再让侧车按时刻 seek。
     * 不渲整片，也不把 base64 写进会话；帧保存在按版本命名的目录里，供审片与复盘使用。
     */
    public PreviewReport preview(Context ctx, Revision revision, List<Long> requested) throws Exception {
        String source = renderSource(ctx, revision);
        String renderHash = AnimationSessionService.sha256(source);
        List<Long> sentenceStarts = new ArrayList<>();
        for (JsonNode sentence : ctx.preparation().scene().path("sentences"))
            sentenceStarts.add(sentence.path("startMs").asLong());
        List<AnimationFramePlanner.VisualEvent> events = events(revision.visualEventsJson());
        List<Long> requestedTimes = requested == null ? List.of() : requested;
        var frames = AnimationFramePlanner.plan(ctx.preparation().durationMs(), ctx.preparation().fps(),
                sentenceStarts, events, requestedTimes, requestedTimes.isEmpty(), properties.getMaxPreviewFrames());
        List<Long> times = new ArrayList<>();
        for (var frame : frames) times.add(frame.timeMs());
        if (times.isEmpty()) return new PreviewReport(false, List.of(), null, "NO_FRAMES");
        String job = newJob("prv");
        try {
            renderer.submit(job, source, ctx.preparation().width(), ctx.preparation().height(),
                    ctx.preparation().fps(), ctx.preparation().durationMs());
            var preview = renderer.preview(job, times);
            if (!preview.ok()) return new PreviewReport(false, List.of(), null, preview.code());
            // 任务目录会被清理：先把帧搬到稳定目录，审片与复盘之后仍能看到当时的画面。
            var saved = renderer.preserve(job, revision.revisionId(), preview.frames());
            ObjectNode manifest = JSON.createObjectNode();
            manifest.put("revisionId", revision.revisionId()).put("renderHash", renderHash)
                    .put("sampledAt", java.time.LocalDateTime.now().toString());
            ArrayNode list = manifest.putArray("frames");
            for (var frame : saved) {
                list.addObject().put("ref", frame.ref()).put("timeMs", frame.timeMs())
                        .put("width", frame.width()).put("height", frame.height())
                        .put("bytes", frame.bytes()).put("sha256", frame.sha256());
            }
            revisions.savePreview(revision.revisionId(), renderHash, manifest.toString(), null);
            return new PreviewReport(true, saved, manifest.toString(), "OK");
        } finally {
            renderer.discard(job);
        }
    }

    /** 读回已保存的抽帧：审片复用同一批图，不重复渲染。 */
    public List<TemplateRenderClient.Frame> savedFrames(String manifestJson) {
        List<TemplateRenderClient.Frame> frames = new ArrayList<>();
        if (manifestJson == null || manifestJson.isBlank()) return frames;
        try {
            JsonNode manifest = JSON.readTree(manifestJson);
            for (JsonNode item : manifest.path("frames")) {
                String ref = item.path("ref").asText("");
                java.nio.file.Path file = renderer.framesRoot().resolve(ref);
                if (!java.nio.file.Files.isRegularFile(file)) continue;
                frames.add(new TemplateRenderClient.Frame(ref, file, item.path("timeMs").asLong(0),
                        item.path("width").asInt(0), item.path("height").asInt(0),
                        item.path("bytes").asLong(0), item.path("sha256").asText("")));
            }
        } catch (Exception error) {
            log.info("抽帧清单无法读取，按无画面处理 类型={}", error.getClass().getSimpleName());
        }
        return frames;
    }

    public List<AnimationFramePlanner.VisualEvent> events(String visualEventsJson) {
        List<AnimationFramePlanner.VisualEvent> events = new ArrayList<>();
        if (visualEventsJson == null || visualEventsJson.isBlank()) return events;
        try {
            JsonNode array = JSON.readTree(visualEventsJson);
            for (JsonNode item : array) {
                events.add(new AnimationFramePlanner.VisualEvent(item.path("id").asText(""),
                        item.hasNonNull("sentenceIndex") ? item.path("sentenceIndex").asInt() : null,
                        item.hasNonNull("timeMs") ? item.path("timeMs").asLong() : null,
                        item.path("targetSelector").asText(null),
                        item.path("expectedChange").asText(null)));
            }
        } catch (Exception error) {
            log.info("视觉事件 JSON 无法读取，按空处理");
        }
        return events;
    }

    private JsonNode parseEvents(String visualEventsJson) {
        if (visualEventsJson == null || visualEventsJson.isBlank()) return JSON.createArrayNode();
        try {
            return JSON.readTree(visualEventsJson);
        } catch (Exception error) {
            return JSON.createArrayNode();
        }
    }

    /** 任务目录名只允许安全字符：侧车按单层目录名解析，随机名避免同幕并发共用目录。 */
    private static String newJob(String prefix) {
        return prefix + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 18);
    }

    /** 相邻幕接缝的采样时间：取末尾（tail）或开头两个时刻，各约 0.2 秒，按真实帧号对齐。 */
    public List<Long> seamTimes(long durationMs, int fps, boolean tail) {
        List<Long> times = new ArrayList<>();
        times.add(tail ? Math.max(0, durationMs - 200) : 0L);
        times.add(tail ? Math.max(0, durationMs - 100) : 100L);
        int total = AnimationFramePlanner.totalFrames(durationMs, fps);
        List<Long> aligned = new ArrayList<>();
        for (Long time : times) {
            int index = (int) Math.round(time * fps / 1000.0);
            aligned.add(AnimationFramePlanner.indexToMs(Math.max(0, Math.min(total - 1, index)), fps));
        }
        return aligned;
    }
}
