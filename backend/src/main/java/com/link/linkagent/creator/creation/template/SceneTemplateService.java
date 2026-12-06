package com.link.linkagent.creator.creation.template;

import com.link.linkagent.llm.DeepSeekThinkingProperties;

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
import java.util.Objects;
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
    private static final int MAX_ATTEMPTS = 3;
    /** 缺省思考档位：max 单次调用可达 6 分钟，high 是能力与可等待时间的折中。 */
    static final String DEFAULT_EFFORT = "high";
    /** ffprobe 只读元数据，给 30 秒足够；真正的渲染超时在客户端侧配置。 */
    private static final long PROBE_TIMEOUT_SECONDS = 30;
    /** 注入块的标记：重渲复用旧 HTML 时先删掉上一份注入，避免样式块越叠越多、旧变量反覆盖。 */
    private static final String INJECT_MARK = "/*linkagent-base*/";
    private static final Pattern INJECTED_STYLE = Pattern.compile(
            "(?is)<style>\\s*" + Pattern.quote(INJECT_MARK) + ".*?</style>");

    /** 本机字体声明：本地渲染必须显式声明，否则静态检查会判字体不可保证。 */
    private static final String FONT_FACES = ""
            + "@font-face{font-family:'Noto Sans CJK SC';src:local('Noto Sans CJK SC'),local('Noto Sans CJK');}"
            + "@font-face{font-family:'PingFang SC';src:local('PingFang SC');}"
            + "@font-face{font-family:'Microsoft YaHei';src:local('Microsoft YaHei');}"
            + "@font-face{font-family:'DejaVu Sans Mono';src:local('DejaVu Sans Mono');}";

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
    private final com.link.linkagent.creator.creation.service.CreationRuntimeService runtime;
    private final VisionReviewer vision;
    private final TemplateRegistry registry;
    private final TemplateArtifactVerifier verifier;
    private final com.link.linkagent.creator.creation.agent.CreationAgentJournal journal;
    private final TemplateProgressService progress;

    public SceneTemplateService(TemplateContractService contracts, TemplateRenderClient renderer,
            StoryboardTextGenerator generator, ObjectStorageService storage, ObjectStorageProperties properties,
            com.link.linkagent.creator.creation.service.CreationRuntimeService runtime, VisionReviewer vision,
            TemplateRegistry registry, TemplateArtifactVerifier verifier,
            com.link.linkagent.creator.creation.agent.CreationAgentJournal journal,
            TemplateProgressService progress) {
        this.contracts = contracts;
        this.renderer = renderer;
        this.generator = generator;
        this.storage = storage;
        this.properties = properties;
        this.runtime = runtime;
        this.vision = vision;
        this.registry = registry;
        this.verifier = verifier;
        this.journal = journal;
        this.progress = progress;
    }

    public record Result(String sceneId, String templateId, String status, boolean bound, String videoAssetId,
            String templateHash, String videoUrl, String expiresAt, long elapsedMs, int attempts,
            List<String> notes, boolean visionChecked, List<String> visionIssues,
            boolean qualityChecked, List<String> qualityIssues, String reason, boolean reused,
            String generationMode, int agentRounds, java.math.BigDecimal costCny) { }

    public Result generate(String task, String owner, String boardId, String sceneId) throws Exception {
        return generate(task, owner, boardId, sceneId, false, null);
    }

    /**
     * 生成一幕的代码动画并登记成模板版本。
     *
     * <p>与「预览」版本的区别：产物先过 ffprobe 与单幕质量门，再登记成素材和模板记录；
     * 只有全部通过（或用户后续确认）才允许被整片编译投影。生成失败不会留下可引用的片段。
     */
    public Result generate(String task, String owner, String boardId, String sceneId, boolean regenerate) throws Exception {
        return generate(task, owner, boardId, sceneId, regenerate, null);
    }

    /**
     * effort = low / high / max 时启用思考并指定强度；为空则沿用原来的关闭思考。
     * 思考内容也占输出预算，所以开启时把单次上限从 8000 提到 16000。
     */
    public Result generate(String task, String owner, String boardId, String sceneId, boolean regenerate,
            String effort) throws Exception {
        // 思考必须开启：关掉推理后模型处理长提示与自检规则的能力明显下降。
        // 没显式选档位就按默认最高强度，不再回落到「关闭思考」。
        String reasoningEffort = Objects.requireNonNullElse(
                DeepSeekThinkingProperties.normalizeReasoningEffort(effort), DEFAULT_EFFORT);
        Preparation preparation = prepare(task, owner, boardId, sceneId);
        if (!regenerate) {
            var reusable = registry.reusable(task, owner, boardId, sceneId, preparation.cacheKey());
            if (reusable.isPresent()) return result(task, owner, sceneId, reusable.get(), List.of(), true);
        }
        long started = System.currentTimeMillis();
        List<String> notes = new ArrayList<>();
        String rejection = null;
        int attempts = preparation.style().free() ? MAX_ATTEMPTS + 1 : MAX_ATTEMPTS;
        String lastCode = "SCENE_TEMPLATE_FAILED";
        String lastMessage = "未知原因";

        for (int attempt = 1; attempt <= attempts; attempt++) {
            String prompt = rejection == null ? userPrompt(preparation)
                    : userPrompt(preparation) + "\n\n上一次的模板被拒绝，原因：\n" + rejection
                            + "\n请修正后重新给出完整 HTML。";
            if (preparation.style().free() && rejection == null) prompt = prompt + compositionHint();
            // 自由模式最后一次改用结构化提示词兜底：宁可这一条保守，也不要整幕生不出来。
            boolean kitFallback = preparation.style().free() && attempt == attempts;
            String system = systemPrompt(preparation, kitFallback);
            progress.attempt(task, owner, boardId, sceneId, attempt - 1);
            progress.stage(task, owner, boardId, sceneId, TemplateProgressService.Stage.THINK,
                    "第 " + attempt + "/" + attempts + " 次，模型正在写画面代码");
            var raw = generator.generateWithEffort(system, prompt, 16000, null, reasoningEffort);
            // 实测：思考吃掉输出预算时会只给推理不给正文。开启思考时不设 max_tokens（用官方默认 64K/128K），
            // 空内容先重新采样一次，仍然为空才降级关闭思考——正常路径始终保留推理。
            if (raw.content() == null || raw.content().isBlank()) {
                notes.add("思考档位下返回空内容，已重新采样一次");
                raw = generator.generateWithEffort(system, prompt, 0, null, reasoningEffort);
                if (raw.content() == null || raw.content().isBlank()) {
                    notes.add("提高上限后仍为空，改用关闭思考重试");
                    raw = generator.generate(system, prompt, 8000);
                }
            }
            var outcome = render(preparation, unwrap(raw.content()), attempt, started, null, "LOOP",
                    raw.inputTokens(), raw.outputTokens(), regenerate);
            if (!outcome.usable()) {
                lastCode = outcome.failureCode() == null ? "SCENE_TEMPLATE_FAILED" : outcome.failureCode();
                lastMessage = outcome.feedback();
                rejection = outcome.feedback();
                notes.add("第 " + attempt + " 次生成未通过：" + outcome.feedback());
                continue;
            }
            if (outcome.reused()) return result(task, owner, sceneId, outcome.template(), notes, true);
            notes.add("产物 " + outcome.probe().frames() + " 帧 / " + outcome.probe().durationMs() + "ms，编码 "
                    + outcome.probe().codec() + "，状态 " + outcome.status());
            return result(task, owner, sceneId, registry.require(task, owner, outcome.template().getTemplateId()),
                    notes, false);
        }
        throw new IllegalStateException("模板连续 " + attempts + " 次都没有通过检查（" + lastCode + "）：" + lastMessage);
    }

    /** 一幕的生成上下文：契约、风格、画幅与缓存键。Agent 与固定循环都从这里起步。 */
    public record Preparation(String task, String owner, String boardId, String sceneId, JsonNode contract,
            JsonNode scene, int width, int height, int fps, int frames, long durationMs, long revision,
            VisualStyles.Style style, String custom, VisualStyleOverrides overrides,
            TemplateRenderClient.Status renderer, String cacheKey) { }

    /**
     * 渲染一次候选代码并登记版本。返回结果区分「代码不合法」「渲染失败」「产物校验失败」
     * 与「已产出但复核有警告」——Agent 需要这些区别来决定下一步改什么。
     */
    public record Outcome(CreationTemplate template, String status, boolean reused, String feedback,
            List<String> issues, String failureCode, TemplateArtifactVerifier.Probe probe) {
        public boolean usable() { return template != null && failureCode == null; }
        public boolean accepted() { return CreationTemplate.ACCEPTED.equals(status); }
    }

    /**
     * 已经做过的检查与审片结论。
     *
     * <p>整片动画链路先单独跑 check / preview / vision，最后才渲染登记；这里把那份结论带进登记流程，
     * 避免同一份源码被审两次（预览一次、渲染再一次），也避免「报告配的是旧代码」。
     * 质量门仍然在真实 MP4 上重算：文件解码与帧数只有渲染出来才知道。
     */
    public record Precomputed(String checkJson, VisionReviewer.Verdict verdict) { }

    public Preparation prepare(String task, String owner, String boardId, String sceneId) throws Exception {
        var rendererStatus = renderer.status();
        if (!rendererStatus.ready()) {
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
        int frames = (int) Math.round(durationMs * (double) fps / 1000);
        long revision = contract.path("revision").asLong(0);
        // 原声场景的画面与声音是一体的，换成静音动画等于悄悄删掉声音，这里直接拒绝。
        if ("ORIGINAL".equals(scene.path("audioMode").asText()))
            throw new IllegalStateException("这一幕保留素材原声，画面不能替换成代码动画；请先改成配音或无声方案");

        var style = runtime.visualStyle(task, owner);
        String custom = runtime.visualStylePrompt(task, owner);
        var overrides = runtime.visualOverrides(task, owner);
        // 覆盖项进缓存键：换了强调色就该生成新模板，不能静默复用旧皮肤。
        String cacheKey = TemplateSpecs.cacheKey(boardId, revision, scene.toString(),
                contract.path("tokens").toString(), style.id(), custom + overrides.signature(),
                generator.configuration().fingerprint());
        return new Preparation(task, owner, boardId, sceneId, contract, scene, width, height, fps, frames,
                durationMs, revision, style, custom, overrides, rendererStatus, cacheKey);
    }

    public String systemPrompt(Preparation preparation, boolean kitFallback) {
        String base = kitFallback ? kitSystemPrompt(VisualStyles.resolve("tech-dark"), preparation.custom())
                : preparation.style().free()
                        ? freeSystemPrompt(preparation.style(), preparation.custom())
                        : kitSystemPrompt(preparation.style(), preparation.custom());
        String hint = preparation.overrides().promptHint();
        return hint.isEmpty() ? base : base + "\n\n## 本条风格覆盖（优先于预设）\n" + hint;
    }

    public String userPrompt(Preparation preparation) {
        return userPrompt(preparation.contract(), preparation.scene());
    }

    public String normalizeFor(Preparation preparation, String html) {
        return normalize(html, preparation.width(), preparation.height(), preparation.fps(),
                preparation.scene().path("background").asText("#102030"), preparation.durationMs(),
                preparation.contract().path("tokens"), preparation.style(), preparation.overrides());
    }

    /**
     * 执行一次候选：归一化 → 静态检查 → 占位落库 → 渲染 → 量产物 → 质量门 → 审片 → 上传登记。
     * 任何一步失败都把原因转成可读反馈，不抛出（真正的系统错误仍会向上冒泡，由调用方决定是否中止）。
     */
    public Outcome render(Preparation preparation, String rawHtml, int attempt, long startedAt,
            String agentRunId, String generationMode, Integer promptTokens, Integer completionTokens)
            throws Exception {
        return render(preparation, rawHtml, attempt, startedAt, agentRunId, generationMode, promptTokens,
                completionTokens, false);
    }

    /**
     * @param regenerate 为真时不复用同一批输入的历史版本：用户点的是「再写一版」。
     *                   同一份 HTML 仍然只渲染一次，靠渲染规格摘要去重。
     */
    public Outcome render(Preparation preparation, String rawHtml, int attempt, long startedAt,
            String agentRunId, String generationMode, Integer promptTokens, Integer completionTokens,
            boolean regenerate) throws Exception {
        return render(preparation, rawHtml, attempt, startedAt, agentRunId, generationMode, promptTokens,
                completionTokens, regenerate, null);
    }

    /**
     * @param precomputed 非空时跳过静态检查与审片，直接用已绑定的结论；质量门与产物校验照旧在真实 MP4 上执行。
     */
    public Outcome render(Preparation preparation, String rawHtml, int attempt, long startedAt,
            String agentRunId, String generationMode, Integer promptTokens, Integer completionTokens,
            boolean regenerate, Precomputed precomputed) throws Exception {
        String html = normalizeFor(preparation, rawHtml);
        // 固定循环也要按幕记账：token 归到这一版模板上，界面才能回答「这一幕花了多少」。
        java.math.BigDecimal cost = journal.cost(promptTokens, completionTokens);
        int prompt = promptTokens == null ? 0 : promptTokens;
        int completion = completionTokens == null ? 0 : completionTokens;
        progress.attempt(preparation.task(), preparation.owner(), preparation.boardId(), preparation.sceneId(),
                attempt);
        progress.stage(preparation.task(), preparation.owner(), preparation.boardId(), preparation.sceneId(),
                TemplateProgressService.Stage.CHECK, "第 " + attempt + " 版静态检查：外部依赖、字体与结构约束");
        List<String> violations = precomputed == null ? inspect(html) : List.of();
        if (!violations.isEmpty())
            return new Outcome(null, "STATIC_CHECK", false, String.join("；", violations), violations,
                    "SCENE_TEMPLATE_STATIC_CHECK", null);
        var slot = registry.acquire(preparation.task(), preparation.owner(), preparation.boardId(),
                preparation.revision(), preparation.sceneId(), preparation.cacheKey(), html,
                preparation.renderer().kitHash(), preparation.renderer().version(), preparation.style().id(),
                preparation.durationMs(), preparation.frames(), preparation.scene().toString(), null,
                generator.configuration().fingerprint(), generationMode, agentRunId, attempt,
                prompt, completion, cost, !regenerate);
        if (slot.reused())
            return new Outcome(slot.template(), slot.template().getStatus(), true, null, List.of(), null, null);
        var row = slot.template();
        // 新链路的钱记在 animation_call，模板行只做派生展示；显式标记来源，不能靠日期或生成方式猜。
        if (precomputed != null) registry.markAccountingSource(row.getTemplateId(), "ANIMATION_CALL");
        // 每次提交都用独立任务名：相同模板并发时不会共用一个工作目录。
        String job = "tpl" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        try {
            progress.stage(preparation.task(), preparation.owner(), preparation.boardId(), preparation.sceneId(),
                    TemplateProgressService.Stage.RENDER,
                    "第 " + attempt + " 版逐帧渲染 " + preparation.frames() + " 帧");
            renderer.submit(job, html, preparation.width(), preparation.height(), preparation.fps(),
                    preparation.durationMs());
            Object rendered = renderer.render(job);
            if (rendered instanceof TemplateRenderClient.Failure failure) {
                registry.fail(row.getTemplateId(), failure.code(), truncate(failure.message(), 480), attempt,
                        System.currentTimeMillis() - startedAt, generationMode, agentRunId, attempt, prompt,
                        completion, cost);
                return new Outcome(null, "RENDER_FAILED", false, "渲染失败：" + failure.message(),
                        List.of(failure.message()), failure.code(), null);
            }
            var video = (TemplateRenderClient.Rendered) rendered;
            // 编码、画幅、帧率、帧数先量准；少一帧都不能进整片。
            progress.stage(preparation.task(), preparation.owner(), preparation.boardId(), preparation.sceneId(),
                    TemplateProgressService.Stage.VERIFY, "校验编码、画幅、帧率与帧数");
            var probe = verifier.verify(video.video(), preparation.width(), preparation.height(),
                    preparation.fps(), preparation.frames(), PROBE_TIMEOUT_SECONDS);
            var quality = verifier.quality(video.video(), preparation.height());
            // 静态检查与帧数都过不了「这画面讲没讲清楚」，这里让模型看几帧再说。
            progress.stage(preparation.task(), preparation.owner(), preparation.boardId(), preparation.sceneId(),
                    TemplateProgressService.Stage.VISION, "模型看几帧，检查文字有没有被压住或溢出");
            // 同一份源码已经审过就不再花第二次钱；结论与源码摘要绑定，代码变了会重新审。
            var verdict = precomputed == null
                    ? vision.review(video.frames(), preparation.scene().path("title").asText())
                    : precomputed.verdict();
            List<String> issues = new ArrayList<>(quality.issues());
            issues.addAll(verdict.issues());
            String sha = TemplateSpecs.sha256(html);
            progress.stage(preparation.task(), preparation.owner(), preparation.boardId(), preparation.sceneId(),
                    TemplateProgressService.Stage.UPLOAD, "上传片段并登记这一版");
            String key = "users/" + preparation.owner() + "/tasks/" + preparation.task() + "/templates/"
                    + preparation.sceneId() + "/" + sha.substring(0, 16) + ".mp4";
            storage.putObject(properties.getBucket(), key, video.video(), "video/mp4");
            long bytes = java.nio.file.Files.size(video.video());
            String artifactSha = sha256(video.video());
            if (storage.headObject(properties.getBucket(), key).contentLength() != bytes)
                throw new IllegalStateException("模板产物上传后字节数不一致，已停止登记");
            String status = describe(quality, verdict);
            String assetId = registry.registerVideo(row, properties.getBucket(), key, bytes, artifactSha,
                    metadata(probe, preparation.sceneId(), preparation.boardId(), preparation.task(),
                            row.getTemplateId(), preparation.style().id()),
                    objects(key, bytes, artifactSha));
            // 审片也是真实模型调用：它的 token 归到这一版，重渲才不会被说成「零费用」。
            int totalPrompt = prompt + verdict.promptTokens();
            int totalCompletion = completion + verdict.completionTokens();
            java.math.BigDecimal totalCost = journal.cost(totalPrompt, totalCompletion);
            String checkJson = precomputed == null || precomputed.checkJson() == null
                    ? video.checkJson() : precomputed.checkJson();
            registry.complete(row, status, assetId, artifactSha, preparation.renderer().kitHash(),
                    preparation.renderer().version(), checkJson, json(qualityReport(quality)),
                    json(visionReport(verdict)), attempt, System.currentTimeMillis() - startedAt,
                    generationMode, attempt, totalPrompt, totalCompletion, totalCost);
            CreationTemplate current = registry.require(preparation.task(), preparation.owner(), row.getTemplateId());
            String feedback = "复核结论：" + status + (issues.isEmpty() ? "" : "；" + String.join("；", issues));
            return new Outcome(current, status, false, feedback, List.copyOf(issues), null, probe);
        } catch (TemplateArtifactVerifier.ArtifactException error) {
            registry.fail(row.getTemplateId(), error.code(), truncate(error.getMessage(), 480), attempt,
                    System.currentTimeMillis() - startedAt, generationMode, agentRunId, attempt, prompt,
                    completion, cost);
            return new Outcome(null, "ARTIFACT_INVALID", false, "产物校验未通过：" + error.getMessage(),
                    List.of(error.getMessage()), error.code(), null);
        } catch (Exception error) {
            // 上传、存储或数据库异常也必须落 FAILED；否则这一行会永远停在 GENERATING。
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            try {
                registry.fail(row.getTemplateId(), "SCENE_TEMPLATE_RENDER_ERROR",
                        truncate(error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage(), 480),
                        attempt, System.currentTimeMillis() - startedAt, generationMode, agentRunId, attempt,
                        prompt, completion, cost);
            } catch (RuntimeException markError) {
                log.warn("模板失败状态写入失败 模板={} 原因={}", row.getTemplateId(),
                        markError.getClass().getSimpleName());
            }
            throw error;
        } finally {
            renderer.discard(job);
        }
    }

    /**
     * 状态语义只有一套，API、数据库、执行视图与发布门都读这一份：
     * 全部可用的检查通过才是 ACCEPTED；有任一检查判定不通过是 WARNING；检查环境缺失是 GENERATED（未检查）。
     */
    static String describe(TemplateArtifactVerifier.Quality quality, VisionReviewer.Verdict verdict) {
        // 未执行不等于通过：任一检查缺失都只能落「未检查」，必须由用户确认后才能接入整片。
        if (!quality.checked() || !verdict.checked()) return CreationTemplate.GENERATED;
        if (quality.passed() && verdict.passed()) return CreationTemplate.ACCEPTED;
        return CreationTemplate.WARNING;
    }

    /** 控制器与 Agent 共用同一份结果映射，避免两处对「能不能接入」给出不同答案。 */
    public Result resultOf(String task, String owner, String sceneId, CreationTemplate row, List<String> notes,
            boolean reused) {
        return result(task, owner, sceneId, row, notes, reused);
    }

    private Result result(String task, String owner, String sceneId, CreationTemplate row, List<String> notes,
            boolean reused) {
        String url = null, expires = null;
        if (row.getVideoAssetId() != null) {
            var asset = registry.previewUrl(task, owner, row.getVideoAssetId(), Duration.ofMinutes(30));
            if (asset != null) {
                url = asset.url();
                expires = asset.expiresAt().toString();
            }
        }
        var quality = parse(row.getQualityJson());
        var vision = parse(row.getVisionJson());
        List<String> qualityIssues = new ArrayList<>(), visionIssues = new ArrayList<>();
        for (JsonNode issue : quality.path("issues")) qualityIssues.add(issue.asText());
        for (JsonNode issue : vision.path("issues")) visionIssues.add(issue.asText());
        boolean bound = row.bindable();
        String reason = switch (row.getStatus()) {
            case CreationTemplate.ACCEPTED -> null;
            case CreationTemplate.WARNING -> "复核给出警告，确认后才会接入整片";
            case CreationTemplate.GENERATED -> "质量门或审片未执行，确认后才会接入整片";
            case CreationTemplate.DISABLED -> "已停用，整片按原场景渲染";
            default -> "当前状态不能接入整片";
        };
        return new Result(sceneId, row.getTemplateId(), row.getStatus(), bound, row.getVideoAssetId(),
                row.getRenderSpecHash(), url, expires, row.getElapsedMs(), row.getAttempts(), List.copyOf(notes),
                vision.path("checked").asBoolean(false), List.copyOf(visionIssues),
                quality.path("checked").asBoolean(false), List.copyOf(qualityIssues), reason, reused,
                row.getGenerationMode() == null ? "LOOP" : row.getGenerationMode(),
                row.getAgentRounds(), row.getLlmCostCny() == null ? java.math.BigDecimal.ZERO : row.getLlmCostCny());
    }

    private static JsonNode parse(String value) {
        if (value == null || value.isBlank()) return JSON.createObjectNode();
        try {
            return JSON.readTree(value);
        } catch (Exception error) {
            return JSON.createObjectNode();
        }
    }

    private static String json(JsonNode node) {
        return node == null ? null : node.toString();
    }

    private static String join(List<String> first, List<String> second) {
        List<String> all = new ArrayList<>(first);
        all.addAll(second);
        return String.join("；", all);
    }

    private static String truncate(String value, int limit) {
        if (value == null) return null;
        String text = value.strip();
        return text.length() <= limit ? text : text.substring(0, limit) + "…";
    }

    private static JsonNode qualityReport(TemplateArtifactVerifier.Quality quality) {
        ObjectNode node = JSON.createObjectNode().put("checked", quality.checked()).put("passed", quality.passed());
        if (quality.note() != null) node.put("note", quality.note());
        var issues = node.putArray("issues");
        quality.issues().forEach(issues::add);
        return node;
    }

    private static JsonNode visionReport(VisionReviewer.Verdict verdict) {
        ObjectNode node = JSON.createObjectNode().put("checked", verdict.checked()).put("passed", verdict.passed());
        var issues = node.putArray("issues");
        verdict.issues().forEach(issues::add);
        return node;
    }

    /**
     * 素材元数据按编译器与渲染器实际读取的字段写全：缺 video 流会让编译器判元数据无效，
     * 缺 generated 标记则会被当成用户上传素材。
     */
    private String metadata(TemplateArtifactVerifier.Probe probe, String sceneId, String boardId, String task,
            String templateId, String styleId) {
        ObjectNode root = JSON.createObjectNode();
        ObjectNode normalized = root.putObject("normalized");
        var streams = normalized.putArray("streams");
        streams.addObject().put("codec_type", "video").put("codec_name", probe.codec())
                .put("width", probe.width()).put("height", probe.height())
                .put("duration", String.format(java.util.Locale.ROOT, "%.6f", probe.durationMs() / 1000.0))
                .put("avg_frame_rate", Math.round(probe.fps()) + "/1")
                .put("sample_aspect_ratio", "1:1")
                .putObject("disposition").put("attached_pic", 0);
        normalized.putObject("format")
                .put("duration", String.format(java.util.Locale.ROOT, "%.6f", probe.durationMs() / 1000.0));
        root.putObject("generated").put("kind", "SCENE_TEMPLATE").put("templateId", templateId)
                .put("sceneId", sceneId).put("storyboardId", boardId).put("taskId", task).put("styleId", styleId)
                .put("width", probe.width()).put("height", probe.height())
                .put("durationMs", probe.durationMs()).put("frames", probe.frames());
        return root.toString();
    }

    /**
     * 派生文件清单必须是数组：素材读取按 List&lt;StoredFile&gt; 反序列化，
     * 少一层数组会在读取时报「派生文件记录无法读取」，而且只有真正预览时才暴露。
     */
    static String objects(String key, long bytes, String sha256) {
        ObjectNode file = JSON.createObjectNode().put("role", "NORMALIZED").put("objectKey", key)
                .put("contentType", "video/mp4").put("bytes", bytes).put("sha256", sha256);
        return JSON.createArrayNode().add(file).toString();
    }

    private static String sha256(java.nio.file.Path file) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(Files.readAllBytes(file)));
        } catch (Exception error) {
            throw new IllegalStateException("无法计算产物摘要", error);
        }
    }




    /** 预设皮肤：结构由我们给定，模型只填内容。 */
    private String kitSystemPrompt(VisualStyles.Style style, String custom) {
        return """
                你是一名开发者产品演示的动效工程师。你要把一段已经写好的旁白，做成一段能看懂「机制」的动画。

                ## 交付物
                一个完整 HTML 文档，只用 HTML/CSS/JS 与 SVG。不要 Markdown 围栏，不要解释文字，不要前言后记。
                依赖只允许两个本地文件：
                  <link rel="stylesheet" href="./vendor/kit.css">
                  <script src="./vendor/gsap.min.js"></script>
                禁止任何外部 URL、CDN、字体文件、图片链接；禁止 fetch / XMLHttpRequest / WebSocket / iframe /
                @import / 动态 import。渲染环境不联网。

                ## 硬性约束（不满足会被打回重写）
                1. 时间轴必须暂停并由渲染器驱动：const tl = gsap.timeline({paused:true})，
                   脚本末尾写 window.__timelines = window.__timelines || {}; window.__timelines.main = tl;
                2. 时间轴总长必须正好等于给定时长，结尾不要留超过 1 秒的完全静止。
                3. 不要画字幕。字幕从 y=560 开始，那以下只允许极淡的背景，不放任何信息。
                4. 只动画 transform（x / y / scale / rotate / opacity）。动画 left/top/width/height/margin 会在
                   逐帧截图下抖动，静态检查会判错。
                5. 字体只写通用族（sans-serif / monospace），不要写具体字体名。
                6. 同一时刻同一位置只放一个文本块，不要让文字互相压住。
                7. 所有文字颜色只能取 var(--kit-ink)、var(--kit-muted)、var(--kit-accent)、var(--kit-ok) 四个变量，
                   不要写 #fff、rgba(...) 或任何自选颜色——风格切换后这些硬编码颜色会变成看不见的字
                   （浅色风格上白字就是 1.09:1 的对比度，可读性检查会直接判不合格）。

                ## 视觉系统（必须复用 kit.css 的类，不要自己发明风格）
                背景三层，顺序固定：
                  <div class="hf-glow"></div>     径向光晕，让四角不空
                  <div class="hf-grid"></div>     48px 极淡网格，边缘自动淡出
                  <div class="hf-camera">…</div>  所有内容放这里，镜头推近挂这一层
                面板：
                  .hf-panel               玻璃面板（边框、顶部高光、投影都在里面）
                  .hf-panel__head         头部：左 .hf-label 标题，右 .hf-caption.hf-mono 元信息
                  .hf-panel__body         内容区
                  .is-focus / .is-dim     当前焦点 / 暂时退后
                行与状态：
                  .hf-row（可加 .is-active / .is-done）、.hf-row__key（等宽编号）、.hf-row__value
                  .hf-chip / .hf-chip.is-active（进行中）/ .hf-chip.is-ok（已命中、已写入）
                流程：
                  .hf-wire + 内层 .hf-wire__live（已走过的区段，用 scaleX 展开）
                  .hf-flowdot             沿线移动的小点，全片唯一允许的持续运动元素
                  .hf-packet + .hf-packet__tag   移动中的请求包
                缓存：
                  .hf-slot + .hf-slot__fill（从左写入）+ .hf-slot__text
                文字：.hf-title（可加 .hf-title--underline）、.hf-label、.hf-body、.hf-caption、.hf-mono

                ## 布局（1280×720）
                - 标题：left 80 / top 64，单行，不要超过 20 个字。
                - 主流程带：y 从 196 到 500。左面板 left 80 宽 360；右面板 right 80 宽 360；中间 360px 留给流程与请求包。
                - 面板高度按内容定，最大 300；面板内最多 3 行信息，行高 46。
                - 缓存面板放在右下或右面板内，不要压到 y>520 以下的字幕区。
                - 流程线必须真的接上两端：从客户端右边缘 440 起，到服务端左边缘 840 止（宽 400，y 对齐第一行中线）。
                  线短一截会让画面像断开的示意图。
                - 中间留给移动元素：请求包里只放编号（形如 REQ-7F2A），不要额外的中文标签，
                  包宽按 120 估。left 坐标只能在 448~620 之间（右边缘最多 740），
                  离右面板左边缘（840）至少留 100px。包必须完整可见——
                  被面板盖掉一角就是废帧，宁可早一点淡出，也不要压在面板边缘上。
                - 到达不是「停在面板上」：包到终点后用 0.2 秒淡出并移出画面，
                  同时服务端对应行在同一时刻变成 .is-active + 「检查中」——交接要无缝，
                  观众看到的应该是「包进去了、那一行亮起来」，而不是包盖在面板上。

                ## 动画规格
                - 进场：面板 y 下移 12px + opacity 0→1，0.45s，power2.out，相邻面板错开 0.08s；标题 0.4s。
                - 关键动作时长 0.3~0.5s，缓动 power1.inOut 或 power2.out；禁止 bounce / elastic / rough。
                - 每个关键状态落地后至少停 0.6 秒再做下一个动作，让观众看清。
                - 状态切换要卡在句子起点：第 N 句开始时，画面里对应的那一处立刻进入 .is-active，
                  不要等动画播完才切状态，否则观众听到的和看到的对不上。
                - 请求包沿 .hf-wire 水平移动：位移用 x，时长 = 该句窗口的 65%，到达后 scale 1→1.05→1（0.22s）作为反馈。
                - 焦点转移：一句话只让一个面板处于 .is-focus，其余加 .is-dim；切换用 0.3s 过渡，不要整块闪烁。
                  不要再用 opacity 降低退后面板的文字——对比度检查会判不合格。
                - 镜头：全程 #camera 从 scale 1 线性推到 1.03（ease:"none"），不要晃动、不要快切。
                - 颜色语义固定：accent 只表示「当前这个请求 / 正在发生」；ok 只表示「已命中 / 已写入」；
                  其余一律用 ink 与 muted。不要把 accent 用来做装饰描边。

                ## 禁止
                - 粒子、故障感噪点、全屏扫描线闪烁、霓虹描边、发光文字、彩虹渐变。
                - 同一时刻超过两处动画（流光点除外）。
                - 用大字号文字充当画面主体——文字是注释，画面要画机制。

                ## 本次风格（只改皮肤，不改上面的结构与约束）
                """ + style.prompt() + """
                风格通过 kit.css 的变量生效，你不需要、也不允许自己写新配色或新圆角。
                同一份结构在任何风格下都必须清楚可读：换风格不等于放松可读性。
                """ + (custom == null || custom.isBlank() ? "" : """

                用户补充的风格要求（在不违反上面硬性约束的前提下执行）：
                """ + custom.strip()) + """

                ## 骨架（照这个结构写，内容换成你这一场的）
                <!doctype html>
                <html lang="zh-CN">
                <head>
                <meta charset="utf-8">
                <link rel="stylesheet" href="./vendor/kit.css">
                <script src="./vendor/gsap.min.js"></script>
                <style>
                  .stage { width: 1280px; height: 720px; }
                  #title { position: absolute; left: 80px; top: 64px; }
                  #client { left: 80px; top: 208px; width: 360px; }
                  #server { right: 80px; top: 208px; width: 360px; }
                  #wire { left: 440px; top: 330px; width: 360px; }
                </style>
                </head>
                <body>
                <div class="hf-stage stage">
                  <div class="hf-glow"></div>
                  <div class="hf-grid"></div>
                  <div class="hf-camera" id="camera">
                    <div id="title"><h1 class="hf-title hf-title--underline">标题</h1></div>

                    <section class="hf-panel" id="client">
                      <div class="hf-panel__head">
                        <span class="hf-label">客户端</span><span class="hf-caption hf-mono">CLIENT</span>
                      </div>
                      <div class="hf-panel__body">
                        <div class="hf-row is-active" id="reqA">
                          <span class="hf-row__key">REQ-0A</span>
                          <span class="hf-row__value hf-caption">发送中</span>
                        </div>
                        <div class="hf-row" id="reqB"><span class="hf-row__key">REQ-0B</span></div>
                      </div>
                    </section>

                    <div class="hf-wire" id="wire"><div class="hf-wire__live" id="wireLive"></div></div>
                    <div class="hf-packet" id="packet"><span class="hf-packet__tag">请求</span><span>REQ-0A</span></div>
                    <div class="hf-flowdot" id="dot"></div>

                    <section class="hf-panel" id="server">
                      <div class="hf-panel__head">
                        <span class="hf-label">服务端</span><span class="hf-caption hf-mono">SERVER</span>
                      </div>
                      <div class="hf-panel__body">
                        <div class="hf-row" id="checkA">
                          <span class="hf-row__key">REQ-0A</span>
                          <span class="hf-chip is-active">检查中</span>
                        </div>
                        <div class="hf-row" id="checkB">
                          <span class="hf-row__key">REQ-0B</span>
                          <span class="hf-chip">等待</span>
                        </div>
                      </div>
                    </section>

                    <section class="hf-panel" id="cache" style="right:80px; top:470px; width:360px;">
                      <div class="hf-panel__head">
                        <span class="hf-label">结果缓存</span><span class="hf-caption hf-mono">CACHE</span>
                      </div>
                      <div class="hf-panel__body">
                        <div class="hf-slot"><div class="hf-slot__fill" id="slotFill"></div>
                          <span class="hf-slot__text hf-mono" id="slotText">空闲</span></div>
                      </div>
                    </section>
                  </div>
                </div>
                <script>
                  const tl = gsap.timeline({paused: true});
                  tl.from("#client", {y: 12, opacity: 0, duration: .45, ease: "power2.out"}, 0);
                  tl.from("#server", {y: 12, opacity: 0, duration: .45, ease: "power2.out"}, .08);
                  // …按句子的时间码排事件…
                  window.__timelines = window.__timelines || {};
                  window.__timelines.main = tl;
                </script>
                </body>
                </html>
                """;
    }

    /**
     * 自由模式：只保可读性与技术底线，构图、配色、节奏都交给模型。
     * 固定的东西越少，连续几条之间的同质化越轻。
     */
    private String freeSystemPrompt(VisualStyles.Style style, String custom) {
        return """
                你是视频导演兼动效工程师。把这段旁白做成一段能看懂「机制」的动画。
                没有固定模板：构图、配色、节奏由这一条的内容决定，不要套上一条的做法。

                ## 技术底线（不满足会被打回重写）
                0. 只用 gsap 的 to / from / fromTo / set / timeline。不要给 timeline 添加自定义方法
                   （例如 tl.setText(...) 会直接报 tl.setText is not a function），也不要依赖任何未提供的库。
                0. 只用 gsap 的 to / from / fromTo / set / timeline。不要给 timeline 添加自定义方法
                   （例如 tl.setText(...) 会直接报 tl.setText is not a function），也不要依赖任何未提供的库。
                1. 输出完整 HTML，只用 HTML/CSS/JS 与 SVG。不要 Markdown 围栏，不要解释文字。
                2. 允许的本地依赖只有 ./vendor/gsap.min.js 与 ./vendor/kit.css；禁止任何外部 URL、CDN、
                   字体文件、图片链接；禁止 fetch / XMLHttpRequest / WebSocket / iframe / @import / 动态 import。
                3. 时间轴必须暂停：const tl = gsap.timeline({paused:true})，
                   脚本末尾 window.__timelines = window.__timelines || {}; window.__timelines.main = tl;
                4. 时间轴总长正好等于给定时长；结尾不要留超过 1 秒的完全静止。
                5. 不要画字幕；y>560 的字幕区只放极淡背景。
                6. 只动画 transform（x/y/scale/rotate/opacity）。动画 left/top/width/height 会抖动，检查会判错。
                7. 字体只写通用族（sans-serif / monospace）。

                ## 可读性底线（这些不是风格问题）
                - 正文 ≥26px，标签 ≥18px；任何文字与背景对比度要够（浅色底上别写白字）。
                - 同一时刻同一位置只放一个文本块，元素不许互相遮挡，文字不许被卡片裁掉。
                - 一句话里只让一个地方在动，观众要知道看哪。
                - 移动的物体（请求包、光标、高亮块）不许飞过任何文字：空间不够就别让卡片飞，
                  改成让目标那一行高亮、或者用一条线连过去。压住文字的帧直接算废。
                - 同一时刻只允许一个状态标签是「进行中」；出现两个，观众就分不清现在在处理哪个。
                - 画面不要空：主体内容要占住 y 120~500 的主要区域，不要四个角都有东西、中间一片黑。
                  宁可少画两个框，也不要让观众看到半屏空白。
                - 连线/箭头至少 2px 且与底色有明显对比；看不清的连线等于没画。

                ## 先规划再落笔
                写代码前先用注释列出区域划分（标题带 / 主舞台 / 注释带），
                给每个元素一个不重叠的矩形；再按矩形写 CSS。先在脑子里排好版，比事后调坐标省事。

                ## 自由的部分（鼓励变化）
                - 构图：时间轴、分层堆叠、单点放大、代码与执行结果并排、数据流、状态机、对照表、
                  剖面图……选最能解释这段机制的，不要习惯性用同一种。
                - 配色：可以用注入的 token，也可以自己定一套；只要对比度够、颜色不超过四个主色。
                - 节奏：可以一句话一个事件，也可以前 2 秒给一个整体，再逐句拆解。

                ## 反面清单（出现这些会让视频看起来像模板）
                - 每一条都是「左上大标题 + 左右两个圆角面板 + 中间一条虚线」。
                - 粒子、故障噪点、霓虹描边、发光文字、彩虹渐变。
                - 用大字号文字充当画面主体——文字是注释，画面要画机制。
                - 为了「有科技感」堆一堆与内容无关的仪表盘和网格。

                ## 可选工具箱
                ./vendor/kit.css 里有现成的玻璃面板、状态芯片、流程线、缓存槽样式，想用就用，
                不想用完全可以自己写 CSS；用了也不会被当成「必须遵守的风格」。
                """ + (custom == null || custom.isBlank() ? ""
                : """

                用户对这条的额外要求（在不违反技术底线的前提下执行）：
                """ + custom.strip()) + """
                """;
    }

    /** 每次换一个构图起点：同一条内容反复生成时，至少不会长得一模一样。 */
    static String compositionHint() {
        String[] ideas = {"时间轴／进度条", "分层剖面（从前到后逐层展开）", "代码块与执行结果并排",
                "数据流从一处流向另一处", "状态机／状态迁移", "左右对照表", "单点放大：先给全貌再推近一处",
                "堆叠序列（同一个东西的三个时刻）"};
        String pick = ideas[java.util.concurrent.ThreadLocalRandom.current().nextInt(ideas.length)];
        return "\n本条建议优先尝试「" + pick + "」这类构图；如果它不适合这段内容，就按内容自己选。\n";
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

                把每一句旁白映射成一个视觉事件，并在时间轴里用注释标出它对应第几句：
                  // 第 1 句：请求从客户端出发
                句子之间的空档留给「停留」，不要塞满动作。

                同一屏内编号必须三处一致、始终可追踪：客户端里的行、飞行中的请求包、服务端里的检查行，
                用的是同一个编号；当前正在处理的那一处才高亮，其余保持常态。

                行的右侧只写状态词（发送中 / 待发送 / 检查中 / 已命中 / 已返回），
                不要把旁白原句抄进状态位——那是字幕的活，抄进去会让画面看起来像朗读稿。

                编号规则（很常见的一类错误，务必遵守）：
                - 每个编号在一个面板里只出现一行，不要出现两行相同编号。
                - 想让画面更丰富，就用不同编号（REQ-7F2A / REQ-7F2B / REQ-7F2C），最多三个。
                - 缓存槽在写入前只显示一个状态词（空闲 / 未命中），不要同时挂编号，
                  否则「空闲」和编号会互相矛盾。

                如果这一场讲的不是请求/缓存，按实际机制换元素（队列、批次、状态机、数据流），
                但背景层次、面板规范、焦点规则、配色语义都不要变。
                """);
        return prompt.toString();
    }

    /**
     * 画幅与时长不能交给模型决定：上一版它按竖屏排，渲出来是 1080×1920、14 秒。
     * 渲染器只认带 data-composition-id 的舞台元素，所以这里统一收口：清掉模型自带的
     * 画幅声明，把正文包进一个尺寸与时长都由我们给定的舞台。
     */
    static String normalize(String html, int width, int height, int fps, String background, long durationMs,
            JsonNode tokens, VisualStyles.Style style) {
        return normalize(html, width, height, fps, background, durationMs, tokens, style, VisualStyleOverrides.NONE);
    }

    static String normalize(String html, int width, int height, int fps, String background, long durationMs,
            JsonNode tokens, VisualStyles.Style style, VisualStyleOverrides overrides) {
        if (html == null || html.isBlank()) return html;
        // 复用旧版本 HTML 时，上一轮注入的变量会和新注入并存；旧块若在后面就会反覆盖新风格。
        String cleaned = INJECTED_STYLE.matcher(html).replaceAll("")
                .replaceAll("(?i)\\sdata-(?:composition-id|start|duration|width|height|fps)=\"[^\"]*\"", "");
        String stage = "<div id=\"frame\" data-composition-id=\"main\" data-start=\"0\" data-duration=\""
                + String.format(java.util.Locale.ROOT, "%.3f", durationMs / 1000.0)
                + "\" data-width=\"" + width + "\" data-height=\"" + height + "\""
                + " style=\"position:relative;width:" + width + "px;height:" + height + "px;overflow:hidden;background:"
                + background + ";\">";
        // 先写场景 token，再叠风格变量：同名变量后写者胜，风格永远压过内容默认值。
        var colors = tokens.path("colors");
        var css = new StringBuilder(":root{");
        css.append("--kit-ink:").append(colors.path("ink").asText("#f4f7fb")).append(';')
                // 次要文字在原色下只有 4.1:1，达不到 AA；统一提亮一档，避免每次都被对比度门打回。
                .append("--kit-muted:").append(lighten(colors.path("muted").asText("#8fa3b8"), 0.22)).append(';')
                .append("--kit-accent:").append(colors.path("accent").asText("#f0c56d")).append(';')
                .append("--kit-panel:").append(colors.path("panel").asText("#182536")).append(';')
                .append("--kit-ground:").append(background).append(';');
        overrides.apply(style.vars()).forEach((name, value) -> css.append(name).append(':').append(value).append(';'));
        css.append('}');
        String vars = css.toString();
        // 字体声明与技术基线有关，和风格无关：模型常自己写字体族，缺 @font-face 会被判「字体不可保证」。
        String base = INJECT_MARK + FONT_FACES + vars
                + "html,body{margin:0;padding:0;overflow:hidden;background:" + background + ";}";
        String styled = injectStyle(cleaned, base);
        // 预设皮肤才补 kit.css；自由模式不给它预设外观。
        if (!style.free() && !styled.contains("kit.css")) {
            styled = styled.replaceFirst("(?i)<head[^>]*>", "$0<link rel=\"stylesheet\" href=\"./vendor/kit.css\">");
        }
        java.util.regex.Matcher body = java.util.regex.Pattern.compile("(?is)<body[^>]*>").matcher(styled);
        if (body.find()) {
            String withStage = styled.substring(0, body.end()) + stage + styled.substring(body.end());
            int close = withStage.toLowerCase(java.util.Locale.ROOT).lastIndexOf("</body>");
            if (close < 0) return withStage + "</div>";
            return withStage.substring(0, close) + "</div>" + withStage.substring(close);
        }
        return injectStyle("<html><body>" + stage + styled + "</div></body></html>",
                INJECT_MARK + "html,body{margin:0;padding:0;overflow:hidden;background:" + background + ";}");
    }

    /** 把颜色向白色混合，用于保证次要文字达到可读对比度。 */
    static String lighten(String hex, double ratio) {
        if (hex == null || !hex.matches("#[0-9a-fA-F]{6}")) return hex;
        int[] rgb = new int[3];
        for (int i = 0; i < 3; i++) {
            int value = Integer.parseInt(hex.substring(1 + i * 2, 3 + i * 2), 16);
            rgb[i] = (int) Math.round(value + (255 - value) * ratio);
        }
        return String.format("#%02x%02x%02x", rgb[0], rgb[1], rgb[2]);
    }

    /**
     * 变量必须放在 </head> 之前：kit.css 自己也有 :root 兜底值，
     * 同优先级下后出现的生效，写在 head 开头会被默认值反覆盖。
     */
    private static String injectStyle(String html, String css) {
        String tag = "<style>" + css + "</style>";
        String lower = html.toLowerCase(java.util.Locale.ROOT);
        int close = lower.lastIndexOf("</head>");
        if (close >= 0) return html.substring(0, close) + tag + html.substring(close);
        int head = lower.indexOf("<head>");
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
    public static String unwrap(String content) {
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
    public static List<String> inspect(String html) {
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

    /** 供控制器判断侧车是否可用；版本与依赖摘要同一次探测拿到，避免两个口径。 */
    public boolean rendererReady() {
        return renderer.status().ready();
    }

    public String rendererVersion() {
        return renderer.status().version();
    }

    public String rendererKitHash() {
        return renderer.status().kitHash();
    }

    static ObjectNode error(String code, String message) {
        return JSON.createObjectNode().put("code", code).put("message", message);
    }
}
