package com.link.linkagent.agent.multi;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.assistant.AssistantInvocationContext;
import com.link.linkagent.common.AesGcmUtil;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.*;

/** 保存一次多 Agent 的固定计划和逐节点结果，重试必须持有独立租约。 */
@Service
public class MultiAgentJournal {
    public record Node(String status, AgentWorkerTrace trace, int attempts) { }
    public record Snapshot(WorkerPlan plan, String conversationContext, String userMessage,
                           AssistantInvocationContext.State assistantContext, Map<Integer, Node> nodes,
                           String finalAnswer, String stopReason) { }
    public record NodeView(int id, String subTask, String workerName, String status, int attempts,
                           String summary, String error, boolean retryable) { }
    public record RunView(String runId, String status, String userMessage, String finalAnswer,
                          String stopReason, List<NodeView> nodes, boolean canRetry) { }

    private final MultiAgentRunMapper mapper;
    private final ObjectMapper json;
    private final String key;
    private final ScheduledExecutorService heartbeats = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "multi-agent-heartbeat");
        thread.setDaemon(true);
        return thread;
    });

    public MultiAgentJournal(MultiAgentRunMapper mapper, ObjectMapper json,
                             @Value("${linkagent.secret.aes-key:}") String key) {
        this.mapper = mapper;
        this.json = json;
        this.key = key;
    }

    public void ensureAvailable() {
        try { AesGcmUtil.encrypt("多Agent检查点", key); }
        catch (RuntimeException e) { throw new MultiAgentJournalException("多 Agent 需要有效的应用 AES 密钥才能保存执行记录", e); }
        try { mapper.checkSchema(); }
        catch (RuntimeException e) { throw new MultiAgentJournalException("多 Agent 执行记录不可用，请检查数据库和初始化脚本", e); }
    }

    public Handle begin(String session, WorkerPlan plan, String context, String message,
                        AssistantInvocationContext.State invocation) {
        ensureAvailable();
        Map<Integer, Node> nodes = new LinkedHashMap<>();
        for (WorkerCall call : plan.calls()) {
            if (nodes.putIfAbsent(call.id(), new Node("PENDING", null, 0)) != null) {
                throw new MultiAgentJournalException("多 Agent 计划包含重复节点编号，未开始执行");
            }
        }
        Snapshot snapshot = new Snapshot(plan, context, message, invocation, nodes, null, null);
        String id = UUID.randomUUID().toString();
        String owner = UUID.randomUUID().toString();
        try {
            mapper.insert(id, session, encrypt(snapshot), owner);
            return new Handle(id, owner, 0, snapshot);
        } catch (RuntimeException e) {
            throw new MultiAgentJournalException("无法保存多 Agent 执行计划，节点未开始；规划可能已消耗模型费用", e);
        }
    }

    public List<RunView> list(String session) {
        if (session == null || session.isBlank()) throw new IllegalArgumentException("会话标识不能为空");
        return mapper.list(session).stream().map(row -> view(recoverExpired(row))).toList();
    }

    public Handle claim(String session, String id) {
        MultiAgentRunMapper.Row row = recoverExpired(mapper.find(id, session)
                .orElseThrow(() -> new IllegalArgumentException("没有找到该会话的执行记录")));
        if (!Set.of("PARTIAL", "INTERRUPTED").contains(row.status())) {
            throw new IllegalStateException("任务正在运行或已经完成，不能重复重试");
        }
        Snapshot snapshot = decrypt(row.snapshot());
        if (!canRetry(snapshot)) throw new IllegalStateException("没有可以安全重试的节点");
        Map<Integer, Node> nodes = new LinkedHashMap<>(snapshot.nodes());
        for (WorkerCall call : snapshot.plan().calls()) {
            Node node = nodes.get(call.id());
            if (retryable(call, node) || ("SKIPPED".equals(node.status()) && node.attempts() == 0
                    && node.trace() != null && "前置 Worker 未成功，已跳过本次调用。".equals(node.trace().errorMessage()))) {
                nodes.put(call.id(), new Node("PENDING", null, node.attempts()));
            }
        }
        Snapshot reset = new Snapshot(snapshot.plan(), snapshot.conversationContext(), snapshot.userMessage(),
                snapshot.assistantContext(), nodes, null, null);
        String owner = UUID.randomUUID().toString();
        if (mapper.claim(id, session, row.revision(), owner, encrypt(reset)) != 1) {
            throw new IllegalStateException("任务状态已变化，请刷新后再试");
        }
        return new Handle(id, owner, row.revision() + 1, reset);
    }

    private MultiAgentRunMapper.Row recoverExpired(MultiAgentRunMapper.Row row) {
        if (!"RUNNING".equals(row.status())) return row;
        Snapshot snapshot = decrypt(row.snapshot());
        Map<Integer, Node> nodes = new LinkedHashMap<>(snapshot.nodes());
        for (WorkerCall call : snapshot.plan().calls()) {
            Node node = nodes.get(call.id());
            if ("RUNNING".equals(node.status())) {
                String reason = "执行中断，外部操作或模型调用的结果尚未确认";
                AgentWorkerTrace trace = new AgentWorkerTrace(call.id(), call.workerName(), "结果未确认", "",
                        WorkerStatus.OUTCOME_UNKNOWN, call.subTask(), call.sharedContext(), null,
                        WorkerBrief.fromSummary(reason, List.of(), WorkerStatus.OUTCOME_UNKNOWN), List.of(), reason, null, List.of());
                nodes.put(call.id(), new Node("OUTCOME_UNKNOWN", trace, node.attempts()));
            }
        }
        Snapshot interrupted = new Snapshot(snapshot.plan(), snapshot.conversationContext(), snapshot.userMessage(),
                snapshot.assistantContext(), nodes, snapshot.finalAnswer(), "执行中断，正在执行的节点结果未确认");
        if (mapper.expire(row.runId(), row.revision(), encrypt(interrupted)) == 1) {
            return mapper.find(row.runId(), row.sessionId()).orElseThrow();
        }
        return row;
    }

    private boolean retryable(WorkerCall call, Node node) {
        return node != null && "FAILED".equals(node.status()) && "direct_reasoning_worker".equals(call.workerName());
    }

    private boolean canRetry(Snapshot snapshot) {
        for (WorkerCall call : snapshot.plan().calls()) {
            Node node = snapshot.nodes().get(call.id());
            if (retryable(call, node)) return true;
            if (node != null && "PENDING".equals(node.status()) && call.dependsOn().stream()
                    .allMatch(id -> snapshot.nodes().containsKey(id) && "SUCCESS".equals(snapshot.nodes().get(id).status()))) return true;
        }
        return false;
    }

    private RunView view(MultiAgentRunMapper.Row row) {
        Snapshot snapshot = decrypt(row.snapshot());
        List<NodeView> nodes = snapshot.plan().calls().stream().map(call -> {
            Node node = snapshot.nodes().get(call.id());
            AgentWorkerTrace trace = node.trace();
            return new NodeView(call.id(), call.subTask(), call.workerName(), node.status(), node.attempts(),
                    trace == null ? null : trace.summary(), trace == null ? null : trace.errorMessage(), retryable(call, node));
        }).toList();
        boolean available = Set.of("PARTIAL", "INTERRUPTED").contains(row.status()) && canRetry(snapshot);
        return new RunView(row.runId(), row.status(), snapshot.userMessage(), snapshot.finalAnswer(), snapshot.stopReason(), nodes, available);
    }

    private String encrypt(Snapshot value) {
        try { return AesGcmUtil.encrypt(json.writeValueAsString(value), key); }
        catch (Exception e) { throw new MultiAgentJournalException("多 Agent 检查点加密失败", e); }
    }

    private Snapshot decrypt(String value) {
        try { return json.readValue(AesGcmUtil.decrypt(value, key), Snapshot.class); }
        catch (Exception e) { throw new MultiAgentJournalException("多 Agent 检查点读取失败，请检查应用密钥", e); }
    }

    @PreDestroy
    public void shutdown() { heartbeats.shutdownNow(); }

    public final class Handle implements AutoCloseable {
        private final String id;
        private final String owner;
        private long revision;
        private Snapshot snapshot;
        private final ScheduledFuture<?> heartbeat;

        private Handle(String id, String owner, long revision, Snapshot snapshot) {
            this.id = id; this.owner = owner; this.revision = revision; this.snapshot = snapshot;
            heartbeat = heartbeats.scheduleAtFixedRate(() -> {
                try { mapper.heartbeat(id, owner); } catch (RuntimeException ignored) { }
            }, 30, 30, TimeUnit.SECONDS);
        }
        public String id() { return id; }
        public Snapshot snapshot() { return snapshot; }

        public void checkpoint() {
            try {
                if (mapper.checkpoint(id, owner, revision, encrypt(snapshot)) != 1) throw new MultiAgentJournalException("多 Agent 执行租约已失效");
                revision++;
            } catch (MultiAgentJournalException e) { throw e; }
            catch (RuntimeException e) { throw new MultiAgentJournalException("无法保存多 Agent 节点，已停止调度", e); }
        }
        public void finish(String status, String answer, String reason) {
            snapshot = new Snapshot(snapshot.plan(), snapshot.conversationContext(), snapshot.userMessage(),
                    snapshot.assistantContext(), snapshot.nodes(), answer, reason);
            try {
                if (mapper.finish(id, owner, revision, status, encrypt(snapshot)) != 1) throw new MultiAgentJournalException("多 Agent 执行租约已失效");
                revision++;
            } catch (MultiAgentJournalException e) { throw e; }
            catch (RuntimeException e) { throw new MultiAgentJournalException("无法保存多 Agent 最终状态", e); }
        }
        @Override public void close() { heartbeat.cancel(false); }
    }
}
