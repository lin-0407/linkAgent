package com.link.linkagent.creator.creation.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.creator.creation.agent.CreationAgentModels.*;
import com.link.linkagent.creator.creation.billing.BillingExchangeRate;
import com.link.linkagent.creator.creation.service.CreationBillingProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 创作 Agent 的账本：预算、用量与逐步工具记录。
 *
 * <p>为什么不用 MultiAgentJournal：那个日志描述的是「固定计划 + 每个节点的重试」，
 * 而这里是一次任务内的自由决策循环，没有可预先枚举的节点。硬套会得到一份既不能续跑、
 * 也不能解释费用的记录。这里保留同样的关键性质：追加写入、独立运行身份、可审计。
 *
 * <p>预算的判断顺序是「先记账、再判断」：供应商已经消耗的 token 不能因为超限就不写，
 * 否则费用会永久低估。超限由调用方捕获 {@link BudgetExceeded}，带着已有合格产物退出。
 */
@Service
public class CreationAgentJournal {
    private static final Logger log = LoggerFactory.getLogger(CreationAgentJournal.class);
    private static final BigDecimal MILLION = new BigDecimal("1000000");

    private final CreationAgentRunMapper runs;
    private final CreationBillingProperties prices;
    private final BillingExchangeRate rates;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;

    public CreationAgentJournal(CreationAgentRunMapper runs, CreationBillingProperties prices,
            BillingExchangeRate rates, ObjectMapper json, PlatformTransactionManager manager) {
        this.runs = runs;
        this.prices = prices;
        this.rates = rates;
        this.json = json;
        this.transactions = new TransactionTemplate(manager);
    }

    /** 超限是正常结束方式，不是故障；带上剩余量让调用方决定「用已有最好版本」还是回退。 */
    public static class BudgetExceeded extends RuntimeException {
        private final String runId;
        public BudgetExceeded(String runId, String message) {
            super(message);
            this.runId = runId;
        }
        public String runId() { return runId; }
    }

    public static class Cancelled extends RuntimeException {
        public Cancelled() { super("生成已取消"); }
    }

    public BigDecimal cost(Integer promptTokens, Integer completionTokens) {
        if (promptTokens == null || completionTokens == null) return BigDecimal.ZERO;
        BigDecimal rate = rates.current().usdToCny();
        return prices.getTextInputUsdPerMillionTokens().multiply(BigDecimal.valueOf(Math.max(0, promptTokens)))
                .add(prices.getTextOutputUsdPerMillionTokens().multiply(BigDecimal.valueOf(Math.max(0, completionTokens))))
                .multiply(rate).divide(MILLION, 6, RoundingMode.HALF_UP);
    }

    /** 单测与离线复盘用同一套算法，避免界面与账本出现两种口径。 */
    public static BigDecimal cost(Integer promptTokens, Integer completionTokens,
            BigDecimal inputUsdPerMillion, BigDecimal outputUsdPerMillion, BigDecimal usdToCny) {
        if (promptTokens == null || completionTokens == null) return BigDecimal.ZERO;
        return inputUsdPerMillion.multiply(BigDecimal.valueOf(Math.max(0, promptTokens)))
                .add(outputUsdPerMillion.multiply(BigDecimal.valueOf(Math.max(0, completionTokens))))
                .multiply(usdToCny).divide(MILLION, 6, RoundingMode.HALF_UP);
    }

    /**
     * 打开或续跑一次运行。subject 是业务对象的稳定身份，同一个对象重复生成沿用同一行，
     * 累加的费用才是这个版本真正花掉的钱。
     */
    public Session open(String task, String owner, String subjectType, String subjectId, String sceneId,
                        String mode, Budget budget) {
        Run previous = runs.find(subjectType, subjectId);
        Run run;
        if (previous == null) {
            run = new Run(UUID.randomUUID().toString(), task, owner, subjectType, subjectId, sceneId,
                    Status.RUNNING, mode, 0, 0, 0, BigDecimal.ZERO, toJson(budget), null, null, null, null);
            runs.insert(run);
        } else {
            // 用户主动续跑已结束的任务时，从 0 开始本次尝试的轮次；token 与费用仍累加，
            // 真正的金额上限不会因此扩大。进程崩溃后的自动接管（状态仍为 RUNNING）不重置。
            int rounds = Status.RUNNING.equals(previous.status()) ? previous.roundCount() : 0;
            run = new Run(previous.runId(), previous.taskId(), previous.ownerId(), previous.subjectType(),
                    previous.subjectId(), sceneId == null ? previous.sceneId() : sceneId, Status.RUNNING, mode,
                    rounds, previous.promptTokens(), previous.completionTokens(),
                    previous.costCny() == null ? BigDecimal.ZERO : previous.costCny(), toJson(budget),
                    previous.stateJson(), null, previous.createTime(), previous.updateTime());
            runs.update(run);
        }
        return new Session(run, budget);
    }

    /**
     * 登记运行所属故事板。单幕生成的运行要能独立归到某一版故事板：
     * 只靠模板行归属，一次都没渲染出来的失败就查不到这笔钱花在哪一幕。
     *
     * <p>只影响记账口径，失败不能挡住生成：旧库还没补列时这里记一条日志即可。
     */
    public void bindBoard(String runId, String storyboardId) {
        if (runId == null || storyboardId == null) return;
        try {
            runs.bindBoard(runId, storyboardId);
        } catch (RuntimeException error) {
            log.warn("运行未登记故事板，本幕费用将无法按幕追溯 运行={} 类型={}", runId, error.getClass().getSimpleName());
        }
    }

    private String toJson(Object value) {
        try {
            return value == null ? null : json.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            return null;
        }
    }

    /** 一次运行内的会话，只在当前线程使用；每次 step 立即落库，进程中断不会丢已完成步骤。 */
    public final class Session {
        private final Budget budget;
        private final long startedAt = System.currentTimeMillis();
        private Run run;

        private Session(Run run, Budget budget) {
            this.run = run;
            this.budget = budget;
        }

        public String runId() { return run.runId(); }
        public Budget budget() { return budget; }
        public int round() { return run.roundCount(); }
        public Run snapshot() { return run; }

        /** 可续跑状态：由业务自己解释，账本只负责原样保存。 */
        public String state() { return run.stateJson(); }

        public long elapsedMs() { return System.currentTimeMillis() - startedAt; }

        public BigDecimal cost() { return run.costCny(); }

        public int tokens() { return run.promptTokens() + run.completionTokens(); }

        public BigDecimal remainingCost() { return budget.maxCostCny().subtract(cost()).max(BigDecimal.ZERO); }

        public int remainingTokens() { return Math.max(0, budget.maxTokens() - tokens()); }

        public boolean exhausted() {
            return tokens() >= budget.maxTokens()
                    || cost().compareTo(budget.maxCostCny()) >= 0
                    || elapsedMs() >= budget.maxWallMillis();
        }

        /** 轮次是硬上限：模型想再试一次也不行，必须按已有产物收敛。 */
        public int nextRound() {
            checkCancelled();
            if (run.roundCount() >= budget.maxRounds())
                throw new BudgetExceeded(run.runId(), "已达到最大轮次 " + budget.maxRounds());
            run = new Run(run.runId(), run.taskId(), run.ownerId(), run.subjectType(), run.subjectId(),
                    run.sceneId(), run.status(), run.mode(), run.roundCount() + 1, run.promptTokens(),
                    run.completionTokens(), run.costCny(), run.budgetJson(), run.stateJson(), run.stopReason(),
                    run.createTime(), run.updateTime());
            return run.roundCount();
        }

        public Usage usage(Integer promptTokens, Integer completionTokens, long elapsedMs) {
            BigDecimal amount = CreationAgentJournal.this.cost(promptTokens, completionTokens);
            boolean known = promptTokens != null && completionTokens != null;
            return new Usage(known ? promptTokens : null, known ? completionTokens : null,
                    known ? amount : BigDecimal.ZERO, elapsedMs);
        }

        /**
         * 记一步。detail 只写结构化结论（问题码、帧数、版本号），不写模型原文。
         * 记账与判断分开：先累加真实用量，再抛超限，避免预算把已经发生的消耗挡在账外。
         */
        public void step(String action, String status, String summary, Object detail, Usage usage) {
            Usage used = usage == null ? Usage.zero() : usage;
            int prompt = run.promptTokens() + (used.promptTokens() == null ? 0 : used.promptTokens());
            int completion = run.completionTokens() + (used.completionTokens() == null ? 0 : used.completionTokens());
            BigDecimal total = run.costCny().add(used.costCny() == null ? BigDecimal.ZERO : used.costCny());
            run = new Run(run.runId(), run.taskId(), run.ownerId(), run.subjectType(), run.subjectId(),
                    run.sceneId(), run.status(), run.mode(), run.roundCount(), prompt, completion, total,
                    run.budgetJson(), run.stateJson(), run.stopReason(), run.createTime(), run.updateTime());
            Step row = new Step(0, run.runId(), run.taskId(), run.ownerId(), run.subjectType(), run.subjectId(),
                    run.sceneId(), run.roundCount(), action, status, truncate(summary, 480),
                    toJson(detail), used.promptTokens() == null ? 0 : used.promptTokens(),
                    used.completionTokens() == null ? 0 : used.completionTokens(),
                    used.costCny() == null ? BigDecimal.ZERO : used.costCny(), used.elapsedMs(), null);
            try {
                transactions.executeWithoutResult(state -> {
                    runs.insertStep(row);
                    runs.update(run);
                });
            } catch (RuntimeException error) {
                // 日志写不进去意味着这一步无法追溯；模板与故事板都不允许在没有任何记录的情况下继续。
                log.warn("Agent 步骤写入失败 运行={} 动作={} 类型={}", run.runId(), action, error.getClass().getSimpleName());
                throw error;
            }
            checkBudget(used);
        }

        /** 只更新可续跑状态，不新增步骤；用于「大纲已定」「已完成第 N 幕」这类检查点。 */
        public void checkpoint(String stateJson) {
            run = new Run(run.runId(), run.taskId(), run.ownerId(), run.subjectType(), run.subjectId(),
                    run.sceneId(), run.status(), run.mode(), run.roundCount(), run.promptTokens(),
                    run.completionTokens(), run.costCny(), run.budgetJson(), stateJson, run.stopReason(),
                    run.createTime(), run.updateTime());
            runs.update(run);
        }

        public void finish(String status, String reason) {
            finish(status, reason, run.stateJson());
        }

        public void finish(String status, String reason, String stateJson) {
            run = new Run(run.runId(), run.taskId(), run.ownerId(), run.subjectType(), run.subjectId(),
                    run.sceneId(), status, run.mode(), run.roundCount(), run.promptTokens(),
                    run.completionTokens(), run.costCny(), run.budgetJson(), stateJson,
                    truncate(reason, 60), run.createTime(), run.updateTime());
            runs.update(run);
        }

        public void checkCancelled() {
            if (Thread.currentThread().isInterrupted()) throw new Cancelled();
        }

        private void checkBudget(Usage used) {
            if (!used.known())
                throw new BudgetExceeded(run.runId(), "模型未返回用量，无法确认费用，已停止继续调用");
            if (run.promptTokens() + run.completionTokens() > budget.maxTokens())
                throw new BudgetExceeded(run.runId(), "已达到 token 上限 " + budget.maxTokens());
            if (run.costCny().compareTo(budget.maxCostCny()) > 0)
                throw new BudgetExceeded(run.runId(), "已达到费用上限 " + budget.maxCostCny().toPlainString() + " 元");
            if (elapsedMs() >= budget.maxWallMillis())
                throw new BudgetExceeded(run.runId(), "已达到耗时上限 " + budget.maxWallMillis() + "ms");
        }
    }

    private static String truncate(String value, int limit) {
        if (value == null) return null;
        String text = value.strip();
        return text.length() <= limit ? text : text.substring(0, limit) + "…";
    }
}
