package com.link.linkagent.creator.creation.template.animation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.creator.creation.agent.CreationAgentRunMapper;
import com.link.linkagent.creator.creation.template.SceneTemplateService;
import com.link.linkagent.creator.creation.template.TemplateContractService;
import com.link.linkagent.creator.creation.template.TemplateRegistry;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.Accepted;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.RunState;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.RunStatus;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.RunView;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.SceneProgress;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.SceneStatus;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.SceneView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 异步运行：受理、幂等、持久状态、取消与恢复。
 *
 * <p>不做外部队列：进程内有界 worker + 数据库扫描已足够单工作台使用，重启后靠 QUEUED 与「RUNNING 但租约过期」
 * 两类记录恢复。租约过期只代表可以接管本地状态，不代表远程模型调用没发生；有 UNKNOWN 调用的会话必须先核实费用。
 */
@Service
@ConditionalOnProperty(prefix = "creator.media", name = "enabled", havingValue = "true")
public class AnimationRunService {
    private static final Logger log = LoggerFactory.getLogger(AnimationRunService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_SCENES_PER_BATCH = 60;

    private final AnimationMapper mapper;
    private final AnimationSessionService sessions;
    private final AnimationRevisionService revisions;
    private final AnimationOrchestrator orchestrator;
    private final AnimationCallLedger ledger;
    private final AnimationModelClient client;
    private final AnimationProperties properties;
    private final TemplateContractService contracts;
    private final SceneTemplateService templates;
    private final TemplateRegistry registry;
    private final CreationAgentRunMapper runs;
    private final ExecutorService workers;
    private final ScheduledExecutorService heartbeat;
    private final java.util.Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final Map<String, Boolean> cancelRequested = new ConcurrentHashMap<>();
    private final String workerId = "anim-" + UUID.randomUUID().toString().substring(0, 8);

    public AnimationRunService(AnimationMapper mapper, AnimationSessionService sessions,
            AnimationRevisionService revisions, AnimationOrchestrator orchestrator, AnimationCallLedger ledger,
            AnimationModelClient client, AnimationProperties properties, TemplateContractService contracts,
            SceneTemplateService templates, TemplateRegistry registry, CreationAgentRunMapper runs,
            @Value("${spring.application.name:linkagent}") String applicationName) {
        this.mapper = mapper;
        this.sessions = sessions;
        this.revisions = revisions;
        this.orchestrator = orchestrator;
        this.ledger = ledger;
        this.client = client;
        this.properties = properties;
        this.contracts = contracts;
        this.templates = templates;
        this.registry = registry;
        this.runs = runs;
        this.workers = Executors.newFixedThreadPool(Math.max(1, properties.getWorkerThreads()), runnable -> {
            Thread thread = new Thread(runnable, applicationName + "-animation-worker");
            thread.setDaemon(true);
            return thread;
        });
        this.heartbeat = Executors.newScheduledThreadPool(1, runnable -> {
            Thread thread = new Thread(runnable, applicationName + "-animation-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** 受理请求。字段全部由服务端校验；模型无关，也不接受任意文件路径。 */
    public record Request(String taskId, String ownerId, String boardId, String requestId,
            long expectedStoryboardRevision, String mode, List<String> sceneIds, String effortPolicy,
            BigDecimal authorizedCny, String changeRequest, String baseRevisionId) { }

    /**
     * 幂等受理：同 key 同内容返回原运行（即使已结束），同 key 不同内容按冲突处理。
     * 受理前把不可替换的幕过滤掉并明确返回，不静默改成另一组目标。
     */
    public Accepted accept(Request request) {
        if (request.authorizedCny() == null || request.authorizedCny().signum() <= 0)
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "必须给出本次运行的费用授权（正数），不能用示例金额代替");
        JsonNode contract = contracts.contract(request.taskId(), request.ownerId(), request.boardId(), null);
        long revision = contract.path("revision").asLong(0);
        if (request.expectedStoryboardRevision() > 0 && request.expectedStoryboardRevision() != revision)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "故事板已更新，请刷新后再提交动画生成");
        String mode = normalizeMode(request.mode());
        String effort = normalizeEffort(request.effortPolicy());
        List<String> targets = targets(contract, request, mode);
        String hash = hash(mode, targets, effort, request.authorizedCny(), revision, request.changeRequest(),
                request.baseRevisionId());

        var existing = mapper.runByRequest(request.taskId(), request.ownerId(), request.requestId());
        if (existing.isPresent()) {
            if (!hash.equals(existing.get().requestHash()))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "相同幂等键对应的请求内容不同");
            return new Accepted(existing.get().runId(), existing.get().sessionId(), existing.get().status(), null,
                    false, null, "同一请求已受理，沿用原运行");
        }

        var active = mapper.activeRun(request.taskId(), request.ownerId());
        String task = request.taskId();
        String owner = request.ownerId();
        if (active.isPresent()) {
            var run = active.get();
            if (!sameInput(run, revision)) {
                // 输入变了：先把旧运行停在安全边界，再允许新运行；旧消息与旧版本都不删。
                RunState previous = state(run.stateJson());
                previous.stopReason = AnimationModels.StopReason.INPUT_CHANGED;
                mapper.updateRun(run.runId(), RunStatus.PAUSED, AnimationModels.StopReason.INPUT_CHANGED, write(previous));
                sessions.release(run.sessionId(), workerId, sessions.leaseGeneration(run.sessionId()));
            } else if (RunStatus.PAUSED.equals(run.status())) {
                // 暂停不是「新的一次」：把已有运行交回页面继续或取消。让人重新提交只会撞上同一份输入，
                // 既拿不到新结果，也解释不了为什么按钮点了没反应。
                return new Accepted(run.runId(), run.sessionId(), run.status(), null, true, null,
                        "这个视频有暂停的动画运行，请继续或取消；不会重复计费");
            } else {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "这个视频已有动画在运行（" + run.runId() + "），等它结束或取消后再提交");
            }
        }

        String snapshot = snapshot(contract);
        var session = sessions.ensure(task, owner, AnimationProtocol.VERSION, properties.getBundleVersion(),
                snapshot, styleBible(contract), client.snapshot().fingerprint());
        if (!session.modelFingerprint().equals(client.snapshot().fingerprint()))
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "文本模型配置已改变，请从设置页确认后重新发起本次动画生成");
        if (session.inputEpoch() > 0 && !snapshot.equals(session.inputSnapshotJson())) {
            // 输入快照变了：递增代次并追加一条明确的变更事件，不改写旧消息。
            sessions.bumpInput(session.sessionId(), session.inputEpoch() + 1, snapshot,
                    client.snapshot().fingerprint());
            sessions.append(session.sessionId(), null, session.inputEpoch() + 1, session.contextEpoch(), null,
                    "user", "INPUT_CHANGED", "整片输入已变化：按新的分镜与时间码继续，旧版本仍保留可查", null, null);
            session = sessions.require(session.sessionId());
        }

        String runId = UUID.randomUUID().toString();
        RunState state = new RunState();
        state.runId = runId;
        state.sessionId = session.sessionId();
        state.boardId = request.boardId();
        state.storyboardRevision = revision;
        state.mode = mode;
        state.effortPolicy = effort;
        state.authorizedCny = request.authorizedCny();
        state.targets = targets;
        state.note = request.changeRequest();
        for (String sceneId : targets) {
            SceneProgress progress = state.scene(sceneId);
            if ("REPAIR".equals(mode)) progress.revisionId = request.baseRevisionId();
        }
        String budget = JSON.createObjectNode().put("authorizedCny", request.authorizedCny())
                .put("effortPolicy", effort).toString();
        mapper.insertRun(runId, task, owner, request.boardId(), budget, write(state), session.sessionId(),
                request.requestId(), hash);
        if (targets.isEmpty()) {
            mapper.updateRun(runId, RunStatus.COMPLETED, null, write(state));
            return new Accepted(runId, session.sessionId(), RunStatus.COMPLETED, null, true, null,
                    "没有需要生成的幕：已有可用画面或该幕不适合代码动画");
        }
        nudge(runId);
        return new Accepted(runId, session.sessionId(), RunStatus.QUEUED, null, false, null, null);
    }

    private boolean sameInput(AnimationMapper.AnimRun run, long revision) {
        try {
            RunState state = state(run.stateJson());
            return state.storyboardRevision == revision;
        } catch (RuntimeException error) {
            return false;
        }
    }

    /** 目标幕按服务端冻结的分镜顺序处理，与客户端提交顺序无关。 */
    private List<String> targets(JsonNode contract, Request request, String mode) {
        List<String> requested = request.sceneIds() == null ? List.of() : request.sceneIds();
        if ("REPAIR".equals(mode)) {
            if (requested.size() != 1)
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "修改一幕时只能指定一个场景");
            if (request.changeRequest() == null || request.changeRequest().isBlank())
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "修改一幕必须写清楚要改什么");
            if (request.baseRevisionId() == null || request.baseRevisionId().isBlank())
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "修改一幕必须指定基准版本");
        }
        List<String> ordered = new ArrayList<>();
        List<String> rejected = new ArrayList<>();
        for (JsonNode scene : contract.path("scenes")) {
            String sceneId = scene.path("id").asText();
            boolean selected = requested.isEmpty() || requested.contains(sceneId);
            if (!selected) continue;
            boolean replaceable = !"ORIGINAL".equals(scene.path("audioMode").asText())
                    && !"VIDEO_CLIP".equals(scene.path("layout").asText())
                    && !"AI_VIDEO".equals(scene.path("layout").asText());
            if (!replaceable) {
                rejected.add(sceneId);
                continue;
            }
            if ("FILL_MISSING".equals(mode) && reusable(contract, request, sceneId)) continue;
            ordered.add(sceneId);
        }
        if (!rejected.isEmpty())
            log.info("动画受理跳过不可替换的幕 任务={} 场景={}", request.taskId(), rejected);
        if (ordered.size() > MAX_SCENES_PER_BATCH)
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "一次最多提交 " + MAX_SCENES_PER_BATCH + " 幕，请分批补齐");
        if ("REPAIR".equals(mode) && ordered.isEmpty())
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "目标场景不能替换成代码动画");
        return List.copyOf(ordered);
    }

    /** 已有可用且对得上当前输入与帧数的模板时不再重新收费。 */
    private boolean reusable(JsonNode contract, Request request, String sceneId) {
        try {
            var preparation = templates.prepare(request.taskId(), request.ownerId(), request.boardId(), sceneId);
            return registry.reusable(request.taskId(), request.ownerId(), request.boardId(), sceneId,
                    preparation.cacheKey()).isPresent();
        } catch (Exception error) {
            // 准备失败（原声幕、渲染器未就绪）就当作不可复用：交给目标过滤与后续步骤报真实原因。
            return false;
        }
    }

    /** 某一幕可被定向修改的基准版本。 */
    public record RevisionRef(String revisionId, String sourceHash, String sourceFormat, String templateId,
            String createTime) { }

    /**
     * 读某一幕在当前故事板上的最新源码版本，供页面发起定向修改。
     *
     * <p>只认同当前故事板产出的版本：旧板的代码与新文案可能对不上，拿它当基准会把旧内容补丁回来。
     * 没有版本时返回空，页面据此提示「先生成一次」。
     */
    public Optional<RevisionRef> latestRevision(String taskId, String ownerId, String boardId, String sceneId) {
        return sessions.find(taskId, ownerId)
                .flatMap(session -> revisions.latest(session.sessionId(), sceneId))
                .filter(revision -> boardId.equals(revision.boardId()))
                .map(revision -> new RevisionRef(revision.revisionId(), revision.sourceHash(),
                        revision.sourceFormat(), revision.linkedTemplateId(),
                        revision.createTime() == null ? null : revision.createTime().toString()));
    }

    /** 当前故事板修订号：兼容入口在受理前用它校验输入是否已变化。 */
    public long boardRevision(String taskId, String ownerId, String boardId) {
        return contracts.contract(taskId, ownerId, boardId, null).path("revision").asLong(0);
    }

    // ------------------------------------------------------------ 状态查询

    public RunView view(String taskId, String ownerId, String runId) {
        var run = mapper.run(runId)
                .filter(value -> value.taskId().equals(taskId) && value.ownerId().equals(ownerId))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "动画运行不存在"));
        return view(run);
    }

    public Optional<RunView> active(String taskId, String ownerId) {
        return mapper.activeRun(taskId, ownerId).map(this::view);
    }

    private RunView view(AnimationMapper.AnimRun run) {
        RunState state = state(run.stateJson());
        List<SceneView> scenes = new ArrayList<>();
        String current = null;
        for (String sceneId : state.targets) {
            SceneProgress progress = state.scene(sceneId);
            if (SceneStatus.RUNNING.equals(progress.status)) current = sceneId;
            scenes.add(new SceneView(progress.sceneId, progress.status, progress.phase, progress.revisionId,
                    progress.templateId, progress.reason, progress.authorCalls, progress.repairCalls,
                    progress.previewCalls, progress.visionCalls, (int) Math.min(Integer.MAX_VALUE, progress.promptTokens),
                    (int) Math.min(Integer.MAX_VALUE, progress.completionTokens), progress.costCny, progress.wallMs));
        }
        BigDecimal occupied = ledger.occupied(run.runId());
        BigDecimal reserved = BigDecimal.ZERO, settled = BigDecimal.ZERO, unknown = BigDecimal.ZERO;
        for (AnimationModels.Call call : calls(run.runId())) {
            if (AnimationModels.CallStatus.SETTLED.equals(call.status()))
                settled = settled.add(call.settledCny() == null ? BigDecimal.ZERO : call.settledCny());
            else if (AnimationModels.CallStatus.RESERVED.equals(call.status())
                    || AnimationModels.CallStatus.SENT.equals(call.status()))
                reserved = reserved.add(call.reservedCny());
            else if (AnimationModels.CallStatus.UNKNOWN.equals(call.status()))
                unknown = unknown.add(call.reservedCny());
        }
        var budget = new AnimationModels.Budget(state.authorizedCny, reserved, settled, unknown);
        boolean hasFailures = state.hasFailures();
        return new RunView(run.runId(), run.sessionId(), state.boardId, state.mode, run.status(),
                state.targets.isEmpty() ? AnimationModels.Phase.DONE : state.scene(current == null
                        ? state.targets.get(Math.min(state.cursor, state.targets.size() - 1)) : current).phase,
                current, state.effortPolicy, run.stopReason(), hasFailures, List.copyOf(scenes), budget,
                sessionEpoch(run.sessionId()), run.createTime() == null ? null : run.createTime().toString(),
                run.updateTime() == null ? null : run.updateTime().toString());
    }

    private long sessionEpoch(String sessionId) {
        return sessions.byId(sessionId).map(AnimationModels.Session::inputEpoch).orElse(0L);
    }

    private List<AnimationModels.Call> calls(String runId) {
        try {
            return mapper.callsByRun(runId);
        } catch (RuntimeException error) {
            return List.of();
        }
    }

    // ------------------------------------------------------------ 取消与恢复

    public void cancel(String taskId, String ownerId, String runId) {
        var run = mapper.run(runId)
                .filter(value -> value.taskId().equals(taskId) && value.ownerId().equals(ownerId))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "动画运行不存在"));
        cancelRequested.put(runId, Boolean.TRUE);
        String next = RunStatus.QUEUED.equals(run.status()) ? RunStatus.CANCELLED : RunStatus.CANCELLING;
        RunState state = state(run.stateJson());
        mapper.updateRun(runId, next, AnimationModels.StopReason.CANCELLED, write(state));
    }

    /**
     * 恢复：只允许继续未发或纯本地的步骤，不自动重试失败幕、不重置预算。
     * 费用未知与输入变更必须由作者先处理，不能被 resume 绕过。
     */
    /** 确认待核实费用后的返回：条数、金额、方式与刷新后的运行视图。 */
    public record CostConfirmation(int count, BigDecimal amount, String kind, AnimationModels.RunView run) { }

    /**
     * 人工确认待核实费用。
     *
     * <p>UNKNOWN 会阻断该会话所有后续付费调用，而阻断本身没有自动出口，所以这里必须有人工入口，
     * 否则一条超时就让这个视频永久停在「待核实」。结清后清掉停止原因，「继续」才能通过校验。
     */
    public CostConfirmation confirmCost(String taskId, String ownerId, String runId, boolean charged) {
        var run = mapper.run(runId)
                .filter(value -> value.taskId().equals(taskId) && value.ownerId().equals(ownerId))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "动画运行不存在"));
        var confirmation = ledger.confirmUnknown(run.sessionId(), charged);
        RunState state = state(run.stateJson());
        if (AnimationModels.StopReason.COST_UNKNOWN.equals(state.stopReason)) {
            state.stopReason = null;
            mapper.updateRun(runId, RunStatus.PAUSED, null, write(state));
        }
        log.info("动画待核实费用已确认 运行={} 条数={} 金额={} 方式={}", runId, confirmation.count(),
                confirmation.amount(), confirmation.kind());
        return new CostConfirmation(confirmation.count(), confirmation.amount(), confirmation.kind(),
                view(taskId, ownerId, runId));
    }

    public void resume(String taskId, String ownerId, String runId) {
        var run = mapper.run(runId)
                .filter(value -> value.taskId().equals(taskId) && value.ownerId().equals(ownerId))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "动画运行不存在"));
        if (!RunStatus.PAUSED.equals(run.status()) && !RunStatus.FAILED.equals(run.status()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "只有暂停或失败的运行可以继续");
        if (AnimationModels.StopReason.COST_UNKNOWN.equals(run.stopReason()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "存在待核实费用，不能直接继续；请先确认费用状态");
        if (AnimationModels.StopReason.INPUT_CHANGED.equals(run.stopReason())
                || AnimationModels.StopReason.MODEL_CHANGED.equals(run.stopReason()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "输入或模型已变化，请重新发起一次动画生成");
        mapper.updateRun(runId, RunStatus.QUEUED, null, run.stateJson());
        nudge(runId);
    }

    // ------------------------------------------------------------ Worker

    @Scheduled(fixedDelayString = "${creator.template.animation.scan-interval-ms:3000}")
    public void scan() {
        if (!properties.isEnabled()) return;
        for (String runId : mapper.queuedRuns(Math.max(1, properties.getWorkerThreads()))) nudge(runId);
        for (String runId : mapper.orphanRuns(Math.max(1, properties.getWorkerThreads()))) nudge(runId);
    }

    private void nudge(String runId) {
        if (inFlight.size() >= Math.max(1, properties.getWorkerThreads())) return;
        if (!inFlight.add(runId)) return;
        workers.execute(() -> {
            try {
                execute(runId);
            } catch (RuntimeException error) {
                log.warn("动画运行执行失败 运行={} 类型={}", runId, error.getClass().getSimpleName());
            } finally {
                inFlight.remove(runId);
                cancelRequested.remove(runId);
            }
        });
    }

    private void execute(String runId) {
        var run = mapper.run(runId).orElse(null);
        if (run == null || !(RunStatus.QUEUED.equals(run.status()) || RunStatus.RUNNING.equals(run.status()))) return;
        var session = sessions.byId(run.sessionId()).orElse(null);
        if (session == null) return;
        if (mapper.unknownCount(session.sessionId()) > 0) {
            RunState state = state(run.stateJson());
            state.stopReason = AnimationModels.StopReason.COST_UNKNOWN;
            mapper.updateRun(runId, RunStatus.PAUSED, AnimationModels.StopReason.COST_UNKNOWN,
                    write(state));
            return;
        }
        long generation = sessions.acquire(session.sessionId(), runId, workerId, properties.getLeaseSeconds());
        if (generation < 0) return;
        AtomicBoolean leaseLost = new AtomicBoolean(false);
        var renew = heartbeat.scheduleAtFixedRate(() -> {
            if (!sessions.renew(session.sessionId(), workerId, generation, properties.getLeaseSeconds()))
                leaseLost.set(true);
        }, properties.getHeartbeatSeconds(), properties.getHeartbeatSeconds(), TimeUnit.SECONDS);

        RunState state = state(run.stateJson());
        mapper.updateRun(runId, RunStatus.RUNNING, null, write(state));
        try {
            ensureBrief(run, state, session);
            ensureIntent(run, state, session);
            // 分镜顺序来自冻结契约，不用目标列表顺序：跳幕补齐时也要按真实相邻关系看接缝。
            JsonNode contract = contracts.contract(run.taskId(), run.ownerId(), state.boardId, null);
            for (int index = state.cursor; index < state.targets.size(); index++) {
                String sceneId = state.targets.get(index);
                if (cancelled(runId) || leaseLost.get()) {
                    state.stopReason = AnimationModels.StopReason.CANCELLED;
                    break;
                }
                var outcome = orchestrator.scene(state, sessions.byId(run.sessionId()).orElse(session), sceneId,
                        workerId, () -> cancelled(runId) || leaseLost.get());
                state.cursor = index + 1;
                mapper.updateState(runId, write(state));
                mapper.refreshDerived(runId);
                if (SceneStatus.SUCCEEDED.equals(outcome.status())
                        || SceneStatus.NEEDS_CONFIRMATION.equals(outcome.status())) {
                    // 相邻幕接缝：只在两侧都有版本时审一次，结果只报告，不自动改代码。
                    String next = neighborScene(contract, sceneId);
                    if (next != null) {
                        orchestrator.seam(state, sessions.byId(run.sessionId()).orElse(session), sceneId, next,
                                state.authorizedCny, () -> cancelled(runId) || leaseLost.get());
                        mapper.updateState(runId, write(state));
                    }
                    runs.insertStep(new com.link.linkagent.creator.creation.agent.CreationAgentModels.Step(0, runId,
                            run.taskId(), run.ownerId(), AnimationModels.SUBJECT, runId, sceneId, index + 1,
                            "RENDER", "OK", truncate(outcome.reason() == null ? "这一幕已产出可用版本" : outcome.reason(), 480),
                            JSON.createObjectNode().put("templateId", outcome.templateId())
                                    .put("revisionId", outcome.revisionId()).toString(),
                            0, 0, BigDecimal.ZERO, 0, null));
                }
            }
            finish(runId, state);
        } catch (AnimationOrchestrator.Stop stop) {
            state.stopReason = stop.reason();
            String status = switch (stop.reason()) {
                case AnimationModels.StopReason.BUDGET_EXCEEDED -> RunStatus.BUDGET_EXCEEDED;
                case AnimationModels.StopReason.CANCELLED -> RunStatus.CANCELLED;
                case AnimationModels.StopReason.COST_UNKNOWN -> RunStatus.PAUSED;
                default -> RunStatus.PAUSED;
            };
            mapper.updateRun(runId, status, stop.reason(), write(state));
            log.info("动画运行停止 运行={} 原因={} 说明={}", runId, stop.reason(), stop.getMessage());
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            state.stopReason = AnimationModels.StopReason.INFRA_UNAVAILABLE;
            mapper.updateRun(runId, RunStatus.PAUSED, AnimationModels.StopReason.INFRA_UNAVAILABLE,
                    write(state));
            log.warn("动画运行遇到基础设施问题 运行={} 类型={} 消息={}", runId, error.getClass().getSimpleName(),
                    truncate(String.valueOf(error.getMessage()), 200));
        } finally {
            renew.cancel(false);
            mapper.refreshDerived(runId);
            sessions.release(session.sessionId(), workerId, generation);
        }
    }

    /** 契约里这一幕的下一幕；已是最后一幕时返回 null。 */
    private static String neighborScene(JsonNode contract, String sceneId) {
        var scenes = contract.path("scenes");
        for (int index = 0; index < scenes.size(); index++) {
            if (!sceneId.equals(scenes.get(index).path("id").asText())) continue;
            if (index + 1 >= scenes.size()) return null;
            JsonNode next = scenes.get(index + 1);
            // 原声或已有实拍素材的幕不能被代码动画替换，接缝也就无从谈起。
            if ("ORIGINAL".equals(next.path("audioMode").asText())) return null;
            if ("VIDEO_CLIP".equals(next.path("layout").asText())
                    || "AI_VIDEO".equals(next.path("layout").asText())) return null;
            return next.path("id").asText();
        }
        return null;
    }

    /**
     * 所有目标幕终止后运行才算结束。即使有失败幕也落 COMPLETED，但视图必须带 hasFailures 与逐幕计数，
     * 不能用「运行结束」代表成片通过。
     */
    private void finish(String runId, RunState state) {
        boolean cancelled = AnimationModels.StopReason.CANCELLED.equals(state.stopReason);
        mapper.updateRun(runId, cancelled ? RunStatus.CANCELLED : RunStatus.COMPLETED,
                cancelled ? AnimationModels.StopReason.CANCELLED : null, write(state));
    }

    private void ensureBrief(AnimationMapper.AnimRun run, RunState state, AnimationModels.Session session) {
        // 首条 user 消息是冻结输入：同一 inputEpoch 只追加一次，之后靠事件推进，不重写这一段。
        for (var message : sessions.history(session.sessionId())) {
            if ("INPUT".equals(message.eventType()) && message.inputEpoch() == session.inputEpoch()) return;
        }
        JsonNode contract = contracts.contract(run.taskId(), run.ownerId(), state.boardId, null);
        String brief = AnimationProtocol.brief(contract, styleId(contract), directory(run, state));
        sessions.append(session.sessionId(), run.runId(), session.inputEpoch(), session.contextEpoch(), null,
                "user", "INPUT", brief, null, null);
    }

    /**
     * 定向修改的要求必须进对话，否则模型只看得到检查问题，不知道作者到底要改什么。
     *
     * <p>按运行去重：崩溃续跑时同一句话只追加一次，不重复占上下文。
     */
    private void ensureIntent(AnimationMapper.AnimRun run, RunState state, AnimationModels.Session session) {
        if (state.note == null || state.note.isBlank()) return;
        for (var message : sessions.history(session.sessionId())) {
            if ("INTENT".equals(message.eventType()) && run.runId().equals(message.runId())) return;
        }
        String content = "本次是定向修改：只改下面要求的地方，其它结构与文案保持不动。\n作者要求："
                + state.note.strip();
        sessions.append(session.sessionId(), run.runId(), session.inputEpoch(), session.contextEpoch(),
                state.targets.isEmpty() ? null : state.targets.get(0), "user", "INTENT", content, null, null);
    }

    private String directory(AnimationMapper.AnimRun run, RunState state) {
        StringBuilder builder = new StringBuilder();
        for (var row : registry.byBoard(run.taskId(), run.ownerId(), state.boardId)) {
            builder.append("- ").append(row.getSceneId()).append("：").append(row.getStatus())
                    .append("（").append(row.getFrameCount()).append(" 帧）\n");
        }
        return builder.length() == 0 ? "（还没有任何已登记版本）" : builder.toString();
    }

    private String styleId(JsonNode contract) {
        return contract.path("style").path("id").asText("free");
    }

    private boolean cancelled(String runId) {
        if (Boolean.TRUE.equals(cancelRequested.get(runId))) return true;
        return mapper.run(runId).map(value -> RunStatus.CANCELLING.equals(value.status())
                || RunStatus.CANCELLED.equals(value.status())).orElse(false);
    }

    // ------------------------------------------------------------ 辅助

    RunState state(String stateJson) {
        if (stateJson == null || stateJson.isBlank()) return new RunState();
        try {
            return JSON.readValue(stateJson, RunState.class);
        } catch (Exception error) {
            log.warn("动画运行状态无法解析，按空状态处理");
            return new RunState();
        }
    }

    private static String normalizeMode(String mode) {
        String value = mode == null || mode.isBlank() ? "FILL_MISSING" : mode.strip().toUpperCase(java.util.Locale.ROOT);
        if (!List.of("FILL_MISSING", "REGENERATE", "REPAIR").contains(value))
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "模式只能是 FILL_MISSING / REGENERATE / REPAIR");
        return value;
    }

    private static String normalizeEffort(String effort) {
        String value = effort == null || effort.isBlank() ? "AUTO" : effort.strip().toUpperCase(java.util.Locale.ROOT);
        if ("LOW".equals(value)) value = "FIXED_LOW";
        if ("HIGH".equals(value)) value = "FIXED_HIGH";
        if ("MAX".equals(value)) value = "FIXED_MAX";
        if (!List.of("AUTO", "FIXED_LOW", "FIXED_HIGH", "FIXED_MAX").contains(value))
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "思考档位只能是 AUTO / LOW / HIGH / MAX");
        return value;
    }

    private static String snapshot(JsonNode contract) {
        return contract.toString();
    }

    private static String styleBible(JsonNode contract) {
        var node = JSON.createObjectNode();
        node.set("style", contract.path("style"));
        node.set("tokens", contract.path("tokens"));
        node.set("video", contract.path("video"));
        return node.toString();
    }

    private static String hash(String mode, List<String> targets, String effort, BigDecimal authorized, long revision,
            String changeRequest, String baseRevisionId) {
        String value = mode + "|" + String.join(",", targets) + "|" + effort + "|" + authorized.toPlainString()
                + "|" + revision + "|" + (changeRequest == null ? "" : changeRequest) + "|"
                + (baseRevisionId == null ? "" : baseRevisionId);
        return AnimationSessionService.sha256(value);
    }

    private static String write(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalStateException("运行状态无法序列化", error);
        }
    }

    private static String truncate(String value, int limit) {
        if (value == null) return null;
        String text = value.strip();
        return text.length() <= limit ? text : text.substring(0, limit) + "…";
    }
}
