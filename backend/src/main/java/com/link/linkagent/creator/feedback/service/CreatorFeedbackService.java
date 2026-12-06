package com.link.linkagent.creator.feedback.service;

import com.link.linkagent.creator.bilibili.service.CreatorPublishedVideoContextService;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.creator.bilibili.mapper.CreatorBilibiliMapper;
import com.link.linkagent.creator.bilibili.model.TaskVideoBindingRecord;
import com.link.linkagent.creator.feedback.mapper.CreatorFeedbackClassificationMapper;
import com.link.linkagent.creator.feedback.mapper.CreatorFeedbackFetchJobMapper;
import com.link.linkagent.creator.feedback.mapper.CreatorFeedbackFetchJobMapper.Job;
import com.link.linkagent.creator.feedback.mapper.CreatorFeedbackMapper;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackAnalyzeRequest;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackAnalysisOutput;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackChatRequest;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackChatResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackClassificationResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackDashboardResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackDashboardStatRecord;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackEvidenceRetrievalResult;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackFetchJobResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackFetchJobResponse.Status;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackFetchRequest;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackFetchResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackImportResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackItemFilter;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackItemRecord;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackItemResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackItemsPage;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackKeywordResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackMetricRecord;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackMetricResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackRecord;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackReportRecord;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackReportResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackSaveRequest;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackStatRecord;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackStatResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackTimelineResponse;
import com.link.linkagent.creator.feedback.util.CreatorFeedbackLabelUtil;
import com.link.linkagent.creator.media.workflow.CreatorMediaWorkflowGateService;
import com.link.linkagent.creator.report.mapper.CreatorReviewInvalidationMapper;
import com.link.linkagent.creator.task.mapper.CreatorTaskMapper;
import com.link.linkagent.creator.task.model.CreatorTaskRecord;
import com.link.linkagent.creator.task.model.CreatorTaskStatus;
import com.link.linkagent.llm.LLMService;
import com.link.linkagent.llm.LlmCallResult;
import com.link.linkagent.llm.usage.LlmUsageContext;
import com.link.linkagent.prompt.service.PromptService;
import com.link.linkagent.common.util.TextUtil;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 评论弹幕反馈服务（创作复盘核心模块）。
 * <p>
 * 本服务是创作者反馈分析的中央编排器，统一承载：
 * <ol>
 *   <li><b>反馈录入</b>：支持手动粘贴、文件上传（JSON/TXT）和 BV 号驱动脚本采集三种数据来源</li>
 *   <li><b>LLM 分析</b>：调用 LLM 对评论弹幕做结构化分析，产出供竞品分析和总体复盘使用的中间结果</li>
 *   <li><b>反馈追问</b>：基于分析报告和已导入明细，支持用户向 AI 追问反馈细节</li>
 *   <li><b>仪表盘</b>：从已落库明细恢复统计数据、分类分布、关键词热度、弹幕时间线</li>
 *   <li><b>批量分类</b>：LLM 批量分类评论/弹幕（分批次 + 失败降级关键词规则）</li>
 * </ol>
 * <p>
 * 架构位置：位于 creator.feedback.service 层，向下依赖 Mapper 层读写数据、LLMService 调用模型、
 * PromptService 管理提示词模板、CreatorFeedbackEvidenceRetrievalService 做证据检索；
 * 向上被 Controller 层直接调用。不依赖 CreatorBilibiliService 等兄弟服务。
 * <p>
 * 设计决策：
 * <ul>
 *   <li>证据检索拆成独立服务（CreatorFeedbackEvidenceRetrievalService）——本类已同时承担
 *       导入、分析、仪表盘、追问和脚本采集，把"选证据"交出去让追问链路只负责编排。</li>
 *   <li>LLM 分类优先但容忍降级——LLM 失败时自动切换关键词规则，保证导入流程不中断。</li>
 *   <li>明细存储以"新批次覆盖旧批次"的方式，每次导入都会软删除旧明细再写入新数据，
 *       保证仪表盘和旧分析入口看到同一批样例。</li>
 * </ul>
 */
@Service
public class CreatorFeedbackService {

    /** 反馈/报告文本最大长度，超长截断防止 prompt 过大 */
    private static final int FEEDBACK_MAX_LENGTH = 12000;
    // 不让管理用名先污染反馈报告，再作为发布后结论被总体复盘沿用。
    private static final String TASK_NAME_EVIDENCE_BOUNDARY = """
            任务名称仅作管理标识，不是视频标题、主题、类型或内容证据；本次不提供任务名称，不得据此判断视频讲了什么。
            复制粘贴梗和泛化评价没有明确指向视频内容时，不得推断具体题材、时间线或创作者定位；不能把泛化玩梗与管理信息组合成内容事实。
            下一期选题和行动建议必须依据样本中的明确信号；无法确认视频内容时只提出收集具体反馈等有依据的建议，不得凭管理用名补出选题。
            """;

    // 只约束生成格式，不对正文做全局解码，避免破坏评论、代码和路径中的合法反斜杠。
    private static final String TEXT_SERIALIZATION_BOUNDARY = """
            JSON 或结果函数参数只序列化一次：每个字符串字段的内容是读者实际阅读的正文，不是预先 JSON 编码后的字符串。
            自然语言引述优先使用中文引号“”，不要在正文里保留仅用于 JSON 序列化的反斜杠；输出应在正常 JSON 解析后直接可读。
            代码、正则表达式、文件路径及引用原文中的合法反斜杠必须保持不变；不要对这些内容全局去转义或改写。
            """;

    /** 用户上传文件大小上限(5MB)，防止超大文件消耗内存 */
    private static final int IMPORT_FILE_MAX_SIZE = 5 * 1024 * 1024;
    /** 脚本生成 JSON 文件大小上限(20MB)，B站热门视频的评论弹幕量可能很大 */
    private static final int GENERATED_FILE_MAX_SIZE = 20 * 1024 * 1024;
    /** 单次导入明细条数上限，超出截断 */
    private static final int IMPORT_ITEM_MAX_COUNT = 2000;
    /** 旧分析入口拼接样例文本的最大长度 */
    private static final int LEGACY_SAMPLE_MAX_LENGTH = 20000;
    /** 仪表盘读取明细上限，防止前端一次性渲染过多 DOM 卡顿 */
    private static final int DASHBOARD_ITEM_LIMIT = 2000;
    /** 仪表盘"最近明细"展示条数 */
    private static final int DASHBOARD_RECENT_LIMIT = 12;
    /** 仪表盘"热门评论"展示条数 */
    private static final int DASHBOARD_TOP_COMMENT_LIMIT = 8;
    /** 追问回答最大长度，防止模型生成过长影响前端展示 */
    private static final int FEEDBACK_CHAT_ANSWER_MAX_LENGTH = 4000;
    /** Python 脚本执行超时秒数(3分钟)，防止接口卡死时阻塞工作线程 */
    private static final long SCRIPT_TIMEOUT_SECONDS = 180;
    /** B站 BV 号正则：10 位字母数字组合，用于从用户输入中提取有效 BV 号 */
    private static final Pattern BVID_PATTERN = Pattern.compile("BV[0-9A-Za-z]{10}");
    /** B站评论弹幕采集脚本路径（相对于项目根目录） */
    private static final String FEEDBACK_SCRIPT_PATH = "integrations/bilibili/bilibili_feedback_fetcher.py";
    /** 脚本采集结果输出目录（相对于项目根目录），后端固定写入，防止页面参数影响服务端写入位置 */
    private static final String FEEDBACK_EXPORT_PATH = "export/bilibili_feedback";
    /**
     * 关键词词典，用于仪表盘关键词热度统计。
     * 不引入第三方分词库（jieba等），只用项目相关词汇做 MVP 统计，
     * 避免为了一个图表统计新增依赖。
     */
    private static final List<String> KEYWORD_DICTIONARY = List.of(
            "AI", "Agent", "Spring", "Spring AI", "LLM", "Java", "后端", "项目", "工具调用",
            "标题", "简介", "标签", "字幕", "文稿", "教程", "代码", "流程", "复盘",
            "评论", "弹幕", "节奏", "清楚", "看不懂", "干货", "实用", "下次", "资料"
    );

    /** 创作任务数据访问层，用于校验任务存在性 */
    private final CreatorTaskMapper creatorTaskMapper;
    /** 任务视频绑定数据访问层，用于保证反馈只发生在已发布视频完成 BV 校验之后 */
    private final CreatorBilibiliMapper creatorBilibiliMapper;
    private final CreatorPublishedVideoContextService publishedVideoContextService;
    /** 反馈数据访问层，负责评论弹幕明细、报告、指标的 CRUD */
    private final CreatorFeedbackMapper creatorFeedbackMapper;
    /** 复盘链路失效访问层，反馈变化后清理不再可信的下游分析结果 */
    private final CreatorReviewInvalidationMapper reviewInvalidationMapper;
    /** LLM 调用入口，统一通过本服务内的 chat/chatStructured 方法调用模型 */
    private final LLMService llmService;
    /** JSON 处理器，用于解析采集/分类结果并序列化结构化反馈报告 */
    private final ObjectMapper objectMapper;
    /** 事务模板，用于脚本采集场景的手动事务控制（脚本采集在事务外执行，但后续落库需要事务） */
    private final TransactionTemplate transactionTemplate;
    /** 证据检索服务（独立拆分），负责从已导入明细中选出与追问相关的证据条目 */
    private final CreatorFeedbackEvidenceRetrievalService evidenceRetrievalService;
    /** 提示词模板服务，管理 feedback_analyze 和 feedback_chat 的 system/user 提示词 */
    private final PromptService promptService;
    /** 发布后流程门禁，防止反馈入口绕过成片媒体探测 */
    private final CreatorMediaWorkflowGateService mediaWorkflowGateService;
    private final CreatorFeedbackClassificationMapper classificationMapper;
    private final CreatorFeedbackFetchJobMapper fetchJobMapper;

    public CreatorFeedbackService(CreatorTaskMapper creatorTaskMapper,
                                  CreatorBilibiliMapper creatorBilibiliMapper,
                                  CreatorFeedbackMapper creatorFeedbackMapper,
                                  CreatorReviewInvalidationMapper reviewInvalidationMapper,
                                  LLMService llmService,
                                  ObjectMapper objectMapper,
                                  TransactionTemplate transactionTemplate,
                                  CreatorFeedbackEvidenceRetrievalService evidenceRetrievalService,
                                  PromptService promptService,
                                  CreatorMediaWorkflowGateService mediaWorkflowGateService,
                                  CreatorPublishedVideoContextService publishedVideoContextService,
                                  CreatorFeedbackClassificationMapper classificationMapper,
                                  CreatorFeedbackFetchJobMapper fetchJobMapper) {
        this.creatorTaskMapper = creatorTaskMapper;
        this.creatorBilibiliMapper = creatorBilibiliMapper;
        this.creatorFeedbackMapper = creatorFeedbackMapper;
        this.reviewInvalidationMapper = reviewInvalidationMapper;
        this.llmService = llmService;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
        this.evidenceRetrievalService = evidenceRetrievalService;
        this.promptService = promptService;
        this.mediaWorkflowGateService = mediaWorkflowGateService;
        this.publishedVideoContextService = publishedVideoContextService;
        this.classificationMapper = classificationMapper;
        this.fetchJobMapper = fetchJobMapper;
    }

    /**
     * 手动保存/粘贴评论弹幕样例。
     * <p>
     * 手动粘贴代表用户切换了数据来源，旧导入明细不能继续驱动仪表盘，
     * 否则前端会展示过期分类结果。因此保存后将旧明细和指标软删除，清空重来。
     *
     * @param taskId 创作任务 ID
     * @param request 含评论样例和弹幕样例的原始文本
     * @return 保存后的完整反馈记录
     * @throws ResponseStatusException 404 任务不存在
     */
    @Transactional
    public CreatorFeedbackResponse saveFeedback(String taskId, CreatorFeedbackSaveRequest request) {
        CreatorTaskRecord taskRecord = getTaskReadyForFeedback(taskId);
        lockFeedbackTask(taskRecord.getTaskId());
        classificationMapper.clear(taskRecord.getTaskId());
        fetchJobMapper.dismissCurrent(taskRecord.getTaskId());
        CreatorFeedbackRecord record = new CreatorFeedbackRecord();
        record.setFeedbackId(UUID.randomUUID().toString());
        record.setTaskId(taskRecord.getTaskId());
        record.setCommentSamples(TextUtil.trimToNull(request.commentSamples()));
        record.setDanmakuSamples(TextUtil.trimToNull(request.danmakuSamples()));
        record.setExtraContext(TextUtil.trimToNull(request.extraContext()));
        creatorFeedbackMapper.upsertFeedback(record);
        // 手动粘贴代表用户切换了数据来源，旧导入明细不能继续驱动仪表盘，否则前端会展示过期分类结果。
        creatorFeedbackMapper.softDeleteItemsByTaskId(taskRecord.getTaskId());
        creatorFeedbackMapper.softDeleteMetricByTaskId(taskRecord.getTaskId());
        invalidateAfterFeedbackChange(taskRecord.getTaskId());
        return getFeedback(taskRecord.getTaskId());
    }

    /**
     * 查询任务的评论弹幕样例记录。
     *
     * @param taskId 创作任务 ID
     * @return 反馈记录（含评论样例、弹幕样例、补充上下文）
     * @throws ResponseStatusException 404 任务不存在或反馈样例未录入
     */
    public CreatorFeedbackResponse getFeedback(String taskId) {
        getTaskRecord(taskId);
        CreatorFeedbackRecord record = creatorFeedbackMapper.findFeedbackByTaskId(taskId.trim())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "评论弹幕样例不存在"));
        return toFeedbackResponse(record);
    }

    /**
     * AI 驱动的评论弹幕分析（LLM 分析入口）。
     * <p>
     * 核心流程：
     * <ol>
     *   <li>校验任务存在 + 评论弹幕样例已提交</li>
     *   <li>构建 system + user prompt（含任务信息、自定义指导、分析焦点、额外要求）</li>
     *   <li>调用 LLM 产出结构化 JSON 分析报告</li>
     *   <li>解析并落库报告（含 feedbackSummary、hotTopics、sentimentSummary 等字段）</li>
     *   <li>更新任务状态为 FEEDBACK_ANALYZED，表示反馈中间结果已经产出</li>
     * </ol>
     * <p>
     * LLM 调用包裹在 LlmUsageContext 中，用于 Langfuse 追踪和 Token 用量统计。
     *
     * <p>
     * <b>事务边界</b>：模型调用在事务外，落库放在新短事务里，写之前复核样例输入是否仍然有效。
     * 原来整个方法一个事务，模型推理几十秒期间一直占着数据库连接，还会把任务行锁住。
     *
     * @param taskId 创作任务 ID
     * @param request 分析请求，含自定义指导、分析焦点、额外要求等可选项
     * @return 结构化分析报告
     * @throws ResponseStatusException 404 任务不存在，400 反馈样例未提交，409 样例在分析期间变化
     */
    public CreatorFeedbackReportResponse analyze(String taskId, CreatorFeedbackAnalyzeRequest request) {
        return analyze(taskId, request, null, ignored -> {});
    }

    public String currentAnalysisSource(String taskId) {
        String id = getTaskReadyForFeedback(taskId).getTaskId();
        return analysisSource(id, requireFeedbackRecord(id));
    }

    public CreatorFeedbackReportResponse analyze(String taskId, CreatorFeedbackAnalyzeRequest request,
                                                  String expectedSource, Consumer<String> onSaved) {
        CreatorTaskRecord taskRecord = getTaskReadyForFeedback(taskId);
        CreatorFeedbackRecord feedbackRecord = requireFeedbackRecord(taskRecord.getTaskId());
        String source = analysisSource(taskRecord.getTaskId(), feedbackRecord);
        if (expectedSource != null && !expectedSource.equals(source)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "反馈样例已更新，请按当前样本重新分析");
        }
        // 写库前要用同一份提示词复核输入，所以这里先把它固定下来
        var sources = CreatorFeedbackAnalysisSources.read(creatorFeedbackMapper, taskRecord.getTaskId(), feedbackRecord);
        String analysisPrompt = buildUserPrompt(taskRecord, feedbackRecord, request) + "\n\n" + sources.prompt(objectMapper);

        CreatorFeedbackAnalysisOutput analysisOutput;
        try (LlmUsageContext.UsageScope ignored = LlmUsageContext.open(taskRecord.getTaskId(), "评论弹幕分析")) {
            analysisOutput = llmService.chatStructured(
                    buildSystemPrompt(),
                    analysisPrompt,
                    CreatorFeedbackAnalysisOutput.class
            );
        }
        return transactionTemplate.execute(status ->
                persistFeedbackAnalysis(taskRecord.getTaskId(), request, source, analysisPrompt, sources, analysisOutput, onSaved));
    }

    /**
     * 在新短事务里保存分析报告，保存前复核样例没有在推理期间被换掉。
     * <p>
     * 用户重新导入或粘贴样例会改写样例文本；这次推理基于旧样例，结论不能盖到新样例上。
     */
    private CreatorFeedbackReportResponse persistFeedbackAnalysis(String taskId,
                                                                  CreatorFeedbackAnalyzeRequest request,
                                                                  String generatedSource,
                                                                  String generatedPrompt,
                                                                  CreatorFeedbackAnalysisSources generatedSources,
                                                                  CreatorFeedbackAnalysisOutput analysisOutput,
                                                                  Consumer<String> onSaved) {
        CreatorTaskRecord taskRecord = lockFeedbackTask(taskId);
        CreatorFeedbackRecord feedbackRecord = requireFeedbackRecord(taskRecord.getTaskId());
        var sources = CreatorFeedbackAnalysisSources.read(creatorFeedbackMapper, taskId, feedbackRecord);
        String currentPrompt = buildUserPrompt(taskRecord, feedbackRecord, request) + "\n\n" + sources.prompt(objectMapper);
        if (!generatedSource.equals(analysisSource(taskId, feedbackRecord))
                || !generatedSources.equals(sources) || !generatedPrompt.equals(currentPrompt)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "反馈样例在分析期间发生变化，本次分析结果已丢弃，请重新分析");
        }
        CreatorFeedbackReportRecord reportRecord = buildReportRecord(taskRecord.getTaskId(), analysisOutput, sources);
        creatorFeedbackMapper.upsertReport(reportRecord);
        invalidateAfterFeedbackAnalysis(taskRecord.getTaskId());
        creatorTaskMapper.updateTaskStatus(taskRecord.getTaskId(), CreatorTaskStatus.FEEDBACK_ANALYZED.name());
        onSaved.accept(reportRecord.getReportId());
        return getReport(taskRecord.getTaskId());
    }

    private String analysisSource(String taskId, CreatorFeedbackRecord feedback) {
        TaskVideoBindingRecord binding = getBoundVideoBinding(taskId);
        return String.join("|", Objects.toString(feedback.getFeedbackId(), ""), binding.getBvid(),
                Objects.toString(binding.getBindingId(), ""), Objects.toString(binding.getPublishedVersionId(), ""));
    }

    /**
     * 读取已提交的评论弹幕样例，缺失时按"用户还没提交样例"报 400。
     */
    private CreatorFeedbackRecord requireFeedbackRecord(String taskId) {
        return creatorFeedbackMapper.findFeedbackByTaskId(taskId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请先提交评论或弹幕样例"));
    }

    /**
     * 查询任务的分析报告。
     *
     * @param taskId 创作任务 ID
     * @return 结构化分析报告响应
     * @throws ResponseStatusException 404 任务不存在或报告未生成
     */
    public CreatorFeedbackReportResponse getReport(String taskId) {
        getTaskRecord(taskId);
        CreatorFeedbackReportRecord record = creatorFeedbackMapper.findReportByTaskId(taskId.trim())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "评论弹幕分析报告不存在"));
        return toReportResponse(record);
    }

    /**
     * 从用户上传文件导入评论弹幕。
     * <p>
     * 支持 JSON 和 TXT 两种格式；JSON 是脚本输出的标准格式（含结构化字段和指标），
     * TXT 是兼容入口（只能按区块做基础解析）。导入后自动触发 LLM 批量分类。
     *
     * <p>
     * 事务边界：解析与 LLM 分类都在事务外，只有最后的明细替换落库走短事务。
     *
     * @param taskId 创作任务 ID
     * @param file 上传文件（MultipartFile），支持 .json 和 .txt
     * @return 导入结果（含评论数、弹幕数、指标是否存在、警告信息）
     * @throws ResponseStatusException 400 文件不符合要求，404 任务不存在
     */
    public CreatorFeedbackImportResponse importFeedback(String taskId, MultipartFile file) {
        CreatorTaskRecord taskRecord = getTaskReadyForFeedback(taskId);
        validateImportFile(file);
        String fileName = normalizeFileName(file.getOriginalFilename());
        String text = readUploadText(file);

        return importFeedbackText(taskRecord.getTaskId(), fileName, text);
    }

    /**
     * 从 B 站采集评论弹幕（BV 号驱动脚本采集）。
     * <p>
     * 执行流程：提取 BV 号 → 定位项目根目录和脚本路径 → 运行 Python 脚本
     * → 读取脚本生成的 JSON → 保存原文并登记后台分类。
     * 脚本执行涉及网络 IO，只有写库阶段开事务。
     *
     * @param taskId 创作任务 ID
     * @param request 采集请求，含 BV 输入、最大评论数、最大弹幕数等参数
     * @return 采集结果（含生成文件列表、导入统计）
     * @throws ResponseStatusException 400 BV号无效，409 与任务绑定视频不一致，502 脚本执行失败，504 脚本超时
     */
    public CreatorFeedbackFetchResponse fetchFeedback(String taskId, CreatorFeedbackFetchRequest request) {
        return runFetchJob(startFetchJob(taskId, UUID.randomUUID().toString(), request, true));
    }

    public CreatorFeedbackFetchJobResponse enqueueFetch(String taskId, String requestKey, CreatorFeedbackFetchRequest request) {
        return toFetchJobResponse(startFetchJob(taskId, requestKey.trim(), request, false));
    }

    public Optional<CreatorFeedbackFetchJobResponse> getCurrentFetch(String taskId) {
        return fetchJobMapper.findCurrent(getTaskRecord(taskId).getTaskId()).map(this::toFetchJobResponse);
    }

    public Optional<CreatorFeedbackFetchJobResponse> cancelFetch(String taskId, String jobId) {
        return transactionTemplate.execute(status -> {
            String id = taskId.trim();
            lockFeedbackTask(id);
            fetchJobMapper.cancel(id, jobId);
            return fetchJobMapper.findById(id, jobId).map(this::toFetchJobResponse);
        });
    }

    private Job startFetchJob(String taskId, String requestKey, CreatorFeedbackFetchRequest request, boolean runNow) {
        String id = getTaskReadyForFeedback(taskId).getTaskId();
        String bvid = extractBvid(request.bvInput());
        TaskVideoBindingRecord binding = getBoundVideoBinding(id);
        if (!bvid.equals(binding.getBvid())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "只能读取当前任务已绑定的视频反馈");
        }
        if (request.maxComments() == 0 && request.maxDanmaku() == 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请至少读取一种反馈，评论数和弹幕数不能同时为 0");
        }
        CreatorFeedbackFetchRequest input = new CreatorFeedbackFetchRequest(
                bvid, request.maxComments(), request.maxRepliesPerComment(), request.maxDanmaku(), request.format());
        Job job = new Job(UUID.randomUUID().toString(), id, requestKey, bvid, binding.getBindingId(),
                binding.getPublishedVersionId(), writeFetchJson(input), Status.QUEUED, null, null, null);
        return transactionTemplate.execute(status -> {
            lockFeedbackTask(id);
            requireFetchBinding(job);
            Optional<Job> previous = fetchJobMapper.findByRequest(id, requestKey);
            if (previous.isPresent()) {
                Job accepted = previous.get();
                if (!input.equals(readFetchJson(accepted.requestJson(), CreatorFeedbackFetchRequest.class))) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "读取参数有变化，请重新提交");
                }
                return accepted;
            }
            if (fetchJobMapper.findCurrent(id).map(current -> current.status().isActive()).orElse(false)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "此项目正在读取反馈");
            }
            fetchJobMapper.dismissCurrent(id);
            fetchJobMapper.enqueue(job);
            // 同步接口仍直接返回读取结果，共用项目内的防重复和写入顺序。
            if (runNow && fetchJobMapper.claim(job.jobId()) == 0) throw stoppedFetch();
            return job;
        });
    }

    CreatorFeedbackFetchResponse runFetchJob(Job job) {
        try {
            if (!fetchJobMapper.isRunning(job.jobId())) throw stoppedFetch();
            getTaskReadyForFeedback(job.taskId());
            requireFetchBinding(job);
            return collectAndImport(job);
        } catch (ResponseStatusException exception) {
            fetchJobMapper.fail(job.jobId(), TextUtil.abbreviateWithSuffix(
                    TextUtil.trimToDefault(exception.getReason(), "读取反馈失败"), 600, "…"));
            throw exception;
        } catch (RuntimeException exception) {
            fetchJobMapper.fail(job.jobId(), "保存读取结果失败，可以重新读取。");
            throw exception;
        }
    }

    private CreatorFeedbackFetchResponse collectAndImport(Job job) {
        CreatorFeedbackFetchRequest request = readFetchJson(job.requestJson(), CreatorFeedbackFetchRequest.class);
        String bvid = job.bvid();
        Path projectRoot = resolveProjectRoot();
        Path scriptPath = resolveRelativePath(projectRoot, FEEDBACK_SCRIPT_PATH);
        Path outputDir = resolveFeedbackOutputDir(projectRoot);

        runFeedbackScript(projectRoot, scriptPath, outputDir, bvid, request,
                () -> fetchJobMapper.isRunning(job.jobId()));
        if (fetchJobMapper.beginImport(job.jobId()) == 0) throw stoppedFetch();

        List<String> warnings = new ArrayList<>();
        JsonNode payload = readFeedbackJson(readGeneratedText(outputDir.resolve(bvid + "_feedback.json")));
        ImportedFeedback imported = readScriptFeedback(payload, warnings);
        List<CreatorFeedbackItemRecord> items = limitImportedItems(imported.items(), warnings);
        validateFetchedFeedback(job.bvid(), request, payload, items.isEmpty(), warnings);
        int classificationCount = prepareImportedItems(job.taskId(), items);
        List<String> files = listGeneratedOutputFiles(outputDir, bvid, request.format());
        return transactionTemplate.execute(status -> {
            String id = job.taskId();
            lockFeedbackTask(id);
            requireFetchBinding(job);
            if (!fetchJobMapper.isRunning(job.jobId())) throw stoppedFetch();
            // 新发布视频可能还没有评论，空样本也有正常回执，但不会替换已有分析和明细。
            CreatorFeedbackImportResponse counts = items.isEmpty()
                    ? new CreatorFeedbackImportResponse(id, 0, 0, false, warnings)
                    : persistImportedFeedback(id, items, classificationCount, imported.metric(),
                            "从 B 站视频 " + bvid + " 读取", warnings);
            CreatorFeedbackFetchResponse result = new CreatorFeedbackFetchResponse(
                    id, bvid, outputDir.toString(), files,
                    counts.commentCount(), counts.danmakuCount(), counts.metricImported(), counts.warnings());
            if (fetchJobMapper.complete(job.jobId(), writeFetchJson(result)) == 0) throw stoppedFetch();
            return result;
        });
    }

    private void requireFetchBinding(Job job) {
        TaskVideoBindingRecord binding = getBoundVideoBinding(job.taskId());
        if (!job.bvid().equals(binding.getBvid()) || !Objects.equals(job.bindingId(), binding.getBindingId())
                || !Objects.equals(job.publishedVersionId(), binding.getPublishedVersionId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "已发布视频发生变化，请按当前绑定重新读取");
        }
    }

    private ResponseStatusException stoppedFetch() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "反馈读取已停止");
    }

    private CreatorFeedbackFetchJobResponse toFetchJobResponse(Job job) {
        return new CreatorFeedbackFetchJobResponse(job.jobId(), job.bvid(), job.status(),
                job.resultJson() == null ? null : readFetchJson(job.resultJson(), CreatorFeedbackFetchResponse.class),
                job.errorMessage(), job.finishedAt());
    }

    private String writeFetchJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "保存反馈读取记录失败", exception);
        }
    }

    private <T> T readFetchJson(String json, Class<T> type) {
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException exception) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "无法读取反馈采集记录", exception);
        }
    }

    /**
     * 获取反馈仪表盘数据（复盘页核心数据源）。
     * <p>
     * 仪表盘从已落库明细恢复，不依赖上传请求的临时状态——这样页面刷新后也能稳定展示。
     * 返回数据含：评论/弹幕计数、噪声统计、视频指标、分类分布、情绪分布、关键词热度、
     * 弹幕时间线、热门评论列表、最近明细列表。
     *
     * @param taskId 创作任务 ID
     * @return 仪表盘聚合数据
     * @throws ResponseStatusException 404 任务不存在或明细未导入
     */
    @Transactional(readOnly = true)
    public CreatorFeedbackDashboardResponse getDashboard(String taskId) {
        getTaskRecord(taskId);
        // 仪表盘从已落库明细恢复，不依赖上传请求的临时状态，页面刷新后也能稳定展示。
        List<CreatorFeedbackItemRecord> items = creatorFeedbackMapper.listItemsByTaskId(taskId.trim(), DASHBOARD_ITEM_LIMIT);
        if (items.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "评论弹幕明细不存在，请先导入样例文件");
        }

        List<String> warnings = new ArrayList<>();
        if (items.size() >= DASHBOARD_ITEM_LIMIT) {
            warnings.add("关键词和弹幕时间线最多统计最近 " + DASHBOARD_ITEM_LIMIT + " 条明细。原始反馈可查看完整明细。");
        }
        CreatorFeedbackMetricResponse metric = creatorFeedbackMapper.findMetricByTaskId(taskId.trim())
                .map(this::toMetricResponse)
                .orElse(null);
        if (metric == null) {
            warnings.add("当前任务没有导入视频基础指标，指标区域会保持为空。");
        }

        List<CreatorFeedbackItemResponse> recentItems = items.stream()
                .limit(DASHBOARD_RECENT_LIMIT)
                .map(this::toItemResponse)
                .toList();
        List<CreatorFeedbackItemResponse> topCommentItems = creatorFeedbackMapper
                .listTopCommentItemsByTaskId(taskId.trim(), DASHBOARD_TOP_COMMENT_LIMIT)
                .stream()
                .map(this::toItemResponse)
                .toList();

        List<CreatorFeedbackDashboardStatRecord> dashboardStats = creatorFeedbackMapper.listDashboardStats(taskId.trim());

        return new CreatorFeedbackDashboardResponse(
                taskId.trim(),
                countDashboardStat(dashboardStats, "SOURCE", "COMMENT"),
                countDashboardStat(dashboardStats, "SOURCE", "DANMAKU"),
                countDashboardStat(dashboardStats, "NOISE", "NOISE"),
                metric,
                toStatResponses(dashboardStatsByScope(dashboardStats, "COMMENT_CATEGORY")),
                toStatResponses(dashboardStatsByScope(dashboardStats, "DANMAKU_CATEGORY")),
                toStatResponses(dashboardStatsByScope(dashboardStats, "SENTIMENT")),
                buildKeywordStats(items),
                buildDanmakuTimeline(items),
                topCommentItems,
                recentItems,
                warnings,
                classificationMapper.findStatus(taskId.trim()).orElse(null)
        );
    }

    public Optional<CreatorFeedbackClassificationResponse> getClassification(String taskId) {
        return classificationMapper.findStatus(getTaskRecord(taskId).getTaskId());
    }

    @Transactional
    public Optional<CreatorFeedbackClassificationResponse> retryClassification(String taskId) {
        String id = getTaskReadyForFeedback(taskId).getTaskId();
        lockFeedbackTask(id);
        classificationMapper.retry(id, UUID.randomUUID().toString());
        return classificationMapper.findStatus(id);
    }

    @Transactional(readOnly = true)
    public CreatorFeedbackItemsPage listItems(String taskId, CreatorFeedbackItemFilter filter, int requestedPage, int size) {
        String id = getTaskRecord(taskId).getTaskId();
        long total = creatorFeedbackMapper.countFilteredItems(id, filter);
        if (total == 0) return new CreatorFeedbackItemsPage(List.of(), 0, 1, size);
        // 重新导入后页数可能变少，回到仍有数据的最后一页。
        int page = (int) Math.min(requestedPage, (total - 1) / size + 1);
        long offset = (long) (page - 1) * size;
        var items = creatorFeedbackMapper.listFilteredItems(id, filter, size, offset)
                .stream().map(this::toItemResponse).toList();
        return new CreatorFeedbackItemsPage(items, total, page, size);
    }

    /**
     * 反馈追问对话（用户基于分析报告和明细向 AI 提问）。
     * <p>
     * 核心流程分为两个阶段，各自包裹在独立的 LlmUsageContext 中便于追踪：
     * <ol>
     *   <li><b>证据检索</b>：委托 CreatorFeedbackEvidenceRetrievalService 选出与问题相关的证据条目</li>
     *   <li><b>LLM 回答</b>：将报告上下文 + 证据条目 + 用户问题拼接为 prompt，调用 LLM 生成回答</li>
     * </ol>
     * <p>
     * 响应中携带检索模式（VECTOR/SQL/VECTOR_WITH_SQL_FALLBACK）、Token 用量、模型名称等，
     * 用于前端展示和 Langfuse 可观测。
     *
     * @param taskId 创作任务 ID
     * @param request 追问请求，含用户问题
     * @return 追问回答 + 证据来源 + 用量统计
     * @throws ResponseStatusException 400 报告未生成且无明细，404 任务不存在
     */
    public CreatorFeedbackChatResponse chat(String taskId, CreatorFeedbackChatRequest request) {
        CreatorTaskRecord taskRecord = getTaskRecord(taskId);
        CreatorFeedbackReportRecord reportRecord = creatorFeedbackMapper.findReportByTaskId(taskRecord.getTaskId())
                .orElse(null);
        List<CreatorFeedbackItemRecord> items = creatorFeedbackMapper.listItemsByTaskId(
                taskRecord.getTaskId(),
                DASHBOARD_ITEM_LIMIT
        );
        if (reportRecord == null && items.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请先生成反馈报告或导入评论弹幕明细");
        }

        // 证据选择交给检索服务：内部根据 RAG 开关和 Milvus 可用性决定走向量检索还是 SQL 轻量匹配，
        // 但无论哪条路径，返回的 evidenceRecords 都来自 MySQL 当前有效明细，保证证据是事实而非向量库脏数据。
        CreatorFeedbackEvidenceRetrievalResult retrievalResult;
        try (LlmUsageContext.UsageScope ignored = LlmUsageContext.open(taskRecord.getTaskId(), "反馈追问证据检索")) {
            retrievalResult = evidenceRetrievalService.retrieve(taskRecord.getTaskId(), request.question(), items);
        }
        List<CreatorFeedbackItemRecord> evidenceRecords = retrievalResult.evidenceRecords();
        LlmCallResult llmCallResult;
        try (LlmUsageContext.UsageScope ignored = LlmUsageContext.open(taskRecord.getTaskId(), "反馈追问回答")) {
            llmCallResult = llmService.chatWithUsage(
                    buildChatSystemPrompt(),
                    buildChatUserPrompt(taskRecord, reportRecord, evidenceRecords, request.question())
            );
        }
        return new CreatorFeedbackChatResponse(
                taskRecord.getTaskId(),
                request.question().trim(),
                normalizeChatAnswer(llmCallResult.content()),
                evidenceRecords.stream().map(this::toItemResponse).toList(),
                reportRecord != null,
                retrievalResult.retrievalMode(),
                retrievalResult.ragEnabled(),
                llmCallResult.modelName(),
                llmCallResult.promptTokens(),
                llmCallResult.completionTokens(),
                llmCallResult.totalTokens(),
                llmCallResult.elapsedMs(),
                LocalDateTime.now()
        );
    }

    /**
     * 导入反馈文本的核心编排方法（上传文件和脚本采集共用）。
     * <p>
     * 处理流程：
     * <ol>
     *   <li>解析文本（JSON 或 TXT 格式）为明细列表</li>
     *   <li>截断超出限制的明细条数</li>
     *   <li>应用任务 ID 与规则前置过滤（不需要模型）</li>
     *   <li>在事务外触发 LLM 批量分类（失败自动降级关键词规则）</li>
     *   <li>短事务内覆盖式导入：软删除旧明细 → 批量插入新明细 → 更新指标（如有）</li>
     *   <li>回填旧分析入口的样例文本（兼容旧接口）</li>
     * </ol>
     * <p>
     * 为什么每次导入都覆盖旧明细：为了让仪表盘、分析报告和手动粘贴入口看到同一批样例，
     * 避免数据来源不一致导致的"仪表盘显示 200 条新明细，但旧分析入口仍用旧样例"这种断层。
     * <p>
     * 事务边界：分类是一次或多次模型调用，必须放在事务外；写库阶段的软删除与批量插入必须同一事务，
     * 否则用户可能看到"旧明细已删、新明细没进来"的空窗。
     *
     * @param taskId 创作任务 ID
     * @param fileName 导入文件名（用于判断 JSON 还是 TXT 解析路径）
     * @param text 原始文本内容
     * @return 导入结果统计
     */
    private CreatorFeedbackImportResponse importFeedbackText(String taskId, String fileName, String text) {
        List<String> warnings = new ArrayList<>();
        ImportedFeedback importedFeedback = parseImportedFeedback(fileName, text, warnings);
        List<CreatorFeedbackItemRecord> items = limitImportedItems(importedFeedback.items(), warnings);
        if (items.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "导入文件没有可用的评论或弹幕内容");
        }

        int classificationCount = prepareImportedItems(taskId, items);

        CreatorFeedbackImportResponse importResponse = transactionTemplate.execute(status -> {
            lockFeedbackTask(taskId);
            fetchJobMapper.dismissCurrent(taskId);
            return persistImportedFeedback(taskId, items, classificationCount, importedFeedback.metric(),
                    "从用户上传文件 " + fileName + " 导入", warnings);
        });
        if (importResponse == null) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "评论弹幕导入事务没有返回结果");
        }
        return importResponse;
    }

    /**
     * 短事务内的导入落库：先软删旧明细再插入新批次，最后回填旧入口样例并让下游结论失效。
     */
    private CreatorFeedbackImportResponse persistImportedFeedback(String taskId,
                                                                 List<CreatorFeedbackItemRecord> items,
                                                                 int classificationCount,
                                                                 CreatorFeedbackMetricRecord metric,
                                                                 String sourceDescription,
                                                                 List<String> warnings) {
        // 每次导入都让新批次覆盖旧明细，是为了让仪表盘、旧分析入口和当前页面看到同一批样例。
        creatorFeedbackMapper.softDeleteItemsByTaskId(taskId);
        creatorFeedbackMapper.softDeleteMetricByTaskId(taskId);
        for (CreatorFeedbackItemRecord item : items) {
            creatorFeedbackMapper.insertItem(item);
        }
        if (metric != null) {
            metric.setTaskId(taskId);
            creatorFeedbackMapper.upsertMetric(metric);
        }
        // 旧 LLM 分析接口仍读取整段样例；这里回填旧表，是为了让"导入后直接分析反馈"这条链路不断。
        upsertLegacyFeedbackFromItems(taskId, sourceDescription, items);
        invalidateAfterFeedbackChange(taskId);
        // 分类队列和原文同事务写入，防止页面看到没有对应明细的作业。
        if (classificationCount > 0) {
            classificationMapper.enqueue(taskId, UUID.randomUUID().toString(), classificationCount);
        } else {
            classificationMapper.clear(taskId);
        }

        int commentCount = countBySource(items, "COMMENT");
        int danmakuCount = countBySource(items, "DANMAKU");
        return new CreatorFeedbackImportResponse(
                taskId,
                commentCount,
                danmakuCount,
                metric != null,
                warnings
        );
    }

    /**
     * 从用户输入中提取有效 BV 号。
     * <p>
     * 使用正则 Pattern 而非 startsWith 匹配——因为用户可能粘贴完整的视频链接
     * 或在其前后带空格/描述性文字。
     *
     * @param value 用户原始输入（纯 BV 号或含 BV 号的文本）
     * @return 提取到的 BV 号
     * @throws ResponseStatusException 400 未识别到有效 BV 号
     */
    private String extractBvid(String value) {
        if (TextUtil.isBlank(value)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "没有识别到有效 BV 号");
        }
        Matcher matcher = BVID_PATTERN.matcher(value);
        if (!matcher.find()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "没有识别到有效 BV 号");
        }
        return matcher.group();
    }

    /**
     * 定位项目根目录（用于找到 Python 采集脚本）。
     * <p>
     * 候选路径来源：
     * <ol>
     *   <li>user.dir（当前工作目录）</li>
     *   <li>classpath 位置（从 JAR/WAR 部署路径反推）</li>
     * </ol>
     * 对每个候选路径向上遍历父目录，找到包含 integrations/bilibili/bilibili_feedback_fetcher.py 的那一级作为项目根目录。
     * 这种向上查找策略兼容 IDE 内部运行（working directory 在子模块）和 JAR 部署两种场景。
     *
     * @return 项目根目录 Path
     * @throws ResponseStatusException 500 找不到脚本
     */
    Path resolveProjectRoot() {
        for (Path candidate : collectProjectRootCandidates()) {
            Path cursor = candidate;
            while (cursor != null) {
                if (Files.isRegularFile(resolveRelativePath(cursor, FEEDBACK_SCRIPT_PATH))) {
                    return cursor;
                }
                cursor = cursor.getParent();
            }
        }
        throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "没有找到项目内 B 站评论弹幕采集脚本");
    }

    private Set<Path> collectProjectRootCandidates() {
        Set<Path> candidates = new LinkedHashSet<>();
        addCandidate(candidates, Path.of("").toAbsolutePath());
        try {
            Path codeLocation = Path.of(
                    CreatorFeedbackService.class.getProtectionDomain().getCodeSource().getLocation().toURI()
            );
            addCandidate(candidates, codeLocation);
        } catch (Exception exception) {
            // classpath 位置只是兜底线索，失败时继续使用 user.dir，避免因为诊断路径异常影响业务请求。
        }
        return candidates;
    }

    private void addCandidate(Set<Path> candidates, Path candidate) {
        if (candidate == null) {
            return;
        }
        candidates.add(candidate.toAbsolutePath().normalize());
    }

    private Path resolveFeedbackOutputDir(Path projectRoot) {
        Path outputDir = resolveRelativePath(projectRoot, FEEDBACK_EXPORT_PATH);
        if (!outputDir.startsWith(projectRoot)) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "评论弹幕输出目录不在项目根目录下");
        }
        try {
            // 每次采集独享目录，避免同一 BV 的并发请求覆盖彼此的样本；返回路径仍可供用户查看。
            Files.createDirectories(outputDir);
            return Files.createTempDirectory(outputDir, "fetch-");
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "创建评论弹幕输出目录失败");
        }
    }

    /**
     * 在基准路径所属的文件系统内解析相对路径。
     *
     * 可执行 JAR 的类加载位置可能来自 JAR 文件系统，旧实现不能直接与默认文件系统创建的 Path 组合；
     * 固定相对路径字符串交给基准路径解析，避免项目根探测因 Provider 不一致提前中断。
     */
    private static Path resolveRelativePath(Path basePath, String relativePath) {
        return basePath.resolve(relativePath).normalize();
    }

    /**
     * 执行 B 站评论弹幕采集 Python 脚本。
     * <p>
     * 脚本执行设置总超时 180 秒——B 站 API 限速和网络波动可能导致单个 BV 采集耗时数分钟。
     * 超时后强制销毁进程，防止僵尸进程占用后端线程。
     * 退出码非 0 时读取 stderr 拼接的错误信息返回给前端，便于定位脚本层问题。
     * <p>
     * ProcessBuilder.directory 设为项目根目录，保证脚本内部的相对路径引用（如配置文件）正确解析。
     *
     * @param projectRoot 项目根目录
     * @param scriptPath 脚本路径
     * @param outputDir 输出目录
     * @param bvid BV 号
     * @param request 采集请求参数（最大评论数、弹幕数、格式）
     * @param running 作业未停止且仍在有效期内
     * @throws ResponseStatusException 500 脚本不存在或 Python 不可用，502 脚本执行失败，504 超时
     */
    private void runFeedbackScript(Path projectRoot,
                                   Path scriptPath,
                                   Path outputDir,
                                   String bvid,
                                   CreatorFeedbackFetchRequest request,
                                   BooleanSupplier running) {
        if (!Files.isRegularFile(scriptPath)) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "B 站评论弹幕采集脚本不存在");
        }
        List<String> command = List.of(
                "python",
                scriptPath.toString(),
                bvid,
                "--output-dir",
                outputDir.toString(),
                "--max-comments",
                String.valueOf(request.maxComments()),
                "--max-replies-per-comment",
                String.valueOf(request.maxRepliesPerComment()),
                "--max-danmaku",
                String.valueOf(request.maxDanmaku()),
                "--format",
                request.format()
        );
        ProcessBuilder processBuilder = new ProcessBuilder(command);
        processBuilder.directory(projectRoot.toFile());
        processBuilder.redirectErrorStream(true);
        processBuilder.environment().put("PYTHONIOENCODING", "utf-8");
        Path logPath = outputDir.resolve(".collector.log");
        // 先重定向输出，避免 stdout 管道写满时脚本和等待它退出的线程相互阻塞。
        processBuilder.redirectOutput(logPath.toFile());

        Process process = null;
        try {
            if (!running.getAsBoolean()) throw stoppedFetch();
            process = processBuilder.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SCRIPT_TIMEOUT_SECONDS);
            while (!process.waitFor(1, TimeUnit.SECONDS)) {
                if (!running.getAsBoolean()) throw stoppedFetch();
                if (System.nanoTime() >= deadline) {
                    throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "B 站反馈读取超时，可以重新读取");
                }
            }
            if (process.exitValue() != 0) {
                try (var stream = Files.newInputStream(logPath)) {
                    String scriptOutput = new String(stream.readNBytes(4096), StandardCharsets.UTF_8);
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                            "B 站反馈读取失败：" + normalizeScriptOutput(scriptOutput));
                }
            }
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "执行 Python 脚本失败，请确认本机 python 命令可用");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "B 站评论弹幕采集脚本被中断");
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            try {
                Files.deleteIfExists(logPath);
            } catch (IOException ignored) {
                // 子进程刚停止时文件句柄可能尚未释放，不影响已记录的读取结果。
            }
        }
    }

    private String readGeneratedText(Path jsonPath) {
        if (!Files.isRegularFile(jsonPath)) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "脚本没有生成可导入的 JSON 文件");
        }
        try {
            if (Files.size(jsonPath) > GENERATED_FILE_MAX_SIZE) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "脚本生成的 JSON 文件不能超过20MB");
            }
            String text = Files.readString(jsonPath, StandardCharsets.UTF_8);
            if (TextUtil.isBlank(text)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "脚本生成的 JSON 文件内容为空");
            }
            return text;
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "读取脚本生成的 JSON 文件失败");
        }
    }

    private List<String> listGeneratedOutputFiles(Path outputDir, String bvid, String format) {
        List<Path> paths = new ArrayList<>();
        paths.add(outputDir.resolve(bvid + "_feedback.json").normalize());
        if ("both".equals(format)) {
            paths.add(outputDir.resolve(bvid + "_feedback.txt").normalize());
        }
        return paths.stream()
                .filter(Files::isRegularFile)
                .map(Path::toString)
                .toList();
    }

    private String normalizeScriptOutput(String scriptOutput) {
        if (TextUtil.isBlank(scriptOutput)) {
            return "脚本没有返回错误详情";
        }
        String normalized = scriptOutput.replaceAll("\\s+", " ").trim();
        return TextUtil.abbreviateWithSuffix(normalized, 500, "...");
    }

    /**
     * 获取已完成发布前媒体门禁的任务。
     * <p>
     * 先检查总开关，保持关闭能力时不读取任务、不运行脚本、不调用模型的原子拒绝语义；
     * 再按任务真实归属检查成片状态，避免仅因全局开关开启就跳过试映进入反馈。
     */
    private CreatorTaskRecord getTaskReadyForFeedback(String taskId) {
        mediaWorkflowGateService.ensureMediaEnabled("观众反馈");
        CreatorTaskRecord taskRecord = getTaskRecord(taskId);
        mediaWorkflowGateService.ensureReadyForPostPublish(
                taskRecord.getTaskId(),
                taskRecord.getUserId(),
                "观众反馈"
        );
        getBoundVideoBinding(taskRecord.getTaskId());
        return taskRecord;
    }

    private CreatorTaskRecord lockFeedbackTask(String taskId) {
        return creatorTaskMapper.lockTaskForDeletion(taskId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "创作任务不存在"));
    }

    /**
     * 反馈原始数据变化后，旧反馈报告及其全部下游结论都必须失效。
     */
    private void invalidateAfterFeedbackChange(String taskId) {
        reviewInvalidationMapper.invalidateFeedbackReport(taskId);
        invalidateAfterFeedbackAnalysis(taskId);
        creatorTaskMapper.updateTaskStatus(taskId, CreatorTaskStatus.FEEDBACK_COLLECTING.name());
    }

    /**
     * 反馈分析结果变化时只清理依赖它的下游结果，当前反馈报告由调用方随后覆盖。
     */
    private void invalidateAfterFeedbackAnalysis(String taskId) {
        reviewInvalidationMapper.invalidateCompetitorReport(taskId);
        reviewInvalidationMapper.invalidateCreatorReport(taskId);
        reviewInvalidationMapper.invalidateGeneratedPreference(taskId);
    }

    /**
     * 获取已完成归属校验的任务视频绑定。
     * 反馈属于实际发布后的链路，因此 WAITING_VERIFY 和异常状态都不能提前写入反馈数据。
     */
    private TaskVideoBindingRecord getBoundVideoBinding(String taskId) {
        return creatorBilibiliMapper.findBindingByTaskId(taskId)
                .filter(binding -> "BOUND".equals(binding.getBindingStatus()))
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.CONFLICT,
                        "请先完成已发布视频的BV绑定和归属校验，再进入观众反馈"
                ));
    }

    private CreatorTaskRecord getTaskRecord(String taskId) {
        return creatorTaskMapper.findTaskByTaskId(taskId.trim())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "创作任务不存在"));
    }

    private void validateImportFile(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "导入文件不能为空");
        }
        if (file.getSize() > IMPORT_FILE_MAX_SIZE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "导入文件不能超过5MB");
        }
        String fileName = normalizeFileName(file.getOriginalFilename());
        if (!fileName.endsWith(".json") && !fileName.endsWith(".txt")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "第一版只支持 JSON 或 TXT 文件");
        }
    }

    private String normalizeFileName(String fileName) {
        if (TextUtil.isBlank(fileName)) {
            return "uploaded_feedback.txt";
        }
        return fileName.trim().toLowerCase(Locale.ROOT);
    }

    private String readUploadText(MultipartFile file) {
        try {
            String text = new String(file.getBytes(), StandardCharsets.UTF_8);
            if (TextUtil.isBlank(text)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "导入文件内容不能为空");
            }
            return text;
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "导入文件读取失败");
        }
    }

    /**
     * 解析导入的反馈文本，根据文件名和内容判断解析路径。
     * <p>
     * 判断逻辑：JSON 是脚本输出的稳定契约（含结构化字段和指标），TXT 是人工可读格式，
     * 所以以文件扩展名和内容首字符作为分流依据——.json 结尾或以 "{" 开头走 JSON 解析，
     * 否则走 TXT 兼容解析。
     *
     * @param fileName 文件名（用于判断扩展名）
     * @param text 文件原始文本内容
     * @param warnings 警告收集列表（原地追加）
     * @return 解析后的反馈（含明细列表和可能的指标记录）
     */
    private ImportedFeedback parseImportedFeedback(String fileName, String text, List<String> warnings) {
        // JSON 是脚本输出的稳定契约；TXT 只是人工可读格式，所以只能作为兼容入口处理。
        if (fileName.endsWith(".json") || text.trim().startsWith("{")) {
            return parseScriptJson(text, warnings);
        }
        return parseTextFeedback(text, warnings);
    }

    private ImportedFeedback parseScriptJson(String text, List<String> warnings) {
        return readScriptFeedback(readFeedbackJson(text), warnings);
    }

    private JsonNode readFeedbackJson(String text) {
        try {
            return objectMapper.readTree(text);
        } catch (JsonProcessingException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "JSON 文件格式不正确");
        }
    }

    private ImportedFeedback readScriptFeedback(JsonNode rootNode, List<String> warnings) {
        List<CreatorFeedbackItemRecord> items = new ArrayList<>();
        readJsonWarnings(rootNode, warnings);
        readJsonComments(rootNode.path("comments").path("rootComments"), items);
        readJsonDanmaku(rootNode.path("danmaku").path("pages"), items);
        return new ImportedFeedback(items, buildMetricRecord(rootNode));
    }

    private void validateFetchedFeedback(String bvid, CreatorFeedbackFetchRequest request, JsonNode payload,
                                         boolean empty, List<String> warnings) {
        String returnedBvid = TextUtil.trimToNull(payload.path("video").path("bvid").asText(null));
        if (returnedBvid != null && !bvid.equals(returnedBvid)) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "B 站返回了不同视频的数据，请重新读取");
        }
        JsonNode comments = payload.path("comments");
        JsonNode danmaku = payload.path("danmaku");
        if ((request.maxComments() > 0 && !comments.path("rootComments").isArray())
                || (request.maxDanmaku() > 0 && !danmaku.path("pages").isArray())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "B 站采集结果缺少评论或弹幕数据");
        }
        boolean commentFailure = request.maxComments() > 0
                && ("FAILED".equals(comments.path("status").asText()) || comments.hasNonNull("emptyReason"));
        String danmakuStatus = danmaku.path("status").asText();
        boolean danmakuFailure = request.maxDanmaku() > 0 && ("FAILED".equals(danmakuStatus) || "PARTIAL".equals(danmakuStatus));
        if (commentFailure || danmakuFailure) {
            String message = commentFailure && danmakuFailure ? "评论和弹幕未能读取"
                    : commentFailure ? "评论未能读取" : "有弹幕未能读取";
            if (empty) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, message + "，请稍后重新读取");
            if (warnings.isEmpty()) warnings.add(message + "，已保存本次读取到的明细");
        }
    }

    private void readJsonWarnings(JsonNode rootNode, List<String> warnings) {
        JsonNode warningNodes = rootNode.path("warnings");
        if (!warningNodes.isArray()) {
            return;
        }
        for (JsonNode warningNode : warningNodes) {
            if (warningNode.isTextual() && TextUtil.hasText(warningNode.asText())) {
                warnings.add(warningNode.asText());
            }
        }
    }

    private void readJsonComments(JsonNode rootComments, List<CreatorFeedbackItemRecord> items) {
        if (!rootComments.isArray()) {
            return;
        }
        for (JsonNode commentNode : rootComments) {
            addJsonCommentItem(commentNode, items);
            JsonNode replyComments = commentNode.path("replyComments");
            if (!replyComments.isArray()) {
                continue;
            }
            for (JsonNode replyNode : replyComments) {
                addJsonCommentItem(replyNode, items);
            }
        }
    }

    private void addJsonCommentItem(JsonNode commentNode, List<CreatorFeedbackItemRecord> items) {
        String content = TextUtil.trimToNull(commentNode.path("message").asText(null));
        if (content == null) {
            return;
        }
        items.add(newItem(
                "COMMENT",
                nullableText(commentNode.path("rpid")),
                content,
                TextUtil.trimToNull(commentNode.path("ctimeText").asText(null)),
                nullableLong(commentNode.path("like")),
                firstNullableInteger(commentNode.path("replyCount"), commentNode.path("rcount"))
        ));
    }

    private void readJsonDanmaku(JsonNode pages, List<CreatorFeedbackItemRecord> items) {
        if (!pages.isArray()) {
            return;
        }
        for (JsonNode pageNode : pages) {
            JsonNode danmakuItems = pageNode.path("items");
            if (!danmakuItems.isArray()) {
                continue;
            }
            for (JsonNode danmakuNode : danmakuItems) {
                String content = TextUtil.trimToNull(danmakuNode.path("text").asText(null));
                if (content == null) {
                    continue;
                }
                items.add(newItem(
                        "DANMAKU",
                        TextUtil.trimToNull(danmakuNode.path("danmakuId").asText(null)),
                        content,
                        TextUtil.trimToNull(danmakuNode.path("progressText").asText(null)),
                        null,
                        null
                ));
            }
        }
    }

    private CreatorFeedbackMetricRecord buildMetricRecord(JsonNode rootNode) {
        JsonNode statNode = rootNode.path("video").path("stat");
        if (!statNode.isObject()) {
            return null;
        }
        CreatorFeedbackMetricRecord record = new CreatorFeedbackMetricRecord();
        record.setMetricId(UUID.randomUUID().toString());
        record.setViewCount(nullableLong(statNode.path("view")));
        record.setFavoriteCount(nullableLong(statNode.path("favorite")));
        record.setCoinCount(nullableLong(statNode.path("coin")));
        record.setLikeCount(nullableLong(statNode.path("like")));
        record.setShareCount(nullableLong(statNode.path("share")));
        record.setSource(TextUtil.trimToDefault(rootNode.path("source").asText(null), "uploaded_json"));
        if (record.getViewCount() == null
                && record.getFavoriteCount() == null
                && record.getCoinCount() == null
                && record.getLikeCount() == null
                && record.getShareCount() == null) {
            return null;
        }
        return record;
    }

    private ImportedFeedback parseTextFeedback(String text, List<String> warnings) {
        List<CreatorFeedbackItemRecord> items = new ArrayList<>();
        String section = "";
        TextCommentMetadata pendingCommentMetadata = null;
        // TXT 没有可靠 schema，只按脚本文本标题切换区块，避免用复杂正则制造难以解释的误解析。
        for (String rawLine : text.split("\\R")) {
            String line = rawLine.trim();
            if (line.startsWith("## 评论样例")) {
                section = "COMMENT";
                pendingCommentMetadata = null;
                continue;
            }
            if (line.startsWith("## 弹幕样例")) {
                section = "DANMAKU";
                pendingCommentMetadata = null;
                continue;
            }
            if (line.startsWith("## ")) {
                section = "";
                pendingCommentMetadata = null;
                continue;
            }
            if (line.isBlank() || line.startsWith("#") || section.isBlank()) {
                continue;
            }
            if ("COMMENT".equals(section)) {
                pendingCommentMetadata = addTextCommentItem(line, pendingCommentMetadata, items);
            }
            if ("DANMAKU".equals(section)) {
                addTextDanmakuItem(line, items);
            }
        }
        warnings.add("TXT 导入只能按区块和行做基础解析，建议优先上传脚本生成的 JSON 文件。");
        return new ImportedFeedback(items, null);
    }

    private TextCommentMetadata addTextCommentItem(String line,
                                                   TextCommentMetadata pendingMetadata,
                                                   List<CreatorFeedbackItemRecord> items) {
        if (line.startsWith("主楼评论数") || line.startsWith("####")) {
            return pendingMetadata;
        }
        TextCommentMetadata currentMetadata = parseTextCommentMetadata(line);
        String content = line;
        int markerIndex = line.indexOf("赞：");
        if (markerIndex >= 0) {
            content = line.substring(markerIndex + 2).trim();
        }
        content = content.replaceFirst("^\\d+\\.\\s*", "").trim();
        if (!TextUtil.hasText(content) && currentMetadata != null) {
            return currentMetadata;
        }
        if (pendingMetadata != null && markerIndex < 0) {
            currentMetadata = pendingMetadata;
        }
        if (TextUtil.hasText(content)) {
            items.add(newItem(
                    "COMMENT",
                    null,
                    content,
                    currentMetadata == null ? null : currentMetadata.occurTimeText(),
                    currentMetadata == null ? null : currentMetadata.likeCount(),
                    null
            ));
        }
        return null;
    }

    private void addTextDanmakuItem(String line, List<CreatorFeedbackItemRecord> items) {
        String occurTimeText = null;
        String content = line;
        if (line.startsWith("[") && line.contains("]")) {
            int endIndex = line.indexOf(']');
            occurTimeText = line.substring(1, endIndex).trim();
            content = line.substring(endIndex + 1).trim();
        }
        if (TextUtil.hasText(content)) {
            items.add(newItem("DANMAKU", null, content, occurTimeText, null, null));
        }
    }

    private TextCommentMetadata parseTextCommentMetadata(String line) {
        int markerIndex = line.indexOf("赞：");
        if (markerIndex < 0) {
            return null;
        }
        String metadataPart = line.substring(0, markerIndex);
        String[] parts = metadataPart.split("·");
        String occurTimeText = null;
        if (parts.length >= 2) {
            occurTimeText = TextUtil.trimToNull(parts[parts.length - 2]);
        }
        String likeText = parts.length >= 1 ? parts[parts.length - 1] : metadataPart;
        String numericText = likeText.replace("赞", "").replaceAll("[^0-9]", "").trim();
        Long likeCount = null;
        if (TextUtil.hasText(numericText)) {
            try {
                likeCount = Long.parseLong(numericText);
            } catch (NumberFormatException exception) {
                likeCount = null;
            }
        }
        return new TextCommentMetadata(likeCount, occurTimeText);
    }

    private List<CreatorFeedbackItemRecord> limitImportedItems(List<CreatorFeedbackItemRecord> items,
                                                               List<String> warnings) {
        if (items.size() <= IMPORT_ITEM_MAX_COUNT) {
            return items;
        }
        warnings.add("文件超过单次导入范围，本次保留最先读取的 " + IMPORT_ITEM_MAX_COUNT + " 条明细。");
        return new ArrayList<>(items.subList(0, IMPORT_ITEM_MAX_COUNT));
    }

    private CreatorFeedbackItemRecord newItem(String sourceType,
                                              String sourceId,
                                              String content,
                                              String occurTimeText,
                                              Long likeCount,
                                              Integer replyCount) {
        CreatorFeedbackItemRecord record = new CreatorFeedbackItemRecord();
        record.setItemId(UUID.randomUUID().toString());
        record.setSourceType(sourceType);
        record.setSourceId(sourceId);
        record.setContent(content);
        record.setOccurTimeText(occurTimeText);
        record.setLikeCount(likeCount);
        record.setReplyCount(replyCount);
        return record;
    }

    /** 标记噪声并给有效明细加上初始标签，返回待模型分类的条数。 */
    private int prepareImportedItems(String taskId, List<CreatorFeedbackItemRecord> items) {
        Map<String, Integer> seenContent = new LinkedHashMap<>();
        int classificationCount = 0;
        for (CreatorFeedbackItemRecord item : items) {
            item.setTaskId(taskId);
            String normalized = normalizeForDuplicate(item.getContent());
            int seenCount = seenContent.getOrDefault(normalized, 0);
            seenContent.put(normalized, seenCount + 1);
            if (normalized.isBlank() || isEmptyMeaning(item.getContent())) {
                item.setNoise(true);
                item.setCategory("EMPTY_MEANING");
                item.setSentiment("NEUTRAL");
                item.setReason("内容过短或语义不足，先标记为无意义内容。");
                continue;
            }
            if (seenCount > 0) {
                item.setNoise(true);
                item.setCategory("DUPLICATE");
                item.setSentiment("NEUTRAL");
                item.setReason("和前面导入的内容重复，仪表盘会单独统计。");
                continue;
            }
            item.setNoise(false);
            classifyItemByRules(item);
            classificationCount++;
        }
        return classificationCount;
    }

    /**
     * 标准化文本用于去重比较。
     * <p>
     * 统一转小写并删去所有空白字符——"你好世界" 和 "你好 世界" 应被视为重复。
     * 不考虑语义去重（如"真棒"和"太棒了"），因为去语义去重需要 Embedding 相似度计算，
     * 开销大且容易误杀；留给 LLM 分类阶段的 reason 字段说明近似即可。
     *
     * @param content 原始内容文本
     * @return 标准化后的去重键
     */
    private String normalizeForDuplicate(String content) {
        if (content == null) {
            return "";
        }
        return content.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
    }

    /**
     * 判断内容是否为空语义（过短、纯标点、纯刷屏词）。
     * <p>
     * 空语义的判断规则基于 B 站评论的常见模式：
     * <ul>
     *   <li>去除标点和空白后长度小于 2（如单独的"。"、"6"、"哈"）</li>
     *   <li>纯刷屏词/数字梗（ha/haha/hhh/233/666/www/哈啊等）</li>
     * </ul>
     * 这些内容对复盘分析无价值，标记为 EMPTY_MEANING 从仪表盘的有效统计中排除。
     *
     * @param content 原始内容文本
     * @return true 表示为空语义内容
     */
    private boolean isEmptyMeaning(String content) {
        String normalized = content.replaceAll("[\\p{P}\\s]+", "");
        if (normalized.length() < 2) {
            return true;
        }
        String lowerValue = normalized.toLowerCase(Locale.ROOT);
        return lowerValue.matches("(ha|haha|hhh|233|666|www)+") || normalized.matches("[哈啊]+");
    }

    /** 给原文生成可直接查看的初始标签。 */
    private void classifyItemByRules(CreatorFeedbackItemRecord item) {
        if ("DANMAKU".equals(item.getSourceType())) {
            item.setCategory(classifyDanmakuByRules(item.getContent()));
        } else {
            item.setCategory(classifyCommentByRules(item.getContent()));
        }
        item.setSentiment(classifySentimentByRules(item.getContent(), item.getCategory()));
        item.setReason("按关键词进行初步分类。");
    }

    private String classifyCommentByRules(String content) {
        if (containsAny(content, "怎么", "为什么", "请问", "能不能", "求", "?", "？")) {
            return "QUESTION";
        }
        if (containsAny(content, "建议", "希望", "下次", "可以", "最好", "能否")) {
            return "SUGGESTION";
        }
        if (containsAny(content, "不对", "不是", "问题", "质疑", "但是", "错误", "看不懂")) {
            return "DOUBT";
        }
        if (containsAny(content, "有用", "清楚", "学会", "感谢", "赞", "支持", "懂了", "实用")) {
            return "APPROVAL";
        }
        if (containsAny(content, "哈哈", "牛", "泪目", "笑", "震惊", "破防")) {
            return "EMOTION";
        }
        if (containsAny(content, "催更", "三连", "关注", "资料", "链接", "收藏")) {
            return "INTERACTION";
        }
        return "OTHER";
    }

    private String classifyDanmakuByRules(String content) {
        if (containsAny(content, "怎么", "为什么", "?", "？", "不懂")) {
            return "QUESTION_POINT";
        }
        if (containsAny(content, "太快", "听不清", "看不懂", "不对", "离谱", "差")) {
            return "COMPLAINT";
        }
        if (containsAny(content, "哈哈", "牛", "泪目", "破防", "震惊", "燃")) {
            return "EMOTION_PEAK";
        }
        if (containsAny(content, "懂了", "确实", "真实", "赞同", "有用")) {
            return "RESONANCE";
        }
        if (containsAny(content, "原来", "这里", "重点", "知识", "工具", "流程")) {
            return "KNOWLEDGE_REACTION";
        }
        return "OTHER";
    }

    private String classifySentimentByRules(String content, String category) {
        if (containsAny(content, "不对", "看不懂", "听不清", "差", "错误", "质疑", "离谱")) {
            return "NEGATIVE";
        }
        if (List.of("APPROVAL", "RESONANCE", "KNOWLEDGE_REACTION").contains(category)
                || containsAny(content, "有用", "清楚", "感谢", "赞", "支持", "懂了", "实用")) {
            return "POSITIVE";
        }
        return "NEUTRAL";
    }

    private boolean containsAny(String content, String... keywords) {
        if (content == null) {
            return false;
        }
        String lowerValue = content.toLowerCase(Locale.ROOT);
        for (String keyword : keywords) {
            if (lowerValue.contains(keyword.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private void upsertLegacyFeedbackFromItems(String taskId, String sourceDescription, List<CreatorFeedbackItemRecord> items) {
        CreatorFeedbackRecord record = new CreatorFeedbackRecord();
        record.setFeedbackId(UUID.randomUUID().toString());
        record.setTaskId(taskId);
        record.setCommentSamples(joinLegacySamples(items, "COMMENT"));
        record.setDanmakuSamples(joinLegacySamples(items, "DANMAKU"));
        record.setExtraContext(sourceDescription + "，已同步为评论弹幕明细。");
        creatorFeedbackMapper.upsertFeedback(record);
    }

    private String joinLegacySamples(List<CreatorFeedbackItemRecord> items, String sourceType) {
        String joined = items.stream()
                .filter(item -> sourceType.equals(item.getSourceType()))
                .map(item -> {
                    if ("DANMAKU".equals(sourceType) && TextUtil.hasText(item.getOccurTimeText())) {
                        return "[" + item.getOccurTimeText() + "] " + item.getContent();
                    }
                    return item.getContent();
                })
                .collect(Collectors.joining("\n"));
        return TextUtil.abbreviateWithSuffix(joined, LEGACY_SAMPLE_MAX_LENGTH, "\n[导入内容过长，旧分析入口已截断]");
    }

    private int countBySource(List<CreatorFeedbackItemRecord> items, String sourceType) {
        return (int) items.stream()
                .filter(item -> sourceType.equals(item.getSourceType()))
                .count();
    }

    private Long nullableLong(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull() || !node.canConvertToLong()) {
            return null;
        }
        return node.asLong();
    }

    private Integer nullableInteger(JsonNode node) {
        Long value = nullableLong(node);
        if (value == null || value > Integer.MAX_VALUE) {
            return null;
        }
        return value.intValue();
    }

    private Integer firstNullableInteger(JsonNode firstNode, JsonNode secondNode) {
        Integer firstValue = nullableInteger(firstNode);
        return firstValue != null ? firstValue : nullableInteger(secondNode);
    }

    private String nullableText(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return String.valueOf(node.asLong());
        }
        return TextUtil.trimToNull(node.asText(null));
    }

    private List<CreatorFeedbackStatResponse> toStatResponses(List<CreatorFeedbackStatRecord> records) {
        return records.stream()
                .map(record -> new CreatorFeedbackStatResponse(
                        record.getName(),
                        labelFor(record.getName()),
                        record.getCount() == null ? 0 : record.getCount()
                ))
                .toList();
    }

    private long countDashboardStat(List<CreatorFeedbackDashboardStatRecord> records, String scope, String name) {
        return records.stream()
                .filter(record -> scope.equals(record.getStatScope()))
                .filter(record -> name.equals(record.getName()))
                .map(CreatorFeedbackDashboardStatRecord::getCount)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(0L);
    }

    private List<CreatorFeedbackStatRecord> dashboardStatsByScope(
            List<CreatorFeedbackDashboardStatRecord> records,
            String scope
    ) {
        return records.stream()
                .filter(record -> scope.equals(record.getStatScope()))
                .sorted(Comparator
                        .comparing((CreatorFeedbackDashboardStatRecord record) -> record.getCount() == null ? 0L : record.getCount())
                        .reversed()
                        .thenComparing(record -> TextUtil.trimToDefault(record.getName(), "")))
                .map(record -> {
                    CreatorFeedbackStatRecord statRecord = new CreatorFeedbackStatRecord();
                    statRecord.setName(record.getName());
                    statRecord.setCount(record.getCount());
                    return statRecord;
                })
                .toList();
    }

    /**
     * 构建关键词热度统计（仪表盘用）。
     * <p>
     * 基于 KEYWORD_DICTIONARY 词典做精确匹配计数，不引入第三方分词库（如 jieba）。
     * 设计权衡：词典匹配的召回率低于分词 + TF-IDF，但实现简单、依赖少、结果可解释。
     * 对 B站 技术教学视频的场景，词典中的 AI/LLM/Java/Spring 等词已经覆盖核心关注点。
     *
     * @param items 已分类的明细列表
     * @return Top 12 关键词热度响应列表（按出现次数降序）
     */
    private List<CreatorFeedbackKeywordResponse> buildKeywordStats(List<CreatorFeedbackItemRecord> items) {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (CreatorFeedbackItemRecord item : items) {
            if (Boolean.TRUE.equals(item.getNoise())) {
                continue;
            }
            // 不额外引入分词库，先用项目相关词典做 MVP 统计，避免为了图表增加新的第三方依赖。
            for (String keyword : KEYWORD_DICTIONARY) {
                if (containsAny(item.getContent(), keyword)) {
                    counts.merge(keyword, 1L, Long::sum);
                }
            }
        }
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder()))
                .limit(12)
                .map(entry -> new CreatorFeedbackKeywordResponse(entry.getKey(), entry.getValue()))
                .toList();
    }

    private List<CreatorFeedbackTimelineResponse> buildDanmakuTimeline(List<CreatorFeedbackItemRecord> items) {
        Map<Integer, Long> counts = new LinkedHashMap<>();
        // 时间段热度只基于导入文件里的弹幕时间戳；如果样例没有时间，就明确返回空而不是编造分布。
        items.stream()
                .filter(item -> "DANMAKU".equals(item.getSourceType()))
                .filter(item -> TextUtil.hasText(item.getOccurTimeText()))
                .forEach(item -> parseMinuteBucket(item.getOccurTimeText())
                        .ifPresent(minute -> counts.merge(minute, 1L, Long::sum)));
        return counts.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(entry -> new CreatorFeedbackTimelineResponse(
                        "%02d-%02d分钟".formatted(entry.getKey(), entry.getKey() + 1),
                        entry.getValue()
                ))
                .toList();
    }

    private java.util.Optional<Integer> parseMinuteBucket(String occurTimeText) {
        String normalized = occurTimeText.trim();
        if (normalized.contains(".")) {
            normalized = normalized.substring(0, normalized.indexOf('.'));
        }
        String[] parts = normalized.split(":");
        try {
            int seconds;
            if (parts.length == 3) {
                seconds = Integer.parseInt(parts[0]) * 3600
                        + Integer.parseInt(parts[1]) * 60
                        + Integer.parseInt(parts[2]);
            } else if (parts.length == 2) {
                seconds = Integer.parseInt(parts[0]) * 60 + Integer.parseInt(parts[1]);
            } else {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(seconds / 60);
        } catch (NumberFormatException exception) {
            return java.util.Optional.empty();
        }
    }

    private CreatorFeedbackItemResponse toItemResponse(CreatorFeedbackItemRecord record) {
        return new CreatorFeedbackItemResponse(
                record.getItemId(),
                record.getSourceType(),
                labelFor(record.getSourceType()),
                record.getContent(),
                record.getOccurTimeText(),
                record.getLikeCount(),
                record.getReplyCount(),
                record.getCategory(),
                labelFor(record.getCategory()),
                record.getSentiment(),
                labelFor(record.getSentiment()),
                Boolean.TRUE.equals(record.getNoise()),
                record.getReason(),
                record.getCreateTime()
        );
    }

    private CreatorFeedbackMetricResponse toMetricResponse(CreatorFeedbackMetricRecord record) {
        return new CreatorFeedbackMetricResponse(
                record.getMetricId(),
                record.getViewCount(),
                record.getFavoriteCount(),
                record.getCoinCount(),
                record.getLikeCount(),
                record.getShareCount(),
                record.getSource(),
                record.getCreateTime()
        );
    }

    private String labelFor(String value) {
        // 标签映射已抽到 CreatorFeedbackLabelUtil，和向量索引服务共用一份，避免两处各维护一份 switch 导致标签漂移。
        return CreatorFeedbackLabelUtil.labelFor(value);
    }

    private record ImportedFeedback(
            List<CreatorFeedbackItemRecord> items,
            CreatorFeedbackMetricRecord metric
    ) {
    }

    private record TextCommentMetadata(
            Long likeCount,
            String occurTimeText
    ) {
    }

    private CreatorFeedbackReportRecord buildReportRecord(
            String taskId,
            CreatorFeedbackAnalysisOutput analysisOutput,
            CreatorFeedbackAnalysisSources sources
    ) {
        CreatorFeedbackReportRecord record = new CreatorFeedbackReportRecord();
        record.setReportId(UUID.randomUUID().toString());
        record.setTaskId(taskId);
        record.setFeedbackSummary(analysisOutput.feedbackSummary());
        record.setHotTopics(writeJson(analysisOutput.hotTopics()));
        record.setSentimentSummary(analysisOutput.sentimentSummary());
        record.setControversyPoints(writeJson(analysisOutput.controversyPoints()));
        record.setMisunderstandingPoints(writeJson(analysisOutput.misunderstandingPoints()));
        Set<String> cited = new LinkedHashSet<>();
        record.setNextContentSuggestions(writeJson(sources.resolveActions(analysisOutput.nextContentSuggestions(),
                CreatorFeedbackAnalysisOutput.NextContentSuggestion::evidenceRefs, objectMapper, cited)));
        record.setInteractionSuggestions(writeJson(analysisOutput.interactionSuggestions()));
        record.setCreatorFeedbackDilemma(analysisOutput.creatorFeedbackDilemma());
        record.setAudienceCoreConcern(analysisOutput.audienceCoreConcern());
        record.setMisunderstandingSourceAnalysis(writeJson(analysisOutput.misunderstandingSourceAnalysis()));
        record.setFeedbackActionPlan(writeJson(sources.resolveActions(analysisOutput.feedbackActionPlan(),
                CreatorFeedbackAnalysisOutput.FeedbackAction::evidenceRefs, objectMapper, cited)));
        if (!cited.isEmpty()) record.setEvidenceSources(writeJson(sources.citedQuotes(cited)));
        record.setRawOutput(writeJson(analysisOutput));
        record.setParseStatus("PARSED");
        return record;
    }

    /** 将结构化模型对象或列表序列化为数据库现有 JSON 字段。 */
    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("结构化反馈报告序列化失败", exception);
        }
    }

    /**
     * 构建反馈分析 System Prompt。
     * <p>
     * 从 PromptService 获取预定义的分析规则；JSON schema 由 chatStructured 根据目标 DTO 统一追加，
     * 避免数据库模板与代码字段定义各维护一份后发生漂移。
     */
    private String buildSystemPrompt() {
        return promptService.get("feedback_analyze.system") + "\n" + TASK_NAME_EVIDENCE_BOUNDARY
                + "\n" + TEXT_SERIALIZATION_BOUNDARY;
    }

    /**
     * 构建反馈分析 User Prompt。
     * <p>
     * 模板变量包括：管理名称固定说明、任务 ID、自定义指导、分析焦点、额外要求、补充上下文、
     * 评论样例、弹幕样例。所有可选字段统一用"未提供"占位，避免模板中存在 null 字符串。
     * 评论弹幕样例在传参前已截断至 FEEDBACK_MAX_LENGTH，防止超长文本撑爆 prompt 窗口。
     *
     * @param taskRecord 创作任务记录
     * @param feedbackRecord 反馈记录（含评论和弹幕样例）
     * @param request 分析请求（含可选的指导字段）
     * @return 渲染后的 User Prompt 文本
     */
    private String buildUserPrompt(CreatorTaskRecord taskRecord,
                                   CreatorFeedbackRecord feedbackRecord,
                                   CreatorFeedbackAnalyzeRequest request) {
        String renderedPrompt = promptService.render("feedback_analyze.user", Map.of(
                // 保留旧模板占位符，但去掉管理用名，避免被模型当作已发布题材。
                "taskName", "不参与分析（管理名称不是已发布视频内容）",
                "taskId", taskRecord.getTaskId(),
                "customGuidance", TextUtil.trimToDefault(request.customGuidance(), "未提供"),
                "analysisFocus", TextUtil.trimToDefault(request.analysisFocus(), "未提供"),
                "extraRequirement", TextUtil.trimToDefault(request.extraRequirement(), "未提供"),
                "extraContext", TextUtil.trimToDefault(feedbackRecord.getExtraContext(), "未提供"),
                "commentSamples", normalizeFeedback(feedbackRecord.getCommentSamples()),
                "danmakuSamples", normalizeFeedback(feedbackRecord.getDanmakuSamples())
        ));
        // 在模板之外补充统计，已有数据库模板和用户自定义模板也能立即获得真实条数。
        return renderedPrompt + "\n\n" + buildFeedbackSampleContext(taskRecord.getTaskId(), feedbackRecord)
                + "\n\n【任务标识与反馈内容依据】\n" + TASK_NAME_EVIDENCE_BOUNDARY
                + "\n\n【已绑定视频的正式发布资料】\n" + publishedVideoContextService.buildPrompt(taskRecord);
    }

    /** 导入条数取自当前有效明细；手动粘贴没有条目边界，不能按换行猜测数量。 */
    private String buildFeedbackSampleContext(String taskId, CreatorFeedbackRecord feedbackRecord) {
        List<CreatorFeedbackDashboardStatRecord> stats = creatorFeedbackMapper.listDashboardStats(taskId);
        long commentCount = countDashboardStat(stats, "SOURCE", "COMMENT");
        long danmakuCount = countDashboardStat(stats, "SOURCE", "DANMAKU");
        String counts = commentCount + danmakuCount > 0
                ? "当前有效导入明细：评论%d条，弹幕%d条。条数不是该视频在平台上的反馈总量。"
                    .formatted(commentCount, danmakuCount)
                : "当前来源为手动粘贴文本：评论条数%s，弹幕条数%s。不得按换行、句子或话题数量估算条数。"
                    .formatted(TextUtil.hasText(feedbackRecord.getCommentSamples()) ? "无法确认" : "为0",
                            TextUtil.hasText(feedbackRecord.getDanmakuSamples()) ? "无法确认" : "为0");
        boolean truncated = isFeedbackTruncated(feedbackRecord.getCommentSamples())
                || isFeedbackTruncated(feedbackRecord.getDanmakuSamples());
        return "样本数量与分析边界（以系统统计为准）：\n" + counts + "\n"
                + (truncated
                    ? "样本文本已截断，只能分析可见内容；不得声称已阅读全部导入明细，也不得把导入总数当作实际阅读条数。"
                    : "本次样本文本未截断。")
                + "\n如报告提及样本条数，必须遵循上述统计；未知条数不得补写约数。";
    }

    private boolean isFeedbackTruncated(String samples) {
        return TextUtil.hasText(samples) && (samples.trim().length() > FEEDBACK_MAX_LENGTH
                || samples.contains("[导入内容过长，旧分析入口已截断]"));
    }

    /**
     * 构建反馈追问 System Prompt。
     * <p>
     * 与反馈分析的 System Prompt 独立管理——追问需要对证据引用的格式要求
     * 和对"基于证据回答"的行为约束，和分析的"产出结构化 JSON"是不同的指令集。
     */
    private String buildChatSystemPrompt() {
        return promptService.get("feedback_chat.system");
    }

    /**
     * 构建反馈追问 User Prompt。
     * <p>
     * 将报告上下文 + 证据列表 + 用户问题拼接为一个 prompt。
     * 报告和证据都可能较长，各自独立截断后再拼接，避免联合长度超出模型上下文窗口。
     *
     * @param taskRecord 创作任务记录
     * @param reportRecord 分析报告（可能为 null，此时标注"仅有明细"）
     * @param evidenceRecords 检索命中的证据条目
     * @param question 用户追问
     * @return 渲染后的 User Prompt 文本
     */
    private String buildChatUserPrompt(CreatorTaskRecord taskRecord,
                                       CreatorFeedbackReportRecord reportRecord,
                                       List<CreatorFeedbackItemRecord> evidenceRecords,
                                       String question) {
        return promptService.render("feedback_chat.user", Map.of(
                "taskName", taskRecord.getTaskName(),
                "taskId", taskRecord.getTaskId(),
                "question", TextUtil.trimToDefault(question, "未提供"),
                "reportContext", buildChatReportContext(reportRecord),
                "evidenceContext", buildChatEvidenceContext(evidenceRecords)
        ));
    }

    /**
     * 构建反馈追问的报告上下文文本。
     * <p>
     * 将报告的所有解析字段拼接为一段包含"整体反馈、情绪倾向、创作者复盘困境、观众核心关注、
     * 高频观点、争议点、误解点、误解来源分析、下一期建议、互动建议、反馈行动计划"的上下文。
     * <p>
     * 阶段 4.12 新增字段（如 creatorFeedbackDilemma、audienceCoreConcern 等）也一并喂给模型——
     * 如果追问只读旧总结字段，"为什么这样反馈、下一步怎么改"这层升级就停留在报告展示层，
     * 无法真正进入交互问答。
     *
     * @param reportRecord 分析报告记录，可能为 null
     * @return 报告上下文文本（null 时返回提示文字）
     */
    private String buildChatReportContext(CreatorFeedbackReportRecord reportRecord) {
        if (reportRecord == null) {
            return "当前任务还没有 LLM 反馈报告，只能基于已导入明细回答。";
        }
        String reportText = """
                整体反馈：%s
                情绪倾向：%s
                创作者复盘困境：%s
                观众核心关注：%s
                高频观点：%s
                争议点：%s
                误解点：%s
                误解来源分析：%s
                下一期建议：%s
                互动建议：%s
                反馈行动计划：%s
                """.formatted(
                TextUtil.trimToDefault(reportRecord.getFeedbackSummary(), "未解析"),
                TextUtil.trimToDefault(reportRecord.getSentimentSummary(), "未解析"),
                TextUtil.trimToDefault(reportRecord.getCreatorFeedbackDilemma(), "未解析"),
                TextUtil.trimToDefault(reportRecord.getAudienceCoreConcern(), "未解析"),
                TextUtil.trimToDefault(reportRecord.getHotTopics(), "未解析"),
                TextUtil.trimToDefault(reportRecord.getControversyPoints(), "未解析"),
                TextUtil.trimToDefault(reportRecord.getMisunderstandingPoints(), "未解析"),
                TextUtil.trimToDefault(reportRecord.getMisunderstandingSourceAnalysis(), "未解析"),
                TextUtil.trimToDefault(reportRecord.getNextContentSuggestions(), "未解析"),
                TextUtil.trimToDefault(reportRecord.getInteractionSuggestions(), "未解析"),
                TextUtil.trimToDefault(reportRecord.getFeedbackActionPlan(), "未解析")
        );
        return TextUtil.abbreviateWithSuffix(reportText, FEEDBACK_MAX_LENGTH, "\n[报告内容过长，已截断用于追问]");
    }

    /**
     * 构建反馈追问的证据上下文文本。
     * <p>
     * 每条证据格式化为"证据N（来源类型，分类，情绪，时间，点赞）：内容 / 分类原因"，
     * 给 LLM 足够的元数据做引用和判断。内容截断至 500 字防止单条过长。
     *
     * @param evidenceRecords 检索命中的证据条目
     * @return 格式化的证据列表文本
     */
    private String buildChatEvidenceContext(List<CreatorFeedbackItemRecord> evidenceRecords) {
        if (evidenceRecords.isEmpty()) {
            return "没有命中可引用的评论或弹幕明细。";
        }
        List<String> lines = new ArrayList<>();
        for (int index = 0; index < evidenceRecords.size(); index++) {
            CreatorFeedbackItemRecord item = evidenceRecords.get(index);
            lines.add("""
                    证据%d（%s，分类：%s，情绪：%s%s%s）：
                    %s
                    分类原因：%s
                    """.formatted(
                    index + 1,
                    labelFor(item.getSourceType()),
                    labelFor(item.getCategory()),
                    labelFor(item.getSentiment()),
                    TextUtil.hasText(item.getOccurTimeText()) ? "，时间：" + item.getOccurTimeText() : "",
                    item.getLikeCount() == null ? "" : "，点赞：" + item.getLikeCount(),
                    TextUtil.abbreviateWithSuffix(TextUtil.trimToDefault(item.getContent(), ""), 500, "..."),
                    TextUtil.trimToDefault(item.getReason(), "未记录")
            ));
        }
        return String.join("\n", lines);
    }

    private String normalizeChatAnswer(String rawAnswer) {
        if (TextUtil.isBlank(rawAnswer)) {
            return "当前模型没有返回可用回答，请稍后重试。";
        }
        return TextUtil.abbreviateWithSuffix(
                rawAnswer.trim(),
                FEEDBACK_CHAT_ANSWER_MAX_LENGTH,
                "\n[回答过长，已截断]"
        );
    }

    private String normalizeFeedback(String value) {
        if (TextUtil.isBlank(value)) {
            return "未提供";
        }
        return TextUtil.abbreviateWithSuffix(
                value.trim(),
                FEEDBACK_MAX_LENGTH,
                "\n[内容过长，已截断用于本次分析]"
        );
    }

    private CreatorFeedbackResponse toFeedbackResponse(CreatorFeedbackRecord record) {
        return new CreatorFeedbackResponse(
                record.getId(),
                record.getFeedbackId(),
                record.getTaskId(),
                record.getCommentSamples(),
                record.getDanmakuSamples(),
                record.getExtraContext(),
                record.getCreateTime(),
                record.getUpdateTime()
        );
    }

    private CreatorFeedbackReportResponse toReportResponse(CreatorFeedbackReportRecord record) {
        return new CreatorFeedbackReportResponse(
                record.getId(),
                record.getReportId(),
                record.getTaskId(),
                record.getFeedbackSummary(),
                record.getHotTopics(),
                record.getSentimentSummary(),
                record.getControversyPoints(),
                record.getMisunderstandingPoints(),
                record.getNextContentSuggestions(),
                record.getInteractionSuggestions(),
                record.getCreatorFeedbackDilemma(),
                record.getAudienceCoreConcern(),
                record.getMisunderstandingSourceAnalysis(),
                record.getFeedbackActionPlan(),
                record.getEvidenceSources(),
                record.getRawOutput(),
                record.getParseStatus(),
                record.getCreateTime(),
                record.getUpdateTime()
        );
    }
}
