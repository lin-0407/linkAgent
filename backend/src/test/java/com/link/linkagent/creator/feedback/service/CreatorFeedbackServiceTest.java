package com.link.linkagent.creator.feedback.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.creator.bilibili.mapper.CreatorBilibiliMapper;
import com.link.linkagent.creator.bilibili.model.TaskVideoBindingRecord;
import com.link.linkagent.creator.feedback.mapper.CreatorFeedbackClassificationMapper;
import com.link.linkagent.creator.feedback.mapper.CreatorFeedbackFetchJobMapper;
import com.link.linkagent.creator.feedback.mapper.CreatorFeedbackMapper;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackAnalyzeRequest;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackDashboardStatRecord;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackAnalysisOutput;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackFetchRequest;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackRecord;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackReportRecord;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackReportResponse;
import com.link.linkagent.creator.feedback.model.CreatorFeedbackSaveRequest;
import com.link.linkagent.creator.media.config.CreatorMediaProperties;
import com.link.linkagent.creator.media.processing.mapper.MediaProcessingMapper;
import com.link.linkagent.creator.media.preflight.mapper.PreflightReviewMapper;
import com.link.linkagent.creator.media.probe.service.DraftVideoProbeRecoveryService;
import com.link.linkagent.creator.media.upload.mapper.MediaUploadMapper;
import com.link.linkagent.creator.media.upload.model.DraftVideoRecord;
import com.link.linkagent.creator.media.workflow.CreatorMediaWorkflowGateService;
import com.link.linkagent.creator.report.mapper.CreatorReviewInvalidationMapper;
import com.link.linkagent.creator.suggestion.mapper.CreatorSuggestionMapper;
import com.link.linkagent.creator.suggestion.model.CreatorSuggestionRecord;
import com.link.linkagent.creator.task.mapper.CreatorTaskMapper;
import com.link.linkagent.creator.task.model.CreatorTaskRecord;
import com.link.linkagent.creator.task.model.CreatorTaskStatus;
import com.link.linkagent.creator.workflow.mapper.CreatorWorkflowMapper;
import com.link.linkagent.creator.workflow.model.CreatorWorkflowSessionRecord;
import com.link.linkagent.creator.workflow.model.CreatorWorkflowStage;
import com.link.linkagent.creator.workflow.model.CreatorWorkflowStatus;
import com.link.linkagent.llm.LLMService;
import com.link.linkagent.prompt.service.PromptService;
import com.link.linkagent.support.TestTransactions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyMap;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 评论弹幕反馈服务回归测试。
 *
 * 使用 Mock 隔离任务、反馈、模型和脚本相关依赖，覆盖流程门禁和结构化报告生成，
 * 避免测试本身触发外部 I/O。
 */
class CreatorFeedbackServiceTest {

    @Test
    void shouldRejectAllFeedbackWritesBeforeAnyStateChangeWhenMediaFeatureIsDisabled() {
        CreatorTaskMapper taskMapper = mock(CreatorTaskMapper.class);
        CreatorBilibiliMapper bilibiliMapper = mock(CreatorBilibiliMapper.class);
        CreatorFeedbackMapper feedbackMapper = mock(CreatorFeedbackMapper.class);
        LLMService llmService = mock(LLMService.class);
        ObjectMapper objectMapper = mock(ObjectMapper.class);
        TransactionTemplate transactionTemplate = TestTransactions.directTemplate();
        CreatorFeedbackEvidenceRetrievalService evidenceRetrievalService =
                mock(CreatorFeedbackEvidenceRetrievalService.class);
        PromptService promptService = mock(PromptService.class);
        CreatorMediaProperties mediaProperties = new CreatorMediaProperties();
        mediaProperties.setEnabled(false);
        MediaUploadMapper mediaUploadMapper = mock(MediaUploadMapper.class);
        CreatorWorkflowMapper workflowMapper = mock(CreatorWorkflowMapper.class);
        CreatorMediaWorkflowGateService mediaWorkflowGateService = new CreatorMediaWorkflowGateService(
                mediaProperties,
                mediaUploadMapper,
                mock(MediaProcessingMapper.class),
                mock(PreflightReviewMapper.class),
                workflowMapper,
                mock(CreatorSuggestionMapper.class),
                new DraftVideoProbeRecoveryService(mediaProperties, mediaUploadMapper)
        );
        CreatorFeedbackService service = new CreatorFeedbackService(
                taskMapper,
                bilibiliMapper,
                feedbackMapper,
                mock(CreatorReviewInvalidationMapper.class),
                llmService,
                objectMapper,
                transactionTemplate,
                evidenceRetrievalService,
                promptService,
                mediaWorkflowGateService
        ,
                org.mockito.Mockito.mock(com.link.linkagent.creator.bilibili.service.CreatorPublishedVideoContextService.class),
                mock(CreatorFeedbackClassificationMapper.class),
                mock(CreatorFeedbackFetchJobMapper.class));

        // 四个入口都会让任务进入或准备进入反馈阶段，关闭试映能力时必须统一返回冲突错误。
        assertThatThrownBy(() -> service.saveFeedback(
                "task-1",
                new CreatorFeedbackSaveRequest("评论样例", null, null)
        )).isInstanceOfSatisfying(ResponseStatusException.class, exception ->
                assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThatThrownBy(() -> service.analyze("task-1", null))
                .isInstanceOfSatisfying(ResponseStatusException.class, exception ->
                        assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThatThrownBy(() -> service.importFeedback("task-1", null))
                .isInstanceOfSatisfying(ResponseStatusException.class, exception ->
                        assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThatThrownBy(() -> service.fetchFeedback("task-1", null))
                .isInstanceOfSatisfying(ResponseStatusException.class, exception ->
                        assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        // 拒绝必须发生在查任务、写反馈、执行脚本和调用模型之前，才能保证状态不发生任何变化。
        verifyNoInteractions(
                taskMapper,
                bilibiliMapper,
                feedbackMapper,
                llmService,
                objectMapper,
                transactionTemplate,
                evidenceRetrievalService,
                promptService,
                mediaUploadMapper,
                workflowMapper
        );
    }

    @Test
    void shouldRejectFeedbackWriteWhenCurrentDraftHasNotPassedProbe() {
        CreatorTaskMapper taskMapper = mock(CreatorTaskMapper.class);
        CreatorBilibiliMapper bilibiliMapper = mock(CreatorBilibiliMapper.class);
        CreatorFeedbackMapper feedbackMapper = mock(CreatorFeedbackMapper.class);
        LLMService llmService = mock(LLMService.class);
        ObjectMapper objectMapper = mock(ObjectMapper.class);
        TransactionTemplate transactionTemplate = TestTransactions.directTemplate();
        CreatorFeedbackEvidenceRetrievalService evidenceRetrievalService =
                mock(CreatorFeedbackEvidenceRetrievalService.class);
        PromptService promptService = mock(PromptService.class);
        CreatorMediaProperties mediaProperties = new CreatorMediaProperties();
        mediaProperties.setEnabled(true);
        MediaUploadMapper mediaUploadMapper = mock(MediaUploadMapper.class);
        CreatorWorkflowMapper workflowMapper = mock(CreatorWorkflowMapper.class);
        CreatorSuggestionMapper suggestionMapper = mock(CreatorSuggestionMapper.class);
        when(taskMapper.findTaskByTaskId("task-1")).thenReturn(Optional.of(task("task-1")));
        when(workflowMapper.findLatestSession("task-1", CreatorWorkflowStage.PRE_PUBLISH.name()))
                .thenReturn(Optional.of(confirmedSession()));
        when(suggestionMapper.findByTaskId("task-1")).thenReturn(Optional.of(suggestion()));
        when(mediaUploadMapper.findDraftVideo("task-1", "default"))
                .thenReturn(Optional.of(draft("UPLOADED")));
        CreatorFeedbackService service = new CreatorFeedbackService(
                taskMapper,
                bilibiliMapper,
                feedbackMapper,
                mock(CreatorReviewInvalidationMapper.class),
                llmService,
                objectMapper,
                transactionTemplate,
                evidenceRetrievalService,
                promptService,
                new CreatorMediaWorkflowGateService(
                        mediaProperties,
                        mediaUploadMapper,
                        mock(MediaProcessingMapper.class),
                        mock(PreflightReviewMapper.class),
                        workflowMapper,
                        suggestionMapper,
                        new DraftVideoProbeRecoveryService(mediaProperties, mediaUploadMapper)
                )
        ,
                org.mockito.Mockito.mock(com.link.linkagent.creator.bilibili.service.CreatorPublishedVideoContextService.class),
                mock(CreatorFeedbackClassificationMapper.class),
                mock(CreatorFeedbackFetchJobMapper.class));

        assertThatThrownBy(() -> service.saveFeedback(
                "task-1",
                new CreatorFeedbackSaveRequest("评论样例", null, null)
        )).isInstanceOfSatisfying(ResponseStatusException.class, exception ->
                assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        // 成片未探测通过时，不能写评论样例、调用模型或进入事务。
        verifyNoInteractions(
                feedbackMapper,
                llmService,
                objectMapper,
                transactionTemplate,
                evidenceRetrievalService,
                promptService
        );
    }

    @Test
    void shouldGenerateParsedReportThroughStructuredOutput() {
        CreatorTaskMapper taskMapper = mock(CreatorTaskMapper.class);
        CreatorBilibiliMapper bilibiliMapper = mock(CreatorBilibiliMapper.class);
        CreatorFeedbackMapper feedbackMapper = mock(CreatorFeedbackMapper.class);
        LLMService llmService = mock(LLMService.class);
        TransactionTemplate transactionTemplate = TestTransactions.directTemplate();
        CreatorFeedbackEvidenceRetrievalService evidenceRetrievalService =
                mock(CreatorFeedbackEvidenceRetrievalService.class);
        PromptService promptService = mock(PromptService.class);
        CreatorMediaWorkflowGateService mediaWorkflowGateService = mock(CreatorMediaWorkflowGateService.class);
        CreatorReviewInvalidationMapper reviewInvalidationMapper = mock(CreatorReviewInvalidationMapper.class);
        ObjectMapper objectMapper = new ObjectMapper();
        CreatorFeedbackRecord feedbackRecord = feedback();
        CreatorFeedbackAnalysisOutput analysisOutput = analysisOutput();
        AtomicReference<CreatorFeedbackReportRecord> savedReport = new AtomicReference<>();

        when(taskMapper.findTaskByTaskId("task-1")).thenReturn(Optional.of(task("task-1")));
        when(taskMapper.lockTaskForDeletion("task-1")).thenReturn(Optional.of(task("task-1")));
        when(bilibiliMapper.findBindingByTaskId("task-1"))
                .thenReturn(Optional.of(boundBinding("BV1xx411c7mD")));
        when(feedbackMapper.findFeedbackByTaskId("task-1")).thenReturn(Optional.of(feedbackRecord));
        when(feedbackMapper.upsertReport(any(CreatorFeedbackReportRecord.class))).thenAnswer(invocation -> {
            savedReport.set(invocation.getArgument(0));
            return 1;
        });
        when(feedbackMapper.findReportByTaskId("task-1"))
                .thenAnswer(invocation -> Optional.ofNullable(savedReport.get()));
        when(promptService.get("feedback_analyze.system")).thenReturn("请分析反馈并返回 JSON");
        when(promptService.render(eq("feedback_analyze.user"), anyMap())).thenReturn("评论和弹幕样例");
        when(llmService.chatStructured(
                anyString(),
                anyString(),
                eq(CreatorFeedbackAnalysisOutput.class)
        )).thenReturn(analysisOutput);

        CreatorFeedbackService service = new CreatorFeedbackService(
                taskMapper,
                bilibiliMapper,
                feedbackMapper,
                reviewInvalidationMapper,
                llmService,
                objectMapper,
                transactionTemplate,
                evidenceRetrievalService,
                promptService,
                mediaWorkflowGateService
        ,
                org.mockito.Mockito.mock(com.link.linkagent.creator.bilibili.service.CreatorPublishedVideoContextService.class),
                mock(CreatorFeedbackClassificationMapper.class),
                mock(CreatorFeedbackFetchJobMapper.class));

        CreatorFeedbackReportResponse response = service.analyze(
                "task-1",
                new CreatorFeedbackAnalyzeRequest(null, null, null)
        );

        assertThat(response.parseStatus()).isEqualTo("PARSED");
        assertThat(response.feedbackSummary()).isEqualTo("整体反馈积极");
        assertThat(response.hotTopics()).contains("证据充分");
        assertThat(savedReport.get()).isNotNull();
        verify(llmService).chatStructured(
                anyString(),
                anyString(),
                eq(CreatorFeedbackAnalysisOutput.class)
        );
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(llmService).chatStructured(anyString(), prompt.capture(), eq(CreatorFeedbackAnalysisOutput.class));
        assertThat(prompt.getValue()).contains("评论条数无法确认", "弹幕条数无法确认", "不得按换行");
        verify(llmService, never()).chat(anyString(), anyString());
        verify(reviewInvalidationMapper).invalidateCompetitorReport("task-1");
        verify(reviewInvalidationMapper).invalidateCreatorReport("task-1");
        verify(reviewInvalidationMapper).invalidateGeneratedPreference("task-1");
        verify(reviewInvalidationMapper, never()).invalidateFeedbackReport("task-1");
        verify(taskMapper).updateTaskStatus("task-1", CreatorTaskStatus.FEEDBACK_ANALYZED.name());
    }

    @Test
    void shouldInvalidateExistingReviewChainWhenFeedbackChanges() {
        CreatorTaskMapper taskMapper = mock(CreatorTaskMapper.class);
        CreatorBilibiliMapper bilibiliMapper = mock(CreatorBilibiliMapper.class);
        CreatorFeedbackMapper feedbackMapper = mock(CreatorFeedbackMapper.class);
        CreatorReviewInvalidationMapper reviewInvalidationMapper = mock(CreatorReviewInvalidationMapper.class);
        AtomicReference<CreatorFeedbackRecord> savedFeedback = new AtomicReference<>();

        when(taskMapper.findTaskByTaskId("task-1")).thenReturn(Optional.of(task("task-1")));
        when(taskMapper.lockTaskForDeletion("task-1")).thenReturn(Optional.of(task("task-1")));
        when(bilibiliMapper.findBindingByTaskId("task-1"))
                .thenReturn(Optional.of(boundBinding("BV1xx411c7mD")));
        when(feedbackMapper.upsertFeedback(any(CreatorFeedbackRecord.class))).thenAnswer(invocation -> {
            savedFeedback.set(invocation.getArgument(0));
            return 1;
        });
        when(feedbackMapper.findFeedbackByTaskId("task-1"))
                .thenAnswer(invocation -> Optional.ofNullable(savedFeedback.get()));

        CreatorFeedbackService service = new CreatorFeedbackService(
                taskMapper,
                bilibiliMapper,
                feedbackMapper,
                reviewInvalidationMapper,
                mock(LLMService.class),
                mock(ObjectMapper.class),
                mock(TransactionTemplate.class),
                mock(CreatorFeedbackEvidenceRetrievalService.class),
                mock(PromptService.class),
                mock(CreatorMediaWorkflowGateService.class)
        ,
                org.mockito.Mockito.mock(com.link.linkagent.creator.bilibili.service.CreatorPublishedVideoContextService.class),
                mock(CreatorFeedbackClassificationMapper.class),
                mock(CreatorFeedbackFetchJobMapper.class));

        CreatorFeedbackResponse response = service.saveFeedback(
                "task-1",
                new CreatorFeedbackSaveRequest("新评论样例", null, null)
        );

        assertThat(response.commentSamples()).isEqualTo("新评论样例");
        verify(reviewInvalidationMapper).invalidateFeedbackReport("task-1");
        verify(reviewInvalidationMapper).invalidateCompetitorReport("task-1");
        verify(reviewInvalidationMapper).invalidateCreatorReport("task-1");
        verify(reviewInvalidationMapper).invalidateGeneratedPreference("task-1");
        verify(taskMapper).updateTaskStatus("task-1", CreatorTaskStatus.FEEDBACK_COLLECTING.name());
    }

    @Test
    void shouldRejectFeedbackWriteBeforeBvBinding() {
        CreatorTaskMapper taskMapper = mock(CreatorTaskMapper.class);
        CreatorBilibiliMapper bilibiliMapper = mock(CreatorBilibiliMapper.class);
        CreatorFeedbackMapper feedbackMapper = mock(CreatorFeedbackMapper.class);
        when(taskMapper.findTaskByTaskId("task-1")).thenReturn(Optional.of(task("task-1")));
        when(bilibiliMapper.findBindingByTaskId("task-1")).thenReturn(Optional.empty());
        CreatorFeedbackService service = new CreatorFeedbackService(
                taskMapper,
                bilibiliMapper,
                feedbackMapper,
                mock(CreatorReviewInvalidationMapper.class),
                mock(LLMService.class),
                mock(ObjectMapper.class),
                mock(TransactionTemplate.class),
                mock(CreatorFeedbackEvidenceRetrievalService.class),
                mock(PromptService.class),
                mock(CreatorMediaWorkflowGateService.class)
        ,
                org.mockito.Mockito.mock(com.link.linkagent.creator.bilibili.service.CreatorPublishedVideoContextService.class),
                mock(CreatorFeedbackClassificationMapper.class),
                mock(CreatorFeedbackFetchJobMapper.class));

        assertThatThrownBy(() -> service.saveFeedback(
                "task-1",
                new CreatorFeedbackSaveRequest("评论样例", null, null)
        )).isInstanceOfSatisfying(ResponseStatusException.class, exception -> {
            assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(exception.getReason()).contains("BV绑定");
        });

        verifyNoInteractions(feedbackMapper);
    }

    @Test
    void shouldRejectFeedbackFetchForAnotherBv() {
        CreatorTaskMapper taskMapper = mock(CreatorTaskMapper.class);
        CreatorBilibiliMapper bilibiliMapper = mock(CreatorBilibiliMapper.class);
        CreatorFeedbackMapper feedbackMapper = mock(CreatorFeedbackMapper.class);
        when(taskMapper.findTaskByTaskId("task-1")).thenReturn(Optional.of(task("task-1")));
        when(bilibiliMapper.findBindingByTaskId("task-1"))
                .thenReturn(Optional.of(boundBinding("BV1xx411c7mD")));
        CreatorFeedbackService service = new CreatorFeedbackService(
                taskMapper,
                bilibiliMapper,
                feedbackMapper,
                mock(CreatorReviewInvalidationMapper.class),
                mock(LLMService.class),
                mock(ObjectMapper.class),
                mock(TransactionTemplate.class),
                mock(CreatorFeedbackEvidenceRetrievalService.class),
                mock(PromptService.class),
                mock(CreatorMediaWorkflowGateService.class)
        ,
                org.mockito.Mockito.mock(com.link.linkagent.creator.bilibili.service.CreatorPublishedVideoContextService.class),
                mock(CreatorFeedbackClassificationMapper.class),
                mock(CreatorFeedbackFetchJobMapper.class));

        assertThatThrownBy(() -> service.fetchFeedback(
                "task-1",
                new CreatorFeedbackFetchRequest("BV1yy511c7eF", 50, 20, 500, "both")
        )).isInstanceOfSatisfying(ResponseStatusException.class, exception -> {
            assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(exception.getReason()).contains("已绑定的视频");
        });

        verifyNoInteractions(feedbackMapper);
    }

    @Test
    void shouldUseImportedCountsInsteadOfCountingMultilineComments() {
        FeedbackAnalysisFixture fixture = feedbackAnalysisFixture();
        fixture.task().setTaskName("黑洞形成原理课堂");
        fixture.feedback().setCommentSamples("一条评论的第一行\n第二行\n还有其他评论");
        fixture.feedback().setDanmakuSamples(null);
        when(fixture.mapper().listDashboardStats("task-1"))
                .thenReturn(List.of(sourceCount("COMMENT", 6)));

        fixture.service().analyze("task-1", new CreatorFeedbackAnalyzeRequest(null, null, null));

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> system = ArgumentCaptor.forClass(String.class);
        verify(fixture.llm()).chatStructured(system.capture(), prompt.capture(), eq(CreatorFeedbackAnalysisOutput.class));
        assertThat(prompt.getValue())
                .contains("评论6条，弹幕0条", "不是该视频在平台上的反馈总量", "本次样本文本未截断",
                        "task-1", "任务名称仅作管理标识")
                .doesNotContain("黑洞形成原理课堂");
        assertThat(system.getValue()).contains("不得推断具体题材", "不得凭管理用名补出选题",
                "只序列化一次", "合法反斜杠必须保持不变");
    }

    @Test
    void shouldKeepImportedCountsSeparateFromTruncatedAnalysisText() {
        FeedbackAnalysisFixture fixture = feedbackAnalysisFixture();
        fixture.feedback().setCommentSamples("长评论".repeat(5000));
        when(fixture.mapper().listDashboardStats("task-1"))
                .thenReturn(List.of(sourceCount("COMMENT", 2000)));

        fixture.service().analyze("task-1", new CreatorFeedbackAnalyzeRequest(null, null, null));

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(fixture.llm()).chatStructured(anyString(), prompt.capture(), eq(CreatorFeedbackAnalysisOutput.class));
        assertThat(prompt.getValue()).contains("评论2000条", "样本文本已截断", "不得把导入总数当作实际阅读条数");
    }

    @Test
    void shouldDiscardAnalysisIfImportedCountsChangedDuringInference() {
        FeedbackAnalysisFixture fixture = feedbackAnalysisFixture();
        when(fixture.mapper().listDashboardStats("task-1"))
                .thenReturn(List.of(sourceCount("COMMENT", 6)), List.of(sourceCount("COMMENT", 7)));

        assertThatThrownBy(() -> fixture.service().analyze("task-1", new CreatorFeedbackAnalyzeRequest(null, null, null)))
                .isInstanceOfSatisfying(ResponseStatusException.class, exception ->
                        assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        verify(fixture.mapper(), never()).upsertReport(any());
    }

    private CreatorFeedbackDashboardStatRecord sourceCount(String name, long count) {
        CreatorFeedbackDashboardStatRecord stat = new CreatorFeedbackDashboardStatRecord();
        stat.setStatScope("SOURCE");
        stat.setName(name);
        stat.setCount(count);
        return stat;
    }

    private FeedbackAnalysisFixture feedbackAnalysisFixture() {
        CreatorTaskMapper taskMapper = mock(CreatorTaskMapper.class);
        CreatorBilibiliMapper bilibiliMapper = mock(CreatorBilibiliMapper.class);
        CreatorFeedbackMapper feedbackMapper = mock(CreatorFeedbackMapper.class);
        LLMService llm = mock(LLMService.class);
        PromptService prompts = mock(PromptService.class);
        CreatorFeedbackRecord feedback = feedback();
        AtomicReference<CreatorFeedbackReportRecord> report = new AtomicReference<>();
        CreatorTaskRecord taskRecord = task("task-1");
        when(taskMapper.findTaskByTaskId("task-1")).thenReturn(Optional.of(taskRecord));
        when(taskMapper.lockTaskForDeletion("task-1")).thenReturn(Optional.of(taskRecord));
        when(bilibiliMapper.findBindingByTaskId("task-1")).thenReturn(Optional.of(boundBinding("BV1xx411c7mD")));
        when(feedbackMapper.findFeedbackByTaskId("task-1")).thenReturn(Optional.of(feedback));
        when(feedbackMapper.upsertReport(any())).thenAnswer(invocation -> {
            report.set(invocation.getArgument(0));
            return 1;
        });
        when(feedbackMapper.findReportByTaskId("task-1"))
                .thenAnswer(invocation -> Optional.ofNullable(report.get()));
        when(prompts.get("feedback_analyze.system")).thenReturn("分析反馈");
        // 模拟仍引用 taskName 的旧模板，核对真实变量不会泄露管理用名。
        when(prompts.render(eq("feedback_analyze.user"), anyMap()))
                .thenAnswer(invocation -> invocation.getArgument(1).toString());
        when(llm.chatStructured(anyString(), anyString(), eq(CreatorFeedbackAnalysisOutput.class)))
                .thenReturn(analysisOutput());
        CreatorFeedbackService service = new CreatorFeedbackService(taskMapper, bilibiliMapper, feedbackMapper,
                mock(CreatorReviewInvalidationMapper.class), llm, new ObjectMapper(), TestTransactions.directTemplate(),
                mock(CreatorFeedbackEvidenceRetrievalService.class), prompts, mock(CreatorMediaWorkflowGateService.class),
                org.mockito.Mockito.mock(com.link.linkagent.creator.bilibili.service.CreatorPublishedVideoContextService.class),
                mock(CreatorFeedbackClassificationMapper.class),
                mock(CreatorFeedbackFetchJobMapper.class));
        return new FeedbackAnalysisFixture(service, feedbackMapper, llm, feedback, taskRecord);
    }

    private record FeedbackAnalysisFixture(CreatorFeedbackService service, CreatorFeedbackMapper mapper,
                                           LLMService llm, CreatorFeedbackRecord feedback, CreatorTaskRecord task) { }

    private CreatorTaskRecord task(String taskId) {
        CreatorTaskRecord task = new CreatorTaskRecord();
        task.setTaskId(taskId);
        task.setUserId("default");
        task.setTaskName("反馈任务");
        task.setStatus(CreatorTaskStatus.FEEDBACK_COLLECTING.name());
        return task;
    }

    private CreatorFeedbackRecord feedback() {
        CreatorFeedbackRecord feedback = new CreatorFeedbackRecord();
        feedback.setFeedbackId("feedback-1");
        feedback.setTaskId("task-1");
        feedback.setCommentSamples("讲得很清楚，希望补充完整示例");
        feedback.setDanmakuSamples("学到了");
        return feedback;
    }

    private TaskVideoBindingRecord boundBinding(String bvid) {
        TaskVideoBindingRecord binding = new TaskVideoBindingRecord();
        binding.setBindingId("binding-1");
        binding.setTaskId("task-1");
        binding.setUserId("default");
        binding.setBilibiliUid("27058248");
        binding.setBvid(bvid);
        binding.setBindingStatus("BOUND");
        return binding;
    }

    private CreatorFeedbackAnalysisOutput analysisOutput() {
        return new CreatorFeedbackAnalysisOutput(
                "整体反馈积极",
                "需要兼顾深度与节奏",
                "观众希望补充完整示例",
                List.of(new CreatorFeedbackAnalysisOutput.HotTopic(
                        "完整示例",
                        "证据充分",
                        "下一期补充",
                        "给出可运行代码"
                )),
                "整体偏正向",
                List.of(),
                List.of(),
                List.of(),
                List.of(new CreatorFeedbackAnalysisOutput.NextContentSuggestion(
                        "完整示例后续篇",
                        "评论高频请求",
                        "补充可运行项目",
                        "避免重复本期内容",
                        List.of()
                )),
                List.of(),
                List.of(new CreatorFeedbackAnalysisOutput.FeedbackAction(
                        "HIGH",
                        "补充完整示例",
                        "高频反馈",
                        "降低理解成本",
                        List.of()
                ))
        );
    }

    private DraftVideoRecord draft(String status) {
        return new DraftVideoRecord(
                1L,
                "version-1",
                "task-1",
                "default",
                1,
                "V1 初剪",
                "source.mp4",
                "linkagent-private-media",
                "users/default/tasks/task-1/versions/version-1/original/source.mp4",
                "video/mp4",
                1024L,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                status,
                null,
                LocalDateTime.now(),
                LocalDateTime.now()
        );
    }

    private CreatorWorkflowSessionRecord confirmedSession() {
        CreatorWorkflowSessionRecord session = new CreatorWorkflowSessionRecord();
        session.setTaskId("task-1");
        session.setUserId("default");
        session.setStage(CreatorWorkflowStage.PRE_PUBLISH.name());
        session.setStatus(CreatorWorkflowStatus.CONFIRMED.name());
        session.setConfirmedResultId("suggestion-1");
        return session;
    }

    private CreatorSuggestionRecord suggestion() {
        CreatorSuggestionRecord suggestion = new CreatorSuggestionRecord();
        suggestion.setTaskId("task-1");
        suggestion.setSuggestionId("suggestion-1");
        return suggestion;
    }
}
