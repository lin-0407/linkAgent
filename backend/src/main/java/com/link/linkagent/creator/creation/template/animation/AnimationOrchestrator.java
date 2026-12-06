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
import com.link.linkagent.creator.creation.template.animation.AnimationModels.Session;
import com.link.linkagent.llm.TokenCounter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * 有限编排器：把「写、验、修」做成有明确槽数和停止条件的阶段机，而不是自由循环。
 *
 * <p>每个阶段只允许固定的动作集合，越界动作由服务端拒绝并消耗当前槽位；槽位、单幕 token、费用与墙钟
 * 任一耗尽就停，带着已有版本收敛。已全部通过就不再为了「更漂亮」多花一次调用。
 *
 * <p>历史只有一个来源：{@link AnimationSessionService}。这里不新建摘要、不做 RAG、不每幕重置。
 */
@Service
@ConditionalOnProperty(prefix = "creator.media", name = "enabled", havingValue = "true")
public class AnimationOrchestrator {
    private static final Logger log = LoggerFactory.getLogger(AnimationOrchestrator.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final AnimationSessionService sessions;
    private final AnimationRevisionService revisions;
    private final AnimationCallLedger ledger;
    private final AnimationModelClient client;
    private final AnimationToolExecutor tools;
    private final AnimationVisionReviewer vision;
    private final AnimationResourceCatalog catalog;
    private final AnimationProperties properties;
    private final SceneTemplateService templates;
    private final TemplateRegistry registry;
    private final TokenCounter counter;

    public AnimationOrchestrator(AnimationSessionService sessions, AnimationRevisionService revisions,
            AnimationCallLedger ledger, AnimationModelClient client, AnimationToolExecutor tools,
            AnimationVisionReviewer vision, AnimationResourceCatalog catalog, AnimationProperties properties,
            SceneTemplateService templates, TemplateRegistry registry, TokenCounter counter) {
        this.sessions = sessions;
        this.revisions = revisions;
        this.ledger = ledger;
        this.client = client;
        this.tools = tools;
        this.vision = vision;
        this.catalog = catalog;
        this.properties = properties;
        this.templates = templates;
        this.registry = registry;
        this.counter = counter;
    }

    /** 编排被迫停止：预算、未知费用、取消、基础设施不可用。原因要能直接给用户看。 */
    public static class Stop extends RuntimeException {
        private final String reason;
        public Stop(String reason, String message) {
            super(message);
            this.reason = reason;
        }
        public String reason() { return reason; }
    }

    public record SceneOutcome(String status, String reason, String revisionId, String templateId,
            boolean promoted) { }

    /**
     * 跑完一幕。调用方负责 per-scene 状态落库与租约；这里只做该幕的工作。
     *
     * @param cancelled 取消检查；返回 true 时在下一个安全边界停止，不再发起付费调用
     */
    public SceneOutcome scene(AnimationModels.RunState state, Session session, String sceneId, String leaseOwner,
            BooleanSupplier cancelled) throws Exception {
        AnimationModels.SceneProgress progress = state.scene(sceneId);
        long startedAt = System.currentTimeMillis();
        progress.status = AnimationModels.SceneStatus.RUNNING;
        progress.phase = AnimationModels.Phase.PREPARE;
        progress.startedAt = startedAt;
        // 场景准备失败（原声、时长不足）是业务结论，不是系统故障：按失败记原因，继续下一幕。
        SceneTemplateService.Preparation preparation;
        try {
            preparation = templates.prepare(session.taskId(), session.ownerId(), state.boardId, sceneId);
        } catch (IllegalStateException error) {
            return fail(progress, "SCENE_NOT_REPAIRABLE", error.getMessage(), startedAt);
        }
        var ctx = new AnimationToolExecutor.Context(state.runId, session.sessionId(), session.taskId(),
                session.ownerId(), state.boardId, session.inputEpoch(), session.contextEpoch(), sceneId, preparation);

        // REPAIR 必须从调用方指定的基准开始；只认本会话、本幕的版本，避免拿别幕源码当基准。
        // 其他模式取这一幕的最新版本，用于跳过已通过的检查。
        Revision revision = null;
        if ("REPAIR".equals(state.mode) && progress.revisionId != null) {
            Revision candidate = revisions.byId(progress.revisionId).orElse(null);
            // 只认本会话、本幕的版本：参数可以被伪造，跨幕源码会让补丁改到别人的画面。
            if (candidate != null && sceneId.equals(candidate.sceneId())
                    && session.sessionId().equals(candidate.sessionId())) revision = candidate;
        } else {
            revision = revisions.latest(session.sessionId(), sceneId).orElse(null);
        }
        // 找不到基准是参数问题，不能默默从零生成——那会让「改一句」变成「重写整幕」。
        if ("REPAIR".equals(state.mode) && revision == null)
            return fail(progress, "BASE_REVISION_NOT_FOUND", "这一幕还没有可修改的版本，请先补齐画面", startedAt);

        String system = AnimationProtocol.system(catalog);
        String feedback = null;
        boolean needsVerify = revision != null && !"REPAIR".equals(state.mode);
        int authorUsed = 0, repairUsed = 0, resourceUsed = 0;
        // 首版截断或空正文时不再原样重采样：直接用一次受控恢复槽（末次修复档），失败就停。
        boolean recoveryUsed = false;
        String stopReason = AnimationModels.StopReason.SLOTS_EXHAUSTED;

        while (true) {
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
                throw new Stop(AnimationModels.StopReason.CANCELLED, "运行已取消");
            if (System.currentTimeMillis() - startedAt > properties.getMaxWallSeconds() * 1000)
                throw new Stop(AnimationModels.StopReason.WALL_EXCEEDED, "这一幕超过墙钟上限，已停止");
            if (progress.costCny.compareTo(properties.getMaxCostCny()) >= 0)
                throw new Stop(AnimationModels.StopReason.BUDGET_EXCEEDED, "这一幕达到费用上限，已停止");

            if (needsVerify) {
                Verify verify = verify(ctx, revision, progress, cancelled, state.authorizedCny);
                if (verify.passed()) {
                    return finalizeScene(state, ctx, revision, verify, progress, startedAt);
                }
                if (!verify.credible()) {
                    // 没检查成不能当成通过，也不能据此反复重写：报未检查，留给人决定。
                    progress.status = AnimationModels.SceneStatus.NEEDS_CONFIRMATION;
                    progress.reason = verify.reason();
                    progress.endedAt = System.currentTimeMillis();
                    progress.wallMs = progress.endedAt - startedAt;
                    return new SceneOutcome(progress.status, progress.reason, revision.revisionId(), null, false);
                }
                feedback = verify.feedback();
                needsVerify = false;
            }

            boolean canAuthor = revision == null && authorUsed < properties.getAuthorSlots();
            boolean recover = revision == null && !canAuthor && !recoveryUsed;
            boolean canRepair = revision != null && repairUsed < properties.getRepairSlots();
            if (!canAuthor && !recover && !canRepair) break;

            boolean writing = canAuthor || recover;
            String phase = writing ? AnimationModels.Phase.AUTHOR : AnimationModels.Phase.REPAIR;
            progress.phase = phase;
            boolean lastRepair = !writing && repairUsed == properties.getRepairSlots() - 1;
            int maxTokens = canAuthor ? properties.getAuthorMaxTokens()
                    : writing ? properties.getFinalRepairMaxTokens()
                    : (repairUsed == 0 ? properties.getFirstRepairMaxTokens() : properties.getFinalRepairMaxTokens());
            String allowed = writing
                    ? "write_scene, read_scene, read_skill, search_components, read_component, read_video_context"
                    : "patch_scene, read_scene, read_skill, search_components, read_component";
            String stageDetail = feedback == null ? (writing ? "这是这一幕的第一版" : "按反馈做定向修改")
                    : "上一轮检查的问题：" + truncate(feedback, 900);
            sessions.append(session.sessionId(), state.runId, session.inputEpoch(), session.contextEpoch(),
                    sceneId, "user", "STAGE", AnimationProtocol.stage(phase, sceneId, stageDetail, allowed),
                    null, null);

            List<JsonNode> messages = messages(session, system);
            int estimated = AnimationModelClient.estimateInputTokens(messages, counter::count);
            long remainingTokens = Math.max(0, properties.getMaxTotalTokensPerScene() - progress.tokens());
            // 输入保守估计加本次输出上限都必须装得下；不临时压缩 max_tokens 造成不可预测的截断。
            if (estimated + maxTokens > remainingTokens) {
                stopReason = AnimationModels.StopReason.BUDGET_EXCEEDED;
                feedback = "本幕累计 token 预算不足（已用 " + progress.tokens() + "，剩余 " + remainingTokens + "）";
                break;
            }
            if (estimated > properties.getMaxInputTokens() * 0.8) {
                checkpoint(state, session, preparation, revision);
                session = sessions.require(session.sessionId());
                ctx = new AnimationToolExecutor.Context(state.runId, session.sessionId(), session.taskId(),
                        session.ownerId(), state.boardId, session.inputEpoch(), session.contextEpoch(), sceneId,
                        preparation);
            }
            String effort = recover ? "high" : effortFor(state.effortPolicy, phase, lastRepair);
            AnimationCallLedger.Outcome call;
            try {
                call = ledger.call(new AnimationCallLedger.CallRequest(session.sessionId(), state.runId,
                        session.taskId(), session.ownerId(), state.boardId, sceneId,
                        writing ? AnimationModels.CallKind.AUTHOR : AnimationModels.CallKind.REPAIR,
                        writing ? authorUsed + (recover ? 1 : 0) : repairUsed, maxTokens, estimated, effort,
                        messages, true, state.authorizedCny, properties.getModelTimeoutSeconds()));
            } catch (AnimationCallLedger.BudgetStop stop) {
                throw new Stop(stop.reason(), stop.getMessage());
            }
            var response = call.response();
            progress.promptTokens += response.promptTokens() == null ? 0 : response.promptTokens();
            progress.completionTokens += response.completionTokens() == null ? 0 : response.completionTokens();
            // 本幕费用按每次调用的真实结算累加；运行总额另有账本口径，两者不互相替代。
            progress.costCny = progress.costCny.add(call.amount() == null ? BigDecimal.ZERO : call.amount());

            if (!response.usable()) {
                // 截断、空正文、非法 JSON 都当作一次失败的作者尝试：不应用、不渲染残片。
                String code = response.truncated() ? "TRUNCATED" : response.code();
                sessions.append(session.sessionId(), state.runId, session.inputEpoch(), session.contextEpoch(),
                        sceneId, "assistant", "ASSISTANT_ACTION",
                        response.content() == null ? "" : response.content(), call.callId(), null);
                sessions.append(session.sessionId(), state.runId, session.inputEpoch(), session.contextEpoch(),
                        sceneId, "user", "TOOL_RESULT",
                        AnimationProtocol.toolResult(writing ? "write_scene" : "patch_scene", call.callId(),
                                false, code, sceneId, null, null,
                                "这次输出没有被应用：" + (response.truncated() ? "输出被截断" : response.message()), null),
                        call.callId(), null);
                if (writing) {
                    if (recover) recoveryUsed = true; else authorUsed++;
                    progress.authorCalls++;
                } else { repairUsed++; progress.repairCalls++; }
                feedback = "上一次输出不可用：" + code;
                if (!canAuthor && repairUsed >= properties.getRepairSlots()) break;
                continue;
            }

            // assistant 原文先持久化，再解析与执行：历史里必须是模型真实写出的代码，不是一句成功摘要。
            sessions.append(session.sessionId(), state.runId, session.inputEpoch(), session.contextEpoch(),
                    sceneId, "assistant", "ASSISTANT_ACTION", response.content(), call.callId(), null);
            var decision = AnimationProtocol.parse(response.content());
            if (decision == null) {
                if (writing) {
                    if (recover) recoveryUsed = true; else authorUsed++;
                    progress.authorCalls++;
                } else { repairUsed++; progress.repairCalls++; }
                feedback = "模型没有输出可执行的决策 JSON";
                sessions.append(session.sessionId(), state.runId, session.inputEpoch(), session.contextEpoch(),
                        sceneId, "user", "TOOL_RESULT",
                        AnimationProtocol.toolResult("protocol", call.callId(), false, "BAD_DECISION", sceneId,
                                null, null, "回复不是 {\"action\":..,\"args\":..} 结构", null),
                        call.callId(), null);
                continue;
            }
            String action = decision.action();
            if (isRead(action)) {
                if (resourceUsed >= properties.getResourceSlots()) {
                    sessions.append(session.sessionId(), state.runId, session.inputEpoch(), session.contextEpoch(),
                            sceneId, "user", "TOOL_RESULT",
                            AnimationProtocol.toolResult(action, call.callId(), false, "SLOT_EXHAUSTED", sceneId,
                                    null, null, "资源读取次数已用完，请直接写代码或做修改", null),
                            call.callId(), null);
                    continue;
                }
                resourceUsed++;
                AnimationToolExecutor.Outcome outcome = tools.execute(action, decision.args(), ctx);
                sessions.append(session.sessionId(), state.runId, session.inputEpoch(), session.contextEpoch(),
                        sceneId, "user", "TOOL_RESULT",
                        AnimationProtocol.toolResult(action, call.callId(), outcome.ok(), outcome.code(), sceneId,
                                outcome.revisionId(), outcome.sourceHash(), outcome.message(), outcome.data()),
                        call.callId(), null);
                continue;
            }
            if ("write_scene".equals(action)) {
                // 整篇重写只在两种情况下允许：还没有版本（首版），或已是最后一次修复槽且说明为什么要整篇换。
                boolean permitted = canAuthor || recover || (canRepair && lastRepair
                        && decision.args().path("replaceReason").asText("").length() >= 4);
                if (!permitted) {
                    // 被拒绝也要消耗当前槽位：否则模型可以靠反复提交同一动作无限循环，每次都真实计费。
                    if (writing) {
                        if (recover) recoveryUsed = true; else authorUsed++;
                        progress.authorCalls++;
                    }
                    sessions.append(session.sessionId(), state.runId, session.inputEpoch(), session.contextEpoch(),
                            sceneId, "user", "TOOL_RESULT",
                            AnimationProtocol.toolResult(action, call.callId(), false, "PHASE_NOT_ALLOWED", sceneId,
                                    null, null, "当前阶段只能做定向 patch；整篇重写只在最后一次修复槽且给出 replaceReason 时允许",
                                    null),
                            call.callId(), null);
                    continue;
                }
                if (writing) {
                    if (recover) recoveryUsed = true; else authorUsed++;
                    progress.authorCalls++;
                } else { repairUsed++; progress.repairCalls++; }
                AnimationToolExecutor.Outcome outcome = tools.execute(action, decision.args(), ctx);
                sessions.append(session.sessionId(), state.runId, session.inputEpoch(), session.contextEpoch(),
                        sceneId, "user", "TOOL_RESULT",
                        AnimationProtocol.toolResult(action, call.callId(), outcome.ok(), outcome.code(), sceneId,
                                outcome.revisionId(), outcome.sourceHash(), outcome.message(), outcome.data()),
                        call.callId(), null);
                if (outcome.ok()) {
                    revision = revisions.byId(outcome.revisionId()).orElse(revision);
                    progress.revisionId = outcome.revisionId();
                    needsVerify = true;
                } else {
                    feedback = "写入被拒绝：" + outcome.message();
                }
                continue;
            }
            if ("patch_scene".equals(action)) {
                if (!canRepair) {
                    if (writing) {
                        if (recover) recoveryUsed = true; else authorUsed++;
                        progress.authorCalls++;
                    }
                    sessions.append(session.sessionId(), state.runId, session.inputEpoch(), session.contextEpoch(),
                            sceneId, "user", "TOOL_RESULT",
                            AnimationProtocol.toolResult(action, call.callId(), false, "PHASE_NOT_ALLOWED", sceneId,
                                    null, null, "还没有可修改的版本，请先用 write_scene 写出完整代码", null),
                            call.callId(), null);
                    continue;
                }
                repairUsed++;
                progress.repairCalls++;
                AnimationToolExecutor.Outcome outcome = tools.execute(action, decision.args(), ctx);
                sessions.append(session.sessionId(), state.runId, session.inputEpoch(), session.contextEpoch(),
                        sceneId, "user", "TOOL_RESULT",
                        AnimationProtocol.toolResult(action, call.callId(), outcome.ok(), outcome.code(), sceneId,
                                outcome.revisionId(), outcome.sourceHash(), outcome.message(), outcome.data()),
                        call.callId(), null);
                if (outcome.ok()) {
                    revision = revisions.byId(outcome.revisionId()).orElse(revision);
                    progress.revisionId = outcome.revisionId();
                    needsVerify = true;
                } else {
                    feedback = "补丁被拒绝：" + outcome.message();
                }
                continue;
            }
            // 阶段外动作：拒绝并消耗当前槽位，避免靠乱试绕过限制。
            if (writing) {
                if (recover) recoveryUsed = true; else authorUsed++;
                progress.authorCalls++;
            } else { repairUsed++; progress.repairCalls++; }
            sessions.append(session.sessionId(), state.runId, session.inputEpoch(), session.contextEpoch(),
                    sceneId, "user", "TOOL_RESULT",
                    AnimationProtocol.toolResult(action, call.callId(), false, "TOOL_NOT_ALLOWED", sceneId, null,
                            null, "不支持的动作：" + action, null),
                    call.callId(), null);
            feedback = "不支持的动作：" + action;
        }

        progress.status = AnimationModels.SceneStatus.FAILED;
        progress.phase = AnimationModels.Phase.DONE;
        progress.reason = stopReason + (feedback == null ? "" : "：" + truncate(feedback, 300));
        progress.endedAt = System.currentTimeMillis();
        progress.wallMs = progress.endedAt - startedAt;
        return new SceneOutcome(progress.status, progress.reason, progress.revisionId, progress.templateId, false);
    }

    private boolean isRead(String action) {
        return switch (action) {
            case "read_video_context", "read_skill", "search_components", "read_component", "read_scene" -> true;
            default -> false;
        };
    }

    private SceneOutcome fail(AnimationModels.SceneProgress progress, String code, String message, long startedAt) {
        progress.status = AnimationModels.SceneStatus.FAILED;
        progress.phase = AnimationModels.Phase.DONE;
        progress.reason = code + "：" + message;
        progress.endedAt = System.currentTimeMillis();
        progress.wallMs = progress.endedAt - startedAt;
        return new SceneOutcome(progress.status, progress.reason, progress.revisionId, null, false);
    }

    // ------------------------------------------------------------ 验证

    private record Verify(boolean passed, boolean credible, String reason, String feedback, String checkJson,
            AnimationVisionReviewer.Verdict verdict, List<TemplateRenderClient.Frame> frames) { }

    /**
     * 确定性检查 → 按事件抽帧 → 授权内审片。
     *
     * <p>检查失败时不抽帧也不审片：明确规则的错不需要模型再看一眼，省下的正是最容易白花的一次调用。
     */
    private Verify verify(AnimationToolExecutor.Context ctx, Revision revision,
            AnimationModels.SceneProgress progress, BooleanSupplier cancelled, BigDecimal authorizedCny)
            throws Exception {
        progress.phase = AnimationModels.Phase.VERIFY;
        List<Long> times = List.of();
        var check = tools.check(ctx, revision, times);
        ObjectNode report = JSON.createObjectNode();
        report.put("checked", check.checked()).put("passed", check.passed());
        ArrayNode findings = report.putArray("findings");
        check.findings().forEach(findings::add);
        String checkJson = report.toString();
        if (!check.checked())
            return new Verify(false, false, "CHECK_UNAVAILABLE：侧车没有给出可信检查结果", checkJson, checkJson,
                    AnimationVisionReviewer.Verdict.skipped("检查未执行"), List.of());
        if (!check.passed()) {
            ObjectNode feedback = JSON.createObjectNode();
            feedback.put("type", "check");
            feedback.set("detail", AnimationProtocol.findings(check.findings(), 30));
            return new Verify(false, true, null, feedback.toString(), checkJson,
                    AnimationVisionReviewer.Verdict.skipped("检查未通过，未进入审片"), List.of());
        }
        if (cancelled.getAsBoolean()) throw new Stop(AnimationModels.StopReason.CANCELLED, "运行已取消");
        if (progress.previewCalls >= properties.getPreviewCallsPerScene())
            return new Verify(false, false, "PREVIEW_SLOTS_EXHAUSTED：本幕预览次数已用完，画面未经审片", checkJson,
                    checkJson, AnimationVisionReviewer.Verdict.skipped("预览次数已用完"), List.of());
        progress.previewCalls++;
        var preview = tools.preview(ctx, revision, null);
        if (!preview.ok())
            return new Verify(false, false, "PREVIEW_FAILED：抽帧未成功（" + preview.code() + "）", checkJson,
                    checkJson, AnimationVisionReviewer.Verdict.skipped("没有可审的画面"), List.of());
        if (!vision.available())
            return new Verify(false, false, "VISION_UNAVAILABLE：未配置审片模型，画面未经检查", checkJson,
                    checkJson, AnimationVisionReviewer.Verdict.skipped("未配置审片"), preview.frames());
        List<String> sentences = new ArrayList<>();
        for (JsonNode sentence : ctx.preparation().scene().path("sentences"))
            sentences.add(sentence.path("text").asText(""));
        // 视觉请求的输入按帧数粗估：每帧约 1.2k 视觉 token，仍远低于文本输入，预留按此保守取整。
        var visionRequest = new AnimationCallLedger.CallRequest(ctx.sessionId(), ctx.runId(), ctx.taskId(),
                ctx.ownerId(), ctx.boardId(), ctx.sceneId(), AnimationModels.CallKind.VISION,
                progress.visionCalls + 1, properties.getVisionMaxTokens(),
                1200 * (preview.frames().size() + 1) + 800, null, List.of(), false, authorizedCny,
                properties.getModelTimeoutSeconds());
        progress.visionCalls++;
        BigDecimal before = progress.costCny;
        var verdict = vision.review(visionRequest, preview.frames(),
                ctx.preparation().scene().path("title").asText(""),
                sentences, tools.events(revision.visualEventsJson()));
        progress.costCny = before.add(verdict.costCny());
        if (!verdict.checked()) {
            revisions.savePreview(revision.revisionId(),
                    AnimationSessionService.sha256(tools.renderSource(ctx, revision)), preview.manifestJson(),
                    verdict.json());
            return new Verify(false, false, "VISION_UNCHECKED：审片未给出可信结论", checkJson, checkJson, verdict,
                    preview.frames());
        }
        // 报告与结论必须绑定同一份源码：改了代码旧报告全部失效。
        revisions.savePreview(revision.revisionId(),
                AnimationSessionService.sha256(tools.renderSource(ctx, revision)), preview.manifestJson(),
                verdict.json());
        if (!verdict.passed()) {
            ObjectNode feedback = JSON.createObjectNode();
            feedback.put("type", "vision");
            feedback.put("issues", verdict.json());
            return new Verify(false, true, null, feedback.toString(), checkJson, verdict, preview.frames());
        }
        return new Verify(true, true, null, null, checkJson, verdict, preview.frames());
    }

    // ------------------------------------------------------------ 收尾

    /**
     * 渲染并登记正式模板。质量门仍在真实 MP4 上执行；审片结论复用同一份源码的结果。
     * 只有 ACCEPTED（或用户确认过的 WARNING/GENERATED）才替换当前版本。
     */
    private SceneOutcome finalizeScene(AnimationModels.RunState state, AnimationToolExecutor.Context ctx,
            Revision revision, Verify verify, AnimationModels.SceneProgress progress, long startedAt)
            throws Exception {
        progress.phase = AnimationModels.Phase.FINALIZE;
        var preparation = ctx.preparation();
        int promptTokens = (int) Math.min(Integer.MAX_VALUE, progress.promptTokens);
        int completionTokens = (int) Math.min(Integer.MAX_VALUE, progress.completionTokens);
        var outcome = templates.render(preparation, revision.sourceHtml(), Math.max(1, progress.authorCalls + progress.repairCalls),
                startedAt, state.runId, "ANIMATION", promptTokens, completionTokens,
                !"FILL_MISSING".equals(state.mode) || revision.parentRevisionId() != null,
                new SceneTemplateService.Precomputed(verify.checkJson(), legacy(verify.verdict())));
        if (!outcome.usable()) {
            progress.status = AnimationModels.SceneStatus.FAILED;
            progress.reason = "FINALIZE_FAILED：" + outcome.feedback();
            progress.endedAt = System.currentTimeMillis();
            progress.wallMs = progress.endedAt - startedAt;
            return new SceneOutcome(progress.status, progress.reason, revision.revisionId(), null, false);
        }
        CreationTemplate row = registry.require(preparation.task(), preparation.owner(), outcome.template().getTemplateId());
        revisions.linkTemplate(revision.revisionId(), row.getTemplateId());
        boolean promoted = CreationTemplate.ACCEPTED.equals(row.getStatus()) || row.isConfirmed();
        if (promoted) registry.supersede(preparation.boardId(), preparation.sceneId(), row.getTemplateId());
        progress.templateId = row.getTemplateId();
        progress.status = CreationTemplate.ACCEPTED.equals(row.getStatus())
                ? AnimationModels.SceneStatus.SUCCEEDED : AnimationModels.SceneStatus.NEEDS_CONFIRMATION;
        progress.reason = CreationTemplate.ACCEPTED.equals(row.getStatus()) ? null
                : "状态 " + row.getStatus() + "，需要作者确认后才会接入整片";
        progress.phase = AnimationModels.Phase.DONE;
        progress.endedAt = System.currentTimeMillis();
        progress.wallMs = progress.endedAt - startedAt;
        return new SceneOutcome(progress.status, progress.reason, revision.revisionId(), row.getTemplateId(), promoted);
    }

    /**
     * 相邻两幕接缝复核：取上一幕末尾与这一幕开头的各两帧，交给一次审片。
     *
     * <p>只判「像不像同一套视觉」：配色、主体位置、编号是否延续。不强制任何固定转场。
     * 每个接缝在一次运行里只审一次；结果写进运行状态与消息，不据此自动改代码——接缝是审美问题，
     * 不是硬性错误，替作者做决定比报告问题更糟。
     */
    public void seam(AnimationModels.RunState state, Session session, String sceneId, String nextSceneId,
            BigDecimal authorizedCny, BooleanSupplier cancelled) {
        String key = sceneId + "->" + nextSceneId;
        if (state.seams.containsKey(key)) return;
        if (cancelled.getAsBoolean()) return;
        state.seams.put(key, "待审");
        try {
            Revision left = revisions.latest(session.sessionId(), sceneId).orElse(null);
            Revision right = revisions.latest(session.sessionId(), nextSceneId).orElse(null);
            if (left == null || right == null) {
                state.seams.put(key, "有一侧还没有版本，跳过");
                return;
            }
            var leftPrep = templates.prepare(session.taskId(), session.ownerId(), state.boardId, sceneId);
            var rightPrep = templates.prepare(session.taskId(), session.ownerId(), state.boardId, nextSceneId);
            var leftCtx = new AnimationToolExecutor.Context(state.runId, session.sessionId(), session.taskId(),
                    session.ownerId(), state.boardId, session.inputEpoch(), session.contextEpoch(), sceneId, leftPrep);
            var rightCtx = new AnimationToolExecutor.Context(state.runId, session.sessionId(), session.taskId(),
                    session.ownerId(), state.boardId, session.inputEpoch(), session.contextEpoch(), nextSceneId,
                    rightPrep);
            var leftPreview = tools.preview(leftCtx, left, tools.seamTimes(leftPrep.durationMs(), leftPrep.fps(), true));
            var rightPreview = tools.preview(rightCtx, right,
                    tools.seamTimes(rightPrep.durationMs(), rightPrep.fps(), false));
            if (!leftPreview.ok() || !rightPreview.ok()) {
                state.seams.put(key, "抽帧未成功，接缝未审");
                return;
            }
            List<TemplateRenderClient.Frame> frames = new ArrayList<>();
            frames.addAll(leftPreview.frames());
            frames.addAll(rightPreview.frames());
            var request = new AnimationCallLedger.CallRequest(session.sessionId(), state.runId, session.taskId(),
                    session.ownerId(), state.boardId, null, AnimationModels.CallKind.SEAM_REVIEW, 1,
                    properties.getVisionMaxTokens(), 1200 * (frames.size() + 1) + 800, null, List.of(), false,
                    authorizedCny, properties.getModelTimeoutSeconds());
            var verdict = vision.review(request, frames, leftPrep.scene().path("title").asText("") + " → "
                            + rightPrep.scene().path("title").asText(""),
                    List.of("接缝复核：只看前后两幕的配色、主体位置与编号是否延续"), List.of());
            String summary = !verdict.checked() ? "审片未给出可信结论"
                    : verdict.passed() ? "通过" : "有 " + verdict.issues().size() + " 条建议";
            state.seams.put(key, summary);
            sessions.append(session.sessionId(), state.runId, session.inputEpoch(), session.contextEpoch(), null,
                    "user", "STAGE", AnimationProtocol.stage(AnimationModels.Phase.VERIFY, null,
                            "接缝 " + key + "：" + summary, "无（接缝结论只报告，不自动改代码）"), null, null);
        } catch (AnimationCallLedger.BudgetStop stop) {
            state.seams.put(key, "未审：" + stop.getMessage());
        } catch (Exception error) {
            state.seams.put(key, "未审：" + error.getClass().getSimpleName());
            log.info("接缝复核跳过 接缝={} 类型={}", key, error.getClass().getSimpleName());
        }
    }

    /**
     * 视觉结论转成登记流程使用的旧结构。两边的判定字段一致，只是问题从结构化对象降成一句话；
     * 结构化版本仍保存在 revision.vision_report_json 里，复盘不受影响。
     */
    private static com.link.linkagent.creator.creation.template.VisionReviewer.Verdict legacy(
            AnimationVisionReviewer.Verdict verdict) {
        List<String> issues = new ArrayList<>();
        for (var issue : verdict.issues()) {
            issues.add((issue.severity() == null ? "" : issue.severity() + "：") + issue.problem()
                    + (issue.suggestedChange() == null ? "" : "；建议：" + issue.suggestedChange()));
        }
        return new com.link.linkagent.creator.creation.template.VisionReviewer.Verdict(verdict.checked(),
                verdict.passed(), List.copyOf(issues), verdict.raw(),
                (int) Math.min(Integer.MAX_VALUE, verdict.promptTokens()),
                (int) Math.min(Integer.MAX_VALUE, verdict.completionTokens()));
    }

    // ------------------------------------------------------------ 历史与上下文

    private List<JsonNode> messages(Session session, String system) {
        List<JsonNode> messages = new ArrayList<>();
        messages.add(AnimationProtocol.message("system", system));
        for (var message : sessions.sinceCheckpoint(session.sessionId())) {
            String role = "assistant".equals(message.role()) ? "assistant" : "user";
            messages.add(AnimationProtocol.message(role, message.content()));
        }
        return messages;
    }

    /**
     * 接近上限时建立确定性检查点：整片目标与规范、每幕正式版本目录、已加载技能、未解决问题、当前幕源码。
     * 不调用额外模型做压缩；原始历史不删，contextEpoch 递增让缓存下降可解释。
     */
    private void checkpoint(AnimationModels.RunState state, Session session,
            SceneTemplateService.Preparation preparation, Revision revision) {
        StringBuilder builder = new StringBuilder("## 上下文检查点\n");
        builder.append("整片：故事板 ").append(state.boardId).append(" 修订 ").append(state.storyboardRevision)
                .append("，模式 ").append(state.mode).append('\n');
        builder.append("当前目标幕：").append(preparation.sceneId()).append('\n');
        ArrayNode directory = JSON.createArrayNode();
        for (CreationTemplate row : registry.byBoard(session.taskId(), session.ownerId(), state.boardId)) {
            directory.addObject().put("sceneId", row.getSceneId()).put("templateId", row.getTemplateId())
                    .put("status", row.getStatus());
        }
        builder.append("已登记版本：").append(directory).append('\n');
        if (revision != null) {
            builder.append("当前幕最新源码版本：").append(revision.revisionId()).append("（摘要 ")
                    .append(revision.sourceHash()).append("）\n");
            builder.append("完整源码见下：\n```html\n").append(revision.sourceHtml()).append("\n```\n");
        }
        builder.append("未解决问题：").append(state.note == null ? "（无记录）" : state.note).append('\n');
        sessions.checkpoint(session.sessionId(), state.runId, session.inputEpoch(), session.contextEpoch(),
                builder.toString());
        log.info("动画上下文已建立检查点 会话={} 场景={}", session.sessionId(), preparation.sceneId());
    }

    /** 思考档位：AUTO 首版 low、末次修复 high；固定档位不静默覆盖作者选择。 */
    static String effortFor(String policy, String phase, boolean lastRepair) {
        String value = policy == null ? "AUTO" : policy;
        return switch (value) {
            case "FIXED_LOW" -> "low";
            case "FIXED_HIGH" -> "high";
            case "FIXED_MAX" -> "max";
            default -> AnimationModels.Phase.AUTHOR.equals(phase) || !lastRepair ? "low" : "high";
        };
    }

    private static String truncate(String value, int limit) {
        if (value == null) return null;
        String text = value.strip();
        return text.length() <= limit ? text : text.substring(0, limit) + "…";
    }
}
