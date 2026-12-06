package com.link.linkagent.creator.creation.template;

import com.link.linkagent.creator.creation.agent.CreationAgentJournal;
import com.link.linkagent.creator.creation.agent.CreationAgentModels;
import com.link.linkagent.creator.creation.agent.CreationAgentModels.Budget;
import com.link.linkagent.creator.creation.agent.CreationAgentModels.Usage;
import com.link.linkagent.llm.LLMService;
import com.link.linkagent.llm.StructuredCallResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 一幕动画的生成 Agent：模型自主决定「读契约 / 渲染 / 结束」，不再走固定的失败重写循环。
 *
 * <p>与固定循环的区别：循环只知道「上一次错在哪」，Agent 可以自己决定先补哪块信息、
 * 哪一版值得保留、什么时候停。但判断权只给到「下一步做什么」——能不能用仍然由
 * 静态检查、产物校验、质量门与审片决定，最后由 {@link TemplateCandidateSelector} 按规则选版本。
 *
 * <p>三个硬边界：
 * <ul>
 *   <li>轮次、token、费用、墙钟任一超限即停，并保留已产出的合格版本；</li>
 *   <li>模型不能在「没有合格版本」时声称完成；没有合格版本就回退固定循环或报失败；</li>
 *   <li>每次决策与工具调用都写入 {@link CreationAgentJournal}，包括失败的尝试。</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(prefix = "creator.media", name = "enabled", havingValue = "true")
public class SceneTemplateAgent {
    private static final Logger log = LoggerFactory.getLogger(SceneTemplateAgent.class);

    private static final String PROTOCOL = """
            你在为一幕已经定稿的旁白制作代码动画。你可以调用三个工具，每次只输出一个决策 JSON。

            工具：
            - READ_CONTRACT：读取这一幕的完整契约（逐句时间码、配色/字号 token、安全区、风格与全部约束）。
              第一次动手前先读；已经读到过就不要重复读。
            - RENDER：提交一份完整 HTML。系统会归一化画幅与时长，然后做静态检查、渲染、产物校验、
              单幕质量门与视觉审片，并把结构化结论返回给你。被拒绝时按结论修改后再次 RENDER。
            - FINISH：结束。version 填你认为最该保留的那一版序号（从 1 开始）。
              注意：最终选哪一版由系统按「是否全部检查通过、问题多少」决定，不按你的偏好。

            决策 JSON 字段：
            - action：READ_CONTRACT / RENDER / FINISH
            - thought：一句话说明这一步为什么这么做
            - html：RENDER 时必填，完整 HTML 文档（不要 Markdown 围栏）
            - version：FINISH 时填目标版本号
            - note：可选，给用户看的一句话

            硬性要求：
            1. 只能在收到 RENDER 结果后再决定是否重写；不允许凭空假设渲染成功。
            2. 不要为了「再多试一版」而重复提交相同或几乎相同的代码。
            3. 预算紧张时优先收敛到已通过检查的版本，而不是继续尝试。
            4. 任何外部 URL、CDN、字体文件、图片链接、fetch、iframe、@import 都会被直接拒绝。
            """;

    private final SceneTemplateService service;
    private final TemplateRegistry registry;
    private final LLMService llm;
    private final CreationAgentJournal journal;
    private final TemplateProgressService progress;
    private final int maxRounds;
    /** 配置默认值；真正生效的预算每次生成时从运行期设置读，支持不重启调整。 */
    private final int defaultMaxTokens;
    private final BigDecimal maxCostCny;
    private final long maxWallSeconds;
    private final com.link.linkagent.settings.service.RuntimeSettingService settings;

    public SceneTemplateAgent(SceneTemplateService service, TemplateRegistry registry, LLMService llm,
            CreationAgentJournal journal,
            com.link.linkagent.settings.service.RuntimeSettingService settings,
            TemplateProgressService progress,
            @Value("${creator.template.agent.max-rounds:5}") int maxRounds,
            @Value("${creator.template.agent.max-tokens:256000}") int defaultMaxTokens,
            @Value("${creator.template.agent.max-cost-cny:0.30}") BigDecimal maxCostCny,
            @Value("${creator.template.agent.max-wall-seconds:900}") long maxWallSeconds) {
        this.service = service;
        this.registry = registry;
        this.llm = llm;
        this.journal = journal;
        this.settings = settings;
        this.progress = progress;
        this.maxRounds = maxRounds;
        this.defaultMaxTokens = defaultMaxTokens;
        this.maxCostCny = maxCostCny;
        this.maxWallSeconds = maxWallSeconds;
    }

    /** 决策结构：字段都可空，由 action 决定哪些必填；严格 JSON 比自由文本更容易复用。 */
    /**
     * 一回合的决策。这里故意不用 record：record 没有 setter，Jackson 遇到模型重复输出的
     * 字段（真实发生过：thought 在同一份 JSON 里出现两次）会抛
     * 「No fallback setter/field defined for creator property」，整次生成直接失败。
     * 可变 POJO 让重复键按「后者覆盖」处理，只丢掉一个冗余字段，不影响这一轮。
     */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public static class Decision {
        private String action;
        private String thought;
        private String html;
        private Integer version;
        private String note;

        public String getAction() { return action; }
        public void setAction(String action) { this.action = action; }
        public String getThought() { return thought; }
        public void setThought(String thought) { this.thought = thought; }
        public String getHtml() { return html; }
        public void setHtml(String html) { this.html = html; }
        public Integer getVersion() { return version; }
        public void setVersion(Integer version) { this.version = version; }
        public String getNote() { return note; }
        public void setNote(String note) { this.note = note; }
    }

    /** Agent 没有产出任何合格版本：交给上层决定是否回退固定循环。 */
    public static class NoCandidate extends RuntimeException {
        private final String reason;

        public NoCandidate(String message, String reason) {
            super(message);
            this.reason = reason == null ? "" : reason;
        }

        /**
         * 只有「质量没达标」才值得换一套循环再试。预算耗尽、取消这类停止条件是钱或授权的问题，
         * 换一条链路继续调用模型等于绕过刚刚生效的上限。
         */
        public boolean fallbackAllowed() {
            return !"BUDGET_EXCEEDED".equals(reason) && !"CANCELLED".equals(reason);
        }
    }

    public SceneTemplateService.Result generate(String task, String owner, String boardId, String sceneId,
            boolean regenerate) throws Exception {
        var preparation = service.prepare(task, owner, boardId, sceneId);
        progress.stage(task, owner, boardId, sceneId, TemplateProgressService.Stage.PREPARE,
                "读取这一幕的契约与逐句时间码");
        if (!regenerate) {
            var reusable = registry.reusable(task, owner, boardId, sceneId, preparation.cacheKey());
            if (reusable.isPresent())
                return service.resultOf(task, owner, sceneId, reusable.get(), List.of("同一批输入已有可用版本"), true);
        }

        // 每次生成读一次设置：设置页改完立即生效，不用重启。
        int maxTokens = settings == null ? defaultMaxTokens : settings.templateAgentMaxTokens();
        Budget budget = new Budget(maxRounds, maxTokens, maxCostCny, maxWallSeconds * 1000);
        String subjectId = "template:" + TemplateSpecs.sha256(task + "|" + boardId + "|" + sceneId + "|"
                + preparation.cacheKey());
        var session = journal.open(task, owner, CreationAgentModels.Subject.TEMPLATE, subjectId, sceneId,
                "AGENT", budget);
        // 运行登记到故事板：这一版即使一次都没渲染出来，费用也能按幕归属，不会被当成「没花钱」。
        journal.bindBoard(session.runId(), boardId);
        long started = System.currentTimeMillis();
        List<TemplateCandidateSelector.Candidate> candidates = new ArrayList<>();
        List<SceneTemplateService.Outcome> outcomes = new ArrayList<>();
        List<String> history = new ArrayList<>();
        StringBuilder state = new StringBuilder();
        String contract = "";
        int attempt = 0;
        String stopReason = "FINISH";
        String status = CreationAgentModels.Status.COMPLETED;

        String system = PROTOCOL + "\n\n" + service.systemPrompt(preparation, false);
        try {
            while (true) {
                session.checkCancelled();
                if (session.exhausted()) {
                    stopReason = "BUDGET_EXCEEDED";
                    status = CreationAgentModels.Status.BUDGET_EXCEEDED;
                    break;
                }
                session.nextRound();
                // 模型这一段可能几分钟没有回声：先把「第几轮、已产出几版」推给界面，
                // 否则页面上就只剩一个不动的「1/18」。
                progress.attempt(task, owner, boardId, sceneId, attempt);
                progress.round(task, owner, boardId, sceneId, session.round(), session.budget().maxRounds());
                progress.stage(task, owner, boardId, sceneId, TemplateProgressService.Stage.THINK,
                        "第 " + session.round() + "/" + session.budget().maxRounds() + " 轮，模型正在写画面代码");
                String input = userPrompt(preparation, contract, history, session, candidates);
                // 思考必须开启：这里的第四个参数是 disableThinking，之前写死 true，
                // 等于无论设置页与生成按钮选什么都强制关闭推理，模型能力被砍掉一大截。
                // 单次上限同步提高，给推理留出预算。
                // 不设 max_tokens：思考内容与正文共用预算，交给官方默认（64K / max 档 128K）。
                StructuredCallResult<Decision> call = llm.chatStructuredWithUsage(system, input, Decision.class,
                        false, null);
                Decision decision = call.entity();
                Usage usage = session.usage(call.promptTokens(), call.completionTokens(),
                        call.elapsedMs() == null ? 0 : call.elapsedMs());
                if (decision == null || decision.getAction() == null || decision.getAction().isBlank()) {
                    session.step(CreationAgentModels.Action.STOP, "FAILED", "模型没有给出可执行的动作", null, usage);
                    stopReason = "NO_ACTION";
                    status = CreationAgentModels.Status.FAILED;
                    break;
                }
                String action = decision.getAction().strip().toUpperCase(java.util.Locale.ROOT);
                switch (action) {
                    case "READ_CONTRACT" -> {
                        contract = preparation.contract().toString();
                        // 契约很长，只留最近一次；历史里只记「读过了」。
                        history.add("已读取完整契约（" + contract.length() + " 字符）");
                        session.step(CreationAgentModels.Action.READ_CONTRACT, "OK",
                                "读取本幕契约", java.util.Map.of("chars", contract.length()), usage);
                    }
                    case "RENDER" -> {
                        if (decision.getHtml() == null || decision.getHtml().isBlank()) {
                            history.add("RENDER 被拒绝：没有给出 HTML");
                            session.step(CreationAgentModels.Action.RENDER, "REJECTED", "没有给出 HTML", null, usage);
                            continue;
                        }
                        attempt++;
                        var outcome = service.render(preparation, decision.getHtml(), attempt, started,
                                session.runId(), "AGENT", null, null, regenerate);
                        outcomes.add(outcome);
                        if (outcome.usable()) {
                            candidates.add(new TemplateCandidateSelector.Candidate(attempt, outcome.template(),
                                    outcome.issues()));
                            history.add("第 " + attempt + " 版已产出：" + outcome.status()
                                    + (outcome.issues().isEmpty() ? "" : "；问题：" + String.join("；", outcome.issues())));
                            session.step(CreationAgentModels.Action.RENDER, "OK",
                                    "第 " + attempt + " 版产出，状态 " + outcome.status(),
                                    java.util.Map.of("attempt", attempt, "status", outcome.status(),
                                            "issues", outcome.issues()), usage);
                        } else {
                            history.add("第 " + attempt + " 版被拒绝：" + outcome.feedback());
                            session.step(CreationAgentModels.Action.RENDER, "REJECTED",
                                    "第 " + attempt + " 版未通过：" + outcome.feedback(),
                                    java.util.Map.of("attempt", attempt, "code",
                                            outcome.failureCode() == null ? "" : outcome.failureCode()),
                                    usage);
                        }
                    }
                    case "FINISH" -> {
                        session.step(CreationAgentModels.Action.FINISH, "OK",
                                decision.getNote() == null ? "模型请求结束" : decision.getNote(),
                                java.util.Map.of("preferred", decision.getVersion() == null ? 0 : decision.getVersion()),
                                usage);
                        state.append("preferred=").append(decision.getVersion() == null ? 0 : decision.getVersion());
                        stopReason = "FINISH";
                        status = CreationAgentModels.Status.COMPLETED;
                        break;
                    }
                    default -> {
                        session.step(CreationAgentModels.Action.STOP, "REJECTED",
                                "不支持的动作：" + action, null, usage);
                        history.add("不支持的动作：" + action + "，只能使用 READ_CONTRACT / RENDER / FINISH");
                    }
                }
                if ("FINISH".equals(action)) break;
            }
        } catch (CreationAgentJournal.BudgetExceeded exceeded) {
            stopReason = "BUDGET_EXCEEDED";
            status = CreationAgentModels.Status.BUDGET_EXCEEDED;
            history.add("预算耗尽：" + exceeded.getMessage());
        } catch (CreationAgentJournal.Cancelled cancelled) {
            session.finish(CreationAgentModels.Status.CANCELLED, "CANCELLED");
            throw cancelled;
        } catch (RuntimeException error) {
            session.finish(CreationAgentModels.Status.FAILED, error.getClass().getSimpleName());
            throw error;
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            session.finish(CreationAgentModels.Status.FAILED, error.getClass().getSimpleName());
            throw error;
        }

        Integer preferred = null;
        if (state.toString().startsWith("preferred=")) {
            try { preferred = Integer.parseInt(state.substring("preferred=".length())); }
            catch (NumberFormatException ignored) { }
        }
        var selection = TemplateCandidateSelector.select(candidates, preferred);
        if (selection.best() == null) {
            session.finish(status == CreationAgentModels.Status.COMPLETED
                    ? CreationAgentModels.Status.FAILED : status, "NO_CANDIDATE");
            log.info("模板 Agent 没有产出可用版本 任务={} 场景={} 轮次={}", task, sceneId, session.round());
            throw new NoCandidate("模板 Agent 连续 " + Math.max(1, session.round()) + " 轮没有产出可用版本（"
                    + stopReason + "）", stopReason);
        }
        CreationTemplate chosen = registry.require(task, owner, selection.best().row().getTemplateId());
        // 这一版的实际成本包含被拒绝的尝试；回填到版本行，列表与按幕汇总才有同一个口径。
        registry.recordAgentOutcome(chosen.getTemplateId(), session.round(), session.cost());
        chosen = registry.require(task, owner, chosen.getTemplateId());
        // 只有真正可接入的版本才替换当前版本；待确认版本不能把已经通过的旧版本顶掉。
        boolean promoted = CreationTemplate.ACCEPTED.equals(chosen.getStatus()) || chosen.isConfirmed();
        if (promoted) registry.supersede(boardId, sceneId, chosen.getTemplateId());
        List<String> notes = new ArrayList<>();
        notes.add("Agent 共 " + session.round() + " 轮、" + candidates.size() + " 个可用版本；"
                + selection.reason());
        if (!promoted) notes.add("本次最佳版本仍需确认，整片暂按原场景渲染");
        for (String line : history) notes.add(line);
        notes.add("本轮模型费用约 " + session.cost().toPlainString() + " 元（按配置单价折算，不是供应商账单）");
        session.finish(status, stopReason, "{\"selected\":" + selection.best().index()
                + ",\"versions\":" + candidates.size() + "}");
        var result = service.resultOf(task, owner, sceneId, chosen, notes, false);
        // 模板行只记状态，Agent 的轮次与费用在账本里；返回给界面时用账本口径，避免显示成 0。
        return new SceneTemplateService.Result(result.sceneId(), result.templateId(), result.status(),
                result.bound(), result.videoAssetId(), result.templateHash(), result.videoUrl(), result.expiresAt(),
                result.elapsedMs(), result.attempts(), result.notes(), result.visionChecked(), result.visionIssues(),
                result.qualityChecked(), result.qualityIssues(), result.reason(), result.reused(),
                result.generationMode(), session.round(), session.cost());
    }

    private String userPrompt(SceneTemplateService.Preparation preparation, String contract, List<String> history,
            CreationAgentJournal.Session session, List<TemplateCandidateSelector.Candidate> candidates) {
        StringBuilder builder = new StringBuilder("## 这一幕要做什么\n");
        builder.append(service.userPrompt(preparation)).append('\n');
        builder.append("\n## 当前进度\n");
        builder.append("- 已产出可用版本：").append(candidates.size()).append(" 个\n");
        builder.append("- 已用轮次：").append(session.round()).append('/').append(session.budget().maxRounds())
                .append("，剩余 token 约 ").append(session.remainingTokens())
                .append("，剩余费用约 ").append(session.remainingCost().toPlainString()).append(" 元\n");
        if (!history.isEmpty()) {
            builder.append("\n## 已经发生的事（按顺序）\n");
            for (String line : history) builder.append("- ").append(line).append('\n');
        }
        if (!contract.isBlank()) {
            builder.append("\n## 完整契约（已读取，不需要再次读取）\n").append(contract).append('\n');
        }
        builder.append("""

                ## 下一步
                只输出一个决策 JSON。如果已有通过全部检查的版本，优先 FINISH 而不是继续尝试；
                如果还没有，就针对最近一次的具体问题修改后 RENDER。
                """);
        return builder.toString();
    }
}
