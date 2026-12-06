package com.link.linkagent.creator.suggestion.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.agent.AgentExecutor;
import com.link.linkagent.agent.AgentExecutionMode;
import com.link.linkagent.assistant.CreatorAgentTraceService;
import com.link.linkagent.creator.context.service.CreatorContextService;
import com.link.linkagent.creator.preference.service.CreatorPreferenceService;
import com.link.linkagent.creator.profile.service.CreatorProfileService;
import com.link.linkagent.creator.report.service.CreatorReportService;
import com.link.linkagent.creator.suggestion.mapper.CreatorSuggestionMapper;
import com.link.linkagent.creator.suggestion.model.AnalysisStrategy;
import com.link.linkagent.creator.suggestion.model.CreatorSuggestionRecord;
import com.link.linkagent.creator.suggestion.model.CreatorSuggestionResponse;
import com.link.linkagent.creator.suggestion.model.PrePublishAnalyzeRequest;
import com.link.linkagent.creator.suggestion.model.PrePublishSuggestionCandidate;
import com.link.linkagent.creator.suggestion.model.PrePublishAuditIssue;
import com.link.linkagent.creator.suggestion.model.PrePublishAuditReport;
import com.link.linkagent.creator.suggestion.model.PrePublishEvidenceRef;
import com.link.linkagent.creator.task.mapper.CreatorTaskMapper;
import com.link.linkagent.creator.task.model.CreatorMaterialRecord;
import com.link.linkagent.creator.task.model.CreatorMaterialType;
import com.link.linkagent.creator.task.model.CreatorTaskRecord;
import com.link.linkagent.agent.dto.AgentChatResponse;
import com.link.linkagent.llm.LLMService;
import com.link.linkagent.llm.usage.LlmUsageContext;
import com.link.linkagent.prompt.service.PromptService;
import com.link.linkagent.llm.LlmJsonUtil;
import com.link.linkagent.common.util.TextUtil;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 发布前优化服务 —— 创作者工作流首段：在内容发布前对标题、简介、标签、内容结构等维度
 * 进行 AI 分析，输出结构化优化建议。
 *
 * <h3>架构定位</h3>
 * 位于创作者工作流管道的首端（素材录入 → 发布前优化 → 反馈分析/竞品分析 → 复盘报告）。
 * 该服务是创作者首次与 AI 交互的核心入口，输出将作为后续复盘阶段的基准参照。
 *
 * <h3>核心设计决策</h3>
 * <ol>
 *   <li><b>双路径生成</b>：提供 {@link #generateSuggestion}（单次 LLM 调用）和
 *       {@link #generateSuggestionByAgent}（ReAct Agent 自主取证）两种分析路径。
 *       单次调用性能好适合常规场景；Agent 路径可调用 knowledge_search 等工具检索
 *       同类型案例做参考，适合需要外部信息支撑的深度分析场景。</li>
 *   <li><b>偏好上下文注入</b>：分析时会根据偏好模式（沿用历史/本期换风格/试验新方向）
 *       注入不同权重和范围的创作者历史偏好和视频类型语境，让建议更贴合创作者风格。</li>
 *   <li><b>分析策略路由</b>：根据用户选定的分析策略（教程/Vlog/测评/评论），调整 LLM
 *       的关注重点和评判维度，避免对所有视频类型用同一套分析标准。</li>
 *   <li><b>三明治截断</b>：长文本（文稿/字幕）用"开头 + 中间抽样 + 结尾"的方式截断，
 *       既控制 token 消耗，又保留开头的"钩子信息"和结尾的"总结信息"。</li>
 *   <li><b>解析容错</b>：LLM 原始输出先尝试解析为结构化 JSON 字段；解析失败时标记为
 *       RAW_ONLY，不影响前端展示原始文本。</li>
 * </ol>
 *
 * @see CreatorPreferenceService 偏好上下文的数据来源
 * @see CreatorReportService 复盘阶段会读取本服务的输出作为基准参照
 */
@Service
public class PrePublishSuggestionService {

    /** 非文稿/字幕类素材在提示词中的最大长度（字符数），标题/简介通常较短 */
    private static final int MATERIAL_MAX_LENGTH = 12000;

    /** 三明治截断保留的开头字符数。开头含标题、开场钩子等信息，必须保留让 AI 判断吸引力 */
    private static final int SANDWICH_HEAD_CHARS = 2000;

    /** 三明治截断保留的结尾字符数。结尾含总结、呼吁关注等信息，也需保留 */
    private static final int SANDWICH_TAIL_CHARS = 2000;

    /** 三明治截断中间抽样的字符数。从正文中部均匀抽样，保持对主体内容的感知 */
    private static final int SANDWICH_MIDDLE_CHARS = 8000;

    /** 偏好模式：沿用历史偏好，历史记录作为主要参考 */
    private static final String PREFERENCE_MODE_USE_HISTORY = "USE_HISTORY";
    /** 偏好模式：本期不参考历史偏好，全新风格 */
    private static final String PREFERENCE_MODE_IGNORE_HISTORY = "IGNORE_HISTORY";
    /** 偏好模式：试验新方向，历史偏好仅用于避开不适配点 */
    private static final String PREFERENCE_MODE_EXPERIMENT = "EXPERIMENT";
    /** 分析策略提示词的最大长度（字符数），防止策略描述挤占本期内容上下文 */
    private static final int STRATEGY_PROMPT_MAX_LENGTH = 800;

    /** 任务 CRUD 的 DAO 层 */
    private final CreatorTaskMapper creatorTaskMapper;
    /** 发布前优化建议自身的 DAO */
    private final CreatorSuggestionMapper creatorSuggestionMapper;
    /** 创作者偏好服务，用于构建上下文中的历史偏好段落 */
    private final CreatorPreferenceService creatorPreferenceService;
    /** 视频类型语境服务，提供同类视频的创作语境库 */
    private final CreatorContextService creatorContextService;
    /** 创作者画像服务，提供跨任务聚合的风格/语气/受众认知（方案一） */
    private final CreatorProfileService creatorProfileService;
    /** LLM 调用入口 */
    private final LLMService llmService;
    /** ReAct Agent 执行器，用于 Agent 路径的自主取证分析 */
    private final AgentExecutor agentExecutor;
    /** JSON 解析器，用于解析 LLM 结构化输出 */
    private final ObjectMapper objectMapper;
    /** 提示词模板服务 */
    private final PromptService promptService;
    /** 发布前优化证据收集器，用于把材料、偏好和案例库结果整理成可追溯依据 */
    private final PrePublishEvidenceCollector evidenceCollector;
    /** 发布前优化建议审查器，用确定性规则标记无证据和夸大承诺等质量问题 */
    private final PrePublishSuggestionAuditor suggestionAuditor;

    private final PrePublishSelfCheck selfCheck;
    /** 事务模板：候选在事务外生成，保存单独走短事务，避免模型调用期间占着数据库连接 */
    private final TransactionTemplate transactionTemplate;
    private CreatorAgentTraceService agentTraces;

    @Autowired
    public void setAgentTraces(CreatorAgentTraceService agentTraces) {
        this.agentTraces=agentTraces;
    }

    /** 兼容旧测试：自检器按同一个 ObjectMapper 构造。 */
    public PrePublishSuggestionService(CreatorTaskMapper creatorTaskMapper,
                                CreatorSuggestionMapper creatorSuggestionMapper,
                                CreatorPreferenceService creatorPreferenceService,
                                CreatorContextService creatorContextService,
                                CreatorProfileService creatorProfileService,
                                LLMService llmService,
                                AgentExecutor agentExecutor,
                                ObjectMapper objectMapper,
                                PromptService promptService,
                                PrePublishEvidenceCollector evidenceCollector,
                                PrePublishSuggestionAuditor suggestionAuditor,
                                TransactionTemplate transactionTemplate) {
        this(creatorTaskMapper, creatorSuggestionMapper, creatorPreferenceService, creatorContextService,
                creatorProfileService, llmService, agentExecutor, objectMapper, promptService, evidenceCollector,
                suggestionAuditor, new PrePublishSelfCheck(objectMapper), transactionTemplate);
    }

    @Autowired
    public PrePublishSuggestionService(CreatorTaskMapper creatorTaskMapper,
                                       CreatorSuggestionMapper creatorSuggestionMapper,
                                       CreatorPreferenceService creatorPreferenceService,
                                       CreatorContextService creatorContextService,
                                       CreatorProfileService creatorProfileService,
                                       LLMService llmService,
                                       AgentExecutor agentExecutor,
                                       ObjectMapper objectMapper,
                                       PromptService promptService,
                                       PrePublishEvidenceCollector evidenceCollector,
                                       PrePublishSuggestionAuditor suggestionAuditor,
                                       PrePublishSelfCheck selfCheck,
                                       TransactionTemplate transactionTemplate) {
        this.creatorTaskMapper = creatorTaskMapper;
        this.creatorSuggestionMapper = creatorSuggestionMapper;
        this.creatorPreferenceService = creatorPreferenceService;
        this.creatorContextService = creatorContextService;
        this.creatorProfileService = creatorProfileService;
        this.llmService = llmService;
        this.agentExecutor = agentExecutor;
        this.objectMapper = objectMapper;
        this.promptService = promptService;
        this.evidenceCollector = evidenceCollector;
        this.suggestionAuditor = suggestionAuditor;
        this.selfCheck = selfCheck;
        this.transactionTemplate = transactionTemplate;
    }

    /**
     * 包级可见构造器：用于单测场景，不注入 AgentExecutor、CreatorProfileService（允许为 null）。
     * 单测通常只测单次 LLM 调用的 prompt 构建和解析逻辑，不涉及 Agent 路径和画像服务。
     */
    PrePublishSuggestionService(CreatorTaskMapper creatorTaskMapper,
                                CreatorSuggestionMapper creatorSuggestionMapper,
                                CreatorPreferenceService creatorPreferenceService,
                                CreatorContextService creatorContextService,
                                LLMService llmService,
                                ObjectMapper objectMapper,
                                PromptService promptService,
                                TransactionTemplate transactionTemplate) {
        this(creatorTaskMapper, creatorSuggestionMapper, creatorPreferenceService, creatorContextService,
                null, llmService, null, objectMapper, promptService, null, null,
                new PrePublishSelfCheck(objectMapper), transactionTemplate);
    }

    /**
     * 生成并保存发布前优化建议（单次 LLM 调用路径），但不推进任务状态。
     *
     * <p>该方法只负责生成候选并保存，任务状态必须等用户在工作流中确认后再推进，
     * 避免模型刚生成内容就绕过发布方案确认门禁。
     *
     * <p>使用单次 LLM 调用（buildSystemPrompt + buildUserPrompt），
     * 适合不需要外部数据取证的常规分析场景。性能比 Agent 路径高（一次调用完成），
     * 但不支持工具调用（如 knowledge_search 检索同类型案例）。
     *
     * @param taskId  创作任务 ID
     * @param request 用户的分析要求
     * @return 结构化的发布前优化建议
     */
    public CreatorSuggestionResponse generateSuggestion(String taskId, PrePublishAnalyzeRequest request) {
        return generateSuggestion(taskId, request, null);
    }

    /**
     * 使用独立的内部偏离提醒重新生成方案。
     * 该提醒不属于用户输入，必须放在系统提示词中，避免多 Agent 传递时被误当成用户的新需求。
     *
     * <p>
     * 事务边界：候选在事务外生成，保存单独走短事务；保存前复核生成依据没有变。
     */
    public CreatorSuggestionResponse generateSuggestion(String taskId,
                                                        PrePublishAnalyzeRequest request,
                                                        String deviationReminder) {
        GeneratedSuggestion generated = generateCandidateInternal(taskId, request, deviationReminder);
        return transactionTemplate.execute(status -> saveGeneratedSuggestion(generated, null));
    }

    /**
     * 只生成候选，不写数据库；工作流需要先让独立审查 Agent 检查该候选。
     */
    public PrePublishSuggestionCandidate generateSuggestionCandidate(String taskId,
                                                                     PrePublishAnalyzeRequest request,
                                                                     String deviationReminder) {
        return generateCandidateInternal(taskId, request, deviationReminder).candidate();
    }

    /**
     * 生成候选，并记录本次生成依据的输入指纹。
     * <p>
     * 为什么要记指纹：模型调用已经移出事务，推理期间用户可能改了任务材料或沉淀了新的历史偏好；
     * 保存时必须确认依据没变，否则这份建议会被当成本期结论写进库。
     */
    private GeneratedSuggestion generateCandidateInternal(String taskId,
                                                          PrePublishAnalyzeRequest request,
                                                          String deviationReminder) {
        CreatorTaskRecord taskRecord = getTaskRecord(taskId);
        List<CreatorMaterialRecord> materials = creatorTaskMapper.listMaterialsByTaskId(taskRecord.getTaskId());
        if (materials.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "创作任务缺少可分析材料");
        }

        PrePublishAnalyzeRequest safeRequest = normalizeRequest(request);
        String preferenceContext = buildPreferencePromptContext(taskRecord, safeRequest);
        String inputKey = buildSuggestionInputKey(materials, preferenceContext);
        List<PrePublishEvidenceRef> evidenceRefs = collectEvidence(taskRecord, materials, safeRequest, preferenceContext);
        String rawOutput;
        // 用 try-with-resources 打开用量上下文，确保 LLM 调用被 Langfuse 正确追踪
        try (LlmUsageContext.UsageScope ignored = LlmUsageContext.open(taskRecord.getTaskId(), "发布前优化")) {
            rawOutput = generateWithSelfCheck(buildSystemPrompt(deviationReminder),
                    buildUserPrompt(taskRecord, materials, safeRequest, preferenceContext, evidenceRefs),
                    evidenceRefs, materials);
        }
        CreatorSuggestionRecord suggestionRecord = buildSuggestionRecord(taskRecord.getTaskId(), rawOutput,
                evidenceRefs, "DIRECT_LLM_EVIDENCE", "EVIDENCE_COLLECTED",
                selfCheck.check(rawOutput, evidenceRefs, materials));
        return new GeneratedSuggestion(new PrePublishSuggestionCandidate(suggestionRecord), safeRequest, inputKey);
    }

    /**
     * 一次候选生成的结果：候选本身、请求快照和输入指纹。请求快照只用于保存前重算指纹。
     */
    private record GeneratedSuggestion(PrePublishSuggestionCandidate candidate,
                                       PrePublishAnalyzeRequest safeRequest,
                                       String inputKey) {
    }

    /**
     * 在新短事务里保存候选，保存前复核材料与历史偏好没有变化。
     */
    private CreatorSuggestionResponse saveGeneratedSuggestion(GeneratedSuggestion generated, String sessionId) {
        CreatorSuggestionRecord record = generated.candidate().record();
        String currentKey = currentSuggestionInputKey(record.getTaskId(), generated.safeRequest());
        if (!generated.inputKey().equals(currentKey)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "创作材料或历史偏好在生成期间发生变化，本次发布前建议已丢弃，请重新生成");
        }
        return doSaveSuggestion(generated.candidate(), sessionId);
    }

    /**
     * 读一次当前材料与偏好上下文，算出输入指纹。生成前和保存前各调一次，两处口径必须一致，
     * 所以都走 {@link #buildSuggestionInputKey(List, String)}。
     */
    private String currentSuggestionInputKey(String taskId, PrePublishAnalyzeRequest safeRequest) {
        CreatorTaskRecord taskRecord = getTaskRecord(taskId);
        List<CreatorMaterialRecord> materials = creatorTaskMapper.listMaterialsByTaskId(taskRecord.getTaskId());
        return buildSuggestionInputKey(materials, buildPreferencePromptContext(taskRecord, safeRequest));
    }

    /**
     * 材料与偏好上下文的输入指纹：材料正文和历史偏好都会影响建议结论，任一处变了都不算同一份依据。
     */
    private String buildSuggestionInputKey(List<CreatorMaterialRecord> materials, String preferenceContext) {
        StringBuilder builder = new StringBuilder(preferenceContext == null ? "" : preferenceContext);
        for (CreatorMaterialRecord material : materials) {
            builder.append('\n')
                    .append(material.getMaterialType())
                    .append(':')
                    .append(material.getContent());
        }
        return builder.toString();
    }

    /**
     * 先用 Plan 执行只读取证，再按业务格式生成候选，避免工具观察与结构化保存相互干扰。
     * 候选仍须经过工作流审查和用户确认，模型调用不放入保存事务。
     */
    public CreatorSuggestionResponse generateSuggestionByAgent(String taskId, PrePublishAnalyzeRequest request) {
        PrePublishAnalyzeRequest safeRequest = normalizeRequest(request);
        // Agent 路径可能多轮工具调用，同样必须在事务外跑；先固定输入指纹，保存时复核
        String inputKey = currentSuggestionInputKey(taskId, safeRequest);
        PrePublishSuggestionCandidate candidate = generateSuggestionCandidateByAgent(taskId, request);
        return transactionTemplate.execute(status -> saveGeneratedSuggestion(
                new GeneratedSuggestion(candidate, safeRequest, inputKey), null));
    }

    /**
     * Agent 路径同样先返回候选，避免审查前覆盖数据库里的上一版可用方案。
     */
    public PrePublishSuggestionCandidate generateSuggestionCandidateByAgent(String taskId,
                                                                            PrePublishAnalyzeRequest request) {
        CreatorTaskRecord taskRecord = getTaskRecord(taskId);
        List<CreatorMaterialRecord> materials = creatorTaskMapper.listMaterialsByTaskId(taskRecord.getTaskId());
        if (materials.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "创作任务缺少可分析材料");
        }

        PrePublishAnalyzeRequest safeRequest = normalizeRequest(request);
        String preferenceContext = buildPreferencePromptContext(taskRecord, safeRequest);
        List<PrePublishEvidenceRef> evidenceRefs = collectEvidence(taskRecord, materials, safeRequest, preferenceContext);
        if (agentExecutor == null) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "发布前优化 Agent 未初始化");
        }
        String evidenceTask="""
                为这期视频的发布方案制定取证计划并执行。先核对任务材料与当前约束，再按需要检索同类案例。
                仅使用只读查询工具；证据不足就说明缺失，不把创作设想当成事实，不创建或执行操作提议。
                最终只汇总实际取得的依据、来源与限制，不生成发布方案 JSON，不替用户确认方案。
                当前任务ID：%s
                %s
                """.formatted(taskRecord.getTaskId(),
                buildAgentTaskPrompt(taskRecord,materials,safeRequest,preferenceContext,evidenceRefs));
        java.util.function.Supplier<AgentChatResponse> evidenceWork=() ->
                agentExecutor.runTask(evidenceTask,AgentExecutionMode.PLAN_EXECUTE);
        AgentChatResponse agentResponse;
        try (var scope=com.link.linkagent.assistant.AssistantInvocationContext.open(
                new com.link.linkagent.assistant.AssistantInvocationContext.State(taskRecord.getTaskId(),false))) {
            agentResponse=agentTraces==null ? evidenceWork.get() : agentTraces.capture(taskRecord.getTaskId(),
                    "发布前方案取证","PLAN_EXECUTE",evidenceWork);
        }
        if (TextUtil.hasText(agentResponse.stopReason())) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "发布前优化 Agent 未能生成最终答案：" + agentResponse.stopReason());
        }
        String evidenceSummary = TextUtil.trimToNull(agentResponse.finalAnswer());
        if (evidenceSummary == null) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "发布前优化 Agent 返回为空");
        }

        // 取证回答与业务 JSON 的职责分开，避免规划合成器的普通文本破坏现有结构化保存与审查。
        String rawOutput=generateWithSelfCheck(buildSystemPrompt(null),
                buildUserPrompt(taskRecord,materials,safeRequest,preferenceContext,evidenceRefs)
                +"\n\n【Plan 实际取证结果，仅作辅助；不得补造证据编号】\n"+evidenceSummary,
                evidenceRefs,materials);

        CreatorSuggestionRecord suggestionRecord = buildSuggestionRecord(taskRecord.getTaskId(), rawOutput,
                evidenceRefs, "PLAN_EXECUTE_EVIDENCE", "EVIDENCE_COLLECTED",
                selfCheck.check(rawOutput, evidenceRefs, materials));
        if (!"PARSED".equals(suggestionRecord.getParseStatus())) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "发布前优化 Agent 输出无法解析为结构化 JSON");
        }
        return new PrePublishSuggestionCandidate(suggestionRecord);
    }

    /**
     * 候选通过工作流审查后再保存，并复用现有响应转换逻辑返回完整结果。
     * <p>
     * 工作流路径的输入复核由工作流自己负责（它会按会话和步骤状态判断能否继续），
     * 这里只保证保存本身是一个短事务。
     */
    @Transactional
    public CreatorSuggestionResponse saveSuggestion(PrePublishSuggestionCandidate candidate) {
        return saveSuggestion(candidate, null);
    }

    /**
     * 工作流结果按会话保存，同一任务的新旧会话即使并行完成也不会互相覆盖。
     */
    @Transactional
    public CreatorSuggestionResponse saveSuggestion(PrePublishSuggestionCandidate candidate,
                                                     String sessionId) {
        return doSaveSuggestion(candidate, sessionId);
    }

    /**
     * 保存本体：不再自带事务注解，由调用方决定事务边界（生成路径用事务模板，工作流路径用本类注解）。
     */
    private CreatorSuggestionResponse doSaveSuggestion(PrePublishSuggestionCandidate candidate,
                                                       String sessionId) {
        CreatorSuggestionRecord record = candidate.record();
        record.setSessionId(TextUtil.trimToNull(sessionId));
        creatorSuggestionMapper.upsert(record);
        return creatorSuggestionMapper.findBySuggestionId(record.getSuggestionId())
                .filter(saved -> record.getTaskId().equals(saved.getTaskId()))
                .map(this::toResponse)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.INTERNAL_SERVER_ERROR,
                        "发布前优化建议保存后读取失败"
                ));
    }

    /**
     * 根据任务 ID 查询已生成的发布前优化建议。
     *
     * @param taskId 创作任务 ID
     * @return 结构化的发布前优化建议
     */
    public CreatorSuggestionResponse getSuggestion(String taskId) {
        getTaskRecord(taskId);
        CreatorSuggestionRecord record = creatorSuggestionMapper.findByTaskId(taskId.trim())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "发布前优化建议不存在"));
        return toResponse(record);
    }

    /**
     * 页面恢复必须带上工作流会话，不能把同一任务其它会话的方案当作当前结果。
     */
    public CreatorSuggestionResponse getSuggestion(String taskId, String sessionId) {
        CreatorTaskRecord taskRecord = getTaskRecord(taskId);
        String normalizedSessionId = TextUtil.trimToNull(sessionId);
        if (normalizedSessionId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "工作流会话ID不能为空");
        }
        CreatorSuggestionRecord record = creatorSuggestionMapper.findByTaskIdAndSessionId(
                        taskRecord.getTaskId(),
                        normalizedSessionId
                )
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "当前工作流会话还没有发布方案"
                ));
        return toResponse(record);
    }

    /** 按任务 ID 查任务记录，不存在抛 404 */
    private CreatorTaskRecord getTaskRecord(String taskId) {
        return creatorTaskMapper.findTaskByTaskId(taskId.trim())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "创作任务不存在"));
    }

    /**
     * 将可能为 null 的请求体标准化为全 null 字段的空对象。
     * 不要求用户必须填写所有字段，未填写的以"未提供"兜底传入 prompt。
     */
    private PrePublishAnalyzeRequest normalizeRequest(PrePublishAnalyzeRequest request) {
        if (request != null) {
            return request;
        }
        return new PrePublishAnalyzeRequest(null, null, null, null, null, null);
    }

    /**
     * 生成并自检：缺必填字段、标题或修改项为空、引用不存在的证据都会带着具体问题重写，
     * 最多三次。三次仍不通过就不保存——留一份不可用的方案比没有方案更糟。
     */
    private String generateWithSelfCheck(String system, String user, List<PrePublishEvidenceRef> evidence,
                                         List<CreatorMaterialRecord> materials) {
        String errors = null;
        String last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            String input = errors == null ? user
                    : user + "\n\n【上一版未通过生成后自检，必须修正以下问题后重新输出完整 JSON】\n" + errors;
            last = llmService.chat(system, input);
            var report = selfCheck.check(last, evidence, materials);
            if (report.passed()) return last;
            errors = String.join("\n", report.critical());
        }
        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "发布方案连续 3 次未通过生成后自检：" + errors + "。请补充材料或降低要求后重试");
    }

    /**
     * 根据 LLM 原始输出构建建议记录。
     * 生成唯一 suggestionId、关联 taskId、保存原始文本，然后尝试解析为结构化字段。
     */
    private CreatorSuggestionRecord buildSuggestionRecord(String taskId, String rawOutput,
                                                          List<PrePublishEvidenceRef> evidenceRefs,
                                                          String generationMode,
                                                          String qualityStatus,
                                                          PrePublishSelfCheck.Report selfCheckReport) {
        CreatorSuggestionRecord record = new CreatorSuggestionRecord();
        record.setSuggestionId(UUID.randomUUID().toString());
        record.setTaskId(taskId);
        record.setRawOutput(rawOutput);
        record.setEvidenceRefs(toJson(evidenceRefs));
        record.setGenerationMode(generationMode);
        record.setQualityStatus(qualityStatus);
        fillParsedFields(record, rawOutput);
        auditSuggestion(record, evidenceRefs, selfCheckReport);
        return record;
    }
    private void auditSuggestion(CreatorSuggestionRecord record, List<PrePublishEvidenceRef> evidenceRefs,
                                 PrePublishSelfCheck.Report selfCheckReport) {
        if (suggestionAuditor == null) {
            record.setAuditReport(toJson(new PrePublishAuditReport(
                    "AUDIT_SKIPPED",
                    0,
                    "当前运行环境未注入建议审查器，无法执行确定性质量审查。",
                    List.of(),
                    null
            )));
            record.setQualityStatus("AUDIT_SKIPPED");
            return;
        }
        PrePublishAuditReport auditReport = suggestionAuditor.audit(record, evidenceRefs);
        if (selfCheckReport != null && !selfCheckReport.warnings().isEmpty()) {
            var issues = new ArrayList<>(auditReport.issues());
            int index = 0;
            for (String warning : selfCheckReport.warnings()) {
                issues.add(new PrePublishAuditIssue("WARNING", "SELF_CHECK_" + (++index), "generated", warning, List.of()));
            }
            // 自检只是提示，不把「已通过」的审查结论擅自降级成失败；但用户要能看到需要复核的点。
            String status = "AUDIT_PASSED".equals(auditReport.status()) ? "AUDIT_WARNED" : auditReport.status();
            String summary = TextUtil.trimToDefault(auditReport.summary(), "")
                    + "；生成后自检提示 " + selfCheckReport.warnings().size() + " 项需复核";
            auditReport = new PrePublishAuditReport(status, auditReport.score(), summary, List.copyOf(issues),
                    auditReport.auditedAt());
        }
        record.setAuditReport(toJson(auditReport));
        record.setQualityStatus(auditReport.status());
    }


    private List<PrePublishEvidenceRef> collectEvidence(CreatorTaskRecord taskRecord,
                                                        List<CreatorMaterialRecord> materials,
                                                        PrePublishAnalyzeRequest request,
                                                        String preferenceContext) {
        if (evidenceCollector == null) {
            return List.of(new PrePublishEvidenceRef(
                    "E1",
                    "SYSTEM_LIMITATION",
                    "证据收集",
                    "pre_publish:evidence_collector",
                    "",
                    "当前运行环境未注入证据收集器，本次建议只保存基础生成结果。",
                    0.3D
            ));
        }
        return evidenceCollector.collect(taskRecord, materials, request, preferenceContext);
    }

    private String buildEvidencePromptInstruction(List<PrePublishEvidenceRef> evidenceRefs) {
        return """
                可引用证据：
                %s

                证据使用要求：
                1. 标题建议、风险点和 HIGH 优先级修改计划必须尽量引用 evidenceIds。
                2. evidenceIds 只能使用上方已经出现的编号，不要编造新编号。
                3. 不要声称知道 B 站推荐算法、真实完播率或未提供的竞品数据。
                4. 如果证据不足，请在 missingInfo 中说明缺失信息。
                5. titleSuggestions 单项请补充 evidenceIds、confidence、assumption；actionableRevisionPlan 单项请补充 evidenceIds、confidence。
                """.formatted(formatEvidenceRefs(evidenceRefs));
    }

    private String formatEvidenceRefs(List<PrePublishEvidenceRef> evidenceRefs) {
        if (evidenceRefs == null || evidenceRefs.isEmpty()) {
            return "没有可引用证据。";
        }
        StringBuilder builder = new StringBuilder();
        for (PrePublishEvidenceRef evidence : evidenceRefs) {
            builder.append("[")
                    .append(evidence.evidenceId())
                    .append("] ")
                    .append(evidence.type())
                    .append("｜")
                    .append(TextUtil.trimToDefault(evidence.sourceName(), "未知来源"))
                    .append("｜置信度=")
                    .append(evidence.confidence())
                    .append("\n摘录：")
                    .append(TextUtil.trimToDefault(evidence.quote(), "无原文摘录"))
                    .append("\n说明：")
                    .append(TextUtil.trimToDefault(evidence.summary(), "无说明"))
                    .append("\n");
        }
        return builder.toString();
    }

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "发布前优化证据序列化失败");
        }
    }

    /**
     * 尝试将 LLM 原始输出解析为结构化 JSON 字段，写入 record。
     *
     * <p>解析容错策略同 {@link CreatorReportService}：
     * 先通过 {@link LlmJsonUtil#extractJsonObject} 提取 JSON 部分，
     * 再用 ObjectMapper 解析。解析成功标记 PARSED，失败标记 RAW_ONLY 保留原始文本。
     */
    private void fillParsedFields(CreatorSuggestionRecord record, String rawOutput) {
        try {
            JsonNode rootNode = objectMapper.readTree(LlmJsonUtil.extractJsonObject(rawOutput));
            record.setContentSummary(LlmJsonUtil.text(rootNode, "contentSummary"));
            record.setCreatorDilemma(LlmJsonUtil.text(rootNode, "creatorDilemma"));
            record.setAudienceProfile(LlmJsonUtil.text(rootNode, "audienceProfile"));
            record.setAudienceHook(LlmJsonUtil.text(rootNode,
                    rootNode.hasNonNull("audienceHook") ? "audienceHook" : "audienceHooks"));
            record.setContentPositioning(LlmJsonUtil.text(rootNode, "contentPositioning"));
            record.setSellingPoints(LlmJsonUtil.json(objectMapper, rootNode, "sellingPoints"));
            record.setRiskPoints(LlmJsonUtil.json(objectMapper, rootNode,
                    rootNode.hasNonNull("riskPoints") ? "riskPoints" : "expressionRisks"));
            record.setTitleSuggestions(LlmJsonUtil.json(objectMapper, rootNode, "titleSuggestions"));
            // 真实 Agent 输出使用过这些简写；已有内容不能因字段名不同而静默丢失。
            record.setDescriptionSuggestion(LlmJsonUtil.text(rootNode,
                    rootNode.hasNonNull("descriptionSuggestion") ? "descriptionSuggestion" : "description"));
            record.setActionableRevisionPlan(LlmJsonUtil.json(objectMapper, rootNode, "actionableRevisionPlan"));
            record.setTagSuggestions(LlmJsonUtil.json(objectMapper, rootNode,
                    rootNode.hasNonNull("tagSuggestions") ? "tagSuggestions" : "tags"));
            record.setPartitionSuggestion(LlmJsonUtil.text(rootNode, "partitionSuggestion"));
            record.setMissingInfo(LlmJsonUtil.json(objectMapper, rootNode, "missingInfo"));
            record.setParseStatus("PARSED");
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            // LLM 输出格式异常时不做二次重试：保留原始文本，让调用方根据 RAW_ONLY 状态决定后续处理
            record.setParseStatus("RAW_ONLY");
        }
    }

    /** 从提示词模板服务中加载发布前优化的系统提示词 */
    private String buildSystemPrompt(String deviationReminder) {
        String basePrompt = promptService.get("pre_publish.system");
        if (!TextUtil.hasText(deviationReminder)) {
            return basePrompt;
        }
        return basePrompt + """


                【内部偏离提醒】
                下面内容来自独立审查，只指出上一版哪里偏离用户原话，不是用户新增的要求，也不是改写方案。
                请重新阅读用户材料后自行调整；不得把提醒扩写成新的目标、受众、立场或限制。
                %s
                """.formatted(deviationReminder.trim());
    }

    /**
     * 构建发布前优化的用户提示词（单次 LLM 调用路径）。
     * 将任务信息、素材内容、用户偏好设置、分析要求拼接为一个完整的 prompt，
     * 通过模板渲染确保格式一致。
     *
     * @param taskRecord 当前任务记录
     * @param materials  任务关联的素材列表
     * @param request    用户的分析要求
     * @return 完整的用户提示词字符串
     */
    private String buildUserPrompt(CreatorTaskRecord taskRecord,
                                   List<CreatorMaterialRecord> materials,
                                   PrePublishAnalyzeRequest request,
                                   String preferenceContext,
                                   List<PrePublishEvidenceRef> evidenceRefs) {
        String basePrompt = promptService.render("pre_publish.user", Map.of(
                "taskName", taskRecord.getTaskName(),
                "taskId", taskRecord.getTaskId(),
                "customGuidance", TextUtil.trimToDefault(request.customGuidance(), "未提供"),
                "preferenceMode", preferenceModeLabel(request.preferenceMode()),
                "preferenceContext", preferenceContext,
                "creatorPreference", TextUtil.trimToDefault(request.creatorPreference(), "未提供"),
                "titleStyle", TextUtil.trimToDefault(request.titleStyle(), "未提供"),
                "extraRequirement", TextUtil.trimToDefault(request.extraRequirement(), "未提供"),
                "materials", buildMaterialPrompt(materials),
                "strategyContext", buildStrategyPrompt(request.analysisStrategy())
        ));
        return basePrompt + "\n\n" + buildEvidencePromptInstruction(evidenceRefs);
    }

    /**
     * 构建 Agent 路径的任务提示词。
     *
     * <p>与单次 LLM 调用路径的 buildUserPrompt 的关键区别：
     * <ul>
     *   <li>不通过模板服务渲染（promptService.render），而是用 Java 字符串格式化，
     *       因为 Agent 路径的提示词内容更固定（固定 JSON schema 和任务目标），
     *       不需要 promptService 的模板管理能力。</li>
     *   <li>包含明确的 JSON schema 约定和 Agent 行为指令（"你的目标"段落），
     *       指导 Agent 在 ReAct 循环中按预期格式输出。</li>
     *   <li>指导 Agent 优先调用知识库工具检索同类型案例，但允许降级（工具不可用时
     *       不报错继续生成），保证 Agent 路径的鲁棒性。</li>
     * </ul>
     */
    private String buildAgentTaskPrompt(CreatorTaskRecord taskRecord,
                                        List<CreatorMaterialRecord> materials,
                                        PrePublishAnalyzeRequest request,
                                        String preferenceContext,
                                        List<PrePublishEvidenceRef> evidenceRefs) {
        return """
                你正在帮助 B 站 UP 主做发布前优化。

                任务信息：
                - taskId：%s
                - taskName：%s
                - videoType：%s
                - 用户补充创作指导：%s
                - 偏好使用方式：%s
                - 用户手动补充偏好：%s
                - 标题风格：%s
                - 额外要求：%s

                创作者历史偏好和当前视频类型语境：
                %s

                已收集的可引用证据：
                %s

                用户主动提供的任务材料：
                %s

                取证目标：
                - 对照用户原话核对主题、受众、限制与材料缺口，不替用户改目标。
                - 使用 creator_task_context 核对当前任务资料，按需用 knowledge_search 获取同类案例。
                - 逐步记录实际查到的来源和限制；工具失败必须如实说明。
                - 仅汇总依据与缺失，不生成发布方案或 JSON，不创建操作提议。
                - 不得编造 B 站算法、播放增长、竞品数据或不存在的证据编号。
                """.formatted(
                taskRecord.getTaskId(),
                taskRecord.getTaskName(),
                TextUtil.trimToDefault(taskRecord.getVideoType(), "未分类"),
                TextUtil.trimToDefault(request.customGuidance(), "未提供"),
                preferenceModeLabel(request.preferenceMode()),
                TextUtil.trimToDefault(request.creatorPreference(), "未提供"),
                TextUtil.trimToDefault(request.titleStyle(), "未提供"),
                TextUtil.trimToDefault(request.extraRequirement(), "未提供"),
                preferenceContext,
                formatEvidenceRefs(evidenceRefs),
                buildMaterialPrompt(materials)
        );
    }

    /**
     * 构建偏好上下文，根据偏好模式决定历史偏好的注入强度和范围。
     *
     * <p>三种模式的设计权衡：
     * <ul>
     *   <li><b>USE_HISTORY</b>（沿用历史偏好）：注入完整的创作者画像 + 历史偏好 + 视频类型语境库，
     *       AI 会尽量保持延续创作者的历史风格。</li>
     *   <li><b>IGNORE_HISTORY</b>（本期换风格）：不注入任何历史数据，AI 仅根据本期材料
     *       和用户手动要求进行分析。适用于创作者想尝试全新表达风格的场景。</li>
     *   <li><b>EXPERIMENT</b>（试验新方向）：注入历史数据，但标记"历史偏好仅用于避开明显不适配点，
     *       本期用户手动要求优先"。适用于创作者想小步迭代而非完全推翻的场景。</li>
     * </ul>
     *
     * <p>上下文拼接顺序：创作者画像 → 分析策略 → 历史偏好 → 视频类型语境库。
     * 画像放在最前面是因为它是最粗粒度的背景信息，类型语境库放在最后因为与本期视频类型直接相关。
     */
    private String buildPreferencePromptContext(CreatorTaskRecord taskRecord, PrePublishAnalyzeRequest request) {
        String preferenceMode = normalizePreferenceMode(request.preferenceMode());
        if (PREFERENCE_MODE_IGNORE_HISTORY.equals(preferenceMode)) {
            return "本次选择不使用历史创作者偏好和视频类型语境库，请只参考本期用户输入和任务材料。";
        }

        // 创作者画像：跨任务聚合的风格/语气/受众认知（方案一）
        String profileContext = creatorProfileService == null
                ? ""
                : creatorProfileService.buildProfilePromptContext(taskRecord.getUserId());

        // 分析策略：用户指定的分析切入角度（方案三）
        String strategyContext = buildStrategyPrompt(request.analysisStrategy());

        String promptContext = creatorPreferenceService.buildPromptContext(taskRecord.getUserId());
        String typeContext = creatorContextService.buildPromptContext(
                taskRecord.getUserId(),
                taskRecord.getVideoType(),
                "PRE_PUBLISH"
        );
        String mergedContext = (profileContext.isEmpty() ? "" : profileContext + "\n\n")
                + (strategyContext.isEmpty() ? "" : strategyContext + "\n\n")
                + promptContext + "\n\n当前视频类型语境库：\n" + typeContext;
        if (PREFERENCE_MODE_EXPERIMENT.equals(preferenceMode)) {
            return mergedContext + "\n本次选择试验新方向：历史偏好和语境库只用于避开明显不适配点，本期用户手动要求优先。";
        }
        return mergedContext;
    }

    /**
     * 根据分析策略名称构建注入到提示词中的策略指导文本。
     *
     * <p>为什么需要分析策略：不同视频类型（教程/Vlog/测评/评论）的评判标准截然不同——
     * 教程要判断知识点是否完整，Vlog 要判断情感起伏是否自然，用同一套标准评价所有类型
     * 会产生不准确甚至误导的建议。
     *
     * <p>策略文本控制在 {@link #STRATEGY_PROMPT_MAX_LENGTH} 字以内，通过
     * {@link TextUtil#abbreviateWithSuffix} 做截断。策略描述包含两个部分：
     * "请侧重以下维度"（告诉 AI 关注什么）和"不要过度关注"（告诉 AI 忽略什么），
     * 后者和前者同样重要——防止 AI 用教程的评判标准去评价 Vlog 的情感表达。
     *
     * @param strategyName 策略标识字符串，对应 {@link AnalysisStrategy} 枚举值
     * @return 策略指导文本；GENERAL 或未知策略返回空串（通用策略不需要额外注入）
     */
    private String buildStrategyPrompt(String strategyName) {
        AnalysisStrategy strategy = AnalysisStrategy.fromString(strategyName);
        if (strategy == AnalysisStrategy.GENERAL) {
            return ""; // 通用策略不需要额外注入
        }
        String hint = switch (strategy) {
            case TUTORIAL -> """
                    分析策略：教程向分析
                    请侧重以下维度：
                    1. 知识点是否完整且逻辑递进，观众能否跟着学会
                    2. 标题应引导用户明确能学到什么，突出技能获得感
                    3. 标签应覆盖技能关键词，方便用户搜索到教程
                    4. 是否缺少必要的前置知识说明
                    不要过度关注情感表达和叙事节奏，教程观众的首要诉求是"学会"。""";
            case VLOG -> """
                    分析策略：Vlog向分析
                    请侧重以下维度：
                    1. 是否有清晰的情感起伏线和高潮点
                    2. 标题应引发共鸣而非信息罗列，突出情感钩子
                    3. 人物弧光和场景转换是否自然流畅
                    4. 是否有能让观众共情的个人视角
                    不要过度关注知识点覆盖度和信息密度。""";
            case REVIEW -> """
                    分析策略：测评向分析
                    请侧重以下维度：
                    1. 对比框架是否清晰，优劣是否客观有依据
                    2. 标题应突出对比结论或核心差异点
                    3. 购买建议是否具体可执行，而非泛泛"按需选择"
                    4. 是否遗漏了目标用户最关心的对比维度
                    不要过度关注情感叙事，测评观众要的是决策依据。""";
            case COMMENTARY -> """
                    分析策略：评论向分析
                    请侧重以下维度：
                    1. 观点是否独特且有论据支撑，而非人云亦云
                    2. 标题应突出核心观点和讨论价值
                    3. 论据链条是否完整，逻辑是否有漏洞
                    4. 是否预判了可能的反对意见并做了回应
                    不要过度关注信息罗列，评论观众要的是思考深度。""";
            default -> "";
        };
        return TextUtil.abbreviateWithSuffix(hint, STRATEGY_PROMPT_MAX_LENGTH, "");
    }

    /**
     * 标准化偏好模式值：空串/null 默认回退 USE_HISTORY（向后兼容——未传默认沿用历史），
     * 非空做 trim 去首尾空格。
     */
    private String normalizePreferenceMode(String preferenceMode) {
        if (TextUtil.isBlank(preferenceMode)) {
            return PREFERENCE_MODE_USE_HISTORY;
        }
        return preferenceMode.trim();
    }

    /** 将偏好模式枚举值转换为面向用户的中文说明文本 */
    private String preferenceModeLabel(String preferenceMode) {
        String normalized = normalizePreferenceMode(preferenceMode);
        if (PREFERENCE_MODE_IGNORE_HISTORY.equals(normalized)) {
            return "本期换风格，不使用历史偏好";
        }
        if (PREFERENCE_MODE_EXPERIMENT.equals(normalized)) {
            return "试验新方向，历史偏好仅作避坑参考";
        }
        return "沿用历史偏好";
    }

    /**
     * 将素材列表格式化为提示词片段。
     *
     * <p>对文稿和字幕使用三明治截断（保留开头+中间抽样+结尾），因为这两种素材通常很长，
     * 直接全文送入 LLM 会撑爆上下文窗口。三明治截断通过保留首尾保留"钩子信息"（开头）
     * 和"总结信息"（结尾），中间抽样保持对主体内容结构的感知。
     *
     * <p>对标题草稿和简介草稿使用简单截断（abbreviateWithSuffix），因为这两种素材通常较短。
     */
    private String buildMaterialPrompt(List<CreatorMaterialRecord> materials) {
        StringBuilder builder = new StringBuilder();
        for (CreatorMaterialRecord material : materials) {
            builder.append("\n【")
                    .append(toChineseMaterialName(material.getMaterialType()))
                    .append("】\n");

            // 文稿和字幕通常很长，用三明治截断保留开头钩子和结尾总结，避免 AI 丢失关键语境
            String materialType = material.getMaterialType();
            if (CreatorMaterialType.MANUSCRIPT.name().equals(materialType)
                    || CreatorMaterialType.SUBTITLE.name().equals(materialType)) {
                builder.append(TextUtil.abbreviateSandwich(
                        material.getContent(),
                        SANDWICH_HEAD_CHARS,
                        SANDWICH_TAIL_CHARS,
                        SANDWICH_MIDDLE_CHARS,
                        "中间段落已抽样保留关键信息"
                ));
            } else {
                // 标题草稿和简介草稿通常较短，直接用简单截断
                builder.append(TextUtil.abbreviateWithSuffix(
                        material.getContent(),
                        MATERIAL_MAX_LENGTH,
                        "\n[内容过长，已截断用于本次分析]"
                ));
            }
            builder.append("\n");
        }
        return builder.toString();
    }

    /** 将素材类型枚举名转换为中文展示名称，未匹配到的类型原样返回（兼容未来新增类型） */
    private String toChineseMaterialName(String materialType) {
        if (CreatorMaterialType.TITLE_DRAFT.name().equals(materialType)) {
            return "标题草稿";
        }
        if (CreatorMaterialType.DESCRIPTION_DRAFT.name().equals(materialType)) {
            return "简介草稿";
        }
        if (CreatorMaterialType.MANUSCRIPT.name().equals(materialType)) {
            return "文稿";
        }
        if (CreatorMaterialType.SUBTITLE.name().equals(materialType)) {
            return "字幕";
        }
        return materialType;
    }

    /** 将数据库记录转为前端响应对象 */
    private CreatorSuggestionResponse toResponse(CreatorSuggestionRecord record) {
        if (TextUtil.hasText(record.getRawOutput()) && (record.getDescriptionSuggestion() == null
                || record.getTagSuggestions() == null || record.getAudienceHook() == null
                || record.getRiskPoints() == null)) {
            // 只从这份已保存的原始结果补缺，不重跑模型，也不覆盖已有字段或回写历史数据。
            CreatorSuggestionRecord recovered = new CreatorSuggestionRecord();
            fillParsedFields(recovered, record.getRawOutput());
            if (record.getDescriptionSuggestion() == null) record.setDescriptionSuggestion(recovered.getDescriptionSuggestion());
            if (record.getTagSuggestions() == null) record.setTagSuggestions(recovered.getTagSuggestions());
            if (record.getAudienceHook() == null) record.setAudienceHook(recovered.getAudienceHook());
            if (record.getRiskPoints() == null) record.setRiskPoints(recovered.getRiskPoints());
        }
        return new CreatorSuggestionResponse(
                record.getId(),
                record.getSuggestionId(),
                record.getTaskId(),
                record.getContentSummary(),
                record.getCreatorDilemma(),
                record.getAudienceProfile(),
                record.getAudienceHook(),
                record.getContentPositioning(),
                record.getSellingPoints(),
                record.getRiskPoints(),
                record.getTitleSuggestions(),
                record.getDescriptionSuggestion(),
                record.getActionableRevisionPlan(),
                record.getTagSuggestions(),
                record.getPartitionSuggestion(),
                record.getEvidenceRefs(),
                record.getMissingInfo(),
                record.getGenerationMode(),
                record.getQualityStatus(),
                record.getAuditReport(),
                record.getRawOutput(),
                record.getParseStatus(),
                record.getCreateTime(),
                record.getUpdateTime()
        );
    }
}
