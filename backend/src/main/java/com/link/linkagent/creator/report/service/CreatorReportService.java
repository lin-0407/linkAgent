package com.link.linkagent.creator.report.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.link.linkagent.creator.bilibili.service.CreatorPublishedVideoContextService;
import com.link.linkagent.assistant.CreatorBusinessAgentService;
import org.springframework.beans.factory.annotation.Autowired;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.link.linkagent.creator.competitor.mapper.CreatorCompetitorMapper;
import com.link.linkagent.creator.competitor.model.CreatorCompetitorReportRecord;
import com.link.linkagent.creator.feedback.mapper.CreatorFeedbackMapper;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackMetricRecord;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackReportRecord;
import com.link.linkagent.creator.feedback.service.CreatorFeedbackAnalysisSources;
import com.link.linkagent.creator.media.workflow.CreatorMediaWorkflowGateService;
import com.link.linkagent.creator.preference.service.CreatorPreferenceService;
import com.link.linkagent.creator.report.mapper.CreatorReportMapper;
import com.link.linkagent.creator.report.model.CreatorReportAnalyzeRequest;
import com.link.linkagent.creator.report.model.CreatorReportAnalysisOutput;
import com.link.linkagent.creator.report.model.CreatorReportRecord;
import com.link.linkagent.creator.report.model.CreatorReportResponse;
import com.link.linkagent.creator.report.model.CreatorReportHistoryPage;
import com.link.linkagent.creator.task.mapper.CreatorTaskMapper;
import com.link.linkagent.creator.task.model.CreatorTaskRecord;
import com.link.linkagent.creator.task.model.CreatorTaskStatus;
import com.link.linkagent.creator.task.model.CreatorTaskSummaryRecord;
import com.link.linkagent.llm.LLMService;
import com.link.linkagent.llm.usage.LlmUsageContext;
import com.link.linkagent.prompt.service.PromptService;
import com.link.linkagent.common.util.TextUtil;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 创作复盘报告服务 —— 创作者工作流终段：聚合发布后视频指标、观众反馈分析和竞品对比结果，
 * 调用 LLM 生成一份结构化的发布后创作复盘报告。
 *
 * <h3>架构定位</h3>
 * 位于创作者工作流管道的最末端（实际发布 → 反馈分析/竞品分析 → 复盘报告）。该服务
 * 聚合已落库的发布后数据，并从当前任务的反馈明细中提供可核对的原文。
 *
 * <h3>核心设计决策</h3>
 * <ol>
 *   <li><b>发布后依赖校验</b>：analyze 方法只强制要求反馈分析完成，竞品分析可选；视频指标
 *       允许缺失，因为手动反馈不一定包含播放、点赞等公开指标。</li>
 *   <li><b>跨期趋势对比</b>：复盘报告不仅看当期表现，还会拉取同一创作者近期已完成
 *       复盘的历史报告，让 LLM 识别"反复出现的问题"和"持续进步的方向"，输出比单期
 *       复盘更有深度。</li>
 *   <li><b>结构完整性校验</b>：通过 LLMService 的结构化输出能力生成强类型结果；
 *       JSON 缺少必填字段时由 DTO 构造校验触发模型重试，避免继续落库空报告。</li>
 *   <li><b>创作者偏好沉淀</b>：复盘完成后自动将 LLM 识别出的创作者偏好洞察写入偏好表，
 *       供后续发布前优化复用，形成"优化→发布→复盘→偏好沉淀→优化"的闭环。</li>
 * </ol>
 *
 * @see CreatorPreferenceService 复盘完成后将偏好洞察写入该服务
 */
@Service
public class CreatorReportService {

    /** 单个段落（如摘要、总判断等）在提示词中的最大长度，防止某一段落过长挤压其他段落的 token 预算 */
    private static final int SECTION_MAX_LENGTH = 8000;

    /** 跨期对比拉取的历史报告数量上限。3 期足够看趋势，更多则 Token 成本过高且边际信息增益低 */
    private static final int CROSS_PERIOD_LIMIT = 3;

    /** 跨期对比中每期报告的单个段落最大长度，比 SECTION_MAX_LENGTH 更紧以控制上下文总量 */
    private static final int CROSS_PERIOD_SECTION_MAX_LENGTH = 3000;

    // 旧数据库和自定义模板仍可能显示管理信息，运行时补充约束，避免误当成视频内容。
    private static final String CONTENT_EVIDENCE_BOUNDARY = """
            任务名称（包括历史任务名称）仅是工作台管理标识，不是正式视频标题、简介、主题或内容证据，不得据此推断视频讲了什么。
            contentSummary 只概括发布后资料支持的内容发现；具体视频内容无法获知时直接说明，不得写成“复盘名称所示”的主题。
            titleDescriptionReview 只能评价发布后资料明确提供的正式标题、简介、标签和分区；缺少原文时明确无法评价，不得用任务名称代替。
            反馈或竞品报告中的改进建议不代表当前视频已经采用的标题、简介或内容，不能把建议改写成已发布事实。
            无法从发布后资料中的明确反馈确认具体题材时，nextActionSuggestions 不得沿用上游或历史报告中缺乏样本依据的具体选题方向，只提出收集具体证据或内容中性的行动。
            “推测”或“低置信度”不能补足完全缺失的题材证据；泛化玩梗不等于视频主题或创作者定位。
            """;

    // 只约束生成格式，不对正文做全局解码，避免破坏评论、代码和路径中的合法反斜杠。
    private static final String TEXT_SERIALIZATION_BOUNDARY = """
            JSON 或结果函数参数只序列化一次：每个字符串字段的内容是读者实际阅读的正文，不是预先 JSON 编码后的字符串。
            自然语言引述优先使用中文引号“”，不要在正文里保留仅用于 JSON 序列化的反斜杠；输出应在正常 JSON 解析后直接可读。
            代码、正则表达式、文件路径及引用原文中的合法反斜杠必须保持不变；不要对这些内容全局去转义或改写。
            """;

    /** 任务 CRUD 的 DAO 层 */
    private final CreatorTaskMapper creatorTaskMapper;
    /** 观众反馈分析报告的 DAO */
    private final CreatorFeedbackMapper creatorFeedbackMapper;
    /** 竞品对比报告的 DAO */
    private final CreatorCompetitorMapper creatorCompetitorMapper;
    /** 复盘报告自身的 DAO */
    private final CreatorReportMapper creatorReportMapper;
    /** 创作者偏好服务，用于在复盘完成后沉淀 LLM 识别出的偏好洞察 */
    private final CreatorPreferenceService creatorPreferenceService;
    /** LLM 调用入口 */
    private final LLMService llmService;
    /** JSON 处理器，用于序列化报告字段并支持 Markdown 导出 */
    private final ObjectMapper objectMapper;
    /** 提示词模板服务，管理系统提示词和用户提示词模板 */
    private final PromptService promptService;
    /** 发布后流程门禁，避免存量前置数据绕过成片试映重新生成复盘报告。 */
    private final CreatorMediaWorkflowGateService mediaWorkflowGateService;
    /** 事务模板：复盘模型调用在事务外，落库单独走短事务 */
    private final TransactionTemplate transactionTemplate;
    /** 只读已核验 BV 的正式公开资料，入口与保存前复核使用同一快照读法。 */
    private final CreatorPublishedVideoContextService publishedVideoContextService;
    private CreatorBusinessAgentService businessAgent;

    @Autowired
    public void setBusinessAgent(CreatorBusinessAgentService businessAgent) {
        this.businessAgent=businessAgent;
    }
    public CreatorReportService(CreatorTaskMapper creatorTaskMapper,
                                CreatorFeedbackMapper creatorFeedbackMapper,
                                CreatorCompetitorMapper creatorCompetitorMapper,
                                CreatorReportMapper creatorReportMapper,
                                CreatorPreferenceService creatorPreferenceService,
                                LLMService llmService,
                                ObjectMapper objectMapper,
                                PromptService promptService,
                                CreatorMediaWorkflowGateService mediaWorkflowGateService,
                                TransactionTemplate transactionTemplate,
                                    CreatorPublishedVideoContextService publishedVideoContextService) {
        this.creatorTaskMapper = creatorTaskMapper;
        this.creatorFeedbackMapper = creatorFeedbackMapper;
        this.creatorCompetitorMapper = creatorCompetitorMapper;
        this.creatorReportMapper = creatorReportMapper;
        this.creatorPreferenceService = creatorPreferenceService;
        this.llmService = llmService;
        this.objectMapper = objectMapper;
        this.promptService = promptService;
        this.mediaWorkflowGateService = mediaWorkflowGateService;
        this.transactionTemplate = transactionTemplate;
        this.publishedVideoContextService = publishedVideoContextService;
    }

    /**
     * 执行完整的创作复盘分析，聚合发布后视频指标、反馈分析和竞品对比结果，调用 LLM 生成结构化复盘报告。
     *
     * <p>执行流程：
     * <ol>
     *   <li>校验任务存在性</li>
     *   <li>校验反馈分析已完成，按需读取完整竞品分析</li>
     *   <li>读取反馈导入时保存的视频公开指标；指标缺失时明确标记，不阻止复盘</li>
     *   <li>构建跨期对比上下文（创作者历史报告摘要）</li>
     *   <li>调用 LLM 生成并校验结构化复盘报告</li>
     *   <li>将强类型输出映射为现有数据库字段，upsert 入库</li>
     *   <li>将 LLM 识别出的创作者偏好洞察沉淀到偏好表</li>
     *   <li>将任务状态推进到 ANALYZED</li>
     * </ol>
     *
     * <p>反馈报告必须完整，竞品报告可选；
     * 发布方案、制作蓝图和任务原始素材属于发布前决策，不作为复盘依据。
     *
     * <p>
     * <b>事务边界</b>：读取与模型调用都在事务外，落库放在新短事务里，写之前重跑入口校验并复核输入。
     * 复盘读的是反馈和竞品两份已落库结论，推理期间它们可能被重新生成或被失效，旧结论不能盖上去。
     *
     * @param taskId  创作任务 ID
     * @param request 用户对复盘分析的自定义要求（聚焦方向、补充说明等）
     * @return 结构化的复盘报告
     * @throws ResponseStatusException 发布后分析结果不存在时抛 BAD_REQUEST，阶段或结果不完整时抛 CONFLICT
     */
    public CreatorReportResponse analyze(String taskId, CreatorReportAnalyzeRequest request) {
        return analyze(taskId, request, null, ignored -> {});
    }

    public String currentAnalysisSource(String taskId) {
        String id = getTaskReadyForReport(taskId).getTaskId();
        return analysisSource(requireParsedFeedbackReport(id), findParsedCompetitorReport(id),
                creatorFeedbackMapper.findMetricByTaskId(id).orElse(null));
    }

    public CreatorReportResponse analyze(String taskId, CreatorReportAnalyzeRequest request,
                                         String expectedSource, Consumer<String> onSaved) {
        CreatorTaskRecord taskRecord = getTaskReadyForReport(taskId);
        // 复盘只校验发布后分析结果，已有成片任务无需补造发布方案或制作蓝图。
        CreatorFeedbackReportRecord feedbackReportRecord = requireParsedFeedbackReport(taskRecord.getTaskId());
        CreatorCompetitorReportRecord competitorReportRecord = findParsedCompetitorReport(taskRecord.getTaskId());
        CreatorFeedbackMetricRecord videoMetricRecord = creatorFeedbackMapper
                .findMetricByTaskId(taskRecord.getTaskId())
                .orElse(null);
        String source = analysisSource(feedbackReportRecord, competitorReportRecord, videoMetricRecord);
        if (expectedSource != null && !expectedSource.equals(source)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "复盘所用的反馈或竞品资料已更新，请重新生成");
        }

        // 拉取同一创作者最近几期复盘报告摘要，供 LLM 识别"反复出现的问题"和"持续进步的方向"
        String crossPeriodContext = buildCrossPeriodContext(taskRecord);
        var sources = readFeedbackSources(taskRecord.getTaskId());
        String reportPrompt = buildUserPrompt(taskRecord, videoMetricRecord, feedbackReportRecord,
                competitorReportRecord, crossPeriodContext, request) + "\n\n" + sources.prompt(objectMapper);

        CreatorReportAnalysisOutput analysisOutput;
        // 用 try-with-resources 打开用量上下文，确保 LLM 调用被 Langfuse 正确追踪
        try (LlmUsageContext.UsageScope ignored = LlmUsageContext.open(taskRecord.getTaskId(), "创作复盘报告")) {
            // 分工分析不改变保存前复核的原始提示词；各 Worker 的观点必须重新对照发布后事实。
            String analysisContext=businessAgent==null ? "" : businessAgent.review(taskRecord.getTaskId(),reportPrompt);
            analysisOutput = llmService.chatStructured(
                    buildSystemPrompt(),
                    reportPrompt+analysisContext,
                    CreatorReportAnalysisOutput.class
            );
        }
        return transactionTemplate.execute(status ->
                persistReportAnalysis(taskRecord.getTaskId(), request, source, reportPrompt, sources, analysisOutput, onSaved));
    }

    /**
     * 在新短事务里保存复盘报告，保存前重跑入口校验并用同一套读法重算提示词。
     * <p>
     * 上游反馈或竞品报告在推理期间被重新生成、被失效（重新分析反馈会让下游结论失效），
     * 重算出来的提示词就不一样，这次复盘结果直接丢弃。
     */
    private CreatorReportResponse persistReportAnalysis(String taskId,
                                                        CreatorReportAnalyzeRequest request,
                                                        String generatedSource,
                                                        String generatedPrompt,
                                                        CreatorFeedbackAnalysisSources generatedSources,
                                                        CreatorReportAnalysisOutput analysisOutput,
                                                        Consumer<String> onSaved) {
        creatorTaskMapper.lockTaskForDeletion(taskId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "创作任务不存在"));
        CreatorTaskRecord taskRecord = getTaskReadyForReport(taskId);
        CreatorFeedbackReportRecord feedbackReportRecord = requireParsedFeedbackReport(taskRecord.getTaskId());
        CreatorCompetitorReportRecord competitorReportRecord = findParsedCompetitorReport(taskRecord.getTaskId());
        CreatorFeedbackMetricRecord videoMetricRecord = creatorFeedbackMapper
                .findMetricByTaskId(taskRecord.getTaskId())
                .orElse(null);
        String crossPeriodContext = buildCrossPeriodContext(taskRecord);
        var sources = readFeedbackSources(taskId);
        String currentPrompt = buildUserPrompt(taskRecord, videoMetricRecord, feedbackReportRecord,
                competitorReportRecord, crossPeriodContext, request) + "\n\n" + sources.prompt(objectMapper);
        if (!generatedSource.equals(analysisSource(feedbackReportRecord, competitorReportRecord, videoMetricRecord))
                || !generatedSources.equals(sources) || !generatedPrompt.equals(currentPrompt)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "发布资料、反馈或竞品分析结果在复盘期间发生变化，本次复盘结果已丢弃，请重新生成");
        }

        // 不让模型在未提供竞品时写入虚构的相对优势和短板。
        if (competitorReportRecord == null) {
            analysisOutput = new CreatorReportAnalysisOutput(
                    analysisOutput.contentSummary(), analysisOutput.coreSellingPoints(),
                    analysisOutput.titleDescriptionReview(), analysisOutput.audienceFeedbackSummary(),
                    new CreatorReportAnalysisOutput.CompetitorComparison(
                            "未提供竞品分析，本次仅复盘自身视频与观众反馈。",
                            List.of("未提供竞品对比数据，无法判断相对优势。"),
                            List.of("未提供竞品对比数据，无法判断相对短板。"),
                            "补充竞品分析后可重新生成复盘。"),
                    analysisOutput.controversyAndMisunderstanding(), analysisOutput.nextActionSuggestions(),
                    analysisOutput.creatorPreferenceInsight(), analysisOutput.overallConclusion());
        }
        // 首次升级后重新生成时，把仍可读取的旧最新报告补存一次；旧输入来源不可恢复，留空。
        creatorReportMapper.findByTaskId(taskId).filter(old -> "PARSED".equals(old.getParseStatus()))
                .ifPresent(old -> creatorReportMapper.insertHistory(old.getReportId(), taskId,
                        null, null, writeJson(toResponse(old))));
        CreatorReportRecord reportRecord = buildReportRecord(taskRecord.getTaskId(), analysisOutput, sources);
        creatorReportMapper.upsert(reportRecord);
        // 复盘完成后，将 LLM 识别出的创作者偏好洞察沉淀到偏好表，供后续发布前优化复用
        creatorPreferenceService.saveFromReport(taskRecord, reportRecord);
        creatorTaskMapper.updateTaskStatus(taskRecord.getTaskId(), CreatorTaskStatus.ANALYZED.name());
        CreatorReportResponse response = getReport(taskRecord.getTaskId());
        creatorReportMapper.insertHistory(response.reportId(), taskId, feedbackReportRecord.getReportId(),
                competitorReportRecord == null ? null : competitorReportRecord.getReportId(), writeJson(response));
        onSaved.accept(response.reportId());
        return response;
    }

    private String analysisSource(CreatorFeedbackReportRecord feedback, CreatorCompetitorReportRecord competitor,
                                  CreatorFeedbackMetricRecord metrics) {
        return String.join("|", Objects.toString(feedback.getReportId(), ""),
                competitor == null ? "" : Objects.toString(competitor.getReportId(), ""),
                metrics == null ? "" : Objects.toString(metrics.getMetricId(), ""));
    }

    /**
     * 根据任务 ID 查询已生成的复盘报告。
     *
     * @param taskId 创作任务 ID
     * @return 结构化的复盘报告
     */
    public CreatorReportResponse getReport(String taskId) {
        getTaskRecord(taskId);
        return toResponse(getReportRecord(taskId));
    }

    /**
     * 将复盘报告导出为 Markdown 文本，用于创作者下载/分享/存档。
     *
     * <p>若读取到历史 RAW_ONLY 报告，Markdown 中会额外附加原始输出段，
     * 保留旧数据的排障线索；新报告只有结构校验成功后才会落库。
     *
     * @param taskId 创作任务 ID
     * @return Markdown 格式的复盘报告全文
     */
    public String exportMarkdown(String taskId) {
        CreatorTaskRecord taskRecord = getTaskRecord(taskId);
        CreatorReportRecord reportRecord = getReportRecord(taskRecord.getTaskId());
        return buildMarkdownReport(taskRecord, reportRecord);
    }

    /** 按任务 ID 查任务记录，不存在抛 404 */
    private CreatorTaskRecord getTaskRecord(String taskId) {
        return creatorTaskMapper.findTaskByTaskId(taskId.trim())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "创作任务不存在"));
    }

    /**
     * 复盘生成会调用模型并覆盖报告、偏好和任务状态，因此不能把它当作历史结果查询绕过试映。
     */
    private CreatorTaskRecord getTaskReadyForReport(String taskId) {
        mediaWorkflowGateService.ensureMediaEnabled("创作复盘");
        CreatorTaskRecord taskRecord = getTaskRecord(taskId);
        mediaWorkflowGateService.ensureReadyForPostPublish(
                taskRecord.getTaskId(),
                taskRecord.getUserId(),
                "创作复盘"
        );
        String status = taskRecord.getStatus();
        if (!CreatorTaskStatus.FEEDBACK_ANALYZED.name().equals(status)
                && !CreatorTaskStatus.COMPETITOR_ANALYZED.name().equals(status)
                && !CreatorTaskStatus.ANALYZED.name().equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先完成评论弹幕分析，再生成总体复盘");
        }
        return taskRecord;
    }

    private CreatorFeedbackReportRecord requireParsedFeedbackReport(String taskId) {
        CreatorFeedbackReportRecord record = creatorFeedbackMapper.findReportByTaskId(taskId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请先完成评论弹幕分析"));
        if (!"PARSED".equals(record.getParseStatus())) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "当前反馈分析报告不完整，请重新完成评论弹幕分析"
            );
        }
        return record;
    }

    /** 竞品是可选材料，存量未完整解析的结果也不作为复盘依据。 */
    private CreatorCompetitorReportRecord findParsedCompetitorReport(String taskId) {
        return creatorCompetitorMapper.findReportByTaskId(taskId)
                .filter(record -> "PARSED".equals(record.getParseStatus())).orElse(null);
    }

    public CreatorReportHistoryPage listHistory(String taskId, int page, int size) {
        String normalizedTaskId = getTaskRecord(taskId).getTaskId();
        return new CreatorReportHistoryPage(
                creatorReportMapper.listHistory(normalizedTaskId, size, (page - 1) * size),
                creatorReportMapper.countHistory(normalizedTaskId), page, size);
    }

    /** 历史只读查询不重跑媒体门禁，并且必须同时匹配任务，防止读到另一任务的快照。 */
    public CreatorReportResponse getHistory(String taskId, String historyId) {
        String normalizedTaskId = getTaskRecord(taskId).getTaskId();
        String snapshot = creatorReportMapper.findHistorySnapshot(normalizedTaskId, historyId.trim())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "复盘历史不存在"));
        try {
            return objectMapper.readValue(snapshot, CreatorReportResponse.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("复盘历史快照读取失败", exception);
        }
    }

    /** 按任务 ID 查复盘报告记录，不存在抛 404 */
    private CreatorReportRecord getReportRecord(String taskId) {
        return creatorReportMapper.findByTaskId(taskId.trim())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "创作复盘报告不存在"));
    }

    /** 将已完成字段校验的模型输出映射到现有报告表。 */
    private CreatorReportRecord buildReportRecord(String taskId, CreatorReportAnalysisOutput analysisOutput,
                                                  CreatorFeedbackAnalysisSources sources) {
        CreatorReportRecord record = new CreatorReportRecord();
        record.setReportId(UUID.randomUUID().toString());
        record.setTaskId(taskId);
        record.setContentSummary(analysisOutput.contentSummary());
        record.setCoreSellingPoints(writeJson(analysisOutput.coreSellingPoints()));
        record.setTitleDescriptionReview(writeJson(analysisOutput.titleDescriptionReview()));
        record.setAudienceFeedbackSummary(analysisOutput.audienceFeedbackSummary());
        record.setCompetitorComparison(writeJson(analysisOutput.competitorComparison()));
        record.setControversyAndMisunderstanding(writeJson(analysisOutput.controversyAndMisunderstanding()));
        Set<String> cited = new LinkedHashSet<>();
        record.setNextActionSuggestions(writeJson(sources.resolveActions(analysisOutput.nextActionSuggestions(),
                CreatorReportAnalysisOutput.NextActionSuggestion::evidenceRefs, objectMapper, cited)));
        if (!cited.isEmpty()) record.setEvidenceSources(writeJson(sources.citedQuotes(cited)));
        record.setCreatorPreferenceInsight(writeJson(analysisOutput.creatorPreferenceInsight()));
        record.setOverallConclusion(analysisOutput.overallConclusion());
        record.setRawOutput(writeJson(analysisOutput));
        record.setParseStatus("PARSED");
        return record;
    }

    /** 将结构化模型对象或列表序列化为数据库现有 JSON 字段。 */
    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("结构化复盘报告序列化失败", exception);
        }
    }

    /**
     * 构建跨期对比上下文，让 LLM 在复盘本期时能看到创作者的历史表现趋势。
     *
     * <p>为什么需要跨期对比：单期复盘只能看到"这一期做了什么"，无法回答"创作者是
     * 在进步还是退步""哪些老问题反复出现"。跨期对比提供了时间维度的参照系，
     * 让 LLM 的分析从"静态点评"升级为"动态趋势洞察"。
     *
     * <p>实现细节：
     * <ul>
     *   <li>拉取同一创作者最近的 N 期任务（多拉一些以留冗余），从中过滤掉当前任务和
     *       未完成复盘的任务，取前 {@link #CROSS_PERIOD_LIMIT} 期。</li>
     *   <li>每期只取"总判断、核心卖点、观众反馈、下一步建议"四个最高信息量的字段，
     *       而非全文，避免上下文膨胀。</li>
     *   <li>单期报告读取失败不中断整体流程（静默跳过），因为没有历史趋势只是少了维度，
     *       不应阻止本期复盘生成。</li>
     *   <li>最终拼接后的文本通过 {@link TextUtil#abbreviateWithSuffix} 做总长度截断，
     *       上限为 {@link #CROSS_PERIOD_SECTION_MAX_LENGTH} * 2。</li>
     * </ul>
     *
     * @param currentTask 当前任务记录，用于过滤掉自身
     * @return 跨期对比提示词上下文；若为第一期则返回无历史记录提示
     */
    private String buildCrossPeriodContext(CreatorTaskRecord currentTask) {
        String userId = TextUtil.trimToDefault(currentTask.getUserId(), "default");
        // 多拉 10 条做冗余，因为过滤掉当前任务和未完成复盘后可能不足 CROSS_PERIOD_LIMIT 条
        List<CreatorTaskSummaryRecord> recentTasks = creatorTaskMapper.listTasksByUser(userId, CROSS_PERIOD_LIMIT + 10);
        // 过滤掉当前任务和未完成复盘的任务，只取已完成复盘的
        List<CreatorTaskSummaryRecord> completedTasks = recentTasks.stream()
                .filter(task -> !task.getTaskId().equals(currentTask.getTaskId()))
                .filter(task -> CreatorTaskStatus.ANALYZED.name().equals(task.getStatus()))
                .limit(CROSS_PERIOD_LIMIT)
                .toList();

        if (completedTasks.isEmpty()) {
            return "暂无历史复盘记录可供对比（这是该创作者的第一期复盘）。";
        }

        StringBuilder builder = new StringBuilder();
        builder.append("以下是该创作者最近 ").append(completedTasks.size()).append(" 期已完成复盘的视频摘要：\n\n");
        for (int i = 0; i < completedTasks.size(); i++) {
            CreatorTaskSummaryRecord task = completedTasks.get(i);
            try {
                CreatorReportRecord report = creatorReportMapper.findByTaskId(task.getTaskId()).orElse(null);
                // 只取 PARSED 状态的报告：RAW_ONLY 说明 LLM 输出不可靠，跳过
                if (report != null && "PARSED".equals(report.getParseStatus())) {
                    builder.append("--- 第").append(i + 1).append("期任务ID：")
                            .append(task.getTaskId())
                            .append(" ---\n");
                    // 只取四个最有信息量的维度做跨期对比，每个维度都做长度截断防膨胀
                    builder.append("总判断：")
                            .append(limitSection(TextUtil.trimToDefault(report.getOverallConclusion(), "无"), CROSS_PERIOD_SECTION_MAX_LENGTH))
                            .append("\n");
                    builder.append("核心卖点：")
                            .append(limitSection(TextUtil.trimToDefault(report.getCoreSellingPoints(), "无"), CROSS_PERIOD_SECTION_MAX_LENGTH))
                            .append("\n");
                    builder.append("观众反馈：")
                            .append(limitSection(TextUtil.trimToDefault(report.getAudienceFeedbackSummary(), "无"), CROSS_PERIOD_SECTION_MAX_LENGTH))
                            .append("\n");
                    builder.append("下一步建议：")
                            .append(limitSection(TextUtil.trimToDefault(report.getNextActionSuggestions(), "无"), CROSS_PERIOD_SECTION_MAX_LENGTH))
                            .append("\n\n");
                }
            } catch (Exception ignored) {
                // 单期报告读取失败不影响整体流程：跨期对比是锦上添花，不是必备
            }
        }

        // 引导 LLM 从三个维度做跨期分析：进步/退步、反复问题、方向优化
        builder.append("请基于以上历史趋势，在本期复盘中分析：\n");
        builder.append("1. 本期相比前几期是否有明显进步或退步。\n");
        builder.append("2. 哪些问题在多期中反复出现（说明需要重点改进）。\n");
        builder.append("3. 创作者的内容方向是否在持续优化。\n");

        // 最终做总长度截断：2 倍 CROSS_PERIOD_SECTION_MAX_LENGTH 作为跨期上下文的上限
        // 这样即使有多期报告，总 token 消耗也是可控的
        return TextUtil.abbreviateWithSuffix(
                builder.toString().trim(),
                CROSS_PERIOD_SECTION_MAX_LENGTH * 2,
                "\n[跨期对比内容过长，已截断]"
        );
    }

    /** 从提示词模板服务中加载复盘报告的系统提示词 */
    private String buildSystemPrompt() {
        return promptService.get("report.system")
                + "\n竞品分析是可选材料。未提供时，competitorComparison 所有文本明确标记未提供竞品，"
                + "ownAdvantages 和 ownDisadvantages 各填写一条无法判断的说明，不得编造对比；其余部分正常复盘自身视频。"
                + "\n" + CONTENT_EVIDENCE_BOUNDARY
                + "\n" + TEXT_SERIALIZATION_BOUNDARY;
    }

    /**
     * 构建复盘报告的用户提示词，将发布后视频指标、反馈分析、竞品分析、跨期对比和用户要求
     * 拼接为一个完整的 prompt，通过模板渲染确保格式一致。
     *
     * @param taskRecord          当前任务记录
     * @param videoMetricRecord   反馈导入时保存的发布后视频指标，可能为空
     * @param feedbackReportRecord 观众反馈分析报告
     * @param competitorReportRecord 竞品对比报告
     * @param crossPeriodContext  跨期对比上下文
     * @param request             用户自定义复盘要求
     * @return 完整的用户提示词字符串
     */
    private String buildUserPrompt(CreatorTaskRecord taskRecord,
                                   CreatorFeedbackMetricRecord videoMetricRecord,
                                   CreatorFeedbackReportRecord feedbackReportRecord,
                                   CreatorCompetitorReportRecord competitorReportRecord,
                                   String crossPeriodContext,
                                   CreatorReportAnalyzeRequest request) {
        return promptService.render("report.user", Map.of(
                // 保留旧模板的占位符，但不向模型传名称，避免管理用名先污染内容判断。
                "taskName", "不参与分析（管理名称不是已发布视频内容）",
                "taskId", taskRecord.getTaskId(),
                "customGuidance", TextUtil.trimToDefault(request.customGuidance(), "未提供"),
                "reviewFocus", TextUtil.trimToDefault(request.reviewFocus(), "未提供"),
                "extraRequirement", TextUtil.trimToDefault(request.extraRequirement(), "未提供"),
                "videoMetrics", buildVideoMetricPrompt(videoMetricRecord),
                "feedbackResult", buildFeedbackReportPrompt(feedbackReportRecord),
                "competitorResult", buildCompetitorReportPrompt(competitorReportRecord),
                "crossPeriodContext", crossPeriodContext
        )) + "\n\n【任务标识与视频内容依据】\n" + CONTENT_EVIDENCE_BOUNDARY
                + "\n\n【自身已绑定视频的正式发布资料】\n" + publishedVideoContextService.buildPrompt(taskRecord);
    }

    /** 视频指标可能未随反馈导入，缺失时明确标记，避免模型补造发布表现。 */
    private String buildVideoMetricPrompt(CreatorFeedbackMetricRecord record) {
        if (record == null) {
            return "未提供（当前反馈数据未包含视频公开指标）";
        }
        return """
                播放量：%s
                点赞数：%s
                投币数：%s
                收藏数：%s
                分享数：%s
                数据来源：%s
                指标导入时间（东八区，非平台统计时间）：%s
                """.formatted(
                formatMetricValue(record.getViewCount()),
                formatMetricValue(record.getLikeCount()),
                formatMetricValue(record.getCoinCount()),
                formatMetricValue(record.getFavoriteCount()),
                formatMetricValue(record.getShareCount()),
                TextUtil.trimToDefault(record.getSource(), "未提供"),
                record.getCreateTime() == null ? "未提供" : record.getCreateTime().toString()
        );
    }

    private String formatMetricValue(Long value) {
        return value == null ? "未提供" : value.toString();
    }

    /** 将观众反馈分析报告格式化为提示词片段 */
    private String buildFeedbackReportPrompt(CreatorFeedbackReportRecord record) {
        return """
                反馈摘要：%s
                创作者反馈困境：%s
                观众核心关注：%s
                高频观点：%s
                情绪倾向：%s
                争议点：%s
                误解点：%s
                误解来源分析：%s
                下一期内容建议（不是本期内容证据，采用前须核对反馈依据）：%s
                互动回应建议：%s
                反馈行动计划（采用前须核对反馈依据）：%s
                解析状态：%s
                """.formatted(
                normalizeSection(record.getFeedbackSummary()),
                normalizeSection(record.getCreatorFeedbackDilemma()),
                normalizeSection(record.getAudienceCoreConcern()),
                normalizeSection(record.getHotTopics()),
                normalizeSection(record.getSentimentSummary()),
                normalizeSection(record.getControversyPoints()),
                normalizeSection(record.getMisunderstandingPoints()),
                normalizeSection(record.getMisunderstandingSourceAnalysis()),
                normalizeSection(record.getNextContentSuggestions()),
                normalizeSection(record.getInteractionSuggestions()),
                normalizeSection(record.getFeedbackActionPlan()),
                normalizeSection(record.getParseStatus())
        );
    }

    /** 将竞品对比报告格式化为提示词片段 */
    private String buildCompetitorReportPrompt(CreatorCompetitorReportRecord record) {
        if (record == null) {
            return "未提供完整竞品分析。本次只根据自身视频指标和观众反馈复盘，不得编造竞品或相对优势、短板。";
        }
        return """
                竞品整体打法：%s
                竞品优势：%s
                本视频优势：%s
                本视频短板：%s
                差距分析：%s
                改进建议：%s
                差异化策略：%s
                解析状态：%s
                """.formatted(
                normalizeSection(record.getCompetitorSummary()),
                normalizeSection(record.getCompetitorAdvantages()),
                normalizeSection(record.getOwnAdvantages()),
                normalizeSection(record.getOwnDisadvantages()),
                normalizeSection(record.getGapAnalysis()),
                normalizeSection(record.getImprovementSuggestions()),
                normalizeSection(record.getDifferentiationStrategy()),
                normalizeSection(record.getParseStatus())
        );
    }

    /**
     * 统一处理段落文本：null/空串回退"未提供"，再按 {@link #SECTION_MAX_LENGTH} 截断。
     * 所有 buildXxxPrompt 方法通过此方法保证一致的空值兜底和长度控制。
     */
    private String normalizeSection(String value) {
        return limitSection(TextUtil.trimToDefault(value, "未提供"), SECTION_MAX_LENGTH);
    }

    private CreatorFeedbackAnalysisSources readFeedbackSources(String taskId) {
        return CreatorFeedbackAnalysisSources.read(creatorFeedbackMapper, taskId,
                creatorFeedbackMapper.findFeedbackByTaskId(taskId).orElse(null));
    }

    /**
     * 对段落文本做长度截断，null/空串回退"未提供"。
     * 截断时使用 {@link TextUtil#abbreviateWithSuffix} 做字符级精确截断，并附加截断标记。
     *
     * @param value     原始段落值（可能为 null）
     * @param maxLength 最大允许长度（字符）
     * @return 截断后的文本
     */
    private String limitSection(String value, int maxLength) {
        String normalized = TextUtil.trimToDefault(value, "未提供");
        return TextUtil.abbreviateWithSuffix(
                normalized,
                maxLength,
                "\n[内容过长，已截断用于本次复盘]"
        );
    }

    /**
     * 将复盘报告构建为 Markdown 格式全文，用于下载/分享/存档场景。
     *
     * <p>Markdown 结构：
     * <ul>
     *   <li>一级标题：任务名称 + "创作复盘报告"</li>
     *   <li>元信息：任务ID、报告ID、解析状态、生成时间、更新时间</li>
     *   <li>正文各段落：依次输出内容摘要、核心卖点、标题简介复盘等 9 个分析维度</li>
     *   <li>兜底段落：若解析状态非 PARSED，额外输出原始输出段保留排障证据</li>
     * </ul>
     *
     * <p>为什么 RAW_ONLY 时必须额外输出原始文本：解析失败说明 LLM 输出格式异常，
     * 若仅展示空字段，创作者和开发者都无法知道 LLM 实际输出了什么，失去排障线索。
     * 原始输出段在 PARSED 状态下不输出，避免干扰正常阅读体验。
     */
    private String buildMarkdownReport(CreatorTaskRecord taskRecord, CreatorReportRecord reportRecord) {
        StringBuilder builder = new StringBuilder();
        builder.append("# ")
                .append(TextUtil.trimToDefault(TextUtil.collapseWhitespace(taskRecord.getTaskName()), "未命名任务"))
                .append(" 创作复盘报告\n\n");
        builder.append("- 任务ID：").append(taskRecord.getTaskId()).append("\n");
        builder.append("- 报告ID：").append(reportRecord.getReportId()).append("\n");
        builder.append("- 解析状态：").append(TextUtil.trimToDefault(reportRecord.getParseStatus(), "未提供")).append("\n");
        builder.append("- 生成时间：").append(reportRecord.getCreateTime() == null ? "未提供" : reportRecord.getCreateTime()).append("\n");
        builder.append("- 更新时间：").append(reportRecord.getUpdateTime() == null ? "未提供" : reportRecord.getUpdateTime()).append("\n\n");

        appendMarkdownSection(builder, "内容摘要", reportRecord.getContentSummary());
        appendMarkdownSection(builder, "核心卖点", reportRecord.getCoreSellingPoints());
        appendMarkdownSection(builder, "标题简介复盘", reportRecord.getTitleDescriptionReview());
        appendMarkdownSection(builder, "观众反馈摘要", reportRecord.getAudienceFeedbackSummary());
        appendMarkdownSection(builder, "竞品对照结论", reportRecord.getCompetitorComparison());
        appendMarkdownSection(builder, "争议与误解", reportRecord.getControversyAndMisunderstanding());
        appendMarkdownSection(builder, "下一步动作建议", actionSuggestionsForMarkdown(reportRecord));
        appendMarkdownSection(builder, "创作者偏好洞察", reportRecord.getCreatorPreferenceInsight());
        appendMarkdownSection(builder, "复盘总判断", reportRecord.getOverallConclusion());

        if (!"PARSED".equals(reportRecord.getParseStatus())) {
            // 解析失败时必须保留原始输出，否则导出的报告会丢失排查 LLM 输出格式问题的关键证据
            appendMarkdownSection(builder, "原始输出", reportRecord.getRawOutput());
        }
        return builder.toString();
    }

    /** 向 Markdown 追加一个二级标题段落，值为空时显示"未提供" */
    private void appendMarkdownSection(StringBuilder builder, String title, String value) {
        builder.append("## ").append(title).append("\n\n");
        builder.append(formatMarkdownValue(value)).append("\n\n");
    }

    private String actionSuggestionsForMarkdown(CreatorReportRecord report) {
        String suggestions = report.getNextActionSuggestions();
        if (suggestions == null || report.getEvidenceSources() == null) return suggestions;
        try {
            JsonNode actions = objectMapper.readTree(suggestions);
            JsonNode sources = objectMapper.readTree(report.getEvidenceSources());
            for (JsonNode item : actions) {
                if (!(item instanceof ObjectNode action)) continue;
                JsonNode refs = action.remove("evidenceRefs");
                if (refs == null || !refs.isArray()) continue;
                var quotes = objectMapper.createArrayNode();
                for (JsonNode ref : refs) {
                    JsonNode quote = sources.path(ref.asText());
                    String text = quote.path("content").asText("");
                    if (!TextUtil.hasText(text)) continue;
                    String label = switch (quote.path("sourceType").asText()) {
                        case "DANMAKU" -> "弹幕";
                        case "COMMENT_SAMPLE" -> "粘贴的评论样本";
                        case "DANMAKU_SAMPLE" -> "粘贴的弹幕样本";
                        default -> "评论";
                    };
                    String time = quote.path("occurTimeText").asText("");
                    if (!time.isBlank()) label += " · " + time;
                    if (quote.path("excerpt").asBoolean()) label += " · 节选";
                    quotes.add(label + "　" + text.replaceAll("\\R", " ").replace("&", "&amp;")
                            .replace("<", "&lt;").replace(">", "&gt;"));
                }
                if (!quotes.isEmpty()) action.set("feedbackQuotes", quotes);
            }
            return actions.toString();
        } catch (JsonProcessingException exception) {
            return suggestions;
        }
    }

    /**
     * 将报告字段值格式化为 Markdown 文本。
     * 若值为合法 JSON，递归展开为缩进 Markdown 列表；若为纯文本，直接返回。
     * JSON 解析失败时回退纯文本——优先保证输出可用，不因格式问题丢失内容。
     */
    private String formatMarkdownValue(String value) {
        String normalized = TextUtil.trimToDefault(value, "未提供");
        try {
            JsonNode rootNode = objectMapper.readTree(normalized);
            StringBuilder builder = new StringBuilder();
            appendJsonNodeMarkdown(builder, rootNode, 0);
            return TextUtil.trimToDefault(builder.toString(), "未提供");
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            // JSON 解析失败回退纯文本：格式降级但内容不丢
            return normalized;
        }
    }

    /**
     * 递归将 JSON 节点展开为 Markdown 缩进列表。
     * 分发策略：值节点 → 标量；数组 → {@link #appendJsonArrayMarkdown}；对象 → {@link #appendJsonObjectMarkdown}。
     */
    private void appendJsonNodeMarkdown(StringBuilder builder, JsonNode node, int indent) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            builder.append(indent(indent)).append("未提供\n");
            return;
        }
        if (node.isValueNode()) {
            builder.append(indent(indent)).append(toMarkdownScalar(node)).append("\n");
            return;
        }
        if (node.isArray()) {
            appendJsonArrayMarkdown(builder, node, indent);
            return;
        }
        appendJsonObjectMarkdown(builder, node, indent);
    }

    /** 将 JSON 数组展开为 Markdown 列表项，元素为对象时尝试提取摘要字段做首行概览 */
    private void appendJsonArrayMarkdown(StringBuilder builder, JsonNode arrayNode, int indent) {
        if (arrayNode.size() == 0) {
            builder.append(indent(indent)).append("- 未提供\n");
            return;
        }
        for (JsonNode item : arrayNode) {
            if (item.isObject()) {
                builder.append(indent(indent)).append("- ").append(resolveObjectSummary(item)).append("\n");
                appendJsonObjectMarkdown(builder, item, indent + 2);
            } else if (item.isArray()) {
                builder.append(indent(indent)).append("-\n");
                appendJsonArrayMarkdown(builder, item, indent + 2);
            } else {
                builder.append(indent(indent)).append("- ").append(toMarkdownScalar(item)).append("\n");
            }
        }
    }

    /** 将 JSON 对象展开为 Markdown 缩进列表，key 通过 {@link #labelForReportKey} 转为中文标签 */
    private void appendJsonObjectMarkdown(StringBuilder builder, JsonNode objectNode, int indent) {
        Iterator<Map.Entry<String, JsonNode>> fields = objectNode.fields();
        if (!fields.hasNext()) {
            builder.append(indent(indent)).append("- 未提供\n");
            return;
        }
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            JsonNode childNode = field.getValue();
            String label = labelForReportKey(field.getKey());
            if (childNode == null || childNode.isNull() || childNode.isMissingNode()) {
                builder.append(indent(indent)).append("- **").append(label).append("**：未提供\n");
                continue;
            }
            if (childNode.isValueNode()) {
                builder.append(indent(indent))
                        .append("- **")
                        .append(label)
                        .append("**：")
                        .append(toMarkdownScalar(childNode))
                        .append("\n");
                continue;
            }
            builder.append(indent(indent)).append("- **").append(label).append("**：\n");
            appendJsonNodeMarkdown(builder, childNode, indent + 2);
        }
    }

    /**
     * 尝试从 JSON 对象的预设摘要字段中提取一行摘要文本，用于 Markdown 列表的首行概览。
     *
     * <p>查找顺序：suggestion > point > title > topic > target > benchmarkConclusion > titleConclusion，
     * 第一个命中且非空的字符串值即为摘要。若所有字段都不存在，返回"条目"。
     */
    private String resolveObjectSummary(JsonNode objectNode) {
        List<String> summaryKeys = List.of(
                "suggestion",
                "point",
                "title",
                "topic",
                "target",
                "benchmarkConclusion",
                "titleConclusion"
        );
        for (String key : summaryKeys) {
            JsonNode valueNode = objectNode.get(key);
            if (valueNode != null && valueNode.isValueNode()) {
                String value = TextUtil.trimToDefault(valueNode.asText(), "");
                if (TextUtil.hasText(value)) {
                    return value;
                }
            }
        }
        return "条目";
    }

    /** 将 JSON 标量值转为 Markdown 展示文本：布尔值转"是/否"，其他值取其文本表示，null/空回退"未提供" */
    private String toMarkdownScalar(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return "未提供";
        }
        if (node.isBoolean()) {
            return node.asBoolean() ? "是" : "否";
        }
        return TextUtil.trimToDefault(node.asText(), "未提供");
    }

    /** 将复盘报告 JSON 字段 key 映射为中文可读标签，未覆盖的 key 原样返回（兼容未来新增字段） */
    private String labelForReportKey(String key) {
        return switch (key) {
            case "titleConclusion" -> "标题结论";
            case "descriptionConclusion" -> "简介结论";
            case "tagAndPartitionConclusion" -> "标签与分区结论";
            case "riskReminder" -> "风险提醒";
            case "benchmarkConclusion" -> "对标结论";
            case "ownAdvantages" -> "本视频优势";
            case "ownDisadvantages" -> "本视频短板";
            case "differentiationStrategy" -> "差异化策略";
            case "point" -> "问题点";
            case "impact" -> "影响";
            case "action" -> "处理建议";
            case "suggestion" -> "动作建议";
            case "feedbackQuotes" -> "观众原文";
            case "reason" -> "依据";
            case "priority" -> "优先级";
            case "title" -> "标题";
            case "topic" -> "选题";
            case "target" -> "目标";
            default -> key;
        };
    }

    /** 生成指定数量的空格缩进，用于 Markdown 层级展示（Math.max(0, count) 防止负数异常） */
    private String indent(int count) {
        return " ".repeat(Math.max(0, count));
    }

    /** 将数据库记录转为前端响应对象 */
    private CreatorReportResponse toResponse(CreatorReportRecord record) {
        return new CreatorReportResponse(
                record.getId(),
                record.getReportId(),
                record.getTaskId(),
                record.getContentSummary(),
                record.getCoreSellingPoints(),
                record.getTitleDescriptionReview(),
                record.getAudienceFeedbackSummary(),
                record.getCompetitorComparison(),
                record.getControversyAndMisunderstanding(),
                record.getNextActionSuggestions(),
                record.getCreatorPreferenceInsight(),
                record.getOverallConclusion(),
                record.getEvidenceSources(),
                record.getRawOutput(),
                record.getParseStatus(),
                record.getCreateTime(),
                record.getUpdateTime()
        );
    }
}
