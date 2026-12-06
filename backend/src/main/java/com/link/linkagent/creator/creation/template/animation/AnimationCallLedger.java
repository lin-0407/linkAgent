package com.link.linkagent.creator.creation.template.animation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.link.linkagent.creator.creation.billing.BillingExchangeRate;
import com.link.linkagent.creator.creation.mapper.CreationRuntimeMapper;
import com.link.linkagent.creator.creation.model.CreationRuntimeModels.Totals;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.Call;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.UUID;

/**
 * 动画链路的费用事实：发送前预留、完成后按真实用量结算、结果不可确认时标记未知。
 *
 * <p>为什么不复用媒体账本：媒体账本的 charge 行绑定在 creator_creation_run 与执行代上，
 * 而动画运行是 agent_run，一次运行里还有多幕多次调用。硬塞进去要么丢粒度，要么改坏媒体预算判断。
 * 两边共用的是同一把任务工作区锁和同一份余额口径。
 *
 * <p>预留按「全部输入都是未命中」计算，不预期未来一定命中缓存；实际结算再按供应商返回的 hit/miss 拆分。
 * 金额是本地按冻结价格估算，和供应商最终账单可能有差异，不宣传成绝对硬封顶。
 */
@Service
public class AnimationCallLedger {
    private static final Logger log = LoggerFactory.getLogger(AnimationCallLedger.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final BigDecimal MILLION = new BigDecimal("1000000");

    private final AnimationMapper mapper;
    private final CreationRuntimeMapper runtime;
    private final AnimationModelClient client;
    private final AnimationProperties properties;
    private final BillingExchangeRate rates;
    private final TransactionTemplate transactions;

    public AnimationCallLedger(AnimationMapper mapper, CreationRuntimeMapper runtime, AnimationModelClient client,
            AnimationProperties properties, BillingExchangeRate rates, PlatformTransactionManager manager) {
        this.mapper = mapper;
        this.runtime = runtime;
        this.client = client;
        this.properties = properties;
        this.rates = rates;
        this.transactions = new TransactionTemplate(manager);
    }

    /** 一次调用要落到哪一幕、哪一轮；这些字段构成账本的稳定调用身份。 */
    public record CallRequest(String sessionId, String runId, String taskId, String ownerId, String boardId,
            String sceneId, String kind, int attemptNo, int maxTokens, int estimatedInputTokens, String effort,
            List<JsonNode> messages, boolean jsonObject, BigDecimal authorizedCny, long timeoutSeconds) { }

    /** 预留失败是正常停止条件，不是异常：调用方带着已有产物收敛。 */
    public static class BudgetStop extends RuntimeException {
        private final String reason;
        public BudgetStop(String reason, String message) {
            super(message);
            this.reason = reason;
        }
        public String reason() { return reason; }
    }

    /** amount 是本次真实结算金额（预留释放时为 0）；调用方按它累计按幕费用。 */
    public record Outcome(String callId, AnimationModelClient.Response response, boolean settled, String failureCode,
            java.math.BigDecimal amount) { }

    public Outcome call(CallRequest request) {
        // 1. 会话里存在未知结果时不再发起新的付费调用：不能靠新 runId 绕过。
        if (mapper.unknownCount(request.sessionId()) > 0)
            throw new BudgetStop(AnimationModels.StopReason.COST_UNKNOWN,
                    "会话里存在待核实的费用，已暂停新增付费调用");
        int turnNo = mapper.maxTurn(request.runId()) + 1;
        PriceSnapshot price = price();
        BigDecimal reserved = reservation(request.estimatedInputTokens(), request.maxTokens(), price);
        String callId = UUID.randomUUID().toString();
        Call call = new Call(callId, request.sessionId(), request.runId(), request.taskId(), request.ownerId(),
                request.boardId(), request.sceneId(), request.kind(), turnNo, request.attemptNo(),
                hash(request.messages()), 0, client.snapshot().fingerprint(), client.snapshot().modelName(),
                request.effort(), request.maxTokens(), price.json(), AnimationModels.CallStatus.RESERVED,
                null, null, null, null, null, null, null, null, null, null, reserved, null, null);
        reserve(call, request.authorizedCny(), reserved);
        // 2. 回到自动提交：模型网络请求期间不持有任何 DB 行锁。
        mapper.markSent(callId);

        AnimationModelClient.Response response = client.call(new AnimationModelClient.Request(
                request.kind(), request.messages(), request.effort(), request.maxTokens(), request.jsonObject(),
                request.timeoutSeconds()));

        if (!response.sent()) {
            mapper.release(callId, response.code());
            return new Outcome(callId, response, false, response.code(), BigDecimal.ZERO);
        }
        if (!response.ok()) {
            if (isRejected(response.code())) {
                mapper.release(callId, response.code());
                return new Outcome(callId, response, false, response.code(), BigDecimal.ZERO);
            }
            mapper.markUnknown(callId, response.code());
            log.info("动画调用结果不可确认，已标记未知 调用={} 原因={}", callId, response.code());
            throw new BudgetStop(AnimationModels.StopReason.COST_UNKNOWN,
                    "模型调用结果不可确认（" + response.code() + "），已停止后续付费调用");
        }
        if (response.promptTokens() == null) {
            // 供应商没返回 usage：按未知处理，不伪造 0。
            mapper.markUnknown(callId, "USAGE_MISSING");
            throw new BudgetStop(AnimationModels.StopReason.COST_UNKNOWN, "模型没有返回用量，无法确认费用");
        }
        Settlement settlement = settle(callId, response, price);
        if (settlement.overrun())
            throw new BudgetStop(AnimationModels.StopReason.BUDGET_EXCEEDED,
                    "本次实际费用超出预留（" + settlement.amount().toPlainString() + " 元），已停止新增调用");
        return new Outcome(callId, response, true, response.code(), settlement.amount());
    }

    private void reserve(Call call, BigDecimal authorizedCny, BigDecimal reserved) {
        try {
            transactions.executeWithoutResult(state -> {
                // 与媒体账本使用同一行任务工作区作为短事务锁，避免两个付费入口同时花掉一份余额。
                BigDecimal limit = runtime.lockBudget(call.taskId(), call.ownerId());
                Totals totals = runtime.totals(call.taskId(), call.ownerId());
                BigDecimal occupied = totals.occupied().add(runtime.templateCost(call.taskId(), call.ownerId()));
                if (limit != null && occupied.add(reserved).compareTo(limit) > 0)
                    throw new BudgetStop(AnimationModels.StopReason.BUDGET_EXCEEDED,
                            "任务预算不足：已占用 " + occupied.toPlainString() + " 元，本次需要预留 "
                                    + reserved.toPlainString() + " 元");
                BigDecimal runOccupied = mapper.occupiedByRun(call.runId());
                BigDecimal authorized = authorizedCny == null ? BigDecimal.ZERO : authorizedCny;
                if (runOccupied.add(reserved).compareTo(authorized) > 0)
                    throw new BudgetStop(AnimationModels.StopReason.BUDGET_EXCEEDED,
                            "本次运行授权不足：已占用 " + runOccupied.toPlainString() + " 元，上限 "
                                    + authorized.toPlainString() + " 元");
                mapper.insertCall(call);
            });
        } catch (ResponseStatusException error) {
            throw new BudgetStop(AnimationModels.StopReason.BUDGET_EXCEEDED,
                    error.getReason() == null ? "预算检查未通过" : error.getReason());
        }
    }

    private Settlement settle(String callId, AnimationModelClient.Response response, PriceSnapshot price) {
        Integer input = response.promptTokens();
        Integer hit = response.cacheHitTokens();
        Integer completion = response.completionTokens();
        // 缓存明细缺失但输入输出已知：按全部未命中保守估算，并标记 estimated，不伪造 cacheHit=0 为真实数据。
        boolean estimated = hit == null;
        int hits = estimated ? 0 : Math.max(0, Math.min(hit, input));
        int miss = Math.max(0, input - hits);
        Integer reasoning = response.reasoningTokens();
        Integer visible = completion != null && reasoning != null ? Math.max(0, completion - reasoning) : null;
        BigDecimal amount = price.amount(miss, hits, completion == null ? 0 : completion);
        mapper.settle(callId, response.code(), response.finishReason(), response.providerRequestId(),
                response.elapsedMs(), input, estimated ? null : hits, miss, completion, reasoning, visible, amount,
                estimated ? "ESTIMATED" : "ACTUAL");
        BigDecimal reserved = mapper.call(callId).map(Call::reservedCny).orElse(BigDecimal.ZERO);
        return new Settlement(amount, amount.compareTo(reserved) > 0);
    }

    public record Settlement(BigDecimal amount, boolean overrun) { }

    /** 人工确认未知费用的结果：条数、金额与归档方式，供界面回显与审计。 */
    public record Confirmation(int count, BigDecimal amount, String kind) { }

    /**
     * 结清会话里的未知调用。
     *
     * <p>阻断没有出口就等于永久锁死：会话里只要留一条 UNKNOWN，这个任务的所有付费动画都会被拒。
     * 出口只有人工判断——按预留上限计入（最坏情况），或确认供应商没有计费后释放。
     * 两种都写 settlement_kind，事后能查出是机器结算还是人确认的。
     */
    public Confirmation confirmUnknown(String sessionId, boolean charged) {
        var rows = mapper.unknownCalls(sessionId);
        int count = 0;
        BigDecimal total = BigDecimal.ZERO;
        for (var row : rows) {
            BigDecimal amount = charged && row.reservedCny() != null ? row.reservedCny() : BigDecimal.ZERO;
            int updated = charged ? mapper.confirmCharged(row.callId(), amount)
                    : mapper.confirmReleased(row.callId());
            // 并发下可能已被别的路径结清：只统计真的改到的那几条。
            if (updated != 1) continue;
            count++;
            total = total.add(amount);
        }
        return new Confirmation(count, total, charged ? "CONFIRMED_CHARGED" : "CONFIRMED_RELEASED");
    }

    /** 本次运行已占用金额，用于界面与授权判断；同一笔钱只从账本读一次。 */
    public BigDecimal occupied(String runId) {
        BigDecimal value = mapper.occupiedByRun(runId);
        return value == null ? BigDecimal.ZERO : value;
    }

    /** 价格快照：区分命中/未命中与输出，并写入当时折算率，后续换价不改写历史。 */
    public record PriceSnapshot(BigDecimal inputUsdPerMillion, BigDecimal hitUsdPerMillion,
            BigDecimal outputUsdPerMillion, BigDecimal usdToCny) {

        public BigDecimal amount(int miss, int hit, int completion) {
            return inputUsdPerMillion.multiply(BigDecimal.valueOf(Math.max(0, miss)))
                    .add(hitUsdPerMillion.multiply(BigDecimal.valueOf(Math.max(0, hit))))
                    .add(outputUsdPerMillion.multiply(BigDecimal.valueOf(Math.max(0, completion))))
                    .multiply(usdToCny).divide(MILLION, 6, RoundingMode.HALF_UP);
        }

        public String json() {
            ObjectNode node = JSON.createObjectNode();
            node.put("inputUsdPerMillion", inputUsdPerMillion).put("cacheHitUsdPerMillion", hitUsdPerMillion)
                    .put("outputUsdPerMillion", outputUsdPerMillion).put("usdToCny", usdToCny)
                    .put("currency", "CNY").put("note", "本地估算，不是供应商账单");
            return node.toString();
        }
    }

    public PriceSnapshot price() {
        return new PriceSnapshot(properties.getInputUsdPerMillionTokens(),
                properties.getCacheHitUsdPerMillionTokens(), properties.getOutputUsdPerMillionTokens(),
                rates.current().usdToCny());
    }

    /** 预留金额：输入按全部未命中、输出按本次上限；计算不出可靠上界时直接阻断。 */
    BigDecimal reservation(int estimatedInputTokens, int maxTokens, PriceSnapshot price) {
        if (estimatedInputTokens < 1 || maxTokens < 1)
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "无法给出可靠的费用预留");
        return price.amount(estimatedInputTokens, 0, maxTokens);
    }

    private static boolean isRejected(String code) {
        return "PROVIDER_REJECTED".equals(code) || "MODEL_NOT_CONFIGURED".equals(code) || "BAD_REQUEST".equals(code);
    }

    private static String hash(List<JsonNode> messages) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            for (JsonNode message : messages) digest.update(message.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (Exception error) {
            throw new IllegalStateException("无法计算请求摘要", error);
        }
    }
}
