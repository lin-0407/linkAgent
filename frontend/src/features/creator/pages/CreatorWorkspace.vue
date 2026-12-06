<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { errorText } from '@/shared/utils/error'
import { storeToRefs } from 'pinia'
import { FileText, FolderOpen, MonitorPlay, Plus } from '@lucide/vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import { ApiError } from '@/shared/api/http'
import {
  createCreatorTask,
  createInteractiveTask,
  getCreatorTask,
  getInteractiveTask,
  getPostPublishReadiness,
  listCreatorReportHistory,
  disableCreatorContextTerm,
  recordCreatorContextTermFeedback,
  saveCreatorContextTerm,
  skipCreatorTaskToPreflight,
} from '@/features/creator/api/creator'
import {
  getCurrentDraftVideo,
  getCurrentMediaProcessingJob,
  getCurrentPreflightReview,
  getMediaFeatureStatus,
} from '@/features/creator/api/media'
import { getCurrentProductionPlan } from '@/features/creator/api/creatorProduction'
import { sendVideoDraftToScreening } from '@/features/creator/api/creationProduction'
import NotificationToast from '@/shared/components/NotificationToast.vue'
import CreatorDeleteConfirmModal from '@/features/creator/components/CreatorDeleteConfirmModal.vue'
import CreatorDevTestModal from '@/features/creator/components/CreatorDevTestModal.vue'
import CreatorPreflightEntryModal from '@/features/creator/components/CreatorPreflightEntryModal.vue'
import CreatorProjectNameDialog from '@/features/creator/components/CreatorProjectNameDialog.vue'
import CreatorResultModal from '@/features/creator/components/CreatorResultModal.vue'
import CreatorTaskManagerModal from '@/features/creator/components/CreatorTaskManagerModal.vue'
import CreatorWorkflowMessageModal from '@/features/creator/components/CreatorWorkflowMessageModal.vue'
import { createPrePublishLayoutPreviewFixture } from '@/features/creator/fixtures/prePublishLayoutPreview'
import { projectProgressLabel } from '@/features/creator/composables/creatorProjects'
import { useRecentProjects } from '@/features/creator/composables/useRecentProjects'
import { useCreatorFeedbackEvent } from '@/features/creator/composables/useCreatorFeedbackEvent'
import {
  provideCreatorWorkspace,
  type CreatorWorkspaceHistoricalPreferenceGroup,
} from '@/features/creator/composables/useCreatorWorkspaceContext'
import {
  contextTermPolarity,
  contextTermTypeLabel,
  formatDate,
  formatDuration,
  formatInputCount,
  formatUsageToken,
  hasFeedbackResult,
  hasPrePublishResult,
  hasText,
  normalizeContextTermText,
  parseJsonArray,
  preferenceItemText,
  preferenceModeNoteByMode,
  shortId,
  statusLabel,
  usageCategoryLabel,
  usageStatusClass,
  usageStatusLabel,
} from '@/features/creator/composables/creatorWorkspaceUtils'
import type {
  CreatorContextPolarity,
  CreatorContextTerm,
  CreatorContextTermPayload,
  CreatorContextTermType,
  CreatorPreferenceMode,
  CreatorProject,
  CreatorProjectName,
  CreatorReport,
  CreatorFeedbackReport,
  CreatorTask,
  CreatorTaskSummary,
  CreatorWorkflowStage,
  LlmApiModelCategory,
  PostPublishReadiness,
  ResultModalTarget,
} from '@/features/creator/types/creator'
import type { DraftVideo, MediaProcessingJob, PreflightReviewStatus, ScreeningDraftEdit } from '@/features/creator/types/media'
import type { DraftForScreening } from '@/features/creator/types/creationProduction'
import { useCreatorStore } from '@/features/creator/stores/creatorStore'
import { useAssistantBusinessRefresh } from '@/shared/composables/useAssistantBusinessRefresh'
import { useCreatorEvaluation, type CreatorEvaluationResultDraft } from '@/features/creator/composables/useCreatorEvaluation'
import { useCreatorUsage } from '@/features/creator/composables/useCreatorUsage'
import { useCreatorContext } from '@/features/creator/composables/useCreatorContext'
import { useCreatorGuidance } from '@/features/creator/composables/useCreatorGuidance'
import { useCreatorTask } from '@/features/creator/composables/useCreatorTask'
import { useCreatorWorkflow } from '@/features/creator/composables/useCreatorWorkflow'
import { useCreatorFeedback } from '@/features/creator/composables/useCreatorFeedback'
import { useCreatorReviewJobs } from '@/features/creator/composables/useCreatorReviewJobs'
type CreatorWorkStep = 'prePublish' | 'production' | 'preflight' | 'feedback' | 'report'
type CreatorStepKey = 'task' | CreatorWorkStep
type TaskSelectionOptions = {
  requestedStep?: 'preflight' | 'feedback' | 'report'
  entryPath?: string
  reload?: boolean
  discardConfirmed?: boolean
  openDrafts?: boolean
  preferredDraftId?: string
}
type ContextTermOption = {
  value: CreatorContextTermType
  label: string
  polarity: CreatorContextPolarity
}

const VideoCreationChat = defineAsyncComponent(() => import('@/features/creator/components/VideoCreationChat.vue'))
const CreatorContextLibraryModal = defineAsyncComponent(
  () => import('@/features/creator/components/CreatorContextLibraryModal.vue'),
)
const CreatorStudioSidebar = defineAsyncComponent(() => import('@/features/creator/components/CreatorStudioSidebar.vue'))
const FeedbackTab = defineAsyncComponent(() => import('@/features/creator/components/FeedbackTab.vue'))
const GuidanceEditorModal = defineAsyncComponent(() => import('@/features/creator/components/GuidanceEditorModal.vue'))
const MaterialsTab = defineAsyncComponent(() => import('@/features/creator/components/MaterialsTab.vue'))
const PreflightTab = defineAsyncComponent(() => import('@/features/creator/components/PreflightTab.vue'))
const PrePublishTab = defineAsyncComponent(() => import('@/features/creator/components/PrePublishTab.vue'))
const ProductionPlanTab = defineAsyncComponent(() => import('@/features/creator/components/ProductionPlanTab.vue'))
const ReportTab = defineAsyncComponent(() => import('@/features/creator/components/ReportTab.vue'))
const TaskListPanel = defineAsyncComponent(() => import('@/features/creator/components/TaskListPanel.vue'))
const UsageTab = defineAsyncComponent(() => import('@/features/creator/components/UsageTab.vue'))

const props = withDefaults(
  defineProps<{
    developerMode?: boolean
  }>(),
  {
    developerMode: false,
  },
)
const route = useRoute()
const router = useRouter()

// 仅开发环境允许通过显式查询参数进入无后端布局预览，生产构建不会响应这个入口。
const isLayoutPreviewMode =
  import.meta.env.DEV &&
  new URLSearchParams(window.location.search).get('layoutPreview') === 'prepublish'

// 发布前设置由任务接口持久化，反馈指导词仍保留为本机通用配置。
const guidance = useCreatorGuidance()
const {
  prePublishForm, feedbackAnalyzeForm,
  guidanceEditorTarget, lastPrePublishPreferenceMode, hasPrePublishPreferenceModeSnapshot,
  hasTaskGuidanceInput, hasPrePublishSettingsChanges,
  isLoadingPrePublishSettings, isSavingPrePublishSettings,
  prePublishSettingsSaveState, prePublishSettingsError, prePublishSettingsErrorSource,
  loadGuidanceSettings, openGuidanceEditor, closeGuidanceEditor,
  resetCurrentGuidance, resetTaskGuidanceFields,
  markPrePublishGuidanceSubmitted, markFeedbackGuidanceSubmitted,
  loadTaskPrePublishSettings, saveTaskPrePublishSettings,
} = guidance
const preferenceModeOptions: Array<{
  value: CreatorPreferenceMode
  label: string
  description: string
}> = [
  {
    value: 'USE_HISTORY',
    label: '沿用历史偏好',
    description: '参考最近复盘',
  },
  {
    value: 'IGNORE_HISTORY',
    label: '本期换风格',
    description: '不带入历史',
  },
  {
    value: 'EXPERIMENT',
    label: '试验新方向',
    description: '新要求优先',
  },
]
// 短文稿在 P0-1 中可能只是“已确认创意方向”，不能当成完整成片文稿来阻断 AI 补稿。
const fullScriptMinLength = 800
// 后端保存 AI 补稿时会写入该前缀。它让短创意和已经可用于生成发布方案的草稿保持可区分。
const aiGeneratedManuscriptPrefix = '【AI 可编辑文稿草稿】'
const contextTermOptions: ContextTermOption[] = [
  { value: 'KEYWORD', label: '关键词', polarity: 'POSITIVE' },
  { value: 'SLANG', label: '圈内黑话', polarity: 'POSITIVE' },
  { value: 'MEME', label: '梗表达', polarity: 'POSITIVE' },
  { value: 'TITLE_PATTERN', label: '标题套路', polarity: 'POSITIVE' },
  { value: 'AUDIENCE_CONCERN', label: '观众关注点', polarity: 'POSITIVE' },
  { value: 'TABOO', label: '慎用表达', polarity: 'NEGATIVE' },
]
const usageCategoryOptions: Array<{
  value: 'ALL' | LlmApiModelCategory
  label: string
}> = [
  { value: 'ALL', label: '全部模型' },
  { value: 'TEXT', label: '文本 LLM' },
  { value: 'EMBEDDING', label: '向量化' },
  { value: 'RERANK', label: 'Rerank' },
]


// feedbackForm 统一来源：见 Adapter Layer → feedbackModule

// feedbackChatForm / feedbackScriptForm 统一来源：见 Adapter Layer → feedbackModule

const errorMessage = ref('')
const successMessage = ref('')
const taskModule = useCreatorTask(errorMessage)
const {
  tasks, selectedTask, taskManageMode, taskSearchQuery, taskStatusFilter,
  taskForm, pendingDeleteTask,
  isLoadingTasks, isCreatingTask, isUpdatingTask, isDeletingTask,
  selectedTaskId, hasSelectedTask, hasSelectedTaskMaterials, hasTaskMaterialInput,
  hasUnsavedTaskFormInput,
  filteredTasks, taskSummaryStats, taskSubmitLabel, taskFormTitle, taskFormHint,
  currentVideoType,
  taskStatusOptions, videoTypeOptions,
} = taskModule

// 任务列表是导航型信息，默认收进弹窗，避免持续挤占创作主流程空间。
const isTaskManagerOpen = ref(false)
const isTaskComposerOpen = ref(false)
const isSkippingToPreflight = ref(false)
const preflightEntryOpen = ref(false)
const preflightEntryExisting = ref(false)
const preflightEntryTaskId = ref('')
const preflightEntryDraft = ref<DraftForScreening | null>(null)
const preflightEntryError = ref('')
const creatorMain = ref<HTMLElement | null>(null)
const studioStart = ref<HTMLElement | null>(null)
// 任务编辑会临时进入资料页，记录编辑前阶段，避免取消或保存后把用户困在第一阶段。
const editReturnStep = ref<CreatorWorkStep>('prePublish')
// 评测域状态迁移至 useCreatorEvaluation
const evaluationModule = useCreatorEvaluation(errorMessage)
const {
  evalCases, selectedEvalResultId, evalStageFilter,
  evalResults, evalPromptVersionStats, evalResultDraft,
  isLoadingEvalCases, isLoadingEvalResults, isRecordingEvalResult,
  filteredEvalCases, selectedEvalCase, selectedEvalResult, canRecordEvalResult,
  loadEvaluationCases, refreshEvaluationResults,
  selectEvalCase, submitEvalResult,
} = evaluationModule
const isDeveloperTestOpen = ref(false)
const isGuidanceBackdropPointerDown = ref(false)
// 语境库域迁移至 useCreatorContext（saveContextTerm 作为编排函数留在组件）
const contextModule = useCreatorContext(errorMessage)
const {
  creatorPreferences, creatorContextTerms,
  isLoadingCreatorPreferences, creatorPreferencesError, isLoadingCreatorContextTerms,
  isSavingCreatorContextTerm, savingContextTermKey,
  loadCreatorPreferences, loadCreatorContextTerms,
} = contextModule
// disableContextTerm / feedbackContextTerm 保留在组件：有 errorMessage/successMessage 交互逻辑
const contextTermForm = reactive({
  term: '',
  termType: 'KEYWORD' as CreatorContextTermType,
  evidenceText: '',
})
// 开销统计域迁移至 useCreatorUsage
const usageModule = useCreatorUsage(() => selectedTaskId.value, errorMessage)
const {
  usageSummary, usageCallPage, usageCategoryFilter, usageCurrentPage,
  isLoadingUsageStats,
  usageCategorySummaries, usageTotalPages,
  refreshUsageStats, changeUsageCategoryFilter, changeUsagePage,
} = usageModule
const workflowModule = useCreatorWorkflow(
  selectedTaskId,
  hasSelectedTaskMaterials,
  errorMessage,
  () => { void refreshUsageStats(1, false) },
)
const {
  workflowSession, workflowMessages, workflowSteps, workflowMessageDraft,
  suggestion, workflowMessageModalOpen,
  isAnalyzingPrePublish, isConfirmingPrePublish, isGeneratingPrePublishDraft,
  isLoadingWorkflow, isSendingWorkflowMessage,
  canSendWorkflowMessage, canRunPrePublishAnalyze, canConfirmPrePublish,
  prePublishAnalyzeUnavailableReason, workflowStatusText,
  workflowSseText: liveWorkflowSseText,
  disconnect: closeWorkflowEventSource,
} = workflowModule
const workflowSseText = computed(() =>
  isLayoutPreviewMode ? '实时连接' : liveWorkflowSseText.value,
)
const hasConfirmedPrePublish = computed(() => {
  return workflowSession.value?.status === 'CONFIRMED'
    && Boolean(workflowSession.value.confirmedResultId)
})
// activeStep / restoredTaskId 从 Pinia creatorStore 读取，替代原来的 localStorage + persistWorkspaceState 模式
const creatorStore = useCreatorStore()
useAssistantBusinessRefresh(['tasks.', 'creative.', 'workflow.', 'blueprint.', 'media.', 'processing.', 'screening.', 'feedback.', 'review.', 'competitor.', 'bilibili.'], async changes => {
  if (isLayoutPreviewMode) return
  const current = selectedTask.value?.taskId || activeInteractiveTaskId.value
  const deleted = changes.some(change => change.operation === 'tasks.deleteTask' && change.taskId === current)
  if (deleted) {
    creatorStore.setActiveInteractiveTaskId(null)
    creatorStore.setSelectedTaskId(null)
    restoredTaskId.value = ''
    resetSelectedWorkspace()
  }
  await taskModule.refreshTasks()
  // 后台结果可以刷新，尚未发送的创作输入和本地上传不能被自动重载覆盖。
  if (!deleted && current && changes.some(change => change.taskId === current)
    && !hasUnsavedCurrentTaskInput.value && !hasPendingInteractiveUpload.value) {
    await selectTask(current, { reload: true })
  }
})
const { activeStep, restoredTaskId, activeInteractiveTaskId } = storeToRefs(creatorStore)
// 恢复期间使用稳定骨架隔离旧任务控件，避免异步状态陆续返回时暴露错误步骤或危险操作。
const isRestoringTask = ref(
  !isLayoutPreviewMode && Boolean(creatorStore.selectedTaskId || creatorStore.activeInteractiveTaskId || routeQueryText(route.query.taskId)),
)
let taskRestoreVersion = 0
const isPreparingPrePublishAnalyze = ref(false)
let prePublishAnalyzeAttemptVersion = 0
const hasPendingInteractiveUpload = ref(false)
const aiCreationInstance = ref(0)
const isMediaFeatureEnabled = ref(false)
const isMediaFeatureAvailabilityResolved = ref(false)
const currentDraftVideo = ref<DraftVideo | null>(null)
const currentMediaProcessingStatus = ref<MediaProcessingJob['status'] | null>(null)
const currentPreflightReviewStatus = ref<PreflightReviewStatus | null>(null)
const postPublishReadiness = ref<PostPublishReadiness | null>(null)
const productionPlanReady = ref(false)
const hasSkippedPlanning = computed(() => Boolean(selectedTask.value?.planningSkipped))
let currentDraftRefreshGeneration = 0
const mediaFeatureUnavailableMessage =
  '发布前试映未启用，任务不能进入观众反馈阶段。请先完成媒体配置并开启该能力。'
const mediaPreflightRequiredMessage =
  '请先在成片试映完成媒体探测、预处理和发布前试映，再进入观众反馈阶段。'
type CreatorStepMeta = {
  key: CreatorStepKey
  label: string
  shortLabel: string
  description: string
}
const creatorStepMetas = computed<CreatorStepMeta[]>(() => {
  const steps: CreatorStepMeta[] = [
    { key: 'task', label: '视频资料', shortLabel: '资料', description: '填写视频基础信息' },
    {
      key: 'prePublish',
      label: '发布方案',
      shortLabel: '发布',
      description: hasSkippedPlanning.value ? '已有成片，已跳过' : '生成发布计划与方案',
    },
    {
      key: 'production',
      label: '制作蓝图',
      shortLabel: '制作',
      description: hasSkippedPlanning.value ? '已有成片，已跳过' : '拆解制作步骤与工具',
    },
  ]
  if (isMediaFeatureEnabled.value) {
    steps.push({ key: 'preflight', label: '成片试映', shortLabel: '试映', description: '上传成片并完成发布前体检' })
  }
  steps.push(
    { key: 'feedback', label: '观众反馈', shortLabel: '反馈', description: '收集观众意见与反馈' },
    { key: 'report', label: '总体复盘', shortLabel: '复盘', description: '汇总反馈与可选竞品结论' },
  )
  return steps
})
const currentTaskProgressIndex = computed(() => {
  if (!selectedTask.value) {
    return 0
  }
  return creatorStepMetas.value.findIndex((step) => step.key === resolveTaskEntryStep(selectedTask.value!))
})
const isContextLibraryOpen = ref(false)
const resultModalTarget = ref<ResultModalTarget | null>(null)

// 建议卡片反馈事件上报：复用已有的 successMessage/errorMessage toast 通道，
// 点击"采纳/不太好"后由这里统一写 creator_event 表，触发画像增量更新
const feedbackEvent = useCreatorFeedbackEvent(successMessage, errorMessage)

const restoredInteractiveTitle = ref<{ taskId: string; taskName: string } | null>(null)
const {
  projects: recentProjects,
  loading: loadingRecentProjects,
  failed: recentProjectsFailed,
  refresh: refreshRecentProjects,
  applyName: applyRecentProjectName,
} = useRecentProjects(!isLayoutPreviewMode)
watch(tasks, () => void refreshRecentProjects())
watch(
  [() => currentDraftVideo.value?.versionId, () => currentDraftVideo.value?.status,
    currentMediaProcessingStatus, currentPreflightReviewStatus],
  () => void refreshRecentProjects(true),
)

const interactiveTaskTitle = computed(() =>
  recentProjects.value.find((project) => project.taskId === activeInteractiveTaskId.value)?.taskName ??
  tasks.value.find((task) => task.taskId === activeInteractiveTaskId.value)?.taskName ??
  (restoredInteractiveTitle.value?.taskId === activeInteractiveTaskId.value ? restoredInteractiveTitle.value.taskName : ''),
)
const interactiveScreeningTaskId = ref('')
const preferredInteractiveDraftId = ref('')
const studioProjects = computed<CreatorProject[]>(() => {
  if (!isLayoutPreviewMode) return recentProjects.value
  return tasks.value.map((task) => ({
    taskId: task.taskId, taskName: task.taskName, videoType: task.videoType, phase: 'CREATION',
    activity: 'PLANNED', entryStep: null, draftId: null, draftVersion: null,
    progressPercent: null, running: false, updatedAt: task.updateTime,
  }))
})
const currentProjectProgress = computed(() => {
  const project = studioProjects.value.find((item) => item.taskId === selectedTaskId.value)
  return project ? projectProgressLabel(project) : ''
})
const renamingProject = ref<CreatorProjectName | null>(null)

function applyProjectName(renamed: CreatorProjectName) {
  const selected = selectedTask.value
  if (selected?.taskId === renamed.taskId) {
    if (taskForm.taskName === selected.taskName) taskForm.taskName = renamed.taskName
    selectedTask.value = { ...selected, taskName: renamed.taskName }
  }
  if (activeInteractiveTaskId.value === renamed.taskId) restoredInteractiveTitle.value = renamed
  tasks.value = tasks.value.map((task) => task.taskId === renamed.taskId ? { ...task, taskName: renamed.taskName } : task)
  applyRecentProjectName(renamed)
  void refreshRecentProjects(true)
  successMessage.value = '项目名称已更新。'
}

const showDeveloperTools = computed(() => props.developerMode)
const hasCompletedCreatorReport = computed(() =>
  ['ANALYZED', 'ARCHIVED'].includes(selectedTask.value?.status ?? ''),
)
const hasFullScriptMaterial = computed(() =>
  Boolean(
    selectedTask.value?.materials.some(
      (material) =>
        (material.materialType === 'MANUSCRIPT' || material.materialType === 'SUBTITLE') &&
        hasText(material.content) &&
        material.content.trim().length >= fullScriptMinLength,
    ),
  ),
)
const hasGeneratedPrePublishDraft = computed(() =>
  Boolean(
    selectedTask.value?.materials.some(
      (material) =>
        material.materialType === 'MANUSCRIPT' &&
        hasText(material.content) &&
        material.content.trim().startsWith(aiGeneratedManuscriptPrefix),
    ),
  ),
)
// 已保存的 AI 草稿虽可能不足 800 字，但已经是可分析材料，不能继续把用户困在补稿状态。
const hasPrePublishScriptMaterial = computed(
  () => hasFullScriptMaterial.value || hasGeneratedPrePublishDraft.value,
)
const canEnterPreflight = computed(() =>
  hasSelectedTask.value
    && isMediaFeatureEnabled.value
    && (hasSkippedPlanning.value || (hasConfirmedPrePublish.value && productionPlanReady.value)),
)
const hasReadyPreflightDraft = computed(() => currentDraftVideo.value?.status === 'READY_FOR_REVIEW')
const hasCompletedPreflightProcessing = computed(
  () => hasReadyPreflightDraft.value && currentMediaProcessingStatus.value === 'COMPLETED',
)
const hasCompletedPreflightReview = computed(
  () => hasCompletedPreflightProcessing.value && currentPreflightReviewStatus.value === 'COMPLETED',
)
const canEnterFeedback = computed(() => {
  const task = selectedTask.value
  if (!task) return false
  if (hasFeedbackResult(task.status)) return true
  if (!isMediaFeatureEnabled.value) return false
  if (postPublishReadiness.value?.taskId === task.taskId) return postPublishReadiness.value.ready
  return (hasSkippedPlanning.value || (hasConfirmedPrePublish.value && productionPlanReady.value))
    && hasCompletedPreflightReview.value
})
const latestOverallReport = ref<CreatorReport | null>(null)
watch(selectedTaskId, () => { latestOverallReport.value = null }, { flush: 'sync' })
const reviewJobs = useCreatorReviewJobs(selectedTaskId, {
  feedback: (report) => void handleFeedbackAnalyzed(report),
  overall: (report) => void handleCreatorReportGenerated(report),
  superseded: (taskId) => void reloadChangedReviewSources(taskId),
}, showError)
const feedbackModule = useCreatorFeedback(
  selectedTaskId,
  canEnterFeedback,
  errorMessage,
  successMessage,
  syncTaskAfterFeedbackChange,
  reviewJobs.isAnalyzingFeedback,
)
watch(() => feedbackModule.feedbackFetchJob.value?.status, () => void refreshRecentProjects(true))
watch([() => reviewJobs.feedback.value?.status, () => reviewJobs.overall.value?.status], () => void refreshRecentProjects(true))
const reportHistoryTaskId = ref('')
const hasReportHistory = computed(() => Boolean(selectedTaskId.value && reportHistoryTaskId.value === selectedTaskId.value))
const {
  feedback, feedbackDashboard, feedbackReport,
  feedbackChatResult, feedbackChatTurns, feedbackFetchResult,
  feedbackImportFile,
  feedbackEvidenceIndexStatus, feedbackEvidenceIndexWarnings,
  feedbackForm, feedbackChatForm, feedbackScriptForm,
  isFeedbackChatDrawerOpen,
  isSavingFeedback, isImportingFeedback, isFetchingFeedback,
  isAnalyzingFeedback, isAskingFeedbackChat,
  isRebuildingFeedbackEvidenceIndex, isLoadingFeedbackEvidenceIndexStatus,
  hasFeedbackSampleInput, canAskFeedbackChat,
  feedbackDashboardWarnings, feedbackImportWarnings, feedbackScriptBv, hasUnsavedTaskFeedbackInput,
} = feedbackModule
const canRunFeedbackAnalyze = computed(() => feedbackModule.canRunFeedbackAnalyze.value && !reviewJobs.isBusy.value)
const hasUnsavedCurrentTaskInput = computed(() =>
  hasUnsavedTaskFormInput.value ||
    hasUnsavedTaskFeedbackInput.value ||
    hasTaskGuidanceInput.value ||
    Boolean(
      workflowMessageDraft.value.trim() ||
        contextTermForm.term.trim() ||
        contextTermForm.evidenceText.trim(),
    ),
)
const canGeneratePrePublishDraft = computed(() => {
  const status = workflowSession.value?.status
  return Boolean(
    hasSelectedTask.value &&
      hasSelectedTaskMaterials.value &&
      workflowSession.value &&
      !hasPrePublishScriptMaterial.value &&
      !isSendingWorkflowMessage.value &&
      !isAnalyzingPrePublish.value &&
      !isConfirmingPrePublish.value &&
      !isGeneratingPrePublishDraft.value &&
      status !== 'RUNNING' &&
      status !== 'CONFIRMED' &&
      status !== 'CANCELLED',
  )
})
const isActiveStepReadOnly = computed(() => {
  if (isLayoutPreviewMode) {
    return true
  }
  if (activeStep.value === 'feedback') {
    // 复盘完成后仍可能收到新评论，更新样本会开启新一轮分析。
    return !isMediaFeatureEnabled.value || selectedTask.value?.status === 'ARCHIVED'
  }
  if (taskManageMode.value === 'edit') {
    return false
  }
  const matchedIndex = creatorStepMetas.value.findIndex((step) => step.key === activeStep.value)
  return matchedIndex >= 0 && matchedIndex < currentTaskProgressIndex.value
})
const historicalPreferenceCategoryOrder = [
  ['title', '标题风格'],
  ['length', '长度'],
  ['tone', '表达语气'],
  ['audience', '受众'],
  ['keyword', '关键词'],
  ['avoidance', '规避项'],
  ['other', '其它偏好'],
] as const
const historicalPreferenceGroups = computed<CreatorWorkspaceHistoricalPreferenceGroup[]>(() => {
  const sourceTasks = new Map(tasks.value.map((task) => [task.taskId, task]))
  const grouped = new Map<CreatorWorkspaceHistoricalPreferenceGroup['key'], CreatorWorkspaceHistoricalPreferenceGroup['items']>()
  const seen = new Set<string>()
  const records = [...creatorPreferences.value].sort((left, right) =>
    (right.updateTime || right.createTime).localeCompare(left.updateTime || left.createTime),
  )

  for (const record of records) {
    const sourceTask = sourceTasks.get(record.sourceTaskId)
    for (const rawValue of parseJsonArray(record.preferenceContent)) {
      if (isRejectedHistoricalPreference(rawValue)) continue
      const rawText = preferenceItemText(rawValue)
      for (const text of cleanHistoricalPreferenceText(rawText)) {
        const category = resolveHistoricalPreferenceCategory(text)
        const dedupeKey = `${category}:${text.toLocaleLowerCase().replace(/[\s，。；、,.!?！？]/g, '')}`
        if (!text || seen.has(dedupeKey)) continue
        seen.add(dedupeKey)
        const items = grouped.get(category) ?? []
        items.push({
          text,
          sourceTaskId: record.sourceTaskId,
          sourceTaskName: record.sourceTaskName || sourceTask?.taskName || '历史创作任务',
          sourceTime: record.updateTime || record.createTime,
          rawText,
        })
        grouped.set(category, items)
      }
    }
  }

  return historicalPreferenceCategoryOrder
    .map(([key, label]) => ({ key, label, items: grouped.get(key) ?? [] }))
    .filter((group) => group.items.length > 0)
})
const historicalPreferenceCount = computed(() =>
  historicalPreferenceGroups.value.reduce((count, group) => count + group.items.length, 0),
)

function cleanHistoricalPreferenceText(rawText: string) {
  if (!rawText.trim() || /\[(?:REJECTED|DISMISSED)\]/i.test(rawText)) return []
  return rawText
    .replace(/\[(?:ADOPTED|MODIFIED|ACCEPTED|PENDING)\]\s*/gi, '')
    .replace(/(?:任务\s*(?:ID|编号)|taskId)\s*[:：=]?\s*[A-Za-z0-9_-]+/gi, '')
    .split(/[；;\n]+/)
    .map((item) => item
      .replace(/^(?:采用发布前优化建议|已采纳偏好|偏好记录|ADOPTED|MODIFIED)\s*[:：]?\s*/i, '')
      .replace(/^[，。；、,.:：\s]+|[，。；、,.:：\s]+$/g, '')
      .trim())
    .filter(Boolean)
}

function isRejectedHistoricalPreference(value: unknown) {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) return false
  const status = (value as Record<string, unknown>).status
  return typeof status === 'string' && /REJECTED|DISMISSED/i.test(status)
}

function resolveHistoricalPreferenceCategory(
  text: string,
): CreatorWorkspaceHistoricalPreferenceGroup['key'] {
  if (/避免|不要|规避|慎用|禁用|少用|标题党|夸张|敏感/.test(text)) return 'avoidance'
  if (/长度|长标题|短标题|中等长度|字数|\d+\s*[-—至~]\s*\d+\s*字|[≤≥<>]\s*\d+\s*字/.test(text)) return 'length'
  if (/受众|观众|人群|用户|读者|粉丝/.test(text)) return 'audience'
  if (/关键词|标签|热词|搜索词|话题词/.test(text)) return 'keyword'
  if (/标题|问句|疑问句|数字标题|标题套路/.test(text)) return 'title'
  if (/语气|语调|表达|口吻|风格|克制|叙事|教程|实用|幽默|专业|网感/.test(text)) return 'tone'
  return 'other'
}
const activeContextTerms = computed(() => creatorContextTerms.value.filter((term) => term.enabled))
const contextTermChips = computed(() =>
  activeContextTerms.value
    .slice(0, 10)
    .map((term) => ({
      id: term.termId,
      text: term.term,
      label: contextTermTypeLabel(term.termType),
      title: term.evidenceText || `${term.videoType} · ${contextTermTypeLabel(term.termType)}`,
    })),
)
const canSaveContextTerm = computed(
  () => hasText(contextTermForm.term) && hasText(currentVideoType.value) && !isSavingCreatorContextTerm.value,
)
const selectedPreferenceModeLabel = computed(
  () =>
    preferenceModeOptions.find((option) => option.value === prePublishForm.preferenceMode)?.label ??
    '沿用历史偏好',
)
const lastPreferenceModeLabel = computed(
  () =>
    preferenceModeOptions.find((option) => option.value === lastPrePublishPreferenceMode.value)
      ?.label ?? '沿用历史偏好',
)
const preferenceModeNote = computed(() =>
  preferenceModeNoteByMode(prePublishForm.preferenceMode, historicalPreferenceCount.value),
)
const lastPreferenceModeNote = computed(() =>
  preferenceModeNoteByMode(
    lastPrePublishPreferenceMode.value,
    historicalPreferenceCount.value,
  ),
)
const evalStats = computed(() => {
  const stats = {
    total: evalCases.value.length,
    prePublish: 0,
    feedback: 0,
    report: 0,
  }
  for (const item of evalCases.value) {
    if (item.targetStage === 'PRE_PUBLISH') {
      stats.prePublish += 1
    } else if (item.targetStage === 'FEEDBACK') {
      stats.feedback += 1
    } else if (item.targetStage === 'REPORT') {
      stats.report += 1
    }
  }
  return stats
})
const workflowRunningStep = computed(() => workflowSteps.value.find((step) => step.status === 'RUNNING') ?? null)
const guidanceEditorTitle = computed(() => {
  if (guidanceEditorTarget.value === 'prePublish') {
    return '发布方案偏好'
  }
  if (guidanceEditorTarget.value === 'feedback') {
    return '反馈分析偏好'
  }
  return ''
})
const resultModalTitle = computed(() => {
  if (resultModalTarget.value === 'feedbackDashboard') {
    return '观众反馈导入结果'
  }
  if (resultModalTarget.value === 'feedbackReport') {
    return '反馈分析结果'
  }
  return ''
})
onMounted(() => {
  loadGuidanceSettings()
  if (isLayoutPreviewMode) {
    loadPrePublishLayoutPreview()
    window.addEventListener('keydown', handleWorkspaceKeydown)
    return
  }
  void initializeWorkspace()
  window.addEventListener('keydown', handleWorkspaceKeydown)
})

async function initializeWorkspace() {
  loadWorkspaceState()
  // 入口步骤必须在媒体能力已确认后再判定，否则合法的成片试映请求可能被未知状态误拦截。
  await refreshMediaFeatureAvailability()
  await refreshTasks()
}

function loadPrePublishLayoutPreview() {
  const fixture = createPrePublishLayoutPreviewFixture()
  // 布局预览覆盖启用媒体后的完整步骤栏，避免六步时的拥挤只能依赖真实后端才能发现。
  isMediaFeatureEnabled.value = true
  taskModule.tasks.value = [fixture.taskSummary]
  taskModule.selectedTask.value = fixture.task
  taskModule.fillTaskForm(fixture.task)
  suggestion.value = fixture.suggestion
  workflowMessages.value = fixture.workflowMessages
  workflowSession.value = fixture.workflowSession
  workflowSteps.value = fixture.workflowSteps
  creatorPreferences.value = fixture.creatorPreferences
  creatorContextTerms.value = fixture.creatorContextTerms
  prePublishForm.preferenceMode = 'USE_HISTORY'
  taskManageMode.value = 'create'
  isTaskComposerOpen.value = true
  activeStep.value = 'prePublish'
  errorMessage.value = ''
}

async function refreshMediaFeatureAvailability() {
  try {
    const status = await getMediaFeatureStatus()
    isMediaFeatureEnabled.value = status.enabled
  } catch {
    // 探测失败同样视为不可用，避免未知状态下绕过发布前试映进入下游阶段。
    isMediaFeatureEnabled.value = false
  } finally {
    isMediaFeatureAvailabilityResolved.value = true
  }
  const task = selectedTask.value
  if (!task || !requiresPreflight(task)) {
    return
  }
  if (!isMediaFeatureEnabled.value) {
    activeStep.value = task.planningSkipped ? 'task' : 'production'
    errorMessage.value = mediaFeatureUnavailableMessage
    return
  }
  void refreshCurrentDraftVideo(task.taskId)
  activeStep.value = task.planningSkipped ? 'preflight' : 'production'
}

onBeforeUnmount(() => {
  closeWorkflowEventSource()
  window.removeEventListener('keydown', handleWorkspaceKeydown)
})

function confirmDiscardUnsavedInput(message: string) {
  return !hasUnsavedCurrentTaskInput.value || window.confirm(message)
}

onBeforeRouteLeave(() => {
  if (hasPendingInteractiveUpload.value) {
    return window.confirm('本地文件仍在上传，离开后浏览器无法恢复这些文件。确定继续吗？')
  }
  return confirmDiscardUnsavedInput('当前任务还有未保存的输入，确定离开吗？')
})

watch(
  () => props.developerMode,
  (enabled) => {
    if (enabled) {
      return
    }
    if (activeStep.value === 'usage') {
      activeStep.value = selectedTask.value ? 'prePublish' : 'task'
    }
    isDeveloperTestOpen.value = false
    workflowMessageModalOpen.value = false
  },
)

function openTaskManager() {
  pendingDeleteTask.value = null
  isTaskManagerOpen.value = true
}

function closeTaskManager() {
  isTaskManagerOpen.value = false
}

function openContextLibrary() {
  isContextLibraryOpen.value = true
}

function handleWorkspaceKeydown(event: KeyboardEvent) {
  if (event.key !== 'Escape') {
    return
  }
  if (isTaskManagerOpen.value) {
    closeTaskManager()
  }
  if (workflowMessageModalOpen.value) {
    closeWorkflowMessageModal()
  }
}

/** 关闭成功通知（NotificationToast 组件通过 @close 事件触发，定时器由组件内部管理） */
function closeSuccessToast() {
  successMessage.value = ''
}

async function refreshTasks() {
  await taskModule.refreshTasks()
  const entryRequest = resolveCreatorEntryRequest()
  if (entryRequest) {
    await selectTask(entryRequest.taskId, entryRequest.options)
    return
  }
  if (isRestoringTask.value && restoredTaskId.value && !selectedTask.value) {
    // 完整项目列表可以打开较早的项目，刷新时直接读取已保存的任务 ID。
    await selectTask(restoredTaskId.value, { requestedStep: workflowEntryStep(activeStep.value), reload: true })
    return
  }
  // 编排：检查是否有待恢复的任务，自动选中
  const targetTask = resolveRefreshTargetTask()
  if (!targetTask) {
    if (activeInteractiveTaskId.value && isRestoringTask.value) {
      // 刷新后恢复上次明确打开的初稿编辑区，已制作的试映版本仍可单独打开。
      await selectTask(activeInteractiveTaskId.value, { reload: true, openDrafts: true })
      return
    }
    if (activeInteractiveTaskId.value) {
      taskRestoreVersion += 1
      isRestoringTask.value = false
      selectedTask.value = null
      creatorStore.selectedTaskId = null
      isTaskComposerOpen.value = false
      activeStep.value = 'task'
      return
    }
    resetSelectedWorkspace()
    creatorStore.selectedTaskId = null
    return
  }
  if (targetTask.taskId !== selectedTask.value?.taskId) {
    await selectTask(targetTask.taskId)
  }
}

function resetTaskForm() { taskModule.resetTaskForm() }
function hasTaskAnalysisInputChanged(task: CreatorTask) { return taskModule.hasTaskAnalysisInputChanged(task) }

function resetGeneratedTaskResults() {
  workflowModule.resetWorkflowState()
  feedbackModule.resetFeedbackData()
  resultModalTarget.value = null
  hasPrePublishPreferenceModeSnapshot.value = false
}

function resetTaskLocalDrafts() {
  resetContextTermForm()
  isContextLibraryOpen.value = false
}

async function submitTask() {
  if (taskManageMode.value === 'edit') {
    await updateTask()
    return
  }
  // 委托 taskModule 执行创建（内部已处理 loading / selectedTask / store）
  const task = await taskModule.submitTask()
  if (!task) return
  // 编排层：跨域操作 + UI 状态
  creatorStore.setActiveInteractiveTaskId(null)
  resetTaskGuidanceFields()
  resetGeneratedTaskResults()
  resetTaskLocalDrafts()
  taskModule.resetTaskForm()
  restoredTaskId.value = task.taskId
  activeStep.value = 'prePublish'
  await Promise.all([
    loadCreatorPreferences(task.userId),
    loadCreatorContextTerms(task.userId, task.videoType),
    loadTaskPrePublishSettings(task.taskId),
  ])
  await loadPrePublishWorkflow(task.taskId)
  await refreshTasks()
  successMessage.value = '创作任务已创建，可以继续做发布前优化。'
}

async function updateTask() {
  if (!selectedTask.value) return
  const analysisInputChanged = hasTaskAnalysisInputChanged(selectedTask.value)
  const returnStep = editReturnStep.value
  // 委托 taskModule 执行更新（内部已处理 loading / store / selectedTask）
  const task = await taskModule.submitUpdateTask()
  if (!task) return
  // 编排层：跨域操作
  restoredTaskId.value = task.taskId
  await Promise.all([
    loadCreatorPreferences(task.userId),
    loadCreatorContextTerms(task.userId, task.videoType),
  ])
  if (analysisInputChanged) {
    resetGeneratedTaskResults()
    await loadPrePublishWorkflow(task.taskId, false)
  } else {
    await loadPrePublishWorkflow(task.taskId)
  }
  taskManageMode.value = 'create'
  activeStep.value = analysisInputChanged ? 'prePublish' : normalizeReturnStepForTask(task, returnStep)
  await refreshTasks()
  successMessage.value = analysisInputChanged
    ? '任务分析输入已更新，旧建议已清空，请重新生成。'
    : '任务名称已更新。'
}

function startCreateTask() {
  if (hasPendingInteractiveUpload.value) {
    if (!window.confirm('本地文件仍在上传，改为手动新建后浏览器无法恢复这些文件。确定继续吗？')) return
  }
  if (!confirmDiscardUnsavedInput('当前任务还有未保存的输入，新建任务后会清空。确定继续吗？')) {
    return
  }
  taskModule.startCreateTask()
  creatorStore.setActiveInteractiveTaskId(null)
  taskManageMode.value = 'create'
  isTaskComposerOpen.value = true
  pendingDeleteTask.value = null
  errorMessage.value = ''
  successMessage.value = ''
  activeStep.value = 'task'
  closeTaskManager()
}

function startAiCreationTask() {
  openNewAiCreation(false)
}

function openNewAiCreation(keepDraft: boolean) {
  if (hasPendingInteractiveUpload.value) {
    if (!window.confirm('本地文件仍在上传，新建任务后浏览器无法恢复这些文件。确定继续吗？')) return
  }
  if (!confirmDiscardUnsavedInput('当前任务还有未保存的输入，确定新建另一项创作任务吗？')) {
    return
  }
  resetSelectedWorkspace()
  creatorStore.setActiveInteractiveTaskId(null)
  if (!keepDraft) creatorStore.clearNewInteractiveTaskDraft()
  restoredTaskId.value = ''
  hasPendingInteractiveUpload.value = false
  aiCreationInstance.value += 1
  errorMessage.value = ''
  successMessage.value = ''
  closeTaskManager()
}

function returnToAiCreation() {
  if (!confirmDiscardUnsavedInput('当前任务还有未保存的输入，离开后会清空。确定继续吗？')) {
    return
  }
  resetSelectedWorkspace()
  // 主动返回创意入口时清空恢复标记，避免任务列表刷新后又自动进入刚离开的项目。
  restoredTaskId.value = ''
  pendingDeleteTask.value = null
  errorMessage.value = ''
  successMessage.value = ''
  closeTaskManager()
}

async function startEditTask(taskId: string) {
  errorMessage.value = ''
  successMessage.value = ''
  editReturnStep.value = resolveCurrentEditReturnStep()
  const alreadyLoaded = selectedTask.value?.taskId === taskId
  if (alreadyLoaded) {
    if (!isTaskMaterialsEditable(selectedTask.value!)) {
      errorMessage.value = '发布方案已确认，任务资料仅可查看，不支持原地修改。'
      return
    }
    taskManageMode.value = 'edit'
    isTaskComposerOpen.value = true
    taskModule.fillTaskForm(selectedTask.value!)
    activeStep.value = 'task'
    pendingDeleteTask.value = null
    closeTaskManager()
    return
  }
  await selectTask(taskId)
  if (selectedTask.value?.taskId !== taskId) return
  if (!isTaskMaterialsEditable(selectedTask.value)) {
    errorMessage.value = '发布方案已确认，任务资料仅可查看，不支持原地修改。'
    return
  }
  taskManageMode.value = 'edit'
  isTaskComposerOpen.value = true
  taskModule.fillTaskForm(selectedTask.value!)
  activeStep.value = 'task'
  pendingDeleteTask.value = null
  closeTaskManager()
}

function cancelEditTask() {
  taskModule.cancelEditTask()
  taskManageMode.value = 'create'
  if (!selectedTask.value) {
    activeStep.value = 'task'
    return
  }
  taskModule.fillTaskForm(selectedTask.value)
  activeStep.value = normalizeReturnStepForTask(selectedTask.value, editReturnStep.value)
}

/**
 * 发布方案确认前任务保持 DRAFT，可继续修正文稿和视频类型；
 * 确认后这些输入会成为反馈与复盘的基线，只允许查看而不能原地覆盖。
 */
function isTaskMaterialsEditable(task: Pick<CreatorTask, 'status'>) {
  return task.status === 'DRAFT'
}

function creatorStepIndex(stepKey: CreatorStepKey) {
  return creatorStepMetas.value.findIndex((step) => step.key === stepKey)
}

function isCreatorStepCompleted(stepKey: CreatorStepKey) {
  if ((stepKey === 'prePublish' || stepKey === 'production') && hasSkippedPlanning.value) {
    return false
  }
  // 成片试映必须完成媒体探测、预处理和 P0-3 试映，避免页面提前开放发布后流程。
  if (stepKey === 'preflight') {
    return hasCompletedPreflightReview.value
  }
  if (stepKey === 'production') {
    return productionPlanReady.value
  }
  const index = creatorStepIndex(stepKey)
  return index >= 0 && index < currentTaskProgressIndex.value
}

function canNavigateCreatorStep(stepKey: CreatorStepKey) {
  if (stepKey === 'task') {
    return Boolean(selectedTask.value || isTaskComposerOpen.value)
  }
  if (stepKey === 'prePublish') {
    return hasSelectedTask.value && !hasSkippedPlanning.value
  }
  if (stepKey === 'production') {
    return hasSelectedTask.value && !hasSkippedPlanning.value && hasConfirmedPrePublish.value
  }
  if (stepKey === 'preflight') {
    return canEnterPreflight.value
  }
  if (stepKey === 'feedback') {
    return canEnterFeedback.value
  }
  return Boolean(feedbackReport.value || hasReportHistory.value || reviewJobs.isGeneratingOverall.value)
}

function creatorStepBlockedReason(stepKey: CreatorStepKey) {
  if ((stepKey === 'prePublish' || stepKey === 'production') && hasSkippedPlanning.value) return '已有成片，已跳过'
  if (!hasSelectedTask.value) return '待保存视频资料'
  switch (stepKey) {
    case 'production': return '待确认发布方案'
    case 'preflight': return '待完成制作蓝图'
    case 'feedback': return '待完成成片试映'
    case 'report': return '待完成反馈分析'
    default: return '当前不可用'
  }
}

function navigateCreatorStep(stepKey: CreatorStepKey) {
  if ((stepKey === 'preflight' || (stepKey === 'feedback' && !canEnterFeedback.value)) &&
      hasConfirmedPrePublish.value && !productionPlanReady.value) {
    errorMessage.value = '请先完成制作蓝图中的全部步骤，再进入成片试映。'
    activeStep.value = 'production'
    return
  }
  if (
    (stepKey === 'preflight' || stepKey === 'feedback' || stepKey === 'report') &&
    selectedTask.value &&
    requiresPreflight(selectedTask.value) &&
    !isMediaFeatureEnabled.value
  ) {
    errorMessage.value = mediaFeatureUnavailableMessage
    return
  }
  if (
    stepKey === 'feedback' &&
    selectedTask.value &&
    requiresPreflight(selectedTask.value) &&
    isMediaFeatureEnabled.value &&
    !canEnterFeedback.value
  ) {
    errorMessage.value = postPublishReadiness.value?.blockingReason || mediaPreflightRequiredMessage
    return
  }
  if (!canNavigateCreatorStep(stepKey)) {
    return
  }
  if (taskManageMode.value === 'edit') {
    taskModule.cancelEditTask()
    if (selectedTask.value) {
      taskModule.fillTaskForm(selectedTask.value)
    }
    taskManageMode.value = 'create'
  }
  if (stepKey === 'task' && selectedTask.value) {
    // 已确认任务的资料页只读展示仍复用同一份表单状态，
    // 每次进入时回填当前任务，避免显示上一个任务残留的材料而误导创作者。
    taskModule.fillTaskForm(selectedTask.value)
  }
  isTaskComposerOpen.value = true
  activeStep.value = stepKey
}

function askDeleteTask(task: CreatorTaskSummary) { taskModule.askDeleteTask(task) }

function askDeleteSelectedTask() {
  if (!selectedTask.value) {
    return
  }
  taskModule.askDeleteTask(selectedTask.value)
  errorMessage.value = ''
  successMessage.value = ''
}

function cancelDeleteTask() {
  taskModule.cancelDeleteTask()
}

async function confirmDeleteTask() {
  const removedId = await taskModule.confirmDeleteTask()
  if (!removedId) return
  if (restoredTaskId.value === removedId) restoredTaskId.value = ''
  await refreshTasks()
  successMessage.value = '项目已删除。'
}

async function selectTask(taskId: string, options: TaskSelectionOptions = {}) {
  // 刷新后缓存的任务标识不代表页面已经恢复，必须先读取实际任务再结束骨架状态。
  if (activeInteractiveTaskId.value === taskId && !isRestoringTask.value && !hasPendingInteractiveUpload.value &&
      !options.reload && !options.requestedStep && !options.openDrafts) {
    closeTaskManager()
    await finishSkippedTaskSelection(options)
    return
  }
  if (hasPendingInteractiveUpload.value && !options.discardConfirmed) {
    const leaveUpload = window.confirm('本地文件仍在上传，切换任务后浏览器无法恢复这些文件。确定继续吗？')
    if (!leaveUpload) {
      await finishSkippedTaskSelection(options)
      return
    }
  }
  if (selectedTaskId.value === taskId && !hasUnsavedCurrentTaskInput.value && !options.reload && !options.openDrafts) {
    if (options.requestedStep) await navigateToRequestedTaskStep(options.requestedStep)
    closeTaskManager()
    await finishSkippedTaskSelection(options)
    return
  }
  const discardMessage = selectedTaskId.value === taskId
    ? '当前任务还有未保存的输入，重新载入后会清空。确定继续吗？'
    : '当前任务还有未保存的输入，切换后会清空。确定继续吗？'
  if (!options.discardConfirmed && !confirmDiscardUnsavedInput(discardMessage)) {
    await finishSkippedTaskSelection(options)
    return
  }
  const restoreVersion = ++taskRestoreVersion
  isRestoringTask.value = true
  closeTaskManager()
  try {
    errorMessage.value = ''
    successMessage.value = ''
    const task = await taskModule.loadTask(taskId)
    if (!task || restoreVersion !== taskRestoreVersion) return
    prePublishAnalyzeAttemptVersion += 1
    isPreparingPrePublishAnalyze.value = false

    if (task.status === 'DRAFT' && (!task.planningSkipped || options.openDrafts)) {
      try {
        await getInteractiveTask(task.taskId)
        if (restoreVersion !== taskRestoreVersion || selectedTaskId.value !== task.taskId) return
        openInteractiveTask(task, options.preferredDraftId)
        return
      } catch (error) {
        if (!(error instanceof ApiError && error.status === 404)) {
          showError(error)
          return
        }
      }
    }
    creatorStore.setActiveInteractiveTaskId(null)

    resultModalTarget.value = null
    pendingDeleteTask.value = null
    taskManageMode.value = 'create'
    taskModule.resetTaskForm()
    currentDraftVideo.value = null
    currentMediaProcessingStatus.value = null
    currentPreflightReviewStatus.value = null
    postPublishReadiness.value = null
    productionPlanReady.value = false
    workflowModule.resetWorkflowState()
    feedbackModule.resetFeedbackData()
    resetTaskLocalDrafts()
    // 编排层：跨域操作
    isTaskComposerOpen.value = true
    activeStep.value = resolveTaskEntryStep(task)
    taskModule.fillTaskForm(task)
    resetTaskGuidanceFields()
    if (requiresPreflight(task) && isMediaFeatureAvailabilityResolved.value && !isMediaFeatureEnabled.value) {
      errorMessage.value = mediaFeatureUnavailableMessage
    }
    restoredTaskId.value = task.taskId
    await Promise.all([
      loadCreatorPreferences(task.userId),
      loadCreatorContextTerms(task.userId, task.videoType),
      loadTaskPrePublishSettings(task.taskId),
      refreshCurrentDraftVideo(task.taskId),
      restoreProductionPlanReadiness(task),
    ])
    if (restoreVersion !== taskRestoreVersion || selectedTaskId.value !== task.taskId) return
    await loadOptionalResults(task)
    if (restoreVersion !== taskRestoreVersion || selectedTaskId.value !== task.taskId) return
    if (!task.planningSkipped) {
      await loadPrePublishWorkflow(taskId)
      if (restoreVersion !== taskRestoreVersion || selectedTaskId.value !== task.taskId) return
    }
    activeStep.value = resolveTaskEntryStep(selectedTask.value ?? task)
    await refreshUsageStats(1)
    if (restoreVersion === taskRestoreVersion && options.requestedStep) {
      await navigateToRequestedTaskStep(options.requestedStep)
    }
  } finally {
    try {
      if (restoreVersion === taskRestoreVersion && options.entryPath) await clearCreatorEntryQuery(options.entryPath)
    } finally {
      if (restoreVersion === taskRestoreVersion) isRestoringTask.value = false
    }
  }
}

async function finishSkippedTaskSelection(options: TaskSelectionOptions) {
  if (!options.entryPath || options.entryPath !== route.fullPath) return
  try {
    await clearCreatorEntryQuery(options.entryPath)
  } finally {
    isRestoringTask.value = false
  }
}

async function navigateToRequestedTaskStep(step: NonNullable<TaskSelectionOptions['requestedStep']>) {
  const task = selectedTask.value
  if (step === 'feedback' && task && !hasFeedbackResult(task.status) && isMediaFeatureEnabled.value) {
    const generation = taskRestoreVersion
    try {
      // 发布版可能已与当前试映版不同，进入反馈时复用服务器针对发布版本的读取门禁。
      const readiness = await getPostPublishReadiness(task.taskId)
      if (generation !== taskRestoreVersion || selectedTaskId.value !== task.taskId) return
      postPublishReadiness.value = readiness
    } catch (error) {
      if (generation !== taskRestoreVersion || selectedTaskId.value !== task.taskId) return
      errorMessage.value = errorText(error, '暂时无法核对成片试映状态')
      return
    }
  }
  if (canNavigateCreatorStep(step)) {
    navigateCreatorStep(step)
    return
  }
  if (step !== 'preflight') {
    errorMessage.value = step === 'feedback'
      ? postPublishReadiness.value?.blockingReason || mediaPreflightRequiredMessage
      : '请先完成反馈分析，再查看总体复盘。'
    if (step === 'feedback' && canEnterPreflight.value) activeStep.value = 'preflight'
    return
  }
  if (!hasSkippedPlanning.value && !hasConfirmedPrePublish.value) {
    errorMessage.value = '请先确认发布方案，再进入制作蓝图和成片试映。'
    return
  }
  // 复用现有导航守卫给出制作蓝图或媒体能力的阻塞原因，同时保持正常任务入口不变。
  navigateCreatorStep(step)
}

function openInteractiveTask(task: { taskId: string; taskName: string; planningSkipped: boolean }, preferredDraftId = '') {
  const { taskId, taskName, planningSkipped } = task
  workflowModule.resetWorkflowState()
  feedbackModule.resetFeedbackData()
  resetTaskGuidanceFields()
  resetTaskLocalDrafts()
  selectedTask.value = null
  taskModule.resetTaskForm()
  creatorStore.selectedTaskId = null
  creatorStore.setActiveInteractiveTaskId(taskId)
  restoredInteractiveTitle.value = { taskId, taskName }
  interactiveScreeningTaskId.value = planningSkipped ? taskId : ''
  preferredInteractiveDraftId.value = preferredDraftId
  restoredTaskId.value = ''
  isTaskComposerOpen.value = false
  activeStep.value = 'task'
  pendingDeleteTask.value = null
  errorMessage.value = ''
  successMessage.value = ''
  closeTaskManager()
}

async function continueDraftEditing(draftId: string, edits: ScreeningDraftEdit[] = []) {
  const taskId = selectedTask.value?.taskId
  if (!taskId) return
  await selectTask(taskId, { reload: true, openDrafts: true, preferredDraftId: draftId })
  if (activeInteractiveTaskId.value !== taskId) return
  creatorStore.setVideoRevisionBase(taskId, draftId)
  if (edits.length) {
    const saved = creatorStore.videoRevisionDrafts[taskId]?.screeningEdits[draftId] ?? []
    const byId = new Map(saved.map((edit) => [edit.editTaskId, edit]))
    for (const edit of edits) byId.set(edit.editTaskId, edit)
    creatorStore.setVideoScreeningEdits(taskId, draftId, [...byId.values()])
  }
}

function returnToScreening(taskId: string) {
  void selectTask(taskId, { reload: true, requestedStep: 'preflight' })
}

async function refreshCurrentDraftVideo(taskId = selectedTask.value?.taskId) {
  const generation = ++currentDraftRefreshGeneration
  if (taskId === selectedTaskId.value) postPublishReadiness.value = null
  if (!taskId || !isMediaFeatureEnabled.value) {
    currentDraftVideo.value = null
    currentMediaProcessingStatus.value = null
    currentPreflightReviewStatus.value = null
    return
  }
  try {
    const draft = await getCurrentDraftVideo(taskId)
    if (generation !== currentDraftRefreshGeneration || selectedTask.value?.taskId !== taskId) {
      return
    }
    currentDraftVideo.value = draft
    if (draft.status !== 'READY_FOR_REVIEW') {
      currentMediaProcessingStatus.value = null
      currentPreflightReviewStatus.value = null
      return
    }
    try {
      const job = await getCurrentMediaProcessingJob(taskId, draft.versionId)
      if (generation === currentDraftRefreshGeneration && selectedTask.value?.taskId === taskId) {
        currentMediaProcessingStatus.value = job.status
      }
      if (job.status !== 'COMPLETED') {
        currentPreflightReviewStatus.value = null
        return
      }
      try {
        const review = await getCurrentPreflightReview(taskId, draft.versionId)
        if (generation === currentDraftRefreshGeneration && selectedTask.value?.taskId === taskId) {
          currentPreflightReviewStatus.value = review.status
        }
      } catch (error) {
        if (generation !== currentDraftRefreshGeneration || selectedTask.value?.taskId !== taskId) {
          return
        }
        if (error instanceof ApiError && error.status === 404) {
          currentPreflightReviewStatus.value = null
          return
        }
        // 临时读取失败时保留上一次试映状态，避免网络抖动让已完成门禁倒退。
        showError(error)
      }
    } catch (error) {
      if (generation !== currentDraftRefreshGeneration || selectedTask.value?.taskId !== taskId) {
        return
      }
      if (error instanceof ApiError && error.status === 404) {
        currentMediaProcessingStatus.value = null
        currentPreflightReviewStatus.value = null
        return
      }
      // 临时读取失败时保留上一次处理状态，避免网络抖动让已完成门禁倒退。
      showError(error)
    }
  } catch (error) {
    if (generation !== currentDraftRefreshGeneration || selectedTask.value?.taskId !== taskId) {
      return
    }
    if (error instanceof ApiError && error.status === 404) {
      currentDraftVideo.value = null
      currentMediaProcessingStatus.value = null
      currentPreflightReviewStatus.value = null
      return
    }
    // 暂时读取失败时保留上一次服务端事实，避免把网络故障伪装成“没有成片”。
    showError(error)
  }
}

async function handleProductionPlanRegenerated() {
  const taskId = selectedTaskId.value
  if (!taskId) return
  // 后端已经使旧发布后链路失效，本地必须同步清空，避免刷新前仍展示旧报告和完成态。
  currentDraftRefreshGeneration += 1
  currentDraftVideo.value = null
  currentMediaProcessingStatus.value = null
  currentPreflightReviewStatus.value = null
  feedbackModule.resetFeedbackData()

  if (selectedTask.value?.taskId === taskId) {
    selectedTask.value = {
      ...selectedTask.value,
      status: 'PRE_PUBLISH_ANALYZED',
    }
  }
  await taskModule.refreshTasks()
}

async function handleCreativeOptionConfirmed(taskId: string) {
  creatorStore.setActiveInteractiveTaskId(null)
  creatorStore.clearInteractiveTaskDraft(taskId)
  creatorStore.clearWorkflowMessageDraft(taskId)
  await selectTask(taskId)
  if (selectedTaskId.value !== taskId) return
  activeStep.value = 'production'
  successMessage.value = '发布方案已确认，下一步生成制作蓝图。'
}

async function openPreflightEntry(taskId = '', draft: DraftForScreening | null = null) {
  if (!isMediaFeatureAvailabilityResolved.value) {
    await refreshMediaFeatureAvailability()
  }
  if (!isMediaFeatureEnabled.value) {
    errorMessage.value = mediaFeatureUnavailableMessage
    return
  }
  preflightEntryTaskId.value = taskId
  preflightEntryDraft.value = draft
  preflightEntryExisting.value = Boolean(taskId)
  preflightEntryError.value = ''
  preflightEntryOpen.value = true
}

async function submitPreflightEntry(title: string) {
  if (isSkippingToPreflight.value || (!preflightEntryTaskId.value && !title)) return
  isSkippingToPreflight.value = true
  preflightEntryError.value = ''
  errorMessage.value = ''
  successMessage.value = ''
  try {
    if (!preflightEntryTaskId.value) {
      // 项目名也可作为用户提供的标题草稿，沿用手动创建接口的材料约定。
      const created = await createCreatorTask({ taskName: title, titleDraft: title })
      preflightEntryTaskId.value = created.taskId
      void taskModule.refreshTasks()
    }
    const taskId = preflightEntryTaskId.value
    const draft = preflightEntryDraft.value
    if (draft) await sendVideoDraftToScreening(taskId, draft.draftId, draft.workspaceRevision)
    else await skipCreatorTaskToPreflight(taskId)
    // 跳过策划会保留 DRAFT 状态，必须重新读取已更新的试映入口，不能命中同任务缓存。
    await selectTask(taskId, { reload: true, requestedStep: 'preflight', discardConfirmed: true })
    if (
      selectedTask.value?.taskId !== taskId ||
      !selectedTask.value.planningSkipped ||
      activeStep.value !== 'preflight'
    ) {
      preflightEntryError.value = errorMessage.value || '未能打开成片试映，可以重试。'
      return
    }
    preflightEntryOpen.value = false
    if (!draft) {
      creatorStore.clearInteractiveTaskDraft(taskId)
      creatorStore.clearWorkflowMessageDraft(taskId)
    }
    await nextTick()
    creatorMain.value?.focus()
  } catch (error) {
    preflightEntryError.value = errorText(error, '暂时无法进入成片试映，请重试。')
  } finally {
    isSkippingToPreflight.value = false
  }
}

function handleInteractiveTaskCreated(taskId: string) {
  creatorStore.setActiveInteractiveTaskId(taskId)
  restoredTaskId.value = ''
  void taskModule.refreshTasks()
}

function handleInteractiveUploadState(pending: boolean) {
  hasPendingInteractiveUpload.value = pending
}

async function loadOptionalResults(task: CreatorTask) {
  usageSummary.value = null
  usageCallPage.value = null
  usageCurrentPage.value = 1
  usageCategoryFilter.value = 'ALL'

  if (hasPrePublishResult(task.status)) {
    const restoreVersion = taskRestoreVersion
    const hasPostPublishData = task.status === 'FEEDBACK_COLLECTING' || hasFeedbackResult(task.status)
    const jobs = await reviewJobs.load(task.taskId)
    if (restoreVersion !== taskRestoreVersion || selectedTaskId.value !== task.taskId) return
    const [, history] = await Promise.all([
      feedbackModule.loadFeedbackData(task.taskId, hasFeedbackResult(task.status) ||
        jobs.some((job) => job.stage === 'FEEDBACK' && job.status === 'COMPLETED')),
      hasPostPublishData ? listCreatorReportHistory(task.taskId, 1, 1).catch(() => null) : null,
    ])
    if (restoreVersion === taskRestoreVersion && selectedTaskId.value === task.taskId) {
      reportHistoryTaskId.value = history?.total ? task.taskId : ''
      // 任务摘要和生成回执可能恰好在报告提交前后分别读到。
      if (!hasFeedbackResult(task.status) && feedbackReport.value) {
        const refreshed = await getCreatorTask(task.taskId).catch(() => null)
        if (refreshed && restoreVersion === taskRestoreVersion && selectedTaskId.value === task.taskId) {
          selectedTask.value = refreshed
        }
      }
    }
  }
}

async function restoreProductionPlanReadiness(task: CreatorTask) {
  if (task.planningSkipped || !hasPrePublishResult(task.status)) return
  try {
    const workspace = await getCurrentProductionPlan(task.taskId)
    if (selectedTaskId.value === task.taskId) productionPlanReady.value = workspace.readyForMedia
  } catch {
    // 蓝图页仍会展示具体读取错误；恢复阶段只按未就绪处理，避免失败请求放宽成片试映门禁。
    if (selectedTaskId.value === task.taskId) productionPlanReady.value = false
  }
}

function resetContextTermForm() {
  contextTermForm.term = ''
  contextTermForm.termType = 'KEYWORD'
  contextTermForm.evidenceText = ''
}

async function saveManualContextTerm() {
  if (!canSaveContextTerm.value) {
    return
  }
  await saveContextTerm({
    term: contextTermForm.term,
    termType: contextTermForm.termType,
    polarity: contextTermPolarity(contextTermForm.termType),
    sourceType: 'USER_SAVE',
    evidenceText: contextTermForm.evidenceText,
  })
  resetContextTermForm()
}

async function saveContextTermFromSuggestion(
  term: string,
  termType: CreatorContextTermType,
  evidenceText?: string,
) {
  if (!hasText(term)) {
    return
  }
  await saveContextTerm({
    term,
    termType,
    polarity: contextTermPolarity(termType),
    sourceType: 'AI_ACCEPTED',
    evidenceText,
  })
}

async function saveContextTerm(payload: Omit<CreatorContextTermPayload, 'videoType'>) {
  if (!selectedTask.value && !hasText(taskForm.videoType)) {
    return
  }
  const normalizedTerm = normalizeContextTermText(payload.term)
  if (!normalizedTerm) {
    return
  }
  const saveKey = `${payload.termType || 'KEYWORD'}-${normalizedTerm}`
  savingContextTermKey.value = saveKey
  isSavingCreatorContextTerm.value = true
  errorMessage.value = ''
  successMessage.value = ''
  try {
    await saveCreatorContextTerm({
      userId: selectedTask.value?.userId || 'default',
      videoType: currentVideoType.value,
      sourceTaskId: selectedTaskId.value || undefined,
      ...payload,
      term: normalizedTerm,
      evidenceText: payload.evidenceText || payload.term,
    })
    await loadCreatorContextTerms(selectedTask.value?.userId, currentVideoType.value)
    successMessage.value = '已保存到当前视频类型语境库。'
  } catch (error) {
    showError(error)
  } finally {
    isSavingCreatorContextTerm.value = false
    savingContextTermKey.value = ''
  }
}

async function disableContextTerm(term: CreatorContextTerm) {
  errorMessage.value = ''
  successMessage.value = ''
  try {
    await disableCreatorContextTerm(term.termId)
    await loadCreatorContextTerms(term.userId, term.videoType)
    successMessage.value = '语境词条已禁用。'
  } catch (error) {
    showError(error)
  }
}

async function feedbackContextTerm(term: CreatorContextTerm, accepted: boolean) {
  errorMessage.value = ''
  successMessage.value = ''
  try {
    await recordCreatorContextTermFeedback(term.termId, accepted)
    await loadCreatorContextTerms(term.userId, term.videoType)
    successMessage.value = accepted ? '已提高该词条权重。' : '已降低该词条权重。'
  } catch (error) {
    showError(error)
  }
}

async function loadPrePublishWorkflow(taskId: string, resumeLatest = true) {
  await workflowModule.loadWorkflow({
    taskId,
    userId: selectedTask.value?.userId,
    resumeLatest,
  })
}

async function saveCurrentPrePublishSettings(force = false) {
  const taskId = selectedTaskId.value
  if (!taskId) {
    errorMessage.value = '请先选择创作任务，再保存本次设置。'
    return false
  }
  if (isLoadingPrePublishSettings.value) {
    errorMessage.value = '正在恢复当前任务的发布前设置，请稍候再保存。'
    return false
  }
  if (isSavingPrePublishSettings.value) {
    errorMessage.value = '本次设置正在保存，请等待完成。'
    return false
  }
  const saved = await saveTaskPrePublishSettings(taskId, force)
  if (selectedTaskId.value !== taskId) return false
  if (!saved) {
    errorMessage.value = prePublishSettingsError.value || '本次设置保存失败，请重试。'
    return false
  }
  successMessage.value = '本次发布前设置已保存。'
  return true
}

async function retryCreatorPreferences() {
  await loadCreatorPreferences(selectedTask.value?.userId || 'default')
}

async function reloadCurrentPrePublishSettings() {
  const taskId = selectedTaskId.value
  if (!taskId) return
  const loaded = await loadTaskPrePublishSettings(taskId)
  if (!loaded && selectedTaskId.value === taskId) {
    errorMessage.value = prePublishSettingsError.value || '发布前设置读取失败，请重试。'
  }
}

async function refreshPrePublishWorkflowMessages() {
  if (!selectedTaskId.value) return
  if (!workflowSession.value) {
    await loadPrePublishWorkflow(selectedTaskId.value)
    return
  }
  await workflowModule.refreshWorkflow()
}

async function generatePrePublishManuscriptDraftForCurrentTask(extraRequirement = '') {
  if (!selectedTaskId.value) return false
  if (hasPrePublishScriptMaterial.value) {
    errorMessage.value = '当前任务已有可用文稿或 AI 草稿，可以直接生成发布方案。'
    return false
  }
  if (!workflowSession.value) {
    await loadPrePublishWorkflow(selectedTaskId.value)
  }
  if (!workflowSession.value || !canGeneratePrePublishDraft.value) {
    return false
  }

  successMessage.value = ''
  const result = await workflowModule.generateDraft(extraRequirement)
  if (!result) return false
  try {
    const task = await getCreatorTask(result.taskId)
    if (selectedTaskId.value !== result.taskId) return false
    selectedTask.value = task
    await refreshUsageStats(1, false)
    successMessage.value = 'AI 已补全文稿草稿，可以继续补充修改要求或生成发布方案。'
    return true
  } catch (error) {
    showError(error)
    return false
  }
}

async function runPrePublishAnalyze() {
  if (isPreparingPrePublishAnalyze.value || isAnalyzingPrePublish.value) {
    errorMessage.value = '发布方案请求已经提交，请等待本轮完成。'
    return
  }
  const taskId = selectedTaskId.value
  if (!taskId) {
    errorMessage.value = '请先选择创作任务，再生成发布方案。'
    return
  }
  if (!hasSelectedTaskMaterials.value) {
    errorMessage.value = '当前任务没有可分析材料，请重新创建包含标题、简介、文稿或字幕的任务。'
    return
  }
  if (isLoadingPrePublishSettings.value) {
    errorMessage.value = '正在恢复当前任务的发布前设置，请等待完成后再生成。'
    return
  }
  if (prePublishSettingsError.value) {
    errorMessage.value = '当前任务设置读取或保存失败，请先在“偏好与语境”中重新读取或重试保存。'
    return
  }
  isPreparingPrePublishAnalyze.value = true
  const attemptVersion = ++prePublishAnalyzeAttemptVersion
  successMessage.value = ''
  try {
    const saved = await saveCurrentPrePublishSettings(true)
    if (!saved || selectedTaskId.value !== taskId) return
    successMessage.value = ''
    const session = await workflowModule.syncWorkflow()
    if (selectedTaskId.value !== taskId) return
    if (!session) {
      if (!errorMessage.value) errorMessage.value = '工作流会话恢复失败，请重试。'
      return
    }
    if (!canRunPrePublishAnalyze.value) {
      errorMessage.value = prePublishAnalyzeUnavailableReason.value || '当前状态不能生成发布方案，请稍后重试。'
      return
    }
    const result = await workflowModule.runAnalyze({
      customGuidance: prePublishForm.customGuidance,
      creatorPreference: prePublishForm.creatorPreference,
      titleStyle: prePublishForm.titleStyle,
      extraRequirement: prePublishForm.extraRequirement,
      preferenceMode: prePublishForm.preferenceMode,
    })
    if (!result) return
    if (selectedTaskId.value !== taskId) return
    lastPrePublishPreferenceMode.value = prePublishForm.preferenceMode
    hasPrePublishPreferenceModeSnapshot.value = true
    markPrePublishGuidanceSubmitted()
    successMessage.value = '发布前优化建议已生成，请确认采用后进入制作蓝图。'
  } finally {
    if (prePublishAnalyzeAttemptVersion === attemptVersion) {
      isPreparingPrePublishAnalyze.value = false
    }
    if (selectedTaskId.value === taskId) await refreshUsageStats(1, false)
  }
}

async function confirmPrePublishResult() {
  if (!selectedTaskId.value || !canConfirmPrePublish.value) return
  successMessage.value = ''
  const session = await workflowModule.confirmSuggestion()
  if (!session) return
  workflowModule.updateMessageDraft('')
  creatorStore.clearWorkflowMessageDraft(session.taskId)
  try {
    const task = await getCreatorTask(session.taskId)
    if (selectedTaskId.value !== session.taskId) return
    selectedTask.value = task
    await refreshMediaFeatureAvailability()
    if (!isMediaFeatureEnabled.value) return
    activeStep.value = 'production'
    successMessage.value = '已采用本轮发布前优化建议，请先生成制作蓝图。'
    await refreshTasks()
  } catch (error) {
    showError(error)
  }
}

async function sendWorkflowSupplement() {
  if (!selectedTaskId.value) {
    errorMessage.value = '请先选择创作任务，再给 AI 补充信息。'
    return
  }
  if (!hasText(workflowMessageDraft.value)) {
    errorMessage.value = '请先填写要补充给 AI 的内容。'
    return
  }
  if (!canSendWorkflowMessage.value) {
    errorMessage.value = workflowSession.value?.status === 'RUNNING'
      ? '工作流正在运行，请等待当前操作完成后再发送。'
      : '当前会话暂时不能继续发送，请先同步会话或检查任务状态。'
    return
  }
  successMessage.value = ''
  const message = await workflowModule.sendSupplement()
  if (!message) return
  successMessage.value = '补充要求已写入工作流消息流。'
}

async function submitFeedback() {
  const result = await feedbackModule.submitFeedback()
  if (!result) return
  await syncTaskAfterFeedbackChange(result.taskId)
  if (selectedTaskId.value !== result.taskId) return
  resultModalTarget.value = null
  activeStep.value = 'feedback'
  successMessage.value = '评论弹幕样例已保存，可以开始分析。'
}

function handleFeedbackFileChange(event: Event) {
  feedbackModule.handleFeedbackFileChange(event)
}

async function importFeedbackFile() {
  if (!feedbackImportFile.value) return
  const taskId = selectedTaskId.value
  if (!taskId) return
  const result = await feedbackModule.importFeedbackFile()
  if (!result) return
  await syncTaskAfterFeedbackChange(taskId)
  if (selectedTaskId.value !== taskId) return
  successMessage.value = `已导入 ${result.commentCount} 条评论、${result.danmakuCount} 条弹幕。`
}

async function syncTaskAfterFeedbackChange(taskId: string) {
  if (selectedTaskId.value !== taskId) return
  feedbackReport.value = null
  latestOverallReport.value = null
  if (selectedTask.value?.taskId === taskId) {
    selectedTask.value = { ...selectedTask.value, status: 'FEEDBACK_COLLECTING' }
  }
  await Promise.all([
    taskModule.refreshTasks(),
    selectedTask.value ? loadCreatorPreferences(selectedTask.value.userId) : Promise.resolve(),
  ])
}

async function runFeedbackAnalyze() {
  if (!canRunFeedbackAnalyze.value) return
  const taskId = selectedTaskId.value
  errorMessage.value = ''
  successMessage.value = ''
  const accepted = await reviewJobs.submit('FEEDBACK', {
    customGuidance: feedbackAnalyzeForm.customGuidance,
    analysisFocus: feedbackAnalyzeForm.analysisFocus,
    extraRequirement: feedbackAnalyzeForm.extraRequirement,
  })
  if (accepted && selectedTaskId.value === taskId) markFeedbackGuidanceSubmitted()
}

async function handleFeedbackAnalyzed(report: CreatorFeedbackReport) {
  if (selectedTask.value?.taskId !== report.taskId) return
  feedbackModule.applyAnalysisResult(report)
  latestOverallReport.value = null
  selectedTask.value = { ...selectedTask.value, status: 'FEEDBACK_ANALYZED' }
  await Promise.all([
    taskModule.refreshTasks(),
    refreshUsageStats(1, false),
  ])
}

async function startOverallReview() {
  errorMessage.value = ''
  successMessage.value = ''
  await reviewJobs.submit('OVERALL')
}

async function reloadChangedReviewSources(taskId: string) {
  const version = taskRestoreVersion
  const task = await getCreatorTask(taskId).catch(() => null)
  if (!task || selectedTaskId.value !== taskId || taskRestoreVersion !== version) return
  selectedTask.value = task
  await feedbackModule.loadFeedbackData(taskId, true)
  if (selectedTaskId.value === taskId && taskRestoreVersion === version) {
    void refreshUsageStats(1, false)
  }
}

async function handleCreatorReportGenerated(report: CreatorReport) {
  const taskId = report.taskId
  if (selectedTaskId.value !== taskId) return
  latestOverallReport.value = report
  reportHistoryTaskId.value = taskId
  if (selectedTask.value?.taskId === report.taskId) {
    selectedTask.value = { ...selectedTask.value, status: 'ANALYZED' }
  }
  await Promise.all([
    taskModule.refreshTasks(),
    selectedTask.value ? loadCreatorPreferences(selectedTask.value.userId) : Promise.resolve(),
  ])
  if (selectedTaskId.value === taskId) {
    await refreshUsageStats(1, false)
  }
}

async function createNextEpisodeFromReport(taskName: string, idea: string) {
  const source = selectedTask.value
  if (!source || activeStep.value !== 'report') return false
  if (!confirmDiscardUnsavedInput('当前项目还有未保存的输入，打开下一期后会清空。确定继续吗？')) return false
  const created = await createInteractiveTask({ taskName, idea, userId: source.userId, videoType: source.videoType })
  void taskModule.refreshTasks()
  // 返回接口时仍停在来源复盘才打开新项目，避免异步结果把用户从其他页面拉回来。
  if (route.name === 'creator' && selectedTaskId.value === source.taskId && activeStep.value === 'report') {
    openInteractiveTask({ taskId: created.taskId, taskName, planningSkipped: false })
    await nextTick()
    studioStart.value?.focus()
  }
  return true
}

async function askFeedbackChat() {
  if (!canAskFeedbackChat.value) return
  const taskId = selectedTaskId.value
  const result = await feedbackModule.askChat()
  if (result) {
    successMessage.value = '反馈追问已生成，回答基于当前反馈分析和评论弹幕证据。'
  }
  if (selectedTaskId.value === taskId) {
    await refreshUsageStats(1, false)
  }
}

async function loadFeedbackEvidenceIndexStatus() {
  await feedbackModule.loadEvidenceIndexStatus()
}

async function rebuildFeedbackEvidenceIndex() {
  const result = await feedbackModule.rebuildEvidenceIndex()
  if (!result) return
  await refreshUsageStats(1, false)
}

function requiresPreflight(task: Pick<CreatorTask, 'status' | 'planningSkipped'>) {
  return (task.planningSkipped || hasPrePublishResult(task.status)) && !hasFeedbackResult(task.status)
}

function resolveTaskEntryStep(task: Pick<CreatorTask, 'status' | 'planningSkipped'>): CreatorWorkStep {
  if (hasFeedbackResult(task.status)) {
    return 'report'
  }
  if (task.status === 'FEEDBACK_COLLECTING') {
    return 'feedback'
  }
  if (task.planningSkipped) {
    return 'preflight'
  }
  if (hasPrePublishResult(task.status) && hasConfirmedPrePublish.value) {
    return 'production'
  }
  return 'prePublish'
}

function normalizeReturnStepForTask(
  task: Pick<CreatorTask, 'status' | 'planningSkipped'>,
  targetStep: CreatorWorkStep,
): CreatorWorkStep {
  // 下游阶段必须由任务状态支撑，避免旧的本地阶段把用户带到不可用页面。
  if (targetStep === 'report' && !hasFeedbackResult(task.status) && !hasReportHistory.value) {
    return resolveTaskEntryStep(task)
  }
  if (targetStep === 'feedback' && !task.planningSkipped && !hasPrePublishResult(task.status)) {
    return resolveTaskEntryStep(task)
  }
  if (targetStep === 'preflight' && !task.planningSkipped && !hasPrePublishResult(task.status)) {
    return resolveTaskEntryStep(task)
  }
  if (targetStep === 'production' && !hasPrePublishResult(task.status)) {
    return resolveTaskEntryStep(task)
  }
  if (
    targetStep === 'feedback' &&
    requiresPreflight(task) &&
    (!isMediaFeatureEnabled.value || !hasCompletedPreflightReview.value)
  ) {
    return resolveTaskEntryStep(task)
  }
  return targetStep
}

function resolveCurrentEditReturnStep(): CreatorWorkStep {
  if (
    activeStep.value === 'prePublish' ||
    activeStep.value === 'production' ||
    activeStep.value === 'preflight' ||
    activeStep.value === 'feedback' ||
    activeStep.value === 'report'
  ) {
    return activeStep.value
  }
  if (selectedTask.value) {
    return resolveTaskEntryStep(selectedTask.value)
  }
  return 'prePublish'
}

function resolveRefreshTargetTask() {
  const currentTaskId = selectedTask.value?.taskId
  const targetTaskId = currentTaskId || restoredTaskId.value
  if (!targetTaskId) {
    return null
  }
  const matchedTask = tasks.value.find((task) => task.taskId === targetTaskId)
  if (matchedTask) {
    return matchedTask
  }
  return null
}

function resetSelectedWorkspace() {
  taskRestoreVersion += 1
  isRestoringTask.value = false
  prePublishAnalyzeAttemptVersion += 1
  isPreparingPrePublishAnalyze.value = false
  workflowModule.resetWorkflowState()
  feedbackModule.resetFeedbackData()
  resetTaskGuidanceFields()
  resetTaskLocalDrafts()
  selectedTask.value = null
  currentDraftVideo.value = null
  currentMediaProcessingStatus.value = null
  currentPreflightReviewStatus.value = null
  postPublishReadiness.value = null
  productionPlanReady.value = false
  creatorStore.selectedTaskId = null
  taskManageMode.value = 'create'
  resetTaskForm()
  creatorPreferences.value = []
  creatorContextTerms.value = []
  usageSummary.value = null
  usageCallPage.value = null
  usageCurrentPage.value = 1
  usageCategoryFilter.value = 'ALL'
  resultModalTarget.value = null
  isTaskComposerOpen.value = false
  activeStep.value = 'task'
  closeDeveloperTest()
}

// 从 Pinia creatorStore 恢复上次选中的任务 ID，替代原来的 localStorage 直接读取。
// Pinia persist 插件在 store 初始化时已自动从 localStorage 反序列化 selectedTaskId。
function loadWorkspaceState() {
  if (activeStep.value === 'videoBinding') {
    // 旧版本把发布后 BV 绑定放在创作台主流程里；现在确认发布方案后应回到发布前试映链路。
    activeStep.value = 'production'
  }
  if (creatorStore.selectedTaskId) {
    restoredTaskId.value = creatorStore.selectedTaskId
  }
}

function routeQueryText(value: unknown) {
  const normalized = Array.isArray(value) ? value[0] : value
  return typeof normalized === 'string' ? normalized.trim() : ''
}

function workflowEntryStep(step: string): TaskSelectionOptions['requestedStep'] {
  return step === 'preflight' || step === 'feedback' || step === 'report' ? step : undefined
}

function resolveCreatorEntryRequest() {
  if (route.name !== 'creator') return null
  const taskId = routeQueryText(route.query.taskId)
  if (!taskId) return null
  const step = routeQueryText(route.query.step)
  const options: TaskSelectionOptions = {
    requestedStep: workflowEntryStep(step),
    openDrafts: step === 'drafts',
    preferredDraftId: step === 'drafts' ? routeQueryText(route.query.draftId) : undefined,
    reload: Boolean(routeQueryText(route.query.reload)) || step === 'feedback' || step === 'report',
    entryPath: route.fullPath,
  }
  return { taskId, options }
}

watch(() => [route.query.taskId, route.query.step, route.query.draftId, route.query.reload], () => {
  const entry = resolveCreatorEntryRequest()
  if (!entry || isLayoutPreviewMode || !isMediaFeatureAvailabilityResolved.value) return
  // 助手保存结果后，即使已经在同一任务页面，也要重读报告，避免只换页签仍展示旧数据。
  void selectTask(entry.taskId, entry.options)
})

async function clearCreatorEntryQuery(entryPath: string) {
  if (route.fullPath !== entryPath) return
  const query = { ...route.query }
  delete query.taskId
  delete query.step
  delete query.draftId
  delete query.reload
  await router.replace({ query })
}

function openResultModal(target: ResultModalTarget) {
  if (target === 'feedbackDashboard' && !feedbackDashboard.value && !feedbackFetchResult.value) {
    return
  }
  if (target === 'feedbackReport' && !feedbackReport.value) {
    return
  }
  resultModalTarget.value = target
  if (guidanceEditorTarget.value) {
    closeGuidanceEditor()
  }
  // 证据索引是工程诊断信息，只有开发者模式才提前读取，避免普通用户看到 RAG/Milvus 等概念。
  if (target === 'feedbackReport' && showDeveloperTools.value) {
    feedbackEvidenceIndexWarnings.value = []
    void loadFeedbackEvidenceIndexStatus()
  }
}

function closeResultModal() {
  resultModalTarget.value = null
  isFeedbackChatDrawerOpen.value = false
}

function openWorkflowMessageModal() {
  if (!hasSelectedTask.value) {
    return
  }
  workflowMessageModalOpen.value = true
}

function closeWorkflowMessageModal() {
  workflowMessageModalOpen.value = false
}

function openFeedbackChatDrawer() {
  if (!feedbackReport.value) {
    return
  }
  isFeedbackChatDrawerOpen.value = true
  feedbackEvidenceIndexWarnings.value = []
  void loadFeedbackEvidenceIndexStatus()
}

function closeFeedbackChatDrawer() {
  isFeedbackChatDrawerOpen.value = false
}

function toggleFeedbackChatDrawer() {
  if (isFeedbackChatDrawerOpen.value) {
    closeFeedbackChatDrawer()
    return
  }
  openFeedbackChatDrawer()
}

function closeDeveloperTest() {
  isDeveloperTestOpen.value = false
}

function handleGuidanceBackdropPointerDown(event: PointerEvent) {
  isGuidanceBackdropPointerDown.value = event.target === event.currentTarget
}

function handleGuidanceBackdropClick(event: MouseEvent) {
  if (isGuidanceBackdropPointerDown.value && event.target === event.currentTarget) {
    closeGuidanceEditor()
    return
  }
  isGuidanceBackdropPointerDown.value = false
}

function showError(error: unknown) {
  errorMessage.value = errorText(error, '请求失败')
}

function updateWorkflowMessageDraft(draft: string) {
  workflowModule.updateMessageDraft(draft)
}

function updateFeedbackChatQuestion(question: string) {
  feedbackChatForm.question = question
}

function updateEvaluationStageFilter(stage: 'ALL' | CreatorWorkflowStage) {
  evalStageFilter.value = stage
  void loadEvaluationCases()
}

function updateEvaluationResultDraft(patch: Partial<CreatorEvaluationResultDraft>) {
  Object.assign(evalResultDraft, patch)
}

function updateSelectedEvalResultId(resultId: string) {
  selectedEvalResultId.value = resultId
}

// 子组件只负责承载下沉后的模板，核心编排仍由主壳统一持有，
// 这样任务恢复、SSE 连接和跨 tab 结果弹窗不会因为拆分产生第二份状态。
provideCreatorWorkspace({
  feedbackEvent,
  shell: {
    askDeleteSelectedTask,
    cancelEditTask,
    canConfirmPrePublish,
    canEnterFeedback,
    canGeneratePrePublishDraft,
    canRunFeedbackAnalyze,
    canRunPrePublishAnalyze,
    canSendWorkflowMessage,
    changeUsageCategoryFilter,
    changeUsagePage,
    confirmPrePublishResult,
    contextTermChips,
    creatorPreferencesError,
    currentDraftVideo,
    currentMediaProcessingStatus,
    currentPreflightReviewStatus,
    currentVideoType,
    feedback,
    feedbackAnalyzeForm,
    feedbackDashboard,
    isRetryingClassification: feedbackModule.isRetryingClassification,
    refreshFeedbackClassification: feedbackModule.refreshFeedbackClassification,
    retryFeedbackClassification: feedbackModule.retryFeedbackClassification,
    feedbackFetchResult,
    feedbackFetchJob: feedbackModule.feedbackFetchJob,
    isSubmittingFeedbackFetch: feedbackModule.isSubmittingFeedbackFetch,
    isStoppingFeedbackFetch: feedbackModule.isStoppingFeedbackFetch,
    cancelFeedbackFetch: feedbackModule.cancelFeedbackFetch,
    feedbackForm,
    feedbackImportFile,
    feedbackImportWarnings,
    feedbackReport,
    hasReportHistory,
    feedbackAnalysisJob: reviewJobs.feedback,
    overallReviewJob: reviewJobs.overall,
    isReviewBusy: reviewJobs.isBusy,
    isGeneratingOverall: reviewJobs.isGeneratingOverall,
    latestOverallReport,
    startOverallReview,
    feedbackScriptBv,
    feedbackScriptForm,
    fetchFeedbackByBv: feedbackModule.fetchFeedbackByBv,
    formatDate,
    formatDuration,
    formatInputCount,
    formatUsageToken,
    hasConfirmedPrePublish,
    hasFeedbackSampleInput,
    hasPrePublishPreferenceModeSnapshot,
    hasPrePublishSettingsChanges,
    hasPrePublishScriptMaterial,
    hasSelectedTask,
    hasTaskMaterialInput,
    generatePrePublishManuscriptDraftForCurrentTask,
    handleFeedbackFileChange,
    historicalPreferenceCount,
    historicalPreferenceGroups,
    importFeedbackFile,
    isActiveStepReadOnly,
    isAnalyzingFeedback,
    isAnalyzingPrePublish,
    isConfirmingPrePublish,
    isCreatingTask,
    isFetchingFeedback,
    isGeneratingPrePublishDraft,
    isImportingFeedback,
    isLoadingCreatorContextTerms,
    isLoadingCreatorPreferences,
    isLoadingPrePublishSettings,
    isLoadingWorkflow,
    isPreparingPrePublishAnalyze,
    isLoadingUsageStats,
    isSavingCreatorContextTerm,
    isSavingFeedback,
    isSavingPrePublishSettings,
    isSendingWorkflowMessage,
    isUpdatingTask,
    lastPreferenceModeLabel,
    lastPreferenceModeNote,
    openContextLibrary,
    openGuidanceEditor,
    openResultModal,
    openTaskManager,
    openWorkflowMessageModal,
    preferenceModeNote,
    preferenceModeOptions,
    prePublishForm,
    prePublishAnalyzeUnavailableReason,
    prePublishSettingsError,
    prePublishSettingsErrorSource,
    prePublishSettingsSaveState,
    reloadCurrentPrePublishSettings,
    refreshUsageStats,
    runFeedbackAnalyze,
    runPrePublishAnalyze,
    saveCurrentPrePublishSettings,
    saveContextTermFromSuggestion,
    savingContextTermKey,
    selectedPreferenceModeLabel,
    selectedTask,
    selectedTaskId,
    shortId,
    showDeveloperTools,
    startAiCreationTask,
    startEditTask,
    statusLabel,
    submitFeedback,
    submitTask,
    suggestion,
    taskForm,
    taskFormHint,
    taskFormTitle,
    taskManageMode,
    taskSubmitLabel,
    usageCallPage,
    usageCategoryFilter,
    usageCategoryLabel,
    usageCategoryOptions,
    usageCategorySummaries,
    usageCurrentPage,
    usageStatusClass,
    usageStatusLabel,
    usageSummary,
    usageTotalPages,
    videoTypeOptions,
    workflowRunningStep,
    workflowMessages,
    workflowMessageDraft,
    workflowSession,
    workflowSseText,
    workflowStatusText,
    workflowSteps,
    retryCreatorPreferences,
    sendWorkflowSupplement,
    updateWorkflowMessageDraft,
    refreshCurrentDraftVideo,
  },
})
</script>

<template>
  <section class="creator-shell creator-workbench-shell" :class="{ 'studio-has-project': Boolean(selectedTask || isTaskComposerOpen) }">
    <NotificationToast
      type="success"
      :message="successMessage"
      @close="closeSuccessToast"
    />

    <NotificationToast type="error" :message="pendingDeleteTask ? '' : errorMessage" @close="errorMessage = ''" />

    <header v-if="selectedTask || isTaskComposerOpen" class="studio-project-bar">
      <TaskListPanel :progress="currentProjectProgress" @rename="renamingProject = $event" />
    </header>

    <CreatorStudioSidebar
      v-if="!isRestoringTask"
      :active-step="activeStep"
      :selected="Boolean(selectedTask || isTaskComposerOpen)"
      :loading="loadingRecentProjects"
      :failed="recentProjectsFailed"
      :projects="studioProjects"
      :selected-task-id="selectedTaskId || activeInteractiveTaskId || ''"
      :steps="creatorStepMetas"
      :can-navigate="canNavigateCreatorStep"
      :is-completed="isCreatorStepCompleted"
      :blocked-reason="creatorStepBlockedReason"
      @navigate="navigateCreatorStep"
      @create="startAiCreationTask"
      @browse="openTaskManager"
    />

    <CreatorTaskManagerModal
      v-if="!isRestoringTask"
      :open="isTaskManagerOpen"
      :tasks="tasks"
      :filtered-tasks="filteredTasks"
      :summary="taskSummaryStats"
      :selected-task-id="selectedTaskId || activeInteractiveTaskId || ''"
      :loading="isLoadingTasks"
      :search-query="taskSearchQuery"
      :status-filter="taskStatusFilter"
      :status-options="taskStatusOptions"
      :can-edit-task="isTaskMaterialsEditable"
      @close="closeTaskManager"
      @create="startAiCreationTask"
      @refresh="refreshTasks"
      @select="selectTask"
      @edit="startEditTask"
      @delete="askDeleteTask"
      @update:search-query="taskSearchQuery = $event"
      @update:status-filter="taskStatusFilter = $event"
    />

    <CreatorDeleteConfirmModal
      v-if="!isRestoringTask"
      :pending-task="pendingDeleteTask"
      :deleting="isDeletingTask"
      :error="errorMessage"
      @cancel="cancelDeleteTask"
      @confirm="confirmDeleteTask"
    />
    <CreatorProjectNameDialog
      :project="renamingProject"
      @close="renamingProject = null"
      @renamed="applyProjectName"
    />

    <CreatorPreflightEntryModal
      :open="preflightEntryOpen"
      :existing-project="preflightEntryExisting"
      :project-created="Boolean(preflightEntryTaskId)"
      :draft-version="preflightEntryDraft?.version"
      :pending-files="hasPendingInteractiveUpload"
      :loading="isSkippingToPreflight"
      :error="preflightEntryError"
      @close="preflightEntryOpen = false"
      @submit="submitPreflightEntry"
    />

    <section
      v-if="isRestoringTask"
      class="creator-task-restoring"
      aria-busy="true"
      aria-live="polite"
    >
      <span class="sr-only">正在恢复创作任务</span>
      <div class="creator-task-restoring-rail" aria-hidden="true">
        <span class="creator-restoring-line creator-restoring-line-short"></span>
        <span v-for="index in 5" :key="`rail-${index}`" class="creator-restoring-step"></span>
      </div>
      <div class="creator-task-restoring-main" aria-hidden="true">
        <span class="creator-restoring-line creator-restoring-line-title"></span>
        <span class="creator-restoring-line"></span>
        <div class="creator-restoring-panel"></div>
        <div class="creator-restoring-panel creator-restoring-panel-short"></div>
      </div>
    </section>

    <section
      v-else-if="!selectedTask && !isTaskComposerOpen"
      ref="studioStart"
      class="studio-start-screen"
      aria-label="创作台入口"
      tabindex="-1"
    >
      <VideoCreationChat
        :key="aiCreationInstance"
        :resume-task-id="activeInteractiveTaskId || ''"
        :task-title="interactiveTaskTitle"
        :preferred-draft-id="preferredInteractiveDraftId"
        :has-screening-workspace="Boolean(activeInteractiveTaskId && activeInteractiveTaskId === interactiveScreeningTaskId)"
        :media-enabled="isMediaFeatureEnabled"
        :skipping-to-preflight="isSkippingToPreflight"
        @confirmed="handleCreativeOptionConfirmed"
        @pending-upload-change="handleInteractiveUploadState"
        @skip-to-preflight="openPreflightEntry"
        @send-to-screening="openPreflightEntry"
        @return-to-screening="returnToScreening"
        @task-created="handleInteractiveTaskCreated"
        @rename="renamingProject = $event"
      >
        <template #start-actions>
          <div class="studio-start-actions">
            <button v-if="!activeInteractiveTaskId" type="button" @click="startCreateTask">
              <FileText :size="16" aria-hidden="true" />手动填写资料
            </button>
            <button v-if="!activeInteractiveTaskId && isMediaFeatureEnabled" type="button" @click="openPreflightEntry()">
              <MonitorPlay :size="16" aria-hidden="true" />已有成片
            </button>
            <button v-if="activeInteractiveTaskId" type="button" class="studio-compact-action" @click="startAiCreationTask">
              <Plus :size="16" aria-hidden="true" />新建视频
            </button>
            <button
              v-if="activeInteractiveTaskId && creatorStore.newInteractiveTaskDraft.idea.trim()"
              type="button"
              @click="openNewAiCreation(true)"
            >
              <FileText :size="16" aria-hidden="true" />继续未提交的想法
            </button>
            <button type="button" class="studio-compact-action" @click="openTaskManager">
              <FolderOpen :size="16" aria-hidden="true" />管理项目
            </button>
          </div>
        </template>
      </VideoCreationChat>
    </section>

    <div v-else class="creator-layout" :data-stage="activeStep">
      <section ref="creatorMain" class="creator-main" tabindex="-1">
        <MaterialsTab
          v-if="activeStep === 'task'"
          @back-to-ai-creation="returnToAiCreation"
        />

        <Teleport to="body">
          <CreatorDevTestModal
            :open="isDeveloperTestOpen"
            :stage-filter="evalStageFilter"
            :stats="evalStats"
            :filtered-cases="filteredEvalCases"
            :selected-case="selectedEvalCase"
            :results="evalResults"
            :selected-result="selectedEvalResult"
            :prompt-version-stats="evalPromptVersionStats"
            :draft="evalResultDraft"
            :loading-cases="isLoadingEvalCases"
            :loading-results="isLoadingEvalResults"
            :recording="isRecordingEvalResult"
            :can-record="canRecordEvalResult"
            @close="closeDeveloperTest"
            @update:stage-filter="updateEvaluationStageFilter"
            @update:selected-result-id="updateSelectedEvalResultId"
            @update:draft="updateEvaluationResultDraft"
            @reload-cases="loadEvaluationCases"
            @select-case="selectEvalCase"
            @submit-result="submitEvalResult"
            @refresh-results="refreshEvaluationResults"
          />
        </Teleport>

        <PrePublishTab v-if="activeStep === 'prePublish'" />

        <ProductionPlanTab
          v-if="activeStep === 'production'"
          @ready-change="productionPlanReady = $event"
          @regenerated="handleProductionPlanRegenerated"
        />

        <PreflightTab
          v-if="isMediaFeatureEnabled && activeStep === 'preflight'"
          @continue-feedback="navigateCreatorStep('feedback')"
          @continue-drafts="continueDraftEditing"
        />

        <FeedbackTab
          v-if="activeStep === 'feedback'"
          @continue-report="navigateCreatorStep('report')"
          @continue-screening="navigateCreatorStep('preflight')"
          @binding-changed="refreshRecentProjects(true)"
        />

        <ReportTab
          v-if="activeStep === 'report'"
          :create-next-episode="createNextEpisodeFromReport"
          @continue-feedback="navigateCreatorStep('feedback')"
        />

        <UsageTab v-if="activeStep === 'usage'" />
      </section>
    </div>

    <CreatorWorkflowMessageModal
      v-if="!isRestoringTask"
      :open="workflowMessageModalOpen"
      :status-text="workflowStatusText"
      :sse-text="workflowSseText"
      :loading="isLoadingWorkflow"
      :steps="workflowSteps"
      @close="closeWorkflowMessageModal"
      @refresh="refreshPrePublishWorkflowMessages"
    />

    <Teleport to="body">
      <CreatorResultModal
        v-if="!isRestoringTask"
        :target="resultModalTarget"
        :title="resultModalTitle"
        :show-developer-tools="showDeveloperTools"
        :feedback-fetch-result="feedbackFetchResult"
        :feedback-dashboard="feedbackDashboard"
        :dashboard-warnings="feedbackDashboardWarnings"
        :feedback-report="feedbackReport"
        :feedback-evidence-index-status="feedbackEvidenceIndexStatus"
        :loading-feedback-evidence-index-status="isLoadingFeedbackEvidenceIndexStatus"
        :rebuilding-feedback-evidence-index="isRebuildingFeedbackEvidenceIndex"
        :feedback-chat-result="feedbackChatResult"
        :feedback-evidence-index-warnings="feedbackEvidenceIndexWarnings"
        :feedback-drawer-open="isFeedbackChatDrawerOpen"
        :feedback-chat-turns="feedbackChatTurns"
        :feedback-chat-question="feedbackChatForm.question"
        :can-ask-feedback-chat="canAskFeedbackChat"
        :asking-feedback-chat="isAskingFeedbackChat"
        @close="closeResultModal"
        @toggle-feedback-drawer="toggleFeedbackChatDrawer"
        @close-feedback-drawer="closeFeedbackChatDrawer"
        @rebuild-evidence-index="rebuildFeedbackEvidenceIndex"
        @update:feedback-question="updateFeedbackChatQuestion"
        @ask-feedback-chat="askFeedbackChat"
      />
    </Teleport>

    <CreatorContextLibraryModal
      v-if="!isRestoringTask"
      :open="isContextLibraryOpen"
      :video-type="currentVideoType"
      :options="contextTermOptions"
      :terms="creatorContextTerms"
      :can-save="canSaveContextTerm"
      :saving="isSavingCreatorContextTerm"
      :loading="isLoadingCreatorContextTerms"
      v-model:term="contextTermForm.term"
      v-model:term-type="contextTermForm.termType"
      v-model:evidence-text="contextTermForm.evidenceText"
      @close="isContextLibraryOpen = false"
      @save="saveManualContextTerm"
      @reset="resetContextTermForm"
      @feedback="feedbackContextTerm"
      @disable="disableContextTerm"
    />

    <GuidanceEditorModal
      v-if="!isRestoringTask"
      :target="guidanceEditorTarget"
      :title="guidanceEditorTitle"
      v-model:pre-publish-guidance="prePublishForm.customGuidance"
      v-model:feedback-guidance="feedbackAnalyzeForm.customGuidance"
      @close="closeGuidanceEditor"
      @reset="resetCurrentGuidance"
      @backdrop-pointer-down="handleGuidanceBackdropPointerDown"
      @backdrop-click="handleGuidanceBackdropClick"
    />
  </section>
</template>

<style scoped>
.workbench-content .creator-workbench-shell {
  height: 100%;
  min-height: 0;
  grid-template-columns: 206px minmax(0, 1fr);
  grid-template-rows: var(--studio-project-row, 0px) minmax(0, 1fr);
  background: var(--surface);
}

.creator-workbench-shell.studio-has-project {
  --studio-project-row: 62px;
}

.workbench-content .creator-workbench-shell:has(.studio-sidebar.is-collapsed) {
  grid-template-columns: 56px minmax(0, 1fr);
}

.workbench-content .creator-workbench-shell .studio-start-screen {
  display: block;
  padding: 0;
  overflow: auto;
  background: var(--canvas);
  scrollbar-gutter: stable;
}

.studio-start-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 16px;
}

.studio-start-actions button {
  display: inline-flex;
  min-height: 34px;
  align-items: center;
  gap: 7px;
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--muted);
  font-size: 13px;
  cursor: pointer;
}

.studio-start-actions button:hover {
  color: var(--accent);
}

.studio-start-actions .studio-compact-action {
  display: none;
}

@container workspace (max-width: 650px) {
  .workbench-content .creator-workbench-shell,
  .workbench-content .creator-workbench-shell:has(.studio-sidebar.is-collapsed) {
    grid-template-columns: minmax(0, 1fr);
  }

  .workbench-content .creator-workbench-shell.studio-has-project {
    --studio-project-row: 54px;
    grid-template-rows: var(--studio-project-row) 48px minmax(0, 1fr);
  }

  .studio-start-actions .studio-compact-action {
    display: inline-flex;
  }
}
</style>
