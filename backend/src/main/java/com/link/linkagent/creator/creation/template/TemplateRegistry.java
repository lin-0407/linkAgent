package com.link.linkagent.creator.creation.template;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.link.linkagent.creator.creation.asset.mapper.CreationAssetMapper;
import com.link.linkagent.creator.creation.asset.model.AssetRequests.StoredFile;
import com.link.linkagent.creator.creation.asset.model.CreationAsset;
import com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.Asset;
import com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.Candidate;
import com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.Scene;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 模板版本的读写与整片投影。
 *
 * <p>两个关键取舍：
 * <ul>
 *   <li>投影在编译期做，不修改故事板文档。故事板是作者意图，模板是产物；产物只在生成工程时
 *       盖上去，停用即恢复原场景，不需要「回写再恢复」这种容易写错的流程。</li>
 *   <li>投影失败一律回落到原场景，而不是报错。这一幕朴素一点可以接受，整片出不来不行。
 *       回落会改变工程摘要，因此绑定/解绑之后必须重新确认整片范围，不会被静默沿用。</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(prefix = "creator.media", name = "enabled", havingValue = "true")
public class TemplateRegistry implements TemplateProjector {
    private static final Logger log = LoggerFactory.getLogger(TemplateRegistry.class);

    private final CreationTemplateMapper templates;
    private final CreationAssetMapper assetMapper;
    private final ObjectMapper json;
    private final com.link.linkagent.creator.media.storage.ObjectStorageService storage;
    private final TransactionTemplate transactions;
    private final com.link.linkagent.creator.creation.storyboard.mapper.StoryboardMapper boards;
    private final com.link.linkagent.creator.creation.storyboard.service.StoryboardCodec codec;

    @org.springframework.beans.factory.annotation.Autowired
    public TemplateRegistry(CreationTemplateMapper templates, CreationAssetMapper assetMapper,
            ObjectMapper json, com.link.linkagent.creator.media.storage.ObjectStorageService storage,
            PlatformTransactionManager manager,
            com.link.linkagent.creator.creation.storyboard.mapper.StoryboardMapper boards,
            com.link.linkagent.creator.creation.storyboard.service.StoryboardCodec codec) {
        this.templates = templates;
        this.assetMapper = assetMapper;
        this.json = json;
        this.storage = storage;
        this.transactions = new TransactionTemplate(manager);
        this.boards = boards;
        this.codec = codec;
    }

    /** 测试与旧装配：没有故事板读取能力时只做投影，不提供覆盖统计。 */
    public TemplateRegistry(CreationTemplateMapper templates, CreationAssetMapper assetMapper,
            ObjectMapper json, com.link.linkagent.creator.media.storage.ObjectStorageService storage,
            PlatformTransactionManager manager) {
        this(templates, assetMapper, json, storage, manager, null, null);
    }

    /**
     * 整片画面来源：多少幕用「模型写 HTML/GSAP、侧车渲染」的代码动画，
     * 多少幕仍是渲染器画的文字卡，多少幕本身已有实拍或 AI 视频素材。
     */
    public record Coverage(int total, int ready, int footage, List<String> missing, String styleId) { }

    public Coverage coverage(String task, String owner, String boardId) {
        if (boards == null || codec == null) return new Coverage(0, 0, 0, List.of(), null);
        var board = boards.board(task, owner, boardId).orElse(null);
        if (board == null) return new Coverage(0, 0, 0, List.of(), null);
        var candidate = codec.candidate(codec.read(board.documentJson()).path("candidate"));
        var rows = templates.projectable(boardId);
        int ready = 0, footage = 0;
        List<String> missing = new ArrayList<>();
        for (Scene scene : candidate.scenes()) {
            if (scene == null) continue;
            // 已经有实拍或 AI 视频素材的场景不再套代码动画：那是把真实素材替换成示意图。
            // 它们既不算「代码动画已就绪」，也不该被说成文字卡，单独计数。
            if ("VIDEO_CLIP".equals(scene.layout()) || "AI_VIDEO".equals(scene.layout())) { footage++; continue; }
            if (matches(rows, scene)) ready++;
            else missing.add(scene.id());
        }
        String style = rows.isEmpty() ? null : rows.getFirst().getStyleId();
        return new Coverage(candidate.scenes().size(), ready, footage, List.copyOf(missing), style);
    }

    private boolean matches(List<CreationTemplate> rows, Scene scene) {
        if (!replaceable(scene)) return false;
        for (CreationTemplate row : rows) {
            if (!scene.id().equals(row.getSceneId())) continue;
            if (!sameScene(row, scene)) continue;
            if (row.getFrameCount() != frames(scene.durationMs())) continue;
            return true;
        }
        return false;
    }

    /**
     * 这一幕的画面能不能被代码动画替换。
     *
     * <p>两种情况不能：用户已经给了自己的画面（实拍或 AI 视频），以及这一幕保留素材原声——
     * 后者画面与声音是一体的，换成静音动画等于悄悄删掉声音。生成入口会拒绝原声场景，
     * 但用户可以在生成之后再改成原声或换素材，所以投影时必须再判一次。
     */
    static boolean replaceable(Scene scene) {
        if (scene == null) return false;
        if ("VIDEO_CLIP".equals(scene.layout()) || "AI_VIDEO".equals(scene.layout())) return false;
        return !"ORIGINAL".equals(scene.audioMode());
    }

    /**
     * 当前场景 → 实际会生效的模板。投影、覆盖统计与列表共用这一份判断，
     * 否则会出现「列表说未生成、整片里却在用旧动画」这种对不上的情况。
     */
    private Map<String, CreationTemplate> resolve(Candidate candidate, List<CreationTemplate> projectable) {
        Map<String, Scene> scenesById = new HashMap<>();
        for (Scene scene : candidate.scenes()) if (scene != null) scenesById.put(scene.id(), scene);
        Map<String, CreationTemplate> byScene = new HashMap<>();
        // projectable 已按创建时间倒序：同一幕取最新的一版。
        for (CreationTemplate row : projectable) {
            Scene scene = scenesById.get(row.getSceneId());
            if (scene == null || byScene.containsKey(scene.id())) continue;
            if (!replaceable(scene)) continue;
            if (!sameScene(row, scene)) continue;
            if (row.getFrameCount() != frames(scene.durationMs())) continue;
            byScene.put(scene.id(), row);
        }
        return byScene;
    }

    // ---------------------------------------------------------------- 投影

    @Override
    public Projection project(String storyboardId, Candidate candidate, List<Asset> assets) {
        if (storyboardId == null || candidate == null || candidate.scenes() == null) return new Projection(candidate, assets);
        List<CreationTemplate> projectable;
        try {
            projectable = templates.projectable(storyboardId);
        } catch (RuntimeException error) {
            // 读不到绑定就让整片按原场景走：这里抛错会把「看一眼故事板」也变成 500。
            log.info("模板绑定读取失败，本次按原场景渲染 故事板={} 原因={}", storyboardId, error.getClass().getSimpleName());
            return new Projection(candidate, assets);
        }
        if (projectable.isEmpty()) return new Projection(candidate, assets);

        // 逐幕按「内容是否还是那一版」挑最新的可用模板。故事板改版不再一刀切作废：
        // 只改了的场景回落到原画面，没改的继续用已经付过钱的动画。
        Map<String, CreationTemplate> byScene = resolve(candidate, projectable);
        if (byScene.isEmpty()) {
            log.info("模板候选 {} 条，没有一条与当前场景内容一致，整片按原场景渲染 故事板={}", projectable.size(), storyboardId);
            return new Projection(candidate, assets);
        }
        log.info("模板投影命中 {} 幕（候选 {} 条）故事板={}", byScene.size(), projectable.size(), storyboardId);

        List<Scene> scenes = new ArrayList<>(candidate.scenes().size());
        List<Asset> extended = new ArrayList<>(assets == null ? List.of() : assets);
        Map<String, Asset> known = new HashMap<>();
        for (Asset asset : extended) if (asset != null) known.put(asset.assetId(), asset);

        for (Scene scene : candidate.scenes()) {
            CreationTemplate row = scene == null ? null : byScene.get(scene.id());
            if (row == null) {
                scenes.add(scene);
                continue;
            }
            int frames = frames(scene.durationMs());
            // 时长变了就不再是同一个冻结产物：宁可退回原图，也不能拿旧片段硬凑这一幕。
            if (row.getVideoAssetId() == null || frames != row.getFrameCount()) {
                scenes.add(scene);
                continue;
            }
            Asset video = known.get(row.getVideoAssetId());
            if (video == null) {
                video = assetOf(row.getTaskId(), row.getOwnerId(), row.getVideoAssetId());
                if (video == null) {
                    log.info("模板素材不可用，本次按原场景渲染 模板={}", row.getTemplateId());
                    scenes.add(scene);
                    continue;
                }
                known.put(video.assetId(), video);
                extended.add(video);
            }
            scenes.add(projection(scene, video.assetId(), row.getFrameCount()));
        }
        return new Projection(new Candidate(scenes, candidate.creativeChoices(), candidate.reviewNotes(),
                candidate.draftSettings()), List.copyOf(extended));
    }

    /**
     * 投影成整片能直接吃的形状：layout=VIDEO_CLIP、body 为空、片段静音。
     * 旁白与字幕原样保留——声音永远归主渲染器，这里只换画面来源。
     */
    static Scene projection(Scene scene, String videoAssetId, int frameCount) {
        return new Scene(scene.id(), "VIDEO_CLIP", scene.title(), List.of(), scene.narration(), scene.durationMs(),
                videoAssetId, 0L, Math.round(frameCount * 1000.0 / 30), "CONTAIN",
                // 片段本身不发声；旁白模式保持不变，voice 才能继续挂在整片音轨上。
                scene.audioMode(), scene.narrationAssetId(), scene.cues(), scene.sourceRefs(), scene.visualPrompt());
    }

    static int frames(long durationMs) {
        return (int) Math.round(durationMs * 30.0 / 1000);
    }

    /**
     * 场景内容是否还是生成模板时那一版。
     *
     * <p>只比「画面上会看到的输入」：标题、正文、逐句时间码、布局、是否原声。
     * 旁白音色这类不影响画面的字段不参与，否则换个音色就把整片动画废掉。
     *
     * <p>时长按帧比：契约里的毫秒是按 30fps 量化后的值（6730ms → 202 帧 → 6733ms），
     * 直接拿原始毫秒和量化毫秒比，会把同一幕判成两个场景，刚生成好的动画永远接不进整片。
     */
    boolean sameScene(CreationTemplate row, Scene scene) {
        if (row == null || scene == null || row.getOriginalSceneJson() == null) return false;
        com.fasterxml.jackson.databind.JsonNode stored;
        try {
            stored = json.readTree(row.getOriginalSceneJson());
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            return false;
        }
        if (!scene.id().equals(stored.path("id").asText(null))) return false;
        if (!scene.title().equals(stored.path("title").asText(null))) return false;
        if (!java.util.Objects.equals(scene.layout(), stored.path("layout").asText(null))) return false;
        // 只有「原声」会改变能不能换画面；TTS 换旁白音色不算场景变化。
        boolean storedOriginal = "ORIGINAL".equals(stored.path("audioMode").asText(""));
        if ("ORIGINAL".equals(scene.audioMode()) != storedOriginal) return false;
        if (frames(scene.durationMs()) != frames(stored.path("durationMs").asLong(-1))) return false;
        if (!texts(scene.body()).equals(texts(stored.path("body")))) return false;
        return cueTexts(scene.cues()).equals(cueTexts(stored.path("cues")));
    }

    private static List<String> texts(List<String> values) {
        return values == null ? List.of() : values;
    }

    private static List<String> texts(com.fasterxml.jackson.databind.JsonNode array) {
        List<String> result = new ArrayList<>();
        if (array != null && array.isArray()) for (var item : array) result.add(item.asText(""));
        return result;
    }

    private static List<String> cueTexts(List<com.link.linkagent.creator.creation.storyboard.model.StoryboardModels.Cue> cues) {
        List<String> result = new ArrayList<>();
        if (cues != null) for (var cue : cues) result.add(cue.startMs() + "-" + cue.endMs() + ":" + cue.text());
        return result;
    }

    private static List<String> cueTexts(com.fasterxml.jackson.databind.JsonNode array) {
        List<String> result = new ArrayList<>();
        if (array != null && array.isArray())
            for (var item : array)
                result.add(item.path("startMs").asLong() + "-" + item.path("endMs").asLong() + ":"
                        + item.path("text").asText(""));
        return result;
    }

    private Asset assetOf(String task, String owner, String assetId) {
        CreationAsset row = assetMapper.find(task, owner, assetId).orElse(null);
        if (row == null || !"READY".equals(row.getStatus()) || !"VIDEO_CLIP".equals(row.getKind())) return null;
        try {
            StoredFile file = null;
            for (StoredFile item : json.readValue(row.getObjectsJson(),
                    new com.fasterxml.jackson.core.type.TypeReference<List<StoredFile>>() { })) {
                if ("NORMALIZED".equals(item.role())) { file = item; break; }
            }
            if (file == null) return null;
            return new Asset(row.getAssetId(), row.getKind(), row.getBucketName(), file.objectKey(), file.sha256(),
                    file.bytes(), file.contentType(), json.readTree(row.getMetadataJson()));
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            log.info("模板素材记录无法读取 素材={}", assetId);
            return null;
        }
    }

    // ---------------------------------------------------------------- 版本

    /**
     * 取一个可用的生成槽位：能复用的直接返回原版本，正在跑的拒绝重复提交，其余情况新建。
     * 幂等键落在 (故事板, 场景, 渲染规格) 上，同一份 HTML 不会渲染两次。
     */
    public Slot acquire(String task, String owner, String boardId, long revision, String sceneId, String cacheKey,
            String html, String kitHash, String rendererVersion, String styleId, long durationMs, int frames,
            String originalSceneJson, String checkJson, String modelVersion) {
        return acquire(task, owner, boardId, revision, sceneId, cacheKey, html, kitHash, rendererVersion, styleId,
                durationMs, frames, originalSceneJson, checkJson, modelVersion, null, null, 0, 0, 0, null);
    }

    /** 带生成方式与用量的槽位：Agent 与固定循环共用同一张表，界面和费用按版本追溯。 */
    public Slot acquire(String task, String owner, String boardId, long revision, String sceneId, String cacheKey,
            String html, String kitHash, String rendererVersion, String styleId, long durationMs, int frames,
            String originalSceneJson, String checkJson, String modelVersion, String generationMode,
            String agentRunId, int agentRounds, int promptTokens, int completionTokens, java.math.BigDecimal costCny) {
        return acquire(task, owner, boardId, revision, sceneId, cacheKey, html, kitHash, rendererVersion, styleId,
                durationMs, frames, originalSceneJson, checkJson, modelVersion, generationMode, agentRunId,
                agentRounds, promptTokens, completionTokens, costCny, true);
    }

    /**
     * @param reuseCached 为 false 时只按「同一份 HTML」去重，不复用同一批输入的历史版本。
     *                    用户点「重新生成」要的是新写的一版，命中旧缓存等于花钱买回旧画面。
     */
    public Slot acquire(String task, String owner, String boardId, long revision, String sceneId, String cacheKey,
            String html, String kitHash, String rendererVersion, String styleId, long durationMs, int frames,
            String originalSceneJson, String checkJson, String modelVersion, String generationMode,
            String agentRunId, int agentRounds, int promptTokens, int completionTokens, java.math.BigDecimal costCny,
            boolean reuseCached) {
        String specHash = TemplateSpecs.specHash(html, 1280, 720, 30, durationMs, frames, kitHash, rendererVersion);
        return transactions.execute(status -> {
            Optional<CreationTemplate> sameSpec = templates.bySpec(boardId, sceneId, specHash);
            if (sameSpec.isPresent()) {
                CreationTemplate row = sameSpec.get();
                // 这份 HTML 已经渲染成功过：直接复用，不再让模型重写同一份代码。
                if (row.getVideoAssetId() != null) return new Slot(row, true);
                // 崩溃可能留下没有产物的 GENERATING；超过恢复窗口先标失败，再按原记录重试。
                if (CreationTemplate.GENERATING.equals(row.getStatus())) {
                    java.time.LocalDateTime cutoff = java.time.LocalDateTime.now().minusMinutes(20);
                    boolean stale = row.getUpdateTime() == null || row.getUpdateTime().isBefore(cutoff);
                    if (!stale)
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "这一幕的动画正在生成，请稍后刷新");
                    if (templates.failStaleGenerating(row.getTemplateId(), cutoff) != 1)
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "模板状态已变化，请刷新后重试");
                    if (templates.reopen(row.getTemplateId()) != 1)
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "模板状态已变化，请刷新后重试");
                    return new Slot(templates.find(task, owner, row.getTemplateId()).orElse(row), false);
                }
                // 之前失败或被人停用：重新打开原记录。再插一行会撞 (故事板, 场景, 规格) 唯一键。
                if (CreationTemplate.FAILED.equals(row.getStatus()) || CreationTemplate.DISABLED.equals(row.getStatus())) {
                    if (templates.reopen(row.getTemplateId()) != 1)
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "模板状态已变化，请刷新后重试");
                    return new Slot(templates.find(task, owner, row.getTemplateId()).orElse(row), false);
                }
                throw new ResponseStatusException(HttpStatus.CONFLICT, "这一幕的动画正在生成，请稍后刷新");
            }
            Optional<CreationTemplate> cached = templates.latestByCache(task, owner, boardId, sceneId, cacheKey);
            if (cached.isPresent()) {
                CreationTemplate row = cached.get();
                boolean running = CreationTemplate.GENERATING.equals(row.getStatus());
                if (running && row.getUpdateTime() != null
                        && row.getUpdateTime().isAfter(java.time.LocalDateTime.now().minusMinutes(20)))
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "这一幕的动画正在生成，请稍后刷新");
                // 只防并发，不复用：强制重新生成时不拿同一批输入的旧产物顶替这一轮的新代码。
                if (reuseCached && !running && row.getVideoAssetId() != null)
                    return new Slot(row, true);
            }
            CreationTemplate fresh = new CreationTemplate();
            fresh.setTemplateId(UUID.randomUUID().toString());
            fresh.setTaskId(task);
            fresh.setOwnerId(owner);
            fresh.setStoryboardId(boardId);
            fresh.setStoryboardRevision(revision);
            fresh.setSceneId(sceneId);
            fresh.setRenderSpecHash(specHash);
            fresh.setCacheKey(cacheKey);
            // 产物还没生成，先写占位摘要：唯一键需要非空，真正的摘要登记时覆盖。
            fresh.setArtifactSha256(TemplateSpecs.sha256("pending:" + specHash));
            fresh.setKitHash(kitHash);
            fresh.setRendererVersion(rendererVersion);
            fresh.setStyleId(styleId);
            fresh.setStatus(CreationTemplate.GENERATING);
            fresh.setDurationMs(durationMs);
            fresh.setFrameCount(frames);
            fresh.setHtml(html);
            fresh.setOriginalSceneJson(originalSceneJson);
            fresh.setCheckJson(checkJson);
            fresh.setGenerationMode(generationMode == null ? "LOOP" : generationMode);
            fresh.setAgentRunId(agentRunId);
            fresh.setAgentRounds(agentRounds);
            fresh.setPromptTokens(promptTokens);
            fresh.setCompletionTokens(completionTokens);
            fresh.setLlmCostCny(costCny == null ? java.math.BigDecimal.ZERO : costCny);
            templates.insert(fresh);
            return new Slot(fresh, false);
        });
    }

    /** 生成槽位：reused=true 时不再调用模型、不再渲染，直接复用已有素材。 */
    public record Slot(CreationTemplate template, boolean reused) { }

    public void complete(CreationTemplate template, String status, String videoAssetId, String artifactSha256,
            String kitHash, String rendererVersion, String checkJson, String qualityJson, String visionJson,
            int attempts, long elapsedMs) {
        complete(template, status, videoAssetId, artifactSha256, kitHash, rendererVersion, checkJson, qualityJson,
                visionJson, attempts, elapsedMs, null, 0, 0, 0, java.math.BigDecimal.ZERO);
    }

    /** 完成时把生成方式与用量一起写进版本行：费用、轮次和状态永远来自同一次提交。 */
    public void complete(CreationTemplate template, String status, String videoAssetId, String artifactSha256,
            String kitHash, String rendererVersion, String checkJson, String qualityJson, String visionJson,
            int attempts, long elapsedMs, String generationMode, int agentRounds, int promptTokens,
            int completionTokens, java.math.BigDecimal costCny) {
        transactions.executeWithoutResult(state -> {
            String specHash = TemplateSpecs.specHash(template.getHtml(), 1280, 720, 30, template.getDurationMs(),
                    template.getFrameCount(), kitHash, rendererVersion);
            int updated = templates.finish(template.getTemplateId(), status, videoAssetId, artifactSha256, specHash,
                    kitHash, rendererVersion, checkJson, qualityJson, visionJson, attempts, elapsedMs,
                    generationMode == null ? "LOOP" : generationMode, template.getAgentRunId(), agentRounds,
                    promptTokens, completionTokens, costCny == null ? java.math.BigDecimal.ZERO : costCny);
            if (updated != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "模板状态已变化，请刷新后重试");
        });
    }

    /** 标记费用来源；写失败不影响产物本身，日志里留一条即可。 */
    public void markAccountingSource(String templateId, String source) {
        try {
            templates.accountingSource(templateId, source);
        } catch (RuntimeException error) {
            log.info("模板费用来源标记失败 模板={} 类型={}", templateId, error.getClass().getSimpleName());
        }
    }

    /** 把 Agent 的整轮费用与决策轮次回填到选中版本；失败尝试的成本也归在这一版上。 */
    public void recordAgentOutcome(String templateId, int rounds, java.math.BigDecimal cost) {
        templates.recordAgentOutcome(templateId, rounds, cost == null ? java.math.BigDecimal.ZERO : cost);
    }

    /** 选定当前版本：其余合格候选降级，保证「一场景一动画」不会被旧候选偷偷接管。 */
    public void supersede(String storyboardId, String sceneId, String keepTemplateId) {
        templates.supersede(storyboardId, sceneId, keepTemplateId);
    }

    public void fail(String templateId, String code, String message, int attempts, long elapsedMs) {
        templates.fail(templateId, code, message, attempts, elapsedMs, "LOOP", null, 0, 0, 0,
                java.math.BigDecimal.ZERO);
    }

    public void fail(String templateId, String code, String message, int attempts, long elapsedMs,
            String generationMode, String agentRunId, int agentRounds, int promptTokens, int completionTokens,
            java.math.BigDecimal costCny) {
        templates.fail(templateId, code, message, attempts, elapsedMs, generationMode == null ? "LOOP" : generationMode,
                agentRunId, agentRounds, promptTokens, completionTokens,
                costCny == null ? java.math.BigDecimal.ZERO : costCny);
    }

    /**
     * 派生视频登记成素材：与模板状态同事务提交，任一步失败都不会留下可被整片引用的半成品。
     * 幂等键用渲染规格摘要，重复登记直接复用原素材。
     */
    public String registerVideo(CreationTemplate template, String bucket, String objectKey, long bytes, String sha256,
            String metadataJson, String objectsJson) {
        String key = "template-" + template.getRenderSpecHash();
        return transactions.execute(state -> {
            Optional<CreationAsset> existing = assetMapper.findKey(template.getTaskId(), template.getOwnerId(), key);
            if (existing.isPresent()) return existing.get().getAssetId();
            String assetId = UUID.randomUUID().toString();
            int inserted = templates.insertDerivedVideo(assetId, template.getTaskId(), template.getOwnerId(), key,
                    "template-" + template.getSceneId() + ".mp4", bytes, sha256, bucket, objectKey, metadataJson, objectsJson);
            if (inserted != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "模板素材登记失败");
            return assetId;
        });
    }

    // ---------------------------------------------------------------- 状态

    public List<CreationTemplate> byBoard(String task, String owner, String boardId) {
        return templates.byBoard(task, owner, boardId);
    }

    public CreationTemplate require(String task, String owner, String templateId) {
        return templates.find(task, owner, templateId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "模板不存在或不属于本任务"));
    }

    public CreationTemplate confirm(String task, String owner, String templateId) {
        CreationTemplate row = require(task, owner, templateId);
        if (templates.confirm(templateId) != 1)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "只有警告或未检查状态需要确认");
        return require(task, owner, templateId);
    }

    public CreationTemplate disable(String task, String owner, String templateId) {
        require(task, owner, templateId);
        if (templates.disable(templateId) != 1)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前状态不能停用");
        return require(task, owner, templateId);
    }

    public CreationTemplate enable(String task, String owner, String templateId) {
        CreationTemplate row = require(task, owner, templateId);
        if (row.getVideoAssetId() == null)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "这条模板没有可用的成片，请重新生成");
        if (templates.enable(templateId) != 1)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "只有已停用的模板可以重新启用");
        return require(task, owner, templateId);
    }

    /** 素材是否还在可用状态：前端据此判断「显示可用但点开是空的」这种反差。 */
    public Map<String, Boolean> assetReady(List<CreationTemplate> rows) {
        Map<String, Boolean> result = new LinkedHashMap<>();
        for (CreationTemplate row : rows) {
            if (row.getVideoAssetId() == null) {
                result.put(row.getTemplateId(), false);
                continue;
            }
            CreationAsset asset = assetMapper.find(row.getTaskId(), row.getOwnerId(), row.getVideoAssetId()).orElse(null);
            result.put(row.getTemplateId(), asset != null && "READY".equals(asset.getStatus()));
        }
        return result;
    }

    /** 预览地址只走规范化文件；素材缺失时返回空，不拿签名地址去骗前端。 */
    public com.link.linkagent.creator.media.storage.PresignedObjectRead previewUrl(String task, String owner,
            String assetId, java.time.Duration ttl) {
        CreationAsset row = assetMapper.find(task, owner, assetId).orElse(null);
        if (row == null || !"READY".equals(row.getStatus())) return null;
        try {
            for (StoredFile file : json.readValue(row.getObjectsJson(),
                    new com.fasterxml.jackson.core.type.TypeReference<List<StoredFile>>() { })) {
                if ("NORMALIZED".equals(file.role()))
                    return storage.presignBrowserGetObject(row.getBucketName(), file.objectKey(), ttl);
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            log.info("模板素材派生文件无法读取 素材={}", assetId);
        }
        return null;
    }

    /** 同一批输入已经有可用产物时直接返回，重复点击不再调用模型。 */
    public Optional<CreationTemplate> reusable(String task, String owner, String boardId, String sceneId, String cacheKey) {
        return templates.latestByCache(task, owner, boardId, sceneId, cacheKey)
                .filter(row -> row.getVideoAssetId() != null && row.bindable());
    }

    /**
     * 给界面的最小事实：状态、能不能用、为什么不能用。
     * 故意不带 html 与原始场景，避免列表接口把整段代码推给浏览器。
     */
    public record SceneTemplateView(String sceneId, String templateId, String status, boolean confirmed, boolean bound,
            boolean assetReady, boolean currentRevision, long durationMs, int frameCount, String styleId,
            int attempts, long elapsedMs, boolean qualityChecked, boolean qualityPassed,
            boolean visionChecked, boolean visionPassed, List<String> qualityIssues, List<String> visionIssues,
            String failureCode, String failureMessage, String createTime, String generationMode, int agentRounds,
            java.math.BigDecimal costCny) { }

    public List<SceneTemplateView> view(String task, String owner, String boardId) {
        List<CreationTemplate> rows = new ArrayList<>(templates.byBoard(task, owner, boardId));
        // 整片会用同任务其他故事板版本的模板（内容没变的幕继续生效）。
        // 列表只给当前 board 的话，用户看得到「未生成」、整片里却在用旧动画，也没法停用。
        Map<String, CreationTemplate> effective = effective(task, owner, boardId);
        java.util.Set<String> known = new java.util.HashSet<>();
        for (CreationTemplate row : rows) known.add(row.getTemplateId());
        for (CreationTemplate row : effective.values()) if (known.add(row.getTemplateId())) rows.add(row);
        if (rows.isEmpty()) return List.of();
        // 「当前版本」只看修订号：状态是否可用是另一件事，两者混在一起会让人误以为失败是改版造成的。
        Integer revision = templates.boardRevision(boardId);
        // 能不能接入只看「实际会不会被投影」，与投影口径同一个判断。
        boolean resolvable = boards != null && codec != null;
        java.util.Set<String> bindable = new java.util.HashSet<>();
        for (CreationTemplate row : templates.bindable(boardId)) bindable.add(row.getTemplateId());
        java.util.Map<String, String> effectiveByScene = new HashMap<>();
        for (CreationTemplate row : effective.values()) effectiveByScene.put(row.getSceneId(), row.getTemplateId());
        Map<String, Boolean> ready = assetReady(rows);
        List<SceneTemplateView> result = new ArrayList<>(rows.size());
        for (CreationTemplate row : rows) {
            boolean currentRevision = revision != null && revision == row.getStoryboardRevision();
            boolean readyNow = Boolean.TRUE.equals(ready.get(row.getTemplateId()));
            boolean usable = resolvable
                    ? row.getTemplateId().equals(effectiveByScene.get(row.getSceneId()))
                    : bindable.contains(row.getTemplateId());
            var quality = report(row.getQualityJson());
            var vision = report(row.getVisionJson());
            result.add(new SceneTemplateView(row.getSceneId(), row.getTemplateId(), row.getStatus(), row.isConfirmed(),
                    usable && readyNow, readyNow, currentRevision, row.getDurationMs(),
                    row.getFrameCount(), row.getStyleId(), row.getAttempts(), row.getElapsedMs(),
                    quality.path("checked").asBoolean(false), quality.path("passed").asBoolean(false),
                    vision.path("checked").asBoolean(false), vision.path("passed").asBoolean(false),
                    issues(quality), issues(vision), row.getFailureCode(),
                    row.getFailureMessage(), row.getCreateTime() == null ? null : row.getCreateTime().toString(),
                    row.getGenerationMode() == null ? "LOOP" : row.getGenerationMode(), row.getAgentRounds(),
                    row.getLlmCostCny() == null ? java.math.BigDecimal.ZERO : row.getLlmCostCny()));
        }
        return result;
    }

    /** 当前故事板下逐幕实际生效的模板；读不到故事板时返回空，由调用方按原逻辑处理。 */
    private Map<String, CreationTemplate> effective(String task, String owner, String boardId) {
        if (boards == null || codec == null) return Map.of();
        var board = boards.board(task, owner, boardId).orElse(null);
        if (board == null) return Map.of();
        List<CreationTemplate> projectable;
        try {
            projectable = templates.projectable(boardId);
        } catch (RuntimeException error) {
            return Map.of();
        }
        if (projectable.isEmpty()) return Map.of();
        var candidate = codec.candidate(codec.read(board.documentJson()).path("candidate"));
        return resolve(candidate, projectable);
    }

    private com.fasterxml.jackson.databind.JsonNode report(String value) {
        if (value == null || value.isBlank()) return json.createObjectNode();
        try {
            return json.readTree(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            return json.createObjectNode();
        }
    }

    private List<String> issues(com.fasterxml.jackson.databind.JsonNode report) {
        List<String> result = new ArrayList<>();
        for (var issue : report.path("issues")) result.add(issue.asText());
        return result;
    }
}
