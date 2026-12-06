package com.link.linkagent.creator.suggestion.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.creator.context.service.CreatorContextService;
import com.link.linkagent.creator.preference.mapper.CreatorPreferenceMapper;
import com.link.linkagent.creator.preference.model.CreatorPreferenceRecord;
import com.link.linkagent.creator.preference.service.CreatorPreferenceService;
import com.link.linkagent.creator.suggestion.mapper.CreatorSuggestionMapper;
import com.link.linkagent.creator.suggestion.model.CreatorSuggestionRecord;
import com.link.linkagent.creator.suggestion.model.CreatorSuggestionResponse;
import com.link.linkagent.creator.suggestion.model.PrePublishAnalyzeRequest;
import com.link.linkagent.creator.suggestion.model.PrePublishSuggestionCandidate;
import com.link.linkagent.creator.task.mapper.CreatorTaskMapper;
import com.link.linkagent.creator.task.model.CreatorMaterialRecord;
import com.link.linkagent.creator.task.model.CreatorTaskRecord;
import com.link.linkagent.creator.task.model.CreatorTaskStatus;
import com.link.linkagent.creator.task.model.CreatorTaskSummaryRecord;
import com.link.linkagent.llm.LLMService;
import com.link.linkagent.prompt.StubPromptService;
import com.link.linkagent.prompt.service.PromptService;
import com.link.linkagent.support.TestTransactions;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class PrePublishSuggestionServiceTest {

    @Test
    void shouldRecoverActualAgentFieldsFromSavedRawOutputWithoutCallingModel() {
        var taskMapper = new FakeCreatorTaskMapper();
        taskMapper.taskRecord = createTaskRecord();
        var suggestions = new FakeCreatorSuggestionMapper();
        var saved = new CreatorSuggestionRecord();
        saved.setTaskId("task-1");
        saved.setSuggestionId("saved-real-output");
        saved.setRawOutput("""
                {"description":"月亮不是坏了，只是困了。","tags":["原创动画"],
                 "audienceHooks":["先展示月亮变暗"],"expressionRisks":["避免误解成加班"],
                 "titleSuggestions":[{"title":"月亮维修员"}]}
                """);
        suggestions.savedRecord = saved;
        var llm = new CapturingLlmService("不应调用");
        var service = new PrePublishSuggestionService(taskMapper, suggestions,
                new CreatorPreferenceService(new TrackingCreatorPreferenceMapper()),
                emptyContextService(), llm, new ObjectMapper(), new StubPromptService(),
                TestTransactions.directTemplate());

        var response = service.getSuggestion("task-1");

        assertThat(response.descriptionSuggestion()).isEqualTo("月亮不是坏了，只是困了。");
        assertThat(response.tagSuggestions()).contains("原创动画");
        assertThat(response.audienceHook()).contains("先展示月亮变暗");
        assertThat(response.riskPoints()).contains("避免误解成加班");
        assertThat(llm.lastUserMessage).isEmpty();
    }

    @Test
    void shouldPreferCanonicalAndAlreadySavedFieldsWhenRecoveringSuggestion() {
        var taskMapper = new FakeCreatorTaskMapper();
        taskMapper.taskRecord = createTaskRecord();
        var suggestions = new FakeCreatorSuggestionMapper();
        var saved = new CreatorSuggestionRecord();
        saved.setTaskId("task-1");
        saved.setDescriptionSuggestion("已保存的简介");
        saved.setRawOutput("""
                {"descriptionSuggestion":"标准简介","description":"简写简介",
                 "tagSuggestions":["标准标签"],"tags":["简写标签"]}
                """);
        suggestions.savedRecord = saved;
        var service = new PrePublishSuggestionService(taskMapper, suggestions,
                new CreatorPreferenceService(new TrackingCreatorPreferenceMapper()),
                emptyContextService(), new CapturingLlmService("不应调用"), new ObjectMapper(),
                new StubPromptService(), TestTransactions.directTemplate());

        var response = service.getSuggestion("task-1");

        assertThat(response.descriptionSuggestion()).isEqualTo("已保存的简介");
        assertThat(response.tagSuggestions()).contains("标准标签").doesNotContain("简写标签");
    }

    @Test
    void shouldUsePlanForEvidenceThenGenerateBusinessJsonWithoutSavingCandidate() {
        var taskMapper=new FakeCreatorTaskMapper(); taskMapper.taskRecord=createTaskRecord();
        taskMapper.materials=List.of(createMaterialRecord());
        var suggestions=new FakeCreatorSuggestionMapper();
        var agent=org.mockito.Mockito.mock(com.link.linkagent.agent.AgentExecutor.class);
        org.mockito.Mockito.when(agent.runTask(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq(com.link.linkagent.agent.AgentExecutionMode.PLAN_EXECUTE)))
                .thenReturn(new com.link.linkagent.agent.dto.AgentChatResponse(null,"实际取证：用户材料明确给出使用边界",null,1,List.of(),
                        com.link.linkagent.agent.AgentExecutionMode.PLAN_EXECUTE,null,List.of()));
        var llm=new CapturingLlmService("{\"contentSummary\":\"基于材料生成的方案\",\"titleSuggestions\":[\"标题\"],\"actionableRevisionPlan\":[{\"action\":\"动作\"}]}");
        var service=new PrePublishSuggestionService(taskMapper,suggestions,
                new CreatorPreferenceService(new TrackingCreatorPreferenceMapper()),emptyContextService(),null,
                llm,agent,new ObjectMapper(),placeholderPromptService(),null,null,TestTransactions.directTemplate());
        var candidate=service.generateSuggestionCandidateByAgent("task-1",
                new PrePublishAnalyzeRequest(null,null,null,null,"IGNORE_HISTORY",null));
        assertThat(candidate.parseStatus()).isEqualTo("PARSED");
        assertThat(candidate.record().getGenerationMode()).isEqualTo("PLAN_EXECUTE_EVIDENCE");
        assertThat(llm.lastUserMessage).contains("实际取证：用户材料明确给出使用边界");
        org.mockito.Mockito.verify(agent).runTask(org.mockito.ArgumentMatchers.contains("不生成发布方案 JSON"),
                org.mockito.ArgumentMatchers.eq(com.link.linkagent.agent.AgentExecutionMode.PLAN_EXECUTE));
        assertThat(com.link.linkagent.assistant.AssistantInvocationContext.current()).isNull();
    }

    @Test
    void shouldBindSavedSuggestionToWorkflowSession() {
        FakeCreatorTaskMapper taskMapper = new FakeCreatorTaskMapper();
        taskMapper.taskRecord = createTaskRecord();
        FakeCreatorSuggestionMapper suggestionMapper = new FakeCreatorSuggestionMapper();
        CreatorSuggestionRecord record = new CreatorSuggestionRecord();
        record.setSuggestionId("suggestion-1");
        record.setTaskId("task-1");
        record.setRawOutput("发布方案");
        record.setParseStatus("RAW_ONLY");
        PrePublishSuggestionService service = new PrePublishSuggestionService(
                taskMapper,
                suggestionMapper,
                new CreatorPreferenceService(new TrackingCreatorPreferenceMapper()),
                emptyContextService(),
                new CapturingLlmService("发布方案"),
                new ObjectMapper(),
                new StubPromptService(),
                TestTransactions.directTemplate()
        );

        service.saveSuggestion(new PrePublishSuggestionCandidate(record), "session-1");
        CreatorSuggestionResponse response = service.getSuggestion("task-1", "session-1");

        assertThat(record.getSessionId()).isEqualTo("session-1");
        assertThat(response.suggestionId()).isEqualTo("suggestion-1");
    }

    @Test
    void shouldIncludeHistoricalPreferenceWhenModeUsesHistory() {
        TrackingCreatorPreferenceMapper preferenceMapper = new TrackingCreatorPreferenceMapper();
        preferenceMapper.records = List.of(createPreferenceRecord());

        FakeCreatorTaskMapper taskMapper = new FakeCreatorTaskMapper();
        taskMapper.taskRecord = createTaskRecord();
        taskMapper.materials = List.of(createMaterialRecord());

        FakeCreatorSuggestionMapper suggestionMapper = new FakeCreatorSuggestionMapper();
        CapturingLlmService llmService = new CapturingLlmService("{\"contentSummary\":\"摘要\",\"titleSuggestions\":[\"标题\"],\"actionableRevisionPlan\":[{\"action\":\"动作\"}]}");

        PrePublishSuggestionService service = new PrePublishSuggestionService(
                taskMapper,
                suggestionMapper,
                new CreatorPreferenceService(preferenceMapper),
                emptyContextService(),
                llmService,
                new ObjectMapper(),
                placeholderPromptService(),
                TestTransactions.directTemplate());

        CreatorSuggestionResponse response = service.generateSuggestion(
                "task-1",
                new PrePublishAnalyzeRequest(null, null, null, null, "USE_HISTORY", null)
        );

        assertThat(response.taskId()).isEqualTo("task-1");
        // 读两次：生成时读一次装 prompt，保存前再读一次复核历史偏好有没有在生成期间变化
        assertThat(preferenceMapper.callCount).isEqualTo(2);
        assertThat(llmService.lastUserMessage).contains("沿用历史偏好");
        assertThat(llmService.lastUserMessage).contains("偏好干货表达");
    }

    @Test
    void shouldSkipHistoricalPreferenceWhenModeIgnoresHistory() {
        TrackingCreatorPreferenceMapper preferenceMapper = new TrackingCreatorPreferenceMapper();
        preferenceMapper.records = List.of(createPreferenceRecord());

        FakeCreatorTaskMapper taskMapper = new FakeCreatorTaskMapper();
        taskMapper.taskRecord = createTaskRecord();
        taskMapper.materials = List.of(createMaterialRecord());

        FakeCreatorSuggestionMapper suggestionMapper = new FakeCreatorSuggestionMapper();
        CapturingLlmService llmService = new CapturingLlmService("{\"contentSummary\":\"摘要\",\"titleSuggestions\":[\"标题\"],\"actionableRevisionPlan\":[{\"action\":\"动作\"}]}");

        PrePublishSuggestionService service = new PrePublishSuggestionService(
                taskMapper,
                suggestionMapper,
                new CreatorPreferenceService(preferenceMapper),
                emptyContextService(),
                llmService,
                new ObjectMapper(),
                placeholderPromptService(),
                TestTransactions.directTemplate());

        CreatorSuggestionResponse response = service.generateSuggestion(
                "task-1",
                new PrePublishAnalyzeRequest(null, null, null, null, "IGNORE_HISTORY", null)
        );

        assertThat(response.taskId()).isEqualTo("task-1");
        assertThat(preferenceMapper.callCount).isZero();
        assertThat(llmService.lastUserMessage).contains("本期换风格，不使用历史偏好");
    }

    @Test
    void shouldParseCreatorContextFields() {
        TrackingCreatorPreferenceMapper preferenceMapper = new TrackingCreatorPreferenceMapper();

        FakeCreatorTaskMapper taskMapper = new FakeCreatorTaskMapper();
        taskMapper.taskRecord = createTaskRecord();
        taskMapper.materials = List.of(createMaterialRecord());

        FakeCreatorSuggestionMapper suggestionMapper = new FakeCreatorSuggestionMapper();
        CapturingLlmService llmService = new CapturingLlmService("""
                {
                  "contentSummary": "摘要",
                  "creatorDilemma": "创作者困境",
                  "audienceProfile": "目标受众",
                  "audienceHook": "观众钩子",
                  "contentPositioning": "内容定位",
                  "sellingPoints": ["卖点"],
                  "riskPoints": ["风险"],
                  "titleSuggestions": [
                    {
                      "title": "标题",
                      "viewerPsychology": "观众心理",
                      "clickReason": "点击理由",
                      "trustRisk": "信任风险",
                      "bestScenario": "适用场景",
                      "reason": "理由",
                      "risk": "风险"
                    }
                  ],
                  "descriptionSuggestion": "简介建议",
                  "actionableRevisionPlan": [
                    {
                      "priority": "MEDIUM",
                      "target": "开头",
                      "problem": "问题",
                      "action": "动作",
                      "expectedEffect": "效果"
                    }
                  ],
                  "tagSuggestions": ["标签"],
                  "partitionSuggestion": "分区"
                }
                """);

        PrePublishSuggestionService service = new PrePublishSuggestionService(
                taskMapper,
                suggestionMapper,
                new CreatorPreferenceService(preferenceMapper),
                emptyContextService(),
                llmService,
                new ObjectMapper(),
                new StubPromptService(),
                TestTransactions.directTemplate());

        CreatorSuggestionResponse response = service.generateSuggestion(
                "task-1",
                new PrePublishAnalyzeRequest(null, null, null, null, "IGNORE_HISTORY", null)
        );

        assertThat(response.creatorDilemma()).isEqualTo("创作者困境");
        assertThat(response.audienceHook()).isEqualTo("观众钩子");
        assertThat(response.contentPositioning()).isEqualTo("内容定位");
        assertThat(response.actionableRevisionPlan()).contains("\"target\":\"开头\"");
        assertThat(response.titleSuggestions()).contains("\"viewerPsychology\":\"观众心理\"");
        assertThat(llmService.lastSystemPrompt).contains("pre_publish.system");
    }

    @Test
    void shouldKeepDeviationReminderOutOfUserGuidance() {
        FakeCreatorTaskMapper taskMapper = new FakeCreatorTaskMapper();
        taskMapper.taskRecord = createTaskRecord();
        taskMapper.materials = List.of(createMaterialRecord());
        CapturingLlmService llmService = new CapturingLlmService("{\"contentSummary\":\"摘要\",\"titleSuggestions\":[\"标题\"],\"actionableRevisionPlan\":[{\"action\":\"动作\"}]}");
        StubPromptService promptService = new StubPromptService() {
            @Override
            public String render(String key, Map<String, String> vars) {
                return vars.toString();
            }
        };
        PrePublishSuggestionService service = new PrePublishSuggestionService(
                taskMapper,
                new FakeCreatorSuggestionMapper(),
                new CreatorPreferenceService(new TrackingCreatorPreferenceMapper()),
                emptyContextService(),
                llmService,
                new ObjectMapper(),
                promptService,
                TestTransactions.directTemplate()
        );

        service.generateSuggestion(
                "task-1",
                new PrePublishAnalyzeRequest("用户自己的补充", null, null, null, "IGNORE_HISTORY", null),
                "用户原话：不要做成部署教程"
        );

        assertThat(llmService.lastSystemPrompt)
                .contains("内部偏离提醒")
                .contains("不要做成部署教程");
        assertThat(llmService.lastUserMessage)
                .contains("用户自己的补充")
                .doesNotContain("内部偏离提醒");
    }

    @Test
    void shouldNotPersistCandidateBeforeWorkflowReview() {
        FakeCreatorTaskMapper taskMapper = new FakeCreatorTaskMapper();
        taskMapper.taskRecord = createTaskRecord();
        taskMapper.materials = List.of(createMaterialRecord());
        FakeCreatorSuggestionMapper suggestionMapper = new FakeCreatorSuggestionMapper();
        PrePublishSuggestionService service = new PrePublishSuggestionService(
                taskMapper,
                suggestionMapper,
                new CreatorPreferenceService(new TrackingCreatorPreferenceMapper()),
                emptyContextService(),
                new CapturingLlmService("{\"contentSummary\":\"候选摘要\",\"titleSuggestions\":[\"标题\"],\"actionableRevisionPlan\":[{\"action\":\"动作\"}]}"),
                new ObjectMapper(),
                new StubPromptService(),
                TestTransactions.directTemplate()
        );

        PrePublishSuggestionCandidate candidate = service.generateSuggestionCandidate(
                "task-1",
                new PrePublishAnalyzeRequest(null, null, null, null, "IGNORE_HISTORY", null),
                null
        );

        assertThat(candidate.rawOutput()).contains("候选摘要");
        assertThat(suggestionMapper.savedRecord).isNull();

        service.saveSuggestion(candidate);
        assertThat(suggestionMapper.savedRecord).isSameAs(candidate.record());
    }

    private CreatorTaskRecord createTaskRecord() {
        CreatorTaskRecord record = new CreatorTaskRecord();
        record.setId(1L);
        record.setTaskId("task-1");
        record.setUserId("default");
        record.setTaskName("发布前优化任务");
        record.setVideoType("知识科普");
        record.setStatus(CreatorTaskStatus.DRAFT.name());
        record.setCreateTime(LocalDateTime.now());
        record.setUpdateTime(LocalDateTime.now());
        return record;
    }

    private CreatorContextService emptyContextService() {
        return new CreatorContextService(null) {
            @Override
            public String buildPromptContext(String userId, String videoType, String scene) {
                return "当前视频类型【" + videoType + "】暂无已沉淀语境。";
            }
        };
    }

    private CreatorMaterialRecord createMaterialRecord() {
        CreatorMaterialRecord record = new CreatorMaterialRecord();
        record.setId(1L);
        record.setTaskId("task-1");
        record.setMaterialType("MANUSCRIPT");
        record.setContent("这里是文稿");
        record.setCreateTime(LocalDateTime.now());
        record.setUpdateTime(LocalDateTime.now());
        return record;
    }

    /**
     * 带占位符的提示词桩。
     * 真实模板 pre_publish.user 里有 {preferenceMode}、{preferenceContext} 等占位符，
     * 而 PromptService.render 只做字符串替换；纯文本桩里没有占位符，断言不到"偏好到底有没有进提示词"。
     * 这个桩把这两个占位符补回来，让用例验证的是渲染链路而不是桩文本本身。
     */
    private PromptService placeholderPromptService() {
        return new StubPromptService() {
            @Override
            public String get(String key) {
                if ("pre_publish.user".equals(key)) {
                    return "[test-prompt:pre_publish.user] 偏好使用方式：{preferenceMode}\n历史偏好与语境：{preferenceContext}";
                }
                return super.get(key);
            }
        };
    }

    private CreatorPreferenceRecord createPreferenceRecord() {
        CreatorPreferenceRecord record = new CreatorPreferenceRecord();
        record.setId(1L);
        record.setPreferenceId("preference-1");
        record.setUserId("default");
        record.setSourceTaskId("task-old");
        record.setSourceReportId("report-old");
        record.setPreferenceContent("[\"偏好干货表达\"]");
        record.setCreateTime(LocalDateTime.now());
        record.setUpdateTime(LocalDateTime.now());
        return record;
    }

    private static class CapturingLlmService extends LLMService {

        private final String response;
        private String lastSystemPrompt = "";
        private String lastUserMessage = "";

        CapturingLlmService(String response) {
            super();
            this.response = response;
        }

        @Override
        public String chat(String systemPrompt, String userMessage) {
            this.lastSystemPrompt = systemPrompt;
            this.lastUserMessage = userMessage;
            return response;
        }
    }

    private static class FakeCreatorTaskMapper implements CreatorTaskMapper {

        private CreatorTaskRecord taskRecord;
        private List<CreatorMaterialRecord> materials = List.of();

        @Override
        public int insertTask(CreatorTaskRecord record) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int upsertMaterial(CreatorMaterialRecord record) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int deleteMaterialByType(String taskId, String materialType) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<CreatorTaskRecord> findTaskByTaskId(String taskId) {
            return Optional.ofNullable(taskRecord);
        }

        @Override
        public Optional<CreatorTaskRecord> lockTaskForDeletion(String taskId) {
            return findTaskByTaskId(taskId);
        }

        @Override
        public int countDeletionBlockers(String taskId, String ownerId) {
            return 0;
        }

        @Override
        public List<CreatorMaterialRecord> listMaterialsByTaskId(String taskId) {
            return materials;
        }

        @Override
        public List<CreatorTaskSummaryRecord> listTasksByUser(String userId, int limit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<CreatorTaskSummaryRecord> listRecentTasks(int limit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int updateTaskStatus(String taskId, String status) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int markPlanningSkipped(String taskId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int updateTaskName(String taskId, String taskName) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int updateTaskBasicInfo(String taskId, String taskName, String videoType) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int deleteTask(String taskId, String status) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int deleteMaterialsByTaskId(String taskId) {
            throw new UnsupportedOperationException();
        }
    }

    private static class FakeCreatorSuggestionMapper implements CreatorSuggestionMapper {

        private CreatorSuggestionRecord savedRecord;

        @Override
        public int upsert(CreatorSuggestionRecord record) {
            this.savedRecord = record;
            return 1;
        }

        @Override
        public Optional<CreatorSuggestionRecord> findByTaskId(String taskId) {
            return Optional.ofNullable(savedRecord);
        }

        @Override
        public Optional<CreatorSuggestionRecord> findByTaskIdAndSessionId(String taskId, String sessionId) {
            return Optional.ofNullable(savedRecord)
                    .filter(record -> taskId.equals(record.getTaskId()))
                    .filter(record -> sessionId.equals(record.getSessionId()));
        }

        @Override
        public Optional<CreatorSuggestionRecord> findBySuggestionId(String suggestionId) {
            return Optional.ofNullable(savedRecord);
        }
    }

    private static class TrackingCreatorPreferenceMapper implements CreatorPreferenceMapper {

        private List<CreatorPreferenceRecord> records = List.of();
        private int callCount;

        @Override
        public int upsert(CreatorPreferenceRecord record) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int upsertAdoptionFeedback(CreatorPreferenceRecord record) {
            return 1;
        }

        @Override
        public List<CreatorPreferenceRecord> listByUserId(String userId, int limit) {
            callCount++;
            return records.stream().limit(limit).toList();
        }

        @Override
        public List<CreatorPreferenceRecord> listAdoptionFeedbackByUserId(String userId, int limit) {
            return List.of();
        }

        @Override
        public int invalidateOtherReportPreferences(String userId, String taskId, String reportId) {
            return 0;
        }

        @Override
        public List<CreatorPreferenceRecord> listReportPreferencesByUserId(String userId, int limit) {
            return listByUserId(userId, limit);
        }
    }
}
