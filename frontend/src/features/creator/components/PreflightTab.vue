<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { errorText } from '@/shared/utils/error'
import {
  Check,
  ChevronLeft,
  ChevronRight,
  CircleAlert,
  CircleCheck,
  LoaderCircle,
  Minus,
  MonitorPlay,
  Pencil,
  Trash2,
  Upload,
  X,
} from '@lucide/vue'
import { ApiError } from '@/shared/api/http'
import { API_BASE_URL } from '@/shared/api/config'
import {
  cancelPreflightReview,
  completePreflightScreening,
  createPreflightReview,
  createMediaProcessingAssetReadUrl,
  createMediaProcessingJob,
  deleteDraftVideoMedia,
  estimateMediaProcessing,
  getCurrentDraftVideo,
  getCurrentMediaProcessingJob,
  getCurrentPreflightReview,
  getDraftVideo,
  getPreflightReview,
  probeDraftVideo,
  prepareMediaProcessing,
  readDraftVideoPreview,
  retryPreflightReview,
  retryMediaProcessingJob,
  updatePreflightEditTask,
  updatePreflightIssue,
} from '@/features/creator/api/media'
import { useCreatorWorkspaceShell } from '@/features/creator/composables/useCreatorWorkspaceContext'
import { formatVideoTimecode } from '@/features/creator/composables/creatorWorkspaceUtils'
import { getCreationWorkspace } from '@/features/creator/api/creation'
import { useModalDialog } from '@/shared/composables/useModalDialog'
import type {
  MediaProcessingOptions,
  PreflightReview,
  ScreeningDraftEdit,
} from '@/features/creator/types/media'
import { useMediaUpload, validateMediaUploadFile } from '@/features/creator/composables/useMediaUpload'
import VideoVersionHistory from './VideoVersionHistory.vue'
import ScreeningClipPlayer from './ScreeningClipPlayer.vue'

const {
  currentDraftVideo,
  currentMediaProcessingStatus,
  currentPreflightReviewStatus,
  selectedTaskId,
  selectedTask,
  canEnterFeedback,
  refreshCurrentDraftVideo,
} = useCreatorWorkspaceShell()
const emit = defineEmits<{ continueFeedback: []; continueDrafts: [draftId: string, edits?: ScreeningDraftEdit[]] }>()
const versionName = ref('V1 初剪')
const screeningView = ref<'media' | 'review'>('media')
const selectedFile = ref<File | null>(null)
const uploadStarting = ref(false)
const draggingFile = ref(false)
const sourceDraftId = ref('')
const originalPreviewUrl = ref('')
const originalPreviewLoading = ref(false)
const originalPreviewError = ref('')
const localError = ref('')
const fileInput = ref<HTMLInputElement | null>(null)
const processingPreviewVideo = ref<HTMLVideoElement | null>(null)
const originalPreviewVideo = ref<HTMLVideoElement | null>(null)
const reviewOptions = ref<HTMLElement | null>(null)
const resultDialog = ref<HTMLElement | null>(null)
const isProbing = ref(false)
const resultModalKind = ref<'upload' | 'probe' | null>(null)
let isDisposed = false
let viewGeneration = 0
let processingEstimateGeneration = 0
let originalPreviewGeneration = 0
let probeRefreshTimer: ReturnType<typeof setTimeout> | null = null
let processingRefreshTimer: ReturnType<typeof setTimeout> | null = null
let preflightEventSource: EventSource | null = null
let preflightReconnectTimer: ReturnType<typeof setTimeout> | null = null
let resultModalReturnFocus: HTMLElement | null = null
let isResultModalBackdropPointerDown = false

const mediaUpload = useMediaUpload()
const {
  currentUpload,
  completedDraft,
  isUploading,
  isPaused,
  errorMessage,
  statusMessage,
  progressPercent,
  restoreStoredUpload,
  startOrResume,
  pauseUpload,
  confirmUploadResult,
  resetForTaskChange,
  disposeUpload,
  cancelUpload,
} = mediaUpload

const defaultProcessingOptions: MediaProcessingOptions = {
  frameIntervalSeconds: 10,
  resolution: 'P480',
  modelPlan: 'FLASH_PLUS_REVIEW',
  includeAsr: true,
}
const processingOptions = reactive({ ...defaultProcessingOptions })
const processingEstimate = ref<Awaited<ReturnType<typeof estimateMediaProcessing>> | null>(null)
const processingEstimateFingerprint = ref('')
const processingJob = ref<Awaited<ReturnType<typeof getCurrentMediaProcessingJob>> | null>(null)
const processingBusy = ref(false)
const restoringProcessing = ref(false)
const processingError = ref('')
const processingAssetUrls = ref<Record<string, string>>({})
const preflightReview = ref<Awaited<ReturnType<typeof getPreflightReview>> | null>(null)
const preflightDisclosureConfirmed = ref(false)
const preflightReviewFocus = ref('')
const preflightBusy = ref(false)
const preflightError = ref('')
const mediaDeleteBusy = ref(false)
const mediaDeleteError = ref('')
const isRestoringMediaState = ref(true)
const mediaStateRestoreFailed = ref(false)
const preparingNewVersion = ref(false)
const newPreflightIdempotencyKey = ref('')
const openIssueIgnoreId = ref('')
const openEditIgnoreId = ref('')
const issueIgnoreReasons = reactive<Record<string, string>>({})
const editIgnoreReasons = reactive<Record<string, string>>({})

type ScreeningIssue = PreflightReview['issues'][number]
type IssueDisposition = ScreeningIssue['userDisposition']
const issueFilters = [
  { value: 'PENDING', label: '待确认' },
  { value: 'ACCEPTED', label: '已采纳' },
  { value: 'IGNORED', label: '未采纳' },
  { value: 'ALL', label: '全部' },
] as const
const issuePriority = { BLOCKER: 0, HIGH: 1, MEDIUM: 2, LOW: 3 }
const evidenceSourceLabels: Record<PreflightReview['evidence'][number]['sourceType'], string> = {
  TRANSCRIPT: '转写字幕',
  AUDIO_TRACK: '音轨',
  KEY_FRAME: '关键画面',
  BLACK: '黑场检测',
  SILENCE: '静音检测',
  FREEZE: '画面停顿检测',
  VOLUME: '音量检测',
  VIDEO_MODEL: '模型观察',
}
const issueFilter = ref<IssueDisposition | 'ALL'>('ALL')
const issueFilterGroup = ref<HTMLElement | null>(null)
const reportModal = ref<'issue' | 'audience' | null>(null)
const reportModalTitle = ref<HTMLElement | null>(null)
const reportModalBody = ref<HTMLElement | null>(null)
const issueIgnoreInput = ref<HTMLTextAreaElement | null>(null)
const activeIssueId = ref('')
const issueNavigation = ref<string[]>([])
const reportModalOpen = computed(() => reportModal.value !== null)

const taskId = computed(() => selectedTaskId.value ?? '')
const mediaDeleted = computed(() => Boolean(completedDraft.value?.mediaDeletedAt))
const canRetryFailedUpload = computed(() => {
  const status = completedDraft.value?.status
  return status === 'UPLOAD_FAILED' || status === 'UPLOAD_ABORTED' || status === 'PROBE_FAILED'
})
const hasStoredMedia = computed(() => {
  const status = completedDraft.value?.status
  return (
    status === 'UPLOADED' ||
    status === 'PROBING' ||
    status === 'READY_FOR_REVIEW' ||
    status === 'PROBE_FAILED'
  )
})
const showUploadWorkbench = computed(
  () =>
    !isRestoringMediaState.value &&
    !mediaStateRestoreFailed.value &&
    !mediaDeleted.value &&
    ((canRetryFailedUpload.value && completedDraft.value?.status !== 'PROBE_FAILED') ||
      (!completedDraft.value && currentUpload.value?.status !== 'COMPLETED')),
)
const fileSummary = computed(() => {
  if (!selectedFile.value) return '尚未选择文件'
  return `${selectedFile.value.name}（${formatBytes(selectedFile.value.size)}）`
})
const visibleError = computed(
  () => localError.value || errorMessage.value || mediaDeleteError.value,
)
const completedPartRatio = computed(() => {
  const upload = currentUpload.value
  if (!upload || upload.totalParts <= 0) return '0 / 0'
  return `${upload.completedPartCount} / ${upload.totalParts}`
})
const uploadActionLabel = computed(() => {
  if (currentUpload.value?.status === 'VERIFYING') return '确认结果'
  if (canRetryFailedUpload.value) return '重新上传'
  return isPaused.value || currentUpload.value ? '继续上传' : '开始上传'
})
const activeVersionId = computed(
  () => completedDraft.value?.versionId ?? currentUpload.value?.versionId ?? '',
)
watch(
  [taskId, activeVersionId],
  async ([task, version], _, onCleanup) => {
    sourceDraftId.value = ''
    if (!task || !version || selectedTask.value?.status !== 'DRAFT') return
    let current = true
    onCleanup(() => { current = false })
    try {
      const snapshot = await getCreationWorkspace(task)
      const id = snapshot.versionContext?.sourceDraftId
      if (current && snapshot.currentVideoVersionId === version && !snapshot.publishedVideoVersionId &&
          snapshot.versionContext?.source === 'CREATION_DRAFT' && typeof id === 'string') {
        sourceDraftId.value = id
      }
    } catch {
      // 初稿入口的补充信息不影响当前版本的媒体操作。
    }
  },
  { immediate: true },
)
const currentProcessingOptionsFingerprint = computed(() =>
  [
    taskId.value,
    activeVersionId.value,
    processingOptions.frameIntervalSeconds,
    processingOptions.resolution,
    processingOptions.modelPlan,
    processingOptions.includeAsr ? '1' : '0',
  ].join('|'),
)
const canProbeDraft = computed(() => {
  if (mediaDeleted.value || !activeVersionId.value || isUploading.value || isProbing.value)
    return false
  if (completedDraft.value) {
    return (
      completedDraft.value.status === 'UPLOADED' || completedDraft.value.status === 'PROBE_FAILED'
    )
  }
  return currentUpload.value?.status === 'COMPLETED'
})
const canStartUpload = computed(() => {
  if (mediaDeleted.value) return false
  if (currentUpload.value?.status === 'VERIFYING') return !isUploading.value && !isProbing.value
  return (
    Boolean(selectedFile.value) &&
    !isProbing.value &&
    (!completedDraft.value || canRetryFailedUpload.value) &&
    (currentUpload.value?.status !== 'COMPLETED' || canRetryFailedUpload.value)
  )
})
const showProbeButton = computed(() => {
  if (mediaDeleted.value) return false
  const status = completedDraft.value?.status
  return (
    status === 'UPLOADED' ||
    status === 'PROBE_FAILED' ||
    status === 'PROBING' ||
    (!status && currentUpload.value?.status === 'COMPLETED') ||
    isProbing.value
  )
})
const probeButtonLabel = computed(() => {
  if (isProbing.value) return '正在检测'
  if (completedDraft.value?.status === 'PROBING') return '刷新状态'
  return '检测成片信息'
})
const canUseProbeAction = computed(
  () => !processingBusy.value && !processingIsActive.value &&
    (completedDraft.value?.status === 'PROBING' || canProbeDraft.value),
)
const mediaProbeSummary = computed(() => {
  const draft = completedDraft.value
  if (!draft?.durationMs) return []
  return [
    ['时长', formatDuration(draft.durationMs)],
    ['分辨率', draft.width && draft.height ? `${draft.width}×${draft.height}` : '未知'],
    ['帧率', draft.frameRate ? `${Number(draft.frameRate).toFixed(2)} fps` : '未知'],
    ['视频编码', draft.videoCodec || '未知'],
    ['音轨', draft.hasAudio ? draft.audioCodec || '有音轨' : '无音轨'],
  ]
})
const hasCompletedUpload = computed(() =>
  Boolean(hasStoredMedia.value || currentUpload.value?.status === 'COMPLETED'),
)
const resultPanelTitle = computed(() => {
  if (mediaDeleted.value) return '媒体文件已删除'
  if (isRestoringMediaState.value) return '正在恢复当前成片'
  if (preflightReview.value?.status === 'FAILED') return '发布前试映未完成'
  if (!hasProbeResult.value && (processingBusy.value || processingIsActive.value)) return '正在准备试映'
  if (!hasProbeResult.value && (processingError.value || processingJob.value?.status === 'FAILED')) return '试映准备未完成'
  if (visibleError.value) return '媒体处理需要检查'
  if (
    completedDraft.value?.status === 'UPLOAD_FAILED' ||
    completedDraft.value?.status === 'UPLOAD_ABORTED'
  ) {
    return '成片上传未完成'
  }
  if (processingJob.value?.status === 'COMPLETED') {
    return preflightReview.value?.status === 'COMPLETED' ? '媒体文件' : '试映预览已就绪'
  }
  if (completedDraft.value?.status === 'READY_FOR_REVIEW') return '媒体检测已完成'
  if (completedDraft.value?.status === 'PROBING' || isProbing.value) return '正在读取成片信息'
  if (completedDraft.value?.status === 'PROBE_FAILED') return '媒体探测未完成'
  if (hasCompletedUpload.value) return sourceDraftId.value ? '初稿已准备好' : '成片上传已完成'
  if (currentUpload.value) return isPaused.value ? '上传已暂停' : '正在传输成片'
  return '等待成片上传'
})
const resultPanelDescription = computed(() => {
  if (mediaDeleted.value) {
    return '云端原片、预览、音频和关键画面已删除；试映报告、问题和修改清单仍保留。'
  }
  if (isRestoringMediaState.value) return '正在读取当前任务已经保存的成片与处理状态。'
  if (preflightReview.value?.status === 'FAILED') {
    return preflightReview.value.errorMessage || '请查看失败原因后重试发布前试映。'
  }
  if (!hasProbeResult.value && (processingBusy.value || processingIsActive.value)) {
    return processingJob.value?.currentStep === 'PROBE' ? '正在检测视频的时长、分辨率与音轨。' : '已提交本地媒体处理，进度会在这里更新。'
  }
  if (!hasProbeResult.value && processingJob.value?.status === 'FAILED')
    return processingJob.value.failureMessage || '检查原片或存储连接后，可以重试准备。'
  if (!hasProbeResult.value && processingError.value) return processingError.value
  if (visibleError.value) return visibleError.value
  if (completedDraft.value?.status === 'UPLOAD_FAILED') {
    return '上次上传未能完成，可重新选择 MP4 文件发起新的上传。'
  }
  if (completedDraft.value?.status === 'UPLOAD_ABORTED') {
    return '上次上传已经取消，可重新选择 MP4 文件发起新的上传。'
  }
  if (processingJob.value?.status === 'COMPLETED') {
    return preflightReview.value?.status === 'COMPLETED' ? '' : '可以播放预览，或查看试映设置。'
  }
  if (completedDraft.value?.status === 'READY_FOR_REVIEW') return '可查看视频参数和预览进度。'
  if (completedDraft.value?.status === 'PROBING' || isProbing.value) {
    return '正在读取时长、分辨率和音轨，结果会在这里更新。'
  }
  if (completedDraft.value?.status === 'PROBE_FAILED') {
    return '可以重新检测；若文件本身异常，也可以重新上传成片。'
  }
  if (hasCompletedUpload.value) return '准备试映会检测原片并生成预览。'
  if (currentUpload.value) return statusMessage.value || '分片进度会自动保存。'
  return '选择要试映的 MP4 成片。'
})
const resultPanelStatus = computed(() => {
  if (mediaDeleted.value) return 'success'
  if (isRestoringMediaState.value) return 'working'
  if (preflightReview.value?.status === 'FAILED') return 'error'
  if (!hasProbeResult.value && (processingBusy.value || processingIsActive.value)) return 'working'
  if (!hasProbeResult.value && (processingError.value || processingJob.value?.status === 'FAILED')) return 'error'
  if (visibleError.value || canRetryFailedUpload.value) return 'error'
  if (completedDraft.value?.status === 'PROBING' || isProbing.value) return 'working'
  if (completedDraft.value?.status === 'READY_FOR_REVIEW' || hasCompletedUpload.value)
    return 'success'
  if (currentUpload.value) return 'working'
  return 'idle'
})
const resultModalTitle = computed(() =>
  resultModalKind.value === 'probe' ? '媒体探测完成' : '成片上传完成',
)
const hasProbeResult = computed(() => completedDraft.value?.status === 'READY_FOR_REVIEW')
const canProcessDraft = computed(() => hasProbeResult.value && !mediaDeleted.value)
const processingIsActive = computed(
  () => processingJob.value?.status === 'QUEUED' || processingJob.value?.status === 'RUNNING',
)
const processingPreviewAsset = computed(() =>
  mediaDeleted.value
    ? undefined
    : processingJob.value?.assets.find((asset) => asset.assetType === 'PREVIEW_VIDEO'),
)
const processingPreviewUrl = computed(() => {
  const assetId = processingPreviewAsset.value?.assetId
  return assetId ? processingAssetUrls.value[assetId] || '' : ''
})
const showOriginalPreview = computed(() =>
  hasStoredMedia.value && !mediaDeleted.value && !preparingNewVersion.value &&
  !processingPreviewUrl.value,
)

watch([taskId, activeVersionId, showOriginalPreview], () => void loadOriginalPreview(), { immediate: true })

async function loadOriginalPreview() {
  const generation = ++originalPreviewGeneration
  originalPreviewUrl.value = ''
  originalPreviewError.value = ''
  const task = taskId.value
  const version = activeVersionId.value
  originalPreviewLoading.value = Boolean(task && version && showOriginalPreview.value)
  if (!originalPreviewLoading.value) return
  try {
    const result = await readDraftVideoPreview(task, version)
    if (!isDisposed && generation === originalPreviewGeneration) originalPreviewUrl.value = result.url
  } catch (error) {
    if (!isDisposed && generation === originalPreviewGeneration) originalPreviewError.value = toMessage(error)
  } finally {
    if (!isDisposed && generation === originalPreviewGeneration) originalPreviewLoading.value = false
  }
}

function handleOriginalPreviewError(event: Event) {
  if (!(event.currentTarget instanceof HTMLVideoElement) ||
      event.currentTarget.getAttribute('src') !== originalPreviewUrl.value) return
  originalPreviewUrl.value = ''
  originalPreviewError.value = '暂时无法播放原片，可重新加载预览。'
}
const processingFrameAssets = computed(() =>
  mediaDeleted.value
    ? []
    : (processingJob.value?.assets.filter((asset) => asset.assetType === 'KEYFRAME').slice(0, 24) ??
      []),
)
const processingPreviewPoster = computed(() => {
  const firstFrame = processingFrameAssets.value.find((asset) => asset.timestampMs === 0)
  return firstFrame ? processingAssetUrls.value[firstFrame.assetId] : undefined
})
const processingStepLabel = computed(() => {
  const step = processingJob.value?.steps.find(
    (item) => item.stepCode === processingJob.value?.currentStep,
  )
  return step?.stepName || processingJob.value?.currentStep || '等待处理'
})
const processingOptionsMatchJob = computed(() => {
  const job = processingJob.value
  return Boolean(
    job &&
    job.frameIntervalSeconds === processingOptions.frameIntervalSeconds &&
    job.targetResolution === processingOptions.resolution &&
    job.modelPlan === processingOptions.modelPlan &&
    job.includeAsr === processingOptions.includeAsr,
  )
})
const processingEstimateMatchesOptions = computed(
  () =>
    Boolean(processingEstimate.value) &&
    processingEstimateFingerprint.value === currentProcessingOptionsFingerprint.value,
)
const showPrepareAction = computed(() =>
  hasStoredMedia.value && !mediaDeleted.value && !preparingNewVersion.value &&
  (!processingJob.value || (processingJob.value.status === 'FAILED' && processingOptionsMatchJob.value)),
)
const canPrepareMedia = computed(() =>
  showPrepareAction.value && !processingBusy.value && !restoringProcessing.value &&
  !isRestoringMediaState.value && !isProbing.value && !isUploading.value,
)
const canStartProcessing = computed(() => {
  if (mediaDeleted.value) return false
  const job = processingJob.value
  return job && ['FAILED', 'COMPLETED'].includes(job.status) && !processingOptionsMatchJob.value
})
const processingSignalFacts = computed(() => {
  const summary = processingJob.value?.signalSummary
  if (!summary) return []
  return [
    ['黑屏片段', (summary.black?.length ?? 0) + ' 段'],
    ['静音片段', (summary.silence?.length ?? 0) + ' 段'],
    ['冻结片段', (summary.freeze?.length ?? 0) + ' 段'],
    ['平均音量', summary.meanVolumeDb == null ? '无音轨' : summary.meanVolumeDb.toFixed(1) + ' dB'],
    ['峰值音量', summary.maxVolumeDb == null ? '无音轨' : summary.maxVolumeDb.toFixed(1) + ' dB'],
  ]
})
const canStartPreflight = computed(
  () =>
    hasProbeResult.value && !mediaDeleted.value && processingJob.value?.status === 'COMPLETED' && !preflightReview.value,
)
async function openReviewOptions() {
  screeningView.value = 'review'
  await nextTick()
  reviewOptions.value?.focus({ preventScroll: true })
  reviewOptions.value?.scrollIntoView({ block: 'start' })
}
const preflightIsActive = computed(() => {
  const status = preflightReview.value?.status
  return (
    status === 'QUEUED' ||
    status === 'RUNNING' ||
    status === 'RETRY_WAIT' ||
    status === 'CANCEL_REQUESTED'
  )
})
const preflightTranscript = computed(
  () => preflightReview.value?.evidence.filter((item) => item.sourceType === 'TRANSCRIPT') ?? [],
)
const preflightIssues = computed(() => preflightReview.value?.issues ?? [])
const issueCounts = computed(() => {
  const counts = { PENDING: 0, ACCEPTED: 0, IGNORED: 0, ALL: preflightIssues.value.length }
  for (const issue of preflightIssues.value) counts[issue.userDisposition] += 1
  return counts
})
const visibleIssues = computed(() => preflightIssues.value
  .filter((issue) => issueFilter.value === 'ALL' || issueFilter.value === issue.userDisposition)
  .sort((a, b) => issuePriority[a.severity] - issuePriority[b.severity] || a.startMs - b.startMs),
)
const activeIssue = computed(() =>
  preflightIssues.value.find((issue) => issue.issueId === activeIssueId.value),
)
const activeIssuePosition = computed(() => issueNavigation.value.indexOf(activeIssueId.value))
const activeIssueEvidence = computed(() => {
  const issue = activeIssue.value
  if (!issue) return []
  const refs = new Set(issue.evidenceRefs)
  return (preflightReview.value?.evidence ?? []).filter((item) =>
    refs.has(item.evidenceId) && item.content && (item.sourceType !== 'VIDEO_MODEL' || item.content !== issue.description),
  )
})
const audienceScreenings = computed(() => preflightReview.value?.audienceScreenings ?? [])
const preflightEditTasks = computed(() => preflightReview.value?.editTasks ?? [])
const pendingScreeningEdits = computed(() => preflightEditTasks.value.filter(
  (edit) => edit.status === 'TODO' || edit.status === 'IN_PROGRESS',
))
const audienceScreeningCompleted = computed(
  () =>
    preflightReview.value?.steps.some(
      (item) => item.stepType === 'SCREEN_AUDIENCE' && item.status === 'SUCCEEDED',
    ) && audienceScreenings.value.length === 3,
)

function bringScreeningEdits() {
  if (!sourceDraftId.value || preflightReview.value?.versionId !== activeVersionId.value) return
  const edits = pendingScreeningEdits.value.map(({ editTaskId, title, action, startMs, endMs, targetOutcome }) =>
    ({ editTaskId, title, action, startMs, endMs, targetOutcome }),
  )
  if (edits.length) emit('continueDrafts', sourceDraftId.value, edits)
}

const screeningPhases = ['上传成片', '媒体处理', '试映与修改建议']
const screeningPhase = computed(() => {
  if (isRestoringMediaState.value || mediaStateRestoreFailed.value) return -1
  if (!hasCompletedUpload.value) return 0
  if (processingJob.value?.status !== 'COMPLETED') return 1
  return preflightReview.value?.status === 'COMPLETED' && audienceScreeningCompleted.value
    ? screeningPhases.length
    : 2
})
const canOpenFeedback = computed(
  () => screeningPhase.value === screeningPhases.length && canEnterFeedback.value,
)
const needsAudienceCompletion = computed(
  () =>
    !mediaDeleted.value &&
    preflightReview.value?.status === 'COMPLETED' &&
    !audienceScreeningCompleted.value,
)
const uploadBlocksMediaDeletion = computed(() => {
  const status = currentUpload.value?.status
  return status === 'CREATED' || status === 'UPLOADING' || status === 'VERIFYING'
})
const canDeleteMedia = computed(
  () =>
    hasStoredMedia.value &&
    !mediaDeleted.value &&
    !mediaDeleteBusy.value &&
    !uploadBlocksMediaDeletion.value &&
    !isProbing.value &&
    !processingIsActive.value &&
    !preflightIsActive.value,
)
const preflightTranscribeStep = computed(() =>
  preflightReview.value?.steps.find((item) => item.stepType === 'TRANSCRIBE'),
)
const preflightProviderTaskId = computed(
  () => preflightTranscribeStep.value?.providerTaskId ?? null,
)
// 创建时跳过的步骤没有 Provider ID；两者同时成立才能说明 ASR 已执行并确认无人声。
const preflightSkippedNoSpeech = computed(
  () =>
    preflightTranscribeStep.value?.status === 'SKIPPED' && Boolean(preflightProviderTaskId.value),
)
const preflightStepLabel = computed(() => {
  if (preflightReview.value?.status === 'FAILED') return '试映中断'
  if (preflightReview.value?.status === 'CANCELLED') return '试映已取消'
  if (preflightReview.value?.status === 'CANCEL_REQUESTED') return '正在取消试映'
  if (preflightReview.value?.status === 'RETRY_WAIT') return '等待重试'
  if (preflightReview.value?.currentStep === 'TRANSCRIBE') return '正在生成带时间戳字幕'
  if (preflightReview.value?.currentStep === 'BUILD_TIMELINE') return '正在汇总媒体时间轴'
  if (preflightReview.value?.currentStep === 'ANALYZE_VIDEO') return '正在生成发布前体检'
  if (preflightReview.value?.currentStep === 'REVIEW_SEGMENTS') return '正在复核重点片段'
  if (preflightReview.value?.currentStep === 'SCREEN_AUDIENCE') return '正在生成三类观众试映'
  return '正在准备发布前试映'
})

function personaLabel(persona: 'CASUAL' | 'TARGET' | 'CORE_FAN') {
  if (persona === 'CASUAL') return '路人观众'
  if (persona === 'TARGET') return '目标观众'
  return '核心粉丝'
}

function editTaskStatusLabel(status: 'TODO' | 'IN_PROGRESS' | 'COMPLETED' | 'IGNORED') {
  if (status === 'TODO') return '待修改'
  if (status === 'IN_PROGRESS') return '修改中'
  if (status === 'COMPLETED') return '已完成'
  return '暂不处理'
}

function severityLabel(severity: 'BLOCKER' | 'HIGH' | 'MEDIUM' | 'LOW') {
  if (severity === 'BLOCKER') return '阻断'
  if (severity === 'HIGH') return '高优先级'
  if (severity === 'MEDIUM') return '中优先级'
  return '低优先级'
}

async function seekPreview(startMs: number) {
  screeningView.value = 'media'
  await nextTick()
  const video = processingPreviewVideo.value
  if (!video) return
  video.currentTime = Math.max(0, startMs / 1000)
  await video.play().catch(() => undefined)
  video.scrollIntoView({ block: 'center' })
}

watch(completedDraft, (draft) => {
  if (draft) preparingNewVersion.value = false
  if (draft && draft.taskId === taskId.value) currentDraftVideo.value = draft
})

watch([activeVersionId, hasStoredMedia], ([version, stored], [previousVersion]) => {
  if (version !== previousVersion) {
    currentMediaProcessingStatus.value = null
    currentPreflightReviewStatus.value = null
  }
  if (version && stored) void restoreProcessingState()
})

watch(
  [
    taskId,
    activeVersionId,
    () => completedDraft.value?.status,
    () => processingOptions.frameIntervalSeconds,
    () => processingOptions.resolution,
    () => processingOptions.modelPlan,
    () => processingOptions.includeAsr,
  ],
  () => {
    // 配置变化时旧估价不再代表当前任务，先失效再请求，避免用户按旧金额启动新配置。
    processingEstimateGeneration += 1
    processingEstimate.value = null
    processingEstimateFingerprint.value = ''
    processingError.value = ''
    if (canProcessDraft.value) void refreshProcessingEstimate()
  },
)

async function restoreMediaState(currentTaskId: string, generation: number) {
  isRestoringMediaState.value = true
  localError.value = ''
  if (!currentTaskId) {
    mediaStateRestoreFailed.value = false
    isRestoringMediaState.value = false
    return
  }
  try {
    await restoreStoredUpload(currentTaskId)
    await restorePersistedDraft(currentTaskId, generation)
    if (isDisposed || generation !== viewGeneration) return
    mediaStateRestoreFailed.value = false
    scheduleProbeRefreshIfNecessary(generation)
  } catch (error) {
    if (isDisposed || generation !== viewGeneration) return
    mediaStateRestoreFailed.value = true
    localError.value = toMessage(error)
  } finally {
    if (!isDisposed && generation === viewGeneration) isRestoringMediaState.value = false
  }
}

function retryMediaStateRestore() {
  // 重试仍复用当前视图代次，任务切换后旧响应不能覆盖新任务。
  void restoreMediaState(taskId.value, viewGeneration)
}

onMounted(() => {
  void restoreMediaState(taskId.value, viewGeneration)
})

function resetMediaView() {
  viewGeneration += 1
  processingEstimateGeneration += 1
  const generation = viewGeneration
  mediaStateRestoreFailed.value = false
  screeningView.value = 'media'
  preparingNewVersion.value = false
  isProbing.value = false
  clearProbeRefreshTimer()
  clearProcessingRefreshTimer()
  processingEstimate.value = null
  processingEstimateFingerprint.value = ''
  processingJob.value = null
  processingBusy.value = false
  restoringProcessing.value = false
  Object.assign(processingOptions, defaultProcessingOptions)
  preflightReview.value = null
  currentPreflightReviewStatus.value = null
  newPreflightIdempotencyKey.value = ''
  preflightDisclosureConfirmed.value = false
  preflightReviewFocus.value = ''
  preflightBusy.value = false
  preflightError.value = ''
  issueFilter.value = 'ALL'
  void closeReportModal()
  mediaDeleteBusy.value = false
  mediaDeleteError.value = ''
  openEditIgnoreId.value = ''
  Object.keys(issueIgnoreReasons).forEach((key) => delete issueIgnoreReasons[key])
  Object.keys(editIgnoreReasons).forEach((key) => delete editIgnoreReasons[key])
  disconnectPreflightEvents()
  processingBusy.value = false
  currentMediaProcessingStatus.value = null
  processingAssetUrls.value = {}
  processingError.value = ''
  resetForTaskChange()
  selectedFile.value = null
  uploadStarting.value = false
  draggingFile.value = false
  if (fileInput.value) fileInput.value.value = ''
  localError.value = ''
  closeResultModal(false)
  return generation
}

async function restoreSelectedVersion(nextTaskId: string) {
  const generation = resetMediaView()
  await restoreMediaState(nextTaskId, generation)
}

watch(taskId, restoreSelectedVersion)

async function handleVersionSelected(selectedTaskId: string) {
  if (selectedTaskId !== taskId.value) return
  currentDraftVideo.value = null
  await restoreSelectedVersion(selectedTaskId)
}

function prepareNewVersion() {
  try {
    mediaUpload.prepareNewVersion(taskId.value)
    resetMediaView()
    versionName.value = '新版本'
    preparingNewVersion.value = true
    statusMessage.value = '新视频上传完成后才会成为当前版本，原视频和报告会保留。'
  } catch (error) {
    localError.value = toMessage(error)
  }
}

onBeforeUnmount(() => {
  isDisposed = true
  viewGeneration += 1
  processingEstimateGeneration += 1
  clearProbeRefreshTimer()
  clearProcessingRefreshTimer()
  disconnectPreflightEvents()
  resultModalReturnFocus = null
  disposeUpload()
})

function selectFile() {
  fileInput.value?.click()
}

function handleFileChange(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  if (file) chooseUploadFile(file)
  input.value = ''
}

function chooseUploadFile(file: File) {
  if (uploadStarting.value || isUploading.value || mediaDeleted.value) return
  localError.value = ''
  try {
    validateMediaUploadFile(file)
    selectedFile.value = file
  } catch (error) {
    selectedFile.value = null
    localError.value = toMessage(error)
  }
}

function handleUploadDrag(event: DragEvent) {
  if (!event.dataTransfer?.types.includes('Files')) return
  event.preventDefault()
  draggingFile.value = !uploadStarting.value && !isUploading.value && !mediaDeleted.value
  event.dataTransfer.dropEffect = draggingFile.value ? 'copy' : 'none'
}

function handleUploadDrop(event: DragEvent) {
  draggingFile.value = false
  const files = event.dataTransfer?.files
  if (!files?.length) return
  event.preventDefault()
  if (files.length === 1 && files[0]) chooseUploadFile(files[0])
  else if (!uploadStarting.value && !isUploading.value) localError.value = '每个成片版本请选择一个 MP4 文件。'
}

async function beginUpload() {
  if (uploadStarting.value || !canStartUpload.value) return
  uploadStarting.value = true
  localError.value = ''
  const currentTaskId = taskId.value
  const generation = viewGeneration
  try {
    if (currentTaskId && currentUpload.value?.status === 'VERIFYING') {
      const draft = await confirmUploadResult(currentTaskId)
      if (isDisposed || generation !== viewGeneration || currentTaskId !== taskId.value) return
      if (draft) currentDraftVideo.value = draft
      return
    }
    const file = selectedFile.value
    if (!currentTaskId || !file) return
    const durationSeconds = await readVideoDuration(file)
    if (isDisposed || generation !== viewGeneration || currentTaskId !== taskId.value) {
      return
    }
    if (durationSeconds > 7200) {
      localError.value = '视频时长不能超过2小时'
      return
    }
    const draft = await startOrResume(currentTaskId, file, versionName.value)
    if (isDisposed || generation !== viewGeneration || currentTaskId !== taskId.value) return
    if (draft) currentDraftVideo.value = draft
  } catch (error) {
    // composable 已保存详细错误，这里只防止事件处理器产生未处理 Promise。
    if (generation === viewGeneration && !errorMessage.value) localError.value = toMessage(error)
  } finally {
    if (generation === viewGeneration) uploadStarting.value = false
  }
}

async function cancelCurrentUpload() {
  const currentTaskId = taskId.value
  const generation = viewGeneration
  if (!currentTaskId) return
  try {
    await cancelUpload(currentTaskId)
    if (isDisposed || generation !== viewGeneration || currentTaskId !== taskId.value) return
    await refreshCurrentDraftVideo(currentTaskId)
    if (isDisposed || generation !== viewGeneration || currentTaskId !== taskId.value) return
    selectedFile.value = null
    if (fileInput.value) fileInput.value.value = ''
  } catch (error) {
    if (!isDisposed && generation === viewGeneration && currentTaskId === taskId.value) {
      localError.value = toMessage(error)
    }
  }
}

async function deleteCurrentMedia() {
  const currentTaskId = taskId.value
  const versionId = activeVersionId.value
  if (!currentTaskId || !versionId || !canDeleteMedia.value) return
  const confirmed = window.confirm(
    '确定删除这个版本的云端媒体吗？\n\n原片、预览、音频和关键画面会永久删除；试映报告、问题和修改清单会保留。当前版本删除后不能重新上传。',
  )
  if (!confirmed) return

  const generation = viewGeneration
  mediaDeleteBusy.value = true
  mediaDeleteError.value = ''
  try {
    const draft = await deleteDraftVideoMedia(currentTaskId, versionId)
    if (
      isDisposed ||
      generation !== viewGeneration ||
      currentTaskId !== taskId.value ||
      versionId !== activeVersionId.value
    ) {
      return
    }
    completedDraft.value = draft
    currentDraftVideo.value = draft
    processingEstimateGeneration += 1
    processingEstimate.value = null
    processingEstimateFingerprint.value = ''
    processingAssetUrls.value = {}
    if (processingJob.value) {
      processingJob.value = { ...processingJob.value, assets: [] }
    }
    selectedFile.value = null
    if (fileInput.value) fileInput.value.value = ''
    localError.value = ''
    errorMessage.value = ''
    statusMessage.value = '媒体文件已由你主动删除，历史报告仍可查看。'
    closeResultModal(false)
  } catch (error) {
    if (!isDisposed && generation === viewGeneration && currentTaskId === taskId.value) {
      mediaDeleteError.value = toMessage(error)
    }
  } finally {
    if (generation === viewGeneration) mediaDeleteBusy.value = false
  }
}

async function restorePersistedDraft(currentTaskId: string, generation: number) {
  if (currentUpload.value) return
  try {
    const draft = await getCurrentDraftVideo(currentTaskId)
    if (isDisposed || generation !== viewGeneration || currentTaskId !== taskId.value) return
    if (
      draft.status === 'UPLOADED' ||
      draft.status === 'PROBING' ||
      draft.status === 'READY_FOR_REVIEW' ||
      draft.status === 'PROBE_FAILED' ||
      draft.status === 'UPLOAD_FAILED' ||
      draft.status === 'UPLOAD_ABORTED'
    ) {
      completedDraft.value = draft
      currentDraftVideo.value = draft
      if (draft.mediaDeletedAt) {
        statusMessage.value = '媒体文件已由你主动删除，历史报告仍可查看。'
      } else {
        updateProbeStatusMessage(draft.status)
      }
      if (draft.status === 'PROBING') scheduleProbeRefreshIfNecessary(generation)
    }
  } catch (error) {
    if (error instanceof ApiError && error.status === 404) return
    throw error
  }
}

async function probeCurrentDraft() {
  localError.value = ''
  const currentTaskId = taskId.value
  const versionId = activeVersionId.value
  if (!currentTaskId || !versionId) {
    localError.value = '请先完成成片上传'
    return
  }
  const generation = viewGeneration
  isProbing.value = true
  try {
    statusMessage.value = '正在读取视频时长、分辨率和音轨信息'
    const draft = await probeDraftVideo(currentTaskId, versionId)
    if (isDisposed || generation !== viewGeneration) return
    completedDraft.value = draft
    currentDraftVideo.value = draft
    updateProbeStatusMessage(draft.status)
    if (draft.status === 'PROBING') scheduleProbeRefreshIfNecessary(generation)
  } catch (error) {
    if (isDisposed || generation !== viewGeneration) return
    try {
      const draft = await getDraftVideo(currentTaskId, versionId)
      if (isDisposed || generation !== viewGeneration) return
      completedDraft.value = draft
      currentDraftVideo.value = draft
      updateProbeStatusMessage(draft.status)
    } catch {
      // 原始探测错误更有助于用户判断问题，状态回读失败时不覆盖它。
    }
    localError.value = toMessage(error)
  } finally {
    if (generation === viewGeneration) {
      isProbing.value = false
    }
  }
}

async function handleProbeAction() {
  if (completedDraft.value?.status === 'PROBING') {
    await refreshProbeStatus(true)
    return
  }
  await probeCurrentDraft()
}

async function refreshProbeStatus(showError = false) {
  const currentTaskId = taskId.value
  const versionId = activeVersionId.value
  const generation = viewGeneration
  if (!currentTaskId || !versionId) return
  try {
    const draft = await getDraftVideo(currentTaskId, versionId)
    if (isDisposed || generation !== viewGeneration || currentTaskId !== taskId.value || versionId !== activeVersionId.value) return
    completedDraft.value = draft
    currentDraftVideo.value = draft
    updateProbeStatusMessage(draft.status)
    if (draft.status === 'PROBING') scheduleProbeRefreshIfNecessary(generation)
  } catch (error) {
    if (isDisposed || generation !== viewGeneration) return
    if (showError) localError.value = toMessage(error)
    if (!showError) scheduleProbeRefreshIfNecessary(generation, 5000)
  }
}

async function refreshProcessingEstimate() {
  const currentTaskId = taskId.value
  const versionId = activeVersionId.value
  if (!currentTaskId || !versionId || !canProcessDraft.value) return
  const fingerprint = currentProcessingOptionsFingerprint.value
  const generation = ++processingEstimateGeneration
  try {
    const estimate = await estimateMediaProcessing(currentTaskId, versionId, processingOptions)
    if (
      isDisposed ||
      generation !== processingEstimateGeneration ||
      currentTaskId !== taskId.value ||
      versionId !== activeVersionId.value ||
      fingerprint !== currentProcessingOptionsFingerprint.value
    ) {
      return
    }
    processingEstimate.value = estimate
    processingEstimateFingerprint.value = fingerprint
    processingError.value = ''
  } catch (error) {
    if (
      isDisposed ||
      generation !== processingEstimateGeneration ||
      currentTaskId !== taskId.value ||
      versionId !== activeVersionId.value ||
      fingerprint !== currentProcessingOptionsFingerprint.value
    ) {
      return
    }
    processingEstimate.value = null
    processingEstimateFingerprint.value = ''
    processingError.value = toMessage(error)
  }
}

async function restoreProcessingState() {
  const currentTaskId = taskId.value
  const versionId = activeVersionId.value
  if (!currentTaskId || !versionId || !hasStoredMedia.value || restoringProcessing.value) return
  const generation = viewGeneration
  restoringProcessing.value = true
  try {
    const job = await getCurrentMediaProcessingJob(currentTaskId, versionId)
    if (
      isDisposed ||
      generation !== viewGeneration ||
      currentTaskId !== taskId.value ||
      versionId !== activeVersionId.value
    ) {
      return
    }
    if (job.jobId !== processingJob.value?.jobId) {
      preflightReview.value = null
      currentPreflightReviewStatus.value = null
      disconnectPreflightEvents()
    }
    processingJob.value = job
    currentMediaProcessingStatus.value = job.status
    processingOptions.frameIntervalSeconds = job.frameIntervalSeconds as 5 | 10 | 15 | 30
    processingOptions.resolution = job.targetResolution as 'P480' | 'P720' | 'P1080'
    processingOptions.modelPlan = job.modelPlan as 'FLASH' | 'FLASH_PLUS_REVIEW'
    processingOptions.includeAsr = job.includeAsr
    await refreshPreparedDraft(job)
    if (isDisposed || generation !== viewGeneration || versionId !== activeVersionId.value) return
    if (job.status === 'COMPLETED' && hasProbeResult.value) {
      await loadProcessingAssetUrls()
      await restorePreflightState()
    } else scheduleProcessingRefreshIfNecessary()
  } catch (error) {
    if (
      isDisposed ||
      generation !== viewGeneration ||
      currentTaskId !== taskId.value ||
      versionId !== activeVersionId.value
    ) {
      return
    }
    if (error instanceof ApiError && error.status === 404) {
      processingJob.value = null
      currentMediaProcessingStatus.value = null
      return
    }
    processingError.value = toMessage(error)
  } finally {
    if (generation === viewGeneration && versionId === activeVersionId.value) restoringProcessing.value = false
  }
}

async function refreshPreparedDraft(job: NonNullable<typeof processingJob.value>) {
  if (hasProbeResult.value || job.versionId !== activeVersionId.value) return
  if (job.steps.some((step) => step.stepCode === 'PROBE' && ['COMPLETED', 'FAILED'].includes(step.status))) {
    await refreshProbeStatus()
  }
}

async function startMediaProcessing(prepare = false) {
  const currentTaskId = taskId.value
  const versionId = activeVersionId.value
  if (!currentTaskId || !versionId || processingBusy.value ||
      (prepare ? !canPrepareMedia.value : !processingEstimateMatchesOptions.value)) return
  const generation = viewGeneration
  processingBusy.value = true
  processingError.value = ''
  localError.value = ''
  try {
    let job: Awaited<ReturnType<typeof getCurrentMediaProcessingJob>>
    if (processingJob.value?.status === 'FAILED' && processingOptionsMatchJob.value) {
      job = await retryMediaProcessingJob(currentTaskId, versionId, processingJob.value.jobId)
    } else if (prepare) {
      job = await prepareMediaProcessing(currentTaskId, versionId, processingOptions)
    } else {
      job = await createMediaProcessingJob(currentTaskId, versionId, processingOptions)
    }
    if (
      isDisposed ||
      generation !== viewGeneration ||
      currentTaskId !== taskId.value ||
      versionId !== activeVersionId.value
    ) {
      return
    }
    if (job.jobId !== processingJob.value?.jobId) {
      preflightReview.value = null
      currentPreflightReviewStatus.value = null
      disconnectPreflightEvents()
    }
    processingJob.value = job
    currentMediaProcessingStatus.value = processingJob.value.status
    await refreshPreparedDraft(job)
    if (isDisposed || generation !== viewGeneration || versionId !== activeVersionId.value) return
    if (job.status === 'COMPLETED' && hasProbeResult.value) {
      await loadProcessingAssetUrls()
      await restorePreflightState()
    } else scheduleProcessingRefreshIfNecessary()
  } catch (error) {
    if (prepare && generation === viewGeneration && versionId === activeVersionId.value) {
      // 回执中断时先按版本找已登记的工作，再让作者决定是否重试。
      await restoreProcessingState()
      if (processingIsActive.value || processingJob.value?.status === 'COMPLETED') return
    }
    if (
      !isDisposed &&
      generation === viewGeneration &&
      currentTaskId === taskId.value &&
      versionId === activeVersionId.value
    ) {
      processingError.value = toMessage(error)
    }
  } finally {
    if (generation === viewGeneration) processingBusy.value = false
  }
}

async function refreshProcessingJob(showError = false) {
  const currentTaskId = taskId.value
  const versionId = activeVersionId.value
  if (!currentTaskId || !versionId) return
  const generation = viewGeneration
  try {
    const job = await getCurrentMediaProcessingJob(currentTaskId, versionId)
    if (
      isDisposed ||
      generation !== viewGeneration ||
      currentTaskId !== taskId.value ||
      versionId !== activeVersionId.value
    ) {
      return
    }
    processingJob.value = job
    currentMediaProcessingStatus.value = processingJob.value.status
    await refreshPreparedDraft(job)
    if (isDisposed || generation !== viewGeneration || versionId !== activeVersionId.value) return
    if (job.status === 'COMPLETED' && hasProbeResult.value) {
      await loadProcessingAssetUrls()
      await restorePreflightState()
    }
    scheduleProcessingRefreshIfNecessary()
  } catch (error) {
    if (
      isDisposed ||
      generation !== viewGeneration ||
      currentTaskId !== taskId.value ||
      versionId !== activeVersionId.value
    ) {
      return
    }
    if (showError) processingError.value = toMessage(error)
    else scheduleProcessingRefreshIfNecessary(5000)
  }
}

async function loadProcessingAssetUrls() {
  const currentTaskId = taskId.value
  const versionId = activeVersionId.value
  const job = processingJob.value
  if (mediaDeleted.value) {
    processingAssetUrls.value = {}
    return
  }
  if (!currentTaskId || !versionId || !job || job.status !== 'COMPLETED') return
  const generation = viewGeneration
  const assets = [processingPreviewAsset.value, ...processingFrameAssets.value].filter(Boolean)
  const nextUrls: Record<string, string> = {}
  await Promise.all(
    assets.map(async (asset) => {
      if (!asset) return
      try {
        const result = await createMediaProcessingAssetReadUrl(
          currentTaskId,
          versionId,
          asset.assetId,
        )
        nextUrls[asset.assetId] = result.readUrl
      } catch {
        // 单个短签失败不影响其它素材和任务状态，用户可刷新任务重新签发。
      }
    }),
  )
  if (
    isDisposed ||
    generation !== viewGeneration ||
    currentTaskId !== taskId.value ||
    versionId !== activeVersionId.value ||
    job.jobId !== processingJob.value?.jobId
  ) {
    return
  }
  processingAssetUrls.value = nextUrls
}

async function restorePreflightState() {
  const currentTaskId = taskId.value
  const versionId = activeVersionId.value
  if (!currentTaskId || !versionId || processingJob.value?.status !== 'COMPLETED') return
  const generation = viewGeneration
  try {
    const review = await getCurrentPreflightReview(currentTaskId, versionId)
    if (
      isDisposed ||
      generation !== viewGeneration ||
      currentTaskId !== taskId.value ||
      versionId !== activeVersionId.value
    )
      return
    applyPreflightSnapshot(review)
  } catch (error) {
    if (error instanceof ApiError && error.status === 404) {
      preflightReview.value = null
      currentPreflightReviewStatus.value = null
      newPreflightIdempotencyKey.value = `preflight-${versionId}-${processingJob.value?.jobId}-video-analysis`
      disconnectPreflightEvents()
      return
    }
    if (!isDisposed && generation === viewGeneration) preflightError.value = toMessage(error)
  }
}

async function startPreflight() {
  const currentTaskId = taskId.value
  const versionId = activeVersionId.value
  if (!currentTaskId || !versionId || !canStartPreflight.value) return
  if (!preflightDisclosureConfirmed.value) {
    preflightError.value = '请先确认代理视频和音轨会通过短时私有地址提交给 DashScope'
    return
  }
  const generation = viewGeneration
  preflightBusy.value = true
  preflightError.value = ''
  try {
    const baseIdempotencyKey = `preflight-${versionId}-${processingJob.value?.jobId}`
    const idempotencyKey = newPreflightIdempotencyKey.value || baseIdempotencyKey
    const review = await createPreflightReview(currentTaskId, idempotencyKey, {
      versionId,
      confirmedProviderDisclosure: preflightDisclosureConfirmed.value,
      reviewFocus: preflightReviewFocus.value.trim() || undefined,
    })
    if (isDisposed || generation !== viewGeneration || currentTaskId !== taskId.value) return
    applyPreflightSnapshot(review)
  } catch (error) {
    if (!isDisposed && generation === viewGeneration) preflightError.value = toMessage(error)
  } finally {
    if (generation === viewGeneration) preflightBusy.value = false
  }
}

async function refreshPreflightReview() {
  const currentTaskId = taskId.value
  const reviewId = preflightReview.value?.reviewId
  const generation = viewGeneration
  if (!currentTaskId || !reviewId) return
  try {
    const review = await getPreflightReview(currentTaskId, reviewId)
    if (
      isDisposed ||
      generation !== viewGeneration ||
      currentTaskId !== taskId.value ||
      reviewId !== preflightReview.value?.reviewId
    )
      return
    applyPreflightSnapshot(review)
  } catch (error) {
    if (!isDisposed && generation === viewGeneration) {
      preflightError.value = toMessage(error)
      schedulePreflightReconnect()
    }
  }
}

async function cancelCurrentPreflight() {
  const currentTaskId = taskId.value
  const reviewId = preflightReview.value?.reviewId
  if (!currentTaskId || !reviewId || !preflightIsActive.value) return
  preflightBusy.value = true
  preflightError.value = ''
  try {
    applyPreflightSnapshot(await cancelPreflightReview(currentTaskId, reviewId))
  } catch (error) {
    preflightError.value = toMessage(error)
  } finally {
    preflightBusy.value = false
  }
}

async function retryCurrentPreflight() {
  const currentTaskId = taskId.value
  const reviewId = preflightReview.value?.reviewId
  if (
    mediaDeleted.value ||
    !currentTaskId ||
    !reviewId ||
    preflightReview.value?.status !== 'FAILED'
  ) {
    return
  }
  preflightBusy.value = true
  preflightError.value = ''
  try {
    applyPreflightSnapshot(await retryPreflightReview(currentTaskId, reviewId))
  } catch (error) {
    preflightError.value = toMessage(error)
  } finally {
    preflightBusy.value = false
  }
}

async function completeAudienceScreening() {
  const currentTaskId = taskId.value
  const reviewId = preflightReview.value?.reviewId
  if (!currentTaskId || !reviewId || !needsAudienceCompletion.value) return
  preflightBusy.value = true
  preflightError.value = ''
  try {
    applyPreflightSnapshot(await completePreflightScreening(currentTaskId, reviewId))
  } catch (error) {
    preflightError.value = toMessage(error)
  } finally {
    preflightBusy.value = false
  }
}

function openIssueDetail(issue: ScreeningIssue) {
  processingPreviewVideo.value?.pause()
  originalPreviewVideo.value?.pause()
  const visibleIds = visibleIssues.value.map((item) => item.issueId)
  issueNavigation.value = visibleIds.includes(issue.issueId) ? visibleIds : [issue.issueId]
  activeIssueId.value = issue.issueId
  openIssueIgnoreId.value = ''
  preflightError.value = ''
  reportModal.value = 'issue'
}

async function navigateIssue(offset: number) {
  const nextIssueId = issueNavigation.value[activeIssuePosition.value + offset]
  if (!nextIssueId || preflightBusy.value) return
  activeIssueId.value = nextIssueId
  openIssueIgnoreId.value = ''
  preflightError.value = ''
  await nextTick()
  reportModalBody.value?.scrollTo({ top: 0 })
  reportModalTitle.value?.focus({ preventScroll: true })
}

async function toggleIssueIgnore(issueId: string) {
  openIssueIgnoreId.value = openIssueIgnoreId.value === issueId ? '' : issueId
  await nextTick()
  if (openIssueIgnoreId.value) issueIgnoreInput.value?.focus()
  else reportModalTitle.value?.focus({ preventScroll: true })
}

function previewEditTask(edit: PreflightReview['editTasks'][number]) {
  const issue = preflightIssues.value.find((item) => item.issueId === edit.issueId)
  if (issue) openIssueDetail(issue)
  else void seekPreview(edit.startMs)
}

async function readReportClipUrl() {
  const task = taskId.value
  const version = activeVersionId.value
  const generation = viewGeneration
  const preview = processingPreviewAsset.value
  if (!task || !version || mediaDeleted.value) return ''
  if (preview) {
    try {
      const result = await createMediaProcessingAssetReadUrl(task, version, preview.assetId)
      return generation === viewGeneration && !isDisposed ? result.readUrl : ''
    } catch {
      // 预览地址暂不可用时，可以用同一版本的原片核对时间点。
    }
  }
  if (generation !== viewGeneration || isDisposed) return ''
  const result = await readDraftVideoPreview(task, version)
  return generation === viewGeneration && !isDisposed ? result.url : ''
}

async function closeReportModal() {
  const closingIssueDialog = reportModal.value === 'issue' ? reportDialogRef.value : null
  reportModal.value = null
  openIssueIgnoreId.value = ''
  if (!closingIssueDialog) return
  await nextTick()
  // 在「待确认」里处理问题后，原来打开弹窗的行已经移出了列表。
  if (!reportModalOpen.value &&
      (document.activeElement === document.body || closingIssueDialog.contains(document.activeElement))) {
    issueFilterGroup.value?.querySelector<HTMLButtonElement>('[aria-pressed="true"]')?.focus({ preventScroll: true })
  }
}

const { dialogRef: reportDialogRef, handleDialogKeydown: handleReportDialogKeydown } =
  useModalDialog(reportModalOpen, closeReportModal)

// 采纳 / 忽略后后端会回一份新快照，问题可能不再存在；弹窗要跟着关，不能停在空详情上。
watch(activeIssue, (issue) => {
  if (reportModal.value === 'issue' && !issue) closeReportModal()
})

async function saveIssueDisposition(issueId: string, disposition: 'ACCEPTED' | 'IGNORED') {
  const currentTaskId = taskId.value
  const reviewId = preflightReview.value?.reviewId
  const generation = viewGeneration
  if (!currentTaskId || !reviewId || preflightBusy.value || !audienceScreeningCompleted.value) return
  const reason = disposition === 'IGNORED' ? issueIgnoreReasons[issueId]?.trim() : undefined
  if (disposition === 'IGNORED' && !reason) {
    preflightError.value = '请简单写明为什么这条不适用于当前成片'
    return
  }
  // 按钮在保存时会禁用，先把焦点留在弹窗里。
  reportModalTitle.value?.focus({ preventScroll: true })
  preflightBusy.value = true
  preflightError.value = ''
  try {
    const review = await updatePreflightIssue(currentTaskId, issueId, { disposition, reason })
    if (isDisposed || generation !== viewGeneration || preflightReview.value?.reviewId !== reviewId) return
    applyPreflightSnapshot(review)
    if (activeIssueId.value === issueId) openIssueIgnoreId.value = ''
  } catch (error) {
    if (!isDisposed && generation === viewGeneration) preflightError.value = toMessage(error)
  } finally {
    if (generation === viewGeneration) preflightBusy.value = false
  }
}

async function changeEditTaskStatus(
  editTaskId: string,
  status: 'TODO' | 'IN_PROGRESS' | 'COMPLETED' | 'IGNORED',
) {
  const currentTaskId = taskId.value
  if (!currentTaskId || preflightBusy.value) return
  const note = status === 'IGNORED' ? editIgnoreReasons[editTaskId]?.trim() : undefined
  if (status === 'IGNORED' && !note) {
    preflightError.value = '请简单写明为什么暂不处理这项修改'
    return
  }
  preflightBusy.value = true
  preflightError.value = ''
  try {
    const updated = await updatePreflightEditTask(currentTaskId, editTaskId, { status, note })
    if (preflightReview.value) {
      preflightReview.value = {
        ...preflightReview.value,
        editTasks: preflightReview.value.editTasks.map((item) =>
          item.editTaskId === editTaskId ? updated : item,
        ),
      }
    }
    openEditIgnoreId.value = ''
  } catch (error) {
    preflightError.value = toMessage(error)
  } finally {
    preflightBusy.value = false
  }
}

function applyPreflightSnapshot(review: Awaited<ReturnType<typeof getPreflightReview>>) {
  const firstSnapshot = review.reviewId !== preflightReview.value?.reviewId
  if (review.status === 'COMPLETED' && (firstSnapshot || preflightReview.value?.status !== 'COMPLETED')) {
    issueFilter.value = review.issues.some((issue) => issue.userDisposition === 'PENDING') ? 'PENDING' : 'ALL'
    if (firstSnapshot) screeningView.value = 'review'
  }
  preflightReview.value = review
  currentPreflightReviewStatus.value = review.status
  newPreflightIdempotencyKey.value = ''
  preflightError.value = ''
  if (preflightIsActive.value) connectPreflightEvents()
  else disconnectPreflightEvents()
}

function prepareNewPreflight() {
  if (mediaDeleted.value) return
  preflightReview.value = null
  currentPreflightReviewStatus.value = null
  preflightDisclosureConfirmed.value = false
  preflightError.value = ''
  openIssueIgnoreId.value = ''
  openEditIgnoreId.value = ''
  newPreflightIdempotencyKey.value = `preflight-${activeVersionId.value}-${processingJob.value?.jobId}-${Date.now()}`
}

function connectPreflightEvents() {
  const currentTaskId = taskId.value
  const review = preflightReview.value
  if (!currentTaskId || !review || !preflightIsActive.value || preflightEventSource) return
  clearPreflightReconnectTimer()
  const baseUrl = API_BASE_URL
  const url = `${baseUrl}/creator/tasks/${encodeURIComponent(currentTaskId)}/preflight-jobs/${encodeURIComponent(review.reviewId)}/events?afterSequence=${review.eventSequence}`
  const source = new EventSource(url, { withCredentials: true })
  preflightEventSource = source
  const refresh = () => void refreshPreflightReview()
  for (const eventName of [
    'snapshot',
    'review_status',
    'step_started',
    'step_progress',
    'step_completed',
    'step_failed',
    'review_completed',
    'review_cancelled',
  ])
    source.addEventListener(eventName, refresh)
  source.onerror = () => {
    disconnectPreflightEvents(false)
    schedulePreflightReconnect()
  }
}

function schedulePreflightReconnect() {
  clearPreflightReconnectTimer()
  if (!preflightIsActive.value || isDisposed) return
  preflightReconnectTimer = setTimeout(async () => {
    preflightReconnectTimer = null
    await refreshPreflightReview()
    if (preflightIsActive.value) connectPreflightEvents()
  }, 2500)
}

function disconnectPreflightEvents(clearReconnect = true) {
  preflightEventSource?.close()
  preflightEventSource = null
  if (clearReconnect) clearPreflightReconnectTimer()
}

function clearPreflightReconnectTimer() {
  if (preflightReconnectTimer) clearTimeout(preflightReconnectTimer)
  preflightReconnectTimer = null
}

function scheduleProcessingRefreshIfNecessary(delay = 2000) {
  clearProcessingRefreshTimer()
  const awaitingProbedMedia = !hasProbeResult.value && processingJob.value?.status === 'COMPLETED'
  if (!processingIsActive.value && !awaitingProbedMedia) return
  processingRefreshTimer = setTimeout(() => void refreshProcessingJob(), delay)
}

function clearProcessingRefreshTimer() {
  if (processingRefreshTimer) clearTimeout(processingRefreshTimer)
  processingRefreshTimer = null
}

function scheduleProbeRefreshIfNecessary(generation: number, delay = 2000) {
  clearProbeRefreshTimer()
  if (completedDraft.value?.status !== 'PROBING' || processingIsActive.value || isDisposed || generation !== viewGeneration)
    return
  probeRefreshTimer = setTimeout(() => void refreshProbeStatus(), delay)
}

function clearProbeRefreshTimer() {
  if (probeRefreshTimer) clearTimeout(probeRefreshTimer)
  probeRefreshTimer = null
}

function formatCost(value: number | null | undefined) {
  return `$${Number(value || 0).toFixed(4)}`
}

function updateProbeStatusMessage(status: string) {
  if (status === 'READY_FOR_REVIEW') {
    statusMessage.value = '成片已完成媒体探测'
  } else if (status === 'PROBING') {
    statusMessage.value = '成片正在进行媒体探测，页面会自动刷新结果'
  } else if (status === 'PROBE_FAILED') {
    statusMessage.value = '上一次媒体探测失败，可以重试检测或重新上传成片'
  } else if (status === 'UPLOADED') {
    statusMessage.value = '成片已经上传完成，等待媒体探测'
  } else if (status === 'UPLOAD_FAILED') {
    statusMessage.value = '上一次上传未能完成，请重新选择文件创建新的上传尝试'
  } else if (status === 'UPLOAD_ABORTED') {
    statusMessage.value = '上一次上传已经取消，请重新选择文件创建新的上传尝试'
  }
}

function openStoredResult() {
  void openResultModal(completedDraft.value?.status === 'READY_FOR_REVIEW' ? 'probe' : 'upload')
}

async function openResultModal(kind: 'upload' | 'probe') {
  // 保存触发按钮，关闭后把键盘焦点送回原处，避免弹窗打断操作路径。
  resultModalReturnFocus =
    document.activeElement instanceof HTMLElement ? document.activeElement : null
  resultModalKind.value = kind
  await nextTick()
  resultDialog.value?.focus()
}

function closeResultModal(restoreFocus = true) {
  const returnFocus = resultModalReturnFocus
  resultModalKind.value = null
  if (restoreFocus) {
    void nextTick(() => returnFocus?.focus())
  }
  resultModalReturnFocus = null
}

function handleResultModalBackdropPointerDown(event: PointerEvent) {
  isResultModalBackdropPointerDown = event.target === event.currentTarget
}

function handleResultModalBackdropClick(event: MouseEvent) {
  if (isResultModalBackdropPointerDown && event.target === event.currentTarget) {
    closeResultModal()
  }
  isResultModalBackdropPointerDown = false
}

async function probeFromResultModal() {
  closeResultModal(false)
  await handleProbeAction()
}

async function prepareFromResultModal() {
  closeResultModal()
  await startMediaProcessing(true)
}

function formatBytes(bytes: number) {
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / 1024 / 1024).toFixed(1)} MB`
  return `${(bytes / 1024 / 1024 / 1024).toFixed(2)} GB`
}

function formatDuration(durationMs: number) {
  const totalSeconds = Math.round(durationMs / 1000)
  const minutes = Math.floor(totalSeconds / 60)
  const seconds = totalSeconds % 60
  return `${minutes}:${String(seconds).padStart(2, '0')}`
}

function readVideoDuration(file: File): Promise<number> {
  return new Promise((resolve, reject) => {
    const video = document.createElement('video')
    const objectUrl = URL.createObjectURL(file)
    video.preload = 'metadata'
    video.onloadedmetadata = () => {
      URL.revokeObjectURL(objectUrl)
      resolve(Number.isFinite(video.duration) ? video.duration : 0)
    }
    video.onerror = () => {
      URL.revokeObjectURL(objectUrl)
      reject(new Error('浏览器无法读取该 MP4 的时长，请确认文件没有损坏'))
    }
    video.src = objectUrl
  })
}

function toMessage(error: unknown) {
  return errorText(error, '媒体操作失败')
}
</script>

<template>
  <section class="preflight-studio">
    <header class="studio-screening-header">
      <div>
        <h3>成片试映</h3>
        <p>查看准备发布的视频和按时间点整理的修改建议。</p>
      </div>
      <details class="studio-version-picker">
        <summary>视频版本</summary>
        <div>
          <VideoVersionHistory
            :task-id="taskId"
            :active-version-id="activeVersionId"
            :busy="
              isRestoringMediaState ||
              isUploading ||
              isProbing ||
              processingIsActive ||
              preflightIsActive ||
              mediaDeleteBusy
            "
            @selected="handleVersionSelected"
            @upload-new="prepareNewVersion"
          />
        </div>
      </details>
      <button
        v-if="sourceDraftId"
        type="button"
        class="preflight-secondary screening-feedback"
        :disabled="isUploading || uploadStarting || isProbing"
        @click="emit('continueDrafts', sourceDraftId)"
      >
        <Pencil :size="15" aria-hidden="true" />继续修改初稿
      </button>
      <button v-if="canOpenFeedback" type="button" class="preflight-secondary screening-feedback" @click="emit('continueFeedback')">
        发布后绑定 BV<ChevronRight :size="15" aria-hidden="true" />
      </button>
    </header>

    <button
      v-if="preparingNewVersion"
      type="button"
      :disabled="isUploading || uploadBlocksMediaDeletion"
      @click="handleVersionSelected(taskId)"
    >
      返回当前版本
    </button>

    <ol class="preflight-route" aria-label="成片试映进度">
      <li
        v-for="(phase, index) in screeningPhases"
        :key="phase"
        :class="{ 'is-done': index < screeningPhase }"
        :aria-current="index === screeningPhase ? 'step' : undefined"
      >
        <span class="preflight-phase-mark" aria-hidden="true">
          <Check v-if="index < screeningPhase" :size="14" />
          <template v-else>{{ index + 1 }}</template>
        </span>
        {{ index === 0 && sourceDraftId ? '使用初稿' : phase }}<span v-if="index < screeningPhase" class="sr-only">，已完成</span>
      </li>
    </ol>

    <nav class="studio-workspace-switch" aria-label="试映工作面">
      <button
        type="button"
        :aria-pressed="screeningView === 'media'"
        @click="screeningView = 'media'"
      >
        成片与处理</button
      ><button
        type="button"
        :aria-pressed="screeningView === 'review'"
        @click="screeningView = 'review'"
      >
        {{ preflightReview?.status === 'COMPLETED' ? '试映报告' : '试映与修改清单' }}
      </button>
    </nav>
    <div class="studio-screening-workspace" :class="{ 'show-review': screeningView === 'review' }">
      <div class="studio-screening-media">
        <section v-if="showUploadWorkbench" class="preflight-file-card">
          <div class="preflight-card-head">
            <div>
              <h4>选择成片</h4>
              <p>MP4 格式，最长 2 小时，最大 1.5 GB。</p>
            </div>
          </div>

          <label class="preflight-version-field">
            <span>版本名称</span>
            <input
              v-model="versionName"
              type="text"
              maxlength="128"
              :disabled="uploadStarting || isUploading || mediaDeleted"
            />
          </label>

          <button
            type="button"
            class="preflight-dropzone"
            :class="{ 'is-dragging': draggingFile }"
            :disabled="uploadStarting || isUploading || mediaDeleted"
            @dragover="handleUploadDrag"
            @dragleave="draggingFile = false"
            @drop="handleUploadDrop"
            @click="selectFile"
          >
            <Upload :size="25" :stroke-width="1.6" aria-hidden="true" />
            <strong>{{
              draggingFile ? '松开后选择成片' : selectedFile ? '更换 MP4 文件' : '选择 MP4 文件'
            }}</strong>
            <small>{{ selectedFile ? fileSummary : '也可以把文件拖到这里' }}</small>
          </button>
          <input
            ref="fileInput"
            class="preflight-hidden-input"
            type="file"
            accept="video/mp4,.mp4"
            @change="handleFileChange"
          />

          <p
            v-if="currentUpload && !selectedFile && currentUpload.status !== 'COMPLETED'"
            class="preflight-resume-note"
          >
            已恢复服务器端分片记录。浏览器不会保存你的本地文件，请重新选择同一个文件继续。
          </p>
        </section>
        <section
          v-if="showUploadWorkbench && (selectedFile || currentUpload)"
          class="preflight-meter-card"
        >
          <div class="preflight-meter-head">
            <div>
              <h4>分片传输</h4>
              <p>支持暂停与继续</p>
            </div>
            <strong>{{ mediaDeleted ? '已删除' : `${progressPercent.toFixed(1)}%` }}</strong>
          </div>

          <div class="preflight-progress-track" aria-label="上传进度">
            <span :style="{ width: mediaDeleted ? '0%' : `${progressPercent}%` }"></span>
          </div>
          <div class="preflight-meter-meta">
            <span>{{ mediaDeleted ? '分片记录已关闭' : `分片 ${completedPartRatio}` }}</span>
            <span>{{
              mediaDeleted
                ? '云端文件已移除'
                : currentUpload
                  ? formatBytes(currentUpload.expectedSize)
                  : '等待文件'
            }}</span>
          </div>

          <p class="preflight-status-copy">
            {{ statusMessage || '上传中断后，重新选择同一个文件可继续。' }}
          </p>

          <div class="preflight-actions">
            <button
              v-if="!mediaDeleted && !isUploading"
              type="button"
              class="preflight-primary"
              :disabled="uploadStarting || !canStartUpload"
              @click="beginUpload"
            >
              {{ uploadStarting ? '正在检查文件…' : uploadActionLabel }}
            </button>
            <button
              v-else-if="currentUpload?.status !== 'VERIFYING'"
              type="button"
              class="preflight-secondary"
              @click="pauseUpload"
            >
              暂停
            </button>
            <button v-else type="button" class="preflight-secondary" disabled>确认中...</button>
            <button
              v-if="currentUpload && currentUpload.status !== 'COMPLETED'"
              type="button"
              class="preflight-ghost"
              :disabled="uploadStarting || isUploading || currentUpload.status === 'VERIFYING'"
              @click="cancelCurrentUpload"
            >
              取消上传
            </button>
          </div>
        </section>

        <section
          v-if="processingPreviewAsset && processingPreviewUrl && !preparingNewVersion"
          class="preflight-preview-result"
          aria-label="试映预览"
        >
          <div class="preflight-processing-status-head">
            <strong>预览成片</strong>
            <button v-if="canStartPreflight" type="button" class="preflight-primary" @click="openReviewOptions">
              查看试映设置
            </button>
          </div>
          <video
            ref="processingPreviewVideo"
            controls
            playsinline
            preload="metadata"
            :src="processingPreviewUrl"
            :poster="processingPreviewPoster"
          ></video>
        </section>

        <section
          v-if="resultPanelStatus !== 'idle'"
          class="preflight-result-dock"
          :class="`is-${resultPanelStatus}`"
          aria-label="当前成片状态"
          aria-live="polite"
        >
          <span class="preflight-result-icon" aria-hidden="true">
            <CircleAlert v-if="resultPanelStatus === 'error'" :size="20" :stroke-width="1.8" />
            <CircleCheck
              v-else-if="resultPanelStatus === 'success'"
              :size="20"
              :stroke-width="1.8"
            />
            <LoaderCircle
              v-else-if="resultPanelStatus === 'working'"
              :size="20"
              :stroke-width="1.8"
            />
            <Minus v-else :size="20" :stroke-width="1.8" />
          </span>
          <div class="preflight-result-copy">
            <small v-if="completedDraft">
              {{ completedDraft.versionName }} · {{ completedDraft.originalFileName }}
            </small>
            <small v-else>当前成片状态</small>
            <strong>{{ resultPanelTitle }}</strong>
            <p v-if="resultPanelDescription" :role="resultPanelStatus === 'error' ? 'alert' : undefined">
              {{ resultPanelDescription }}
            </p>
          </div>
          <div class="preflight-result-actions">
            <button
              v-if="mediaStateRestoreFailed"
              type="button"
              class="preflight-secondary"
              :disabled="isRestoringMediaState"
              @click="retryMediaStateRestore"
            >
              <LoaderCircle
                v-if="isRestoringMediaState"
                :size="15"
                :stroke-width="1.8"
                aria-hidden="true"
              />
              {{ isRestoringMediaState ? '重新读取中...' : '重新读取' }}
            </button>
            <button
              v-if="hasCompletedUpload"
              type="button"
              class="preflight-ghost-action"
              @click="openStoredResult"
            >
              查看详情
            </button>
            <button
              v-if="showPrepareAction"
              type="button"
              class="preflight-primary"
              :disabled="!canPrepareMedia"
              @click="startMediaProcessing(true)"
            >
              {{ processingBusy ? '正在提交…' : processingJob?.status === 'FAILED' ? '重试准备' : '准备试映' }}
            </button>
            <button v-else-if="canStartPreflight && !processingPreviewUrl" type="button" class="preflight-primary" @click="openReviewOptions">
              查看试映设置
            </button>
            <button
              v-if="completedDraft?.status === 'PROBE_FAILED' && !processingBusy && !processingIsActive"
              type="button"
              class="preflight-ghost-action"
              @click="prepareNewVersion(taskId)"
            >上传其他成片</button>
            <button
              v-if="hasStoredMedia && !mediaDeleted"
              type="button"
              class="preflight-danger-action creator-danger-action"
              :disabled="!canDeleteMedia"
              :title="canDeleteMedia ? '删除云端媒体' : '请等待当前媒体操作完成后再删除'"
              @click="deleteCurrentMedia"
            >
              <LoaderCircle
                v-if="mediaDeleteBusy"
                :size="15"
                :stroke-width="1.8"
                aria-hidden="true"
              />
              <Trash2 v-else :size="15" :stroke-width="1.8" aria-hidden="true" />
              {{ mediaDeleteBusy ? '删除中...' : '删除媒体' }}
            </button>
          </div>
        </section>
        <section v-if="showOriginalPreview" class="screening-original" aria-labelledby="screening-original-title">
          <h4 id="screening-original-title">试映原片</h4>
          <video
            v-if="originalPreviewUrl"
            ref="originalPreviewVideo"
            :key="originalPreviewUrl"
            :src="originalPreviewUrl"
            controls
            playsinline
            preload="metadata"
            aria-label="当前试映原片"
            @error="handleOriginalPreviewError"
          />
          <p v-else-if="originalPreviewLoading" role="status">正在加载原片…</p>
          <div v-else-if="originalPreviewError" class="screening-original-error">
            <p role="status">{{ originalPreviewError }}</p>
            <button type="button" class="preflight-secondary" @click="loadOriginalPreview">重新加载预览</button>
          </div>
        </section>
        <section v-if="canProcessDraft" class="preflight-processing-panel">
          <div class="preflight-processing-head">
            <div>
              <h4>关键画面与处理明细</h4>
            </div>
          </div>

          <details class="preflight-options">
            <summary>
              处理设置
              <span
                >每 {{ processingOptions.frameIntervalSeconds }} 秒抽帧，{{
                  processingOptions.includeAsr ? '识别人声' : '仅分析画面'
                }}</span
              >
            </summary>
            <div class="preflight-processing-options">
              <label>
                <span>抽帧间隔</span>
                <select
                  v-model="processingOptions.frameIntervalSeconds"
                  :disabled="processingIsActive || processingBusy"
                >
                  <option :value="5">每 5 秒</option>
                  <option :value="10">每 10 秒</option>
                  <option :value="15">每 15 秒</option>
                  <option :value="30">每 30 秒</option>
                </select>
              </label>
              <label>
                <span>分析清晰度</span>
                <select
                  v-model="processingOptions.resolution"
                  :disabled="processingIsActive || processingBusy"
                >
                  <option value="P480">480p · 低成本</option>
                  <option value="P720">720p · 平衡</option>
                  <option value="P1080">1080p · 高细节</option>
                </select>
              </label>
              <label>
                <span>试映方式</span>
                <select
                  v-model="processingOptions.modelPlan"
                  :disabled="processingIsActive || processingBusy"
                >
                  <option value="FLASH">Plus · 基础观察</option>
                  <option value="FLASH_PLUS_REVIEW">Plus · 全片观察与抽样复核</option>
                </select>
              </label>
              <label class="preflight-check-option">
                <input
                  v-model="processingOptions.includeAsr"
                  type="checkbox"
                  :disabled="processingIsActive || processingBusy"
                />
                <span>正式试映时识别人声并生成字幕</span>
              </label>
            </div>
            <div v-if="processingEstimateMatchesOptions && processingEstimate" class="preflight-cost-strip">
              <div>
                <span>预计图片</span><strong>{{ processingEstimate.estimatedFrameCount }} 张</strong>
              </div>
              <div>
                <span>视觉 Token</span><strong>{{ processingEstimate.estimatedVisualInputTokens.toLocaleString() }}</strong>
              </div>
              <div>
                <span>ASR 时长</span><strong>{{ processingEstimate.estimatedAsrSeconds }} 秒</strong>
              </div>
              <div>
                <span>试映估算</span><strong>{{ formatCost(processingEstimate.estimatedTotalCostUsd) }}</strong>
              </div>
            </div>
            <p v-if="processingEstimateMatchesOptions && processingEstimate" class="preflight-cost-note">
              {{ processingEstimate.notice }}
            </p>
          </details>
          <p v-if="processingError" class="preflight-processing-error" role="alert">
            {{ processingError }}
          </p>

          <div v-if="processingJob" class="preflight-processing-status">
            <div class="preflight-processing-status-head">
              <strong>{{
                processingJob.status === 'COMPLETED'
                  ? '预览已生成'
                  : processingJob.status === 'FAILED'
                    ? '预处理失败'
                    : processingStepLabel
              }}</strong>
              <span>{{ processingJob.progressPercent }}%</span>
            </div>
            <div class="preflight-progress-track">
              <span :style="{ width: processingJob.progressPercent + `%` }"></span>
            </div>
            <p v-if="processingJob.failureMessage" class="preflight-processing-error">
              {{ processingJob.failureMessage }}
            </p>
          </div>

          <dl v-if="processingSignalFacts.length" class="preflight-signal-strip">
            <div v-for="fact in processingSignalFacts" :key="fact[0]">
              <dt>{{ fact[0] }}</dt>
              <dd>{{ fact[1] }}</dd>
            </div>
          </dl>

          <div class="preflight-actions">
            <button
              v-if="canStartProcessing"
              type="button"
              class="preflight-primary"
              :disabled="!processingEstimateMatchesOptions || processingBusy"
              @click="startMediaProcessing(false)"
            >
              使用新设置重新生成
            </button>
          </div>

          <div
            v-if="processingFrameAssets.length"
            class="preflight-frame-grid"
            role="region"
            aria-label="视频关键画面，可横向滚动"
            tabindex="0"
          >
            <figure v-for="asset in processingFrameAssets" :key="asset.assetId">
              <img
                v-if="processingAssetUrls[asset.assetId]"
                :src="processingAssetUrls[asset.assetId]"
                :alt="`视频 ${formatDuration(asset.timestampMs || 0)} 的关键画面`"
                loading="lazy"
              />
              <figcaption>{{ formatDuration(asset.timestampMs || 0) }}</figcaption>
            </figure>
          </div>
        </section>
      </div>
      <aside class="studio-screening-review" aria-label="试映结果与修改清单">
        <section v-if="processingJob?.status === 'COMPLETED'" id="screening-review-options"
          ref="reviewOptions" class="preflight-review-panel" tabindex="-1">
          <div v-if="preflightReview?.status !== 'COMPLETED'" class="preflight-processing-head">
            <div>
              <h4>完成发布前试映</h4>
              <p>
                页面关闭后任务仍会继续；系统会检查成片、按所选模型档位复核重点，再给出三类观众反馈。
              </p>
            </div>
          </div>

          <template v-if="!preflightReview && !mediaDeleted">
            <p class="preflight-cost-note">预计试映费用 {{ formatCost(processingJob.estimatedTotalCostUsd) }}</p>
            <label class="preflight-focus-field">
              <span>后续试映重点（可选）</span>
              <textarea
                v-model="preflightReviewFocus"
                maxlength="1000"
                rows="3"
                placeholder="例如：重点检查项目演示是否能让非技术观众看懂"
                :disabled="preflightBusy"
              ></textarea>
            </label>
            <label class="preflight-provider-consent">
              <input
                v-model="preflightDisclosureConfirmed"
                type="checkbox"
                :disabled="preflightBusy"
              />
              <span>我确认试映所需的预览{{ completedDraft?.hasAudio && processingJob.includeAsr ? '和音轨' : '' }}会通过短时私有地址提交给 DashScope。</span>
            </label>
            <div class="preflight-actions">
              <button
                type="button"
                class="preflight-primary"
                :disabled="!canStartPreflight || !preflightDisclosureConfirmed || preflightBusy"
                @click="startPreflight"
              >
                {{ preflightBusy ? '正在创建任务' : '开始发布前试映' }}
              </button>
            </div>
          </template>

          <p v-else-if="!preflightReview" class="preflight-deleted-note">
            媒体文件已删除，不能开始新的试映；已有的处理记录仍保留。
          </p>

          <template v-else>
            <div v-if="preflightReview.status !== 'COMPLETED'" class="preflight-processing-status" aria-live="polite">
              <div class="preflight-processing-status-head">
                <strong>{{ preflightStepLabel }}</strong>
                <span>{{ preflightReview.progressPercent }}%</span>
              </div>
              <div class="preflight-progress-track">
                <span :style="{ width: preflightReview.progressPercent + `%` }"></span>
              </div>
              <p class="preflight-cost-note">
                媒体检测事实、模型观察与三类观众假设分别解读；AI
                观众不是真实反馈。报告只对应这个视频版本，发布文案变更后请另行核对。
              </p>
              <p v-if="preflightReview.executiveSummary" class="preflight-cost-note">
                {{ preflightReview.executiveSummary }}
              </p>
              <p v-if="preflightReview.errorMessage" class="preflight-processing-error">
                {{ preflightReview.errorMessage }}
              </p>
              <p v-if="preflightSkippedNoSpeech" class="preflight-cost-note">
                未检测到人声，已跳过字幕。当前试映不评鉴音乐与背景音内容。
              </p>
            </div>

            <div v-if="preflightReview.status !== 'COMPLETED'" class="preflight-actions">
              <button
                v-if="preflightIsActive"
                type="button"
                class="preflight-ghost"
                :disabled="preflightBusy || preflightReview.status === 'CANCEL_REQUESTED'"
                @click="cancelCurrentPreflight"
              >
                {{ preflightReview.status === 'CANCEL_REQUESTED' ? '正在取消' : '取消任务' }}
              </button>
              <button
                v-if="
                  !mediaDeleted &&
                  preflightReview.status === 'FAILED' &&
                  preflightReview.errorCode !== 'ASR_SUBMISSION_AMBIGUOUS'
                "
                type="button"
                class="preflight-primary"
                :disabled="preflightBusy"
                @click="retryCurrentPreflight"
              >
                人工重试
              </button>
              <button
                v-if="!mediaDeleted && preflightReview.status === 'CANCELLED'"
                type="button"
                class="preflight-primary"
                :disabled="preflightBusy"
                @click="prepareNewPreflight"
              >
                重新开始试映
              </button>
            </div>

            <section
              v-if="preflightReview.status === 'COMPLETED'"
              class="preflight-report"
              aria-labelledby="screening-report-title"
            >
              <header class="preflight-report-head">
                <div class="preflight-report-heading">
                  <div>
                    <h4 id="screening-report-title">试映报告</h4>
                    <p>
                      {{ completedDraft?.versionName || '当前成片' }}
                      <template v-if="!audienceScreeningCompleted"> · 基础体检</template>
                    </p>
                  </div>
                  <button
                    v-if="audienceScreeningCompleted && sourceDraftId && pendingScreeningEdits.length"
                    type="button"
                    class="preflight-compact-primary preflight-edit-handoff"
                    :disabled="preflightBusy"
                    @click="bringScreeningEdits"
                  >
                    带入 {{ pendingScreeningEdits.length }} 项修改
                    <ChevronRight :size="15" aria-hidden="true" />
                  </button>
                </div>
                <p v-if="preflightReview.executiveSummary" class="preflight-executive-summary">
                  {{ preflightReview.executiveSummary }}
                </p>
              </header>

              <div v-if="needsAudienceCompletion" class="preflight-completion-card">
                <div>
                  <strong>补全后可确认问题</strong>
                  <p>沿用已完成的字幕和全片粗审，继续复核重点片段并生成模拟观众反馈。</p>
                </div>
                <button
                  type="button"
                  class="preflight-primary"
                  :disabled="preflightBusy"
                  @click="completeAudienceScreening"
                >
                  {{ preflightBusy ? '正在补全' : '补全观众试映' }}
                </button>
              </div>

              <section class="preflight-issue-section" aria-labelledby="screening-issues-title">
                <h5 id="screening-issues-title">问题确认</h5>
                <div
                  v-if="preflightIssues.length"
                  ref="issueFilterGroup"
                  class="preflight-issue-filters"
                  role="group"
                  aria-label="按问题状态筛选"
                >
                  <button
                    v-for="filter in issueFilters"
                    :key="filter.value"
                    type="button"
                    :aria-pressed="issueFilter === filter.value"
                    @click="issueFilter = filter.value"
                  >
                    {{ filter.label }} <span>{{ issueCounts[filter.value] }}</span>
                  </button>
                </div>
                <div
                  v-if="visibleIssues.length"
                  class="preflight-issue-list"
                  role="group"
                  aria-label="试映问题清单"
                >
                  <button
                    v-for="issue in visibleIssues"
                    :key="issue.issueId"
                    type="button"
                    class="preflight-issue-row"
                    :data-severity="issue.severity"
                    :data-disposition="issue.userDisposition"
                    @click="openIssueDetail(issue)"
                  >
                    <span class="preflight-issue-row-main">
                      <span class="preflight-issue-row-meta">
                        <b>{{ severityLabel(issue.severity) }}</b>
                        <time>{{ formatVideoTimecode(issue.startMs) }}–{{ formatVideoTimecode(issue.endMs) }}</time>
                        <span>{{ issue.dimension }}</span>
                      </span>
                      <strong>{{ issue.title }}</strong>
                      <span v-if="issueFilter === 'ALL'" class="preflight-issue-row-state">
                        <template v-if="issue.userDisposition === 'ACCEPTED'">已采纳</template>
                        <template v-else-if="issue.userDisposition === 'IGNORED'">未采纳</template>
                        <template v-else>待确认</template>
                      </span>
                    </span>
                    <ChevronRight class="preflight-issue-row-arrow" :size="16" aria-hidden="true" />
                  </button>
                </div>
                <p v-else class="preflight-report-empty">
                  <template v-if="!preflightIssues.length">这次试映没有发现可定位的问题。</template>
                  <template v-else-if="issueFilter === 'PENDING'">所有问题都已确认，可查看修改清单。</template>
                  <template v-else-if="issueFilter === 'ACCEPTED'">暂未采纳问题。</template>
                  <template v-else>暂无未采纳的问题。</template>
                </p>
              </section>

              <section v-if="audienceScreeningCompleted" class="preflight-edit-section">
                <h5>
                  修改清单
                  <span v-if="pendingScreeningEdits.length">{{ pendingScreeningEdits.length }} 项待修改</span>
                </h5>
                <div
                  v-if="preflightEditTasks.length"
                  class="preflight-edit-list"
                  role="region"
                  aria-label="视频修改清单"
                  tabindex="0"
                >
                  <article
                    v-for="editTask in preflightEditTasks"
                    :key="editTask.editTaskId"
                    class="preflight-edit-card"
                    :data-status="editTask.status"
                  >
                    <header>
                      <div>
                        <span>{{ editTaskStatusLabel(editTask.status) }}</span>
                        <time>{{ formatVideoTimecode(editTask.startMs) }}–{{ formatVideoTimecode(editTask.endMs) }}</time>
                      </div>
                      <button
                        v-if="!mediaDeleted"
                        type="button"
                        class="preflight-issue-seek"
                        @click="previewEditTask(editTask)"
                      >
                        去看这一段
                      </button>
                    </header>
                    <h6>{{ editTask.title }}</h6>
                    <p>{{ editTask.action }}</p>
                    <small>完成标准：{{ editTask.targetOutcome }}</small>
                    <p
                      v-if="editTask.status === 'IGNORED' && editTask.userNote"
                      class="preflight-edit-note"
                    >
                      暂不处理原因：{{ editTask.userNote }}
                    </p>
                    <div class="preflight-edit-actions">
                      <button
                        v-if="editTask.status === 'TODO'"
                        type="button"
                        class="preflight-compact-primary"
                        :disabled="preflightBusy"
                        @click="changeEditTaskStatus(editTask.editTaskId, 'IN_PROGRESS')"
                      >
                        开始修改
                      </button>
                      <button
                        v-if="editTask.status === 'IN_PROGRESS'"
                        type="button"
                        class="preflight-compact-primary"
                        :disabled="preflightBusy"
                        @click="changeEditTaskStatus(editTask.editTaskId, 'COMPLETED')"
                      >
                        标记完成
                      </button>
                      <button
                        v-if="editTask.status === 'TODO' || editTask.status === 'IN_PROGRESS'"
                        type="button"
                        class="preflight-text-button"
                        :disabled="preflightBusy"
                        @click="
                          openEditIgnoreId =
                            openEditIgnoreId === editTask.editTaskId ? '' : editTask.editTaskId
                        "
                      >
                        暂不处理
                      </button>
                      <button
                        v-if="editTask.status === 'IGNORED'"
                        type="button"
                        class="preflight-text-button"
                        :disabled="preflightBusy"
                        @click="changeEditTaskStatus(editTask.editTaskId, 'TODO')"
                      >
                        恢复
                      </button>
                    </div>
                    <div
                      v-if="openEditIgnoreId === editTask.editTaskId"
                      class="preflight-inline-reason"
                    >
                      <textarea
                        v-model="editIgnoreReasons[editTask.editTaskId]"
                        maxlength="1000"
                        rows="2"
                        placeholder="简单写明为什么这次先不处理"
                        :disabled="preflightBusy"
                      ></textarea>
                      <div>
                        <button
                          type="button"
                          class="preflight-text-button"
                          @click="openEditIgnoreId = ''"
                        >
                          取消
                        </button>
                        <button
                          type="button"
                          class="preflight-compact-primary"
                          :disabled="preflightBusy"
                          @click="changeEditTaskStatus(editTask.editTaskId, 'IGNORED')"
                        >
                          确认暂不处理
                        </button>
                      </div>
                    </div>
                  </article>
                </div>
                <p v-else class="preflight-report-empty">认可某条问题后，它会立即出现在这里。</p>
              </section>

              <section v-if="audienceScreeningCompleted" class="preflight-audience-section">
                <div class="preflight-section-title">
                  <h5>AI 模拟观众反馈</h5>
                  <button type="button" class="preflight-text-button" @click="reportModal = 'audience'">
                    查看完整反馈
                  </button>
                </div>
                <ul class="preflight-audience-summary">
                  <li v-for="screening in audienceScreenings" :key="screening.screeningId" :data-persona="screening.personaType">
                    <span class="preflight-persona">{{ personaLabel(screening.personaType) }}</span>
                    <p>{{ screening.overallReaction }}</p>
                  </li>
                </ul>
              </section>
            </section>

            <details class="studio-screening-receipt">
              <summary>用量与账单明细</summary>
              <dl class="preflight-review-facts">
                <div>
                  <dt>ASR 任务 ID</dt>
                  <dd>{{ preflightProviderTaskId || '尚未提交' }}</dd>
                </div>
                <div>
                  <dt>实际用量</dt>
                  <dd>
                    {{
                      preflightReview.usageSeconds == null
                        ? preflightSkippedNoSpeech
                          ? '供应商未返回'
                          : '等待返回'
                        : `${preflightReview.usageSeconds} 秒`
                    }}
                  </dd>
                </div>
                <div>
                  <dt>实际费用</dt>
                  <dd>
                    {{
                      preflightReview.actualCostUsd == null
                        ? preflightSkippedNoSpeech
                          ? '供应商未返回'
                          : '等待返回'
                        : preflightSkippedNoSpeech &&
                            preflightReview.usageSeconds == null &&
                            preflightReview.actualCostUsd === 0
                          ? '供应商未返回'
                          : formatCost(preflightReview.actualCostUsd)
                    }}
                  </dd>
                </div>
              </dl>
            </details>

            <div v-if="preflightTranscript.length" class="preflight-transcript-list">
              <div class="preflight-processing-status-head">
                <strong>带时间戳转写</strong>
                <span>{{ preflightTranscript.length }} 段</span>
              </div>
              <ol tabindex="0" aria-label="带时间戳的转写内容">
                <li v-for="segment in preflightTranscript" :key="segment.evidenceId">
                  <time
                    >{{ formatDuration(segment.startMs) }} -
                    {{ formatDuration(segment.endMs) }}</time
                  >
                  <p>{{ segment.content }}</p>
                </li>
              </ol>
            </div>
          </template>

          <p v-if="preflightError" class="preflight-processing-error" role="alert">
            {{ preflightError }}
          </p>

        </section>
        <section v-else class="studio-screening-await">
          <MonitorPlay :size="26" :stroke-width="1.3" aria-hidden="true" />
          <h4>试映报告</h4>
          <p>完成媒体处理后可以开始试映。报告会列出问题对应的时间点。</p>
        </section>
      </aside>
    </div>

    <Teleport to="body">
      <Transition name="preflight-modal">
        <div
          v-if="resultModalKind"
          class="creator-modal-backdrop preflight-result-backdrop"
          role="presentation"
          @pointerdown="handleResultModalBackdropPointerDown"
          @click="handleResultModalBackdropClick"
        >
          <section
            ref="resultDialog"
            class="creator-result-modal preflight-result-modal"
            role="dialog"
            aria-modal="true"
            aria-labelledby="preflight-result-title"
            tabindex="-1"
            @keydown.esc.stop="closeResultModal()"
          >
            <header class="creator-result-modal-head">
              <div>
                <h3 id="preflight-result-title">{{ resultModalTitle }}</h3>
              </div>
              <button
                type="button"
                class="preflight-modal-close"
                aria-label="关闭结果窗口"
                @click="closeResultModal()"
              >
                <X :size="19" :stroke-width="1.8" aria-hidden="true" />
              </button>
            </header>

            <div class="creator-result-modal-body preflight-modal-body">
              <div class="preflight-modal-status">
                <span aria-hidden="true">
                  <Check :size="19" :stroke-width="2" />
                </span>
                <div>
                  <strong>{{ resultModalTitle }}</strong>
                  <p>
                    {{
                      resultModalKind === 'probe'
                        ? '视频时长、分辨率和音轨已读取。'
                        : '成片已存好，可以准备试映。'
                    }}
                  </p>
                </div>
              </div>

              <dl class="preflight-result-facts">
                <div>
                  <dt>文件</dt>
                  <dd>
                    {{ completedDraft?.originalFileName || selectedFile?.name || '已上传成片' }}
                  </dd>
                </div>
                <div>
                  <dt>版本</dt>
                  <dd>{{ completedDraft?.versionName || versionName }}</dd>
                </div>
                <div>
                  <dt>大小</dt>
                  <dd>
                    {{ formatBytes(completedDraft?.fileSize || currentUpload?.expectedSize || 0) }}
                  </dd>
                </div>
              </dl>

              <div v-if="resultModalKind === 'probe'" class="preflight-modal-probe">
                <div class="preflight-modal-section-head">
                  <strong>媒体探测结果</strong>
                  <span>可开始检查</span>
                </div>
                <dl>
                  <div v-for="item in mediaProbeSummary" :key="item[0]">
                    <dt>{{ item[0] }}</dt>
                    <dd>{{ item[1] }}</dd>
                  </div>
                </dl>
              </div>
              <p v-else class="preflight-modal-next-step">
                检测成片后，可以查看时长、分辨率、帧率、编码和音轨。
              </p>
            </div>

            <footer class="preflight-modal-actions">
              <button
                v-if="resultModalKind === 'upload'"
                type="button"
                class="preflight-ghost-action"
                @click="closeResultModal()"
              >
                稍后查看
              </button>
              <button
                v-if="resultModalKind === 'upload' && showProbeButton"
                type="button"
                class="preflight-ghost-action"
                :disabled="!canUseProbeAction"
                @click="probeFromResultModal"
              >
                {{ probeButtonLabel }}
              </button>
              <button
                v-if="resultModalKind === 'upload' && showPrepareAction"
                type="button"
                class="preflight-primary"
                :disabled="!canPrepareMedia"
                @click="prepareFromResultModal"
              >{{ processingJob?.status === 'FAILED' ? '重试准备' : '准备试映' }}</button>
              <button v-else type="button" class="preflight-primary" @click="closeResultModal()">
                知道了
              </button>
            </footer>
          </section>
        </div>
      </Transition>
    </Teleport>

    <Teleport to="body">
      <Transition name="preflight-modal">
        <div
          v-if="reportModal"
          class="creator-modal-backdrop preflight-result-backdrop"
          role="presentation"
          @click.self="closeReportModal"
        >
          <section
            ref="reportDialogRef"
            class="creator-result-modal preflight-report-modal"
            :class="{ 'preflight-issue-modal': reportModal === 'issue' && !mediaDeleted }"
            role="dialog"
            aria-modal="true"
            aria-labelledby="preflight-report-modal-title"
            tabindex="-1"
            @keydown="handleReportDialogKeydown"
          >
            <header class="creator-result-modal-head">
              <div>
                <p class="preflight-modal-kicker">
                  <template v-if="reportModal === 'issue' && activeIssue">
                    {{ severityLabel(activeIssue.severity) }} · {{ activeIssue.dimension }}
                  </template>
                  <template v-else>AI 模拟观众反馈</template>
                </p>
                <h3 id="preflight-report-modal-title" ref="reportModalTitle" tabindex="-1" data-dialog-initial-focus>
                  <template v-if="reportModal === 'issue' && activeIssue">
                    {{ activeIssue.title }}
                  </template>
                  <template v-else>三类观众怎么看这条片子</template>
                </h3>
              </div>
              <button
                type="button"
                class="preflight-modal-close"
                aria-label="关闭"
                @click="closeReportModal"
              >
                <X :size="19" :stroke-width="1.8" aria-hidden="true" />
              </button>
            </header>

            <div ref="reportModalBody" class="creator-result-modal-body preflight-report-modal-body">
              <div v-if="reportModal === 'issue' && activeIssue" class="preflight-issue-sheet">
                <ScreeningClipPlayer
                  v-if="!mediaDeleted"
                  :issue-id="activeIssue.issueId"
                  :start-ms="activeIssue.startMs"
                  :end-ms="activeIssue.endMs"
                  :preview-url="processingPreviewUrl || originalPreviewUrl"
                  :read-url="readReportClipUrl"
                />
                <div class="preflight-issue-notes">
                  <p v-if="mediaDeleted" class="preflight-deleted-note">
                    <time>{{ formatVideoTimecode(activeIssue.startMs) }}–{{ formatVideoTimecode(activeIssue.endMs) }}</time>
                    · 媒体已删除
                  </p>
                  <div class="preflight-issue-facts">
                    <span>模型置信度 {{ Math.round(activeIssue.confidence * 100) }}%</span>
                    <span v-if="activeIssue.needsHumanReview">建议人工复核</span>
                    <span v-if="activeIssue.affectedPersonas.length">
                      可能影响{{ activeIssue.affectedPersonas.map(personaLabel).join('、') }}
                    </span>
                  </div>
                  <p class="preflight-report-desc">{{ activeIssue.description }}</p>
                  <section class="preflight-report-suggest">
                    <h4>建议怎么改</h4>
                    <p>{{ activeIssue.suggestedAction }}</p>
                  </section>
                  <details v-if="activeIssueEvidence.length" :key="activeIssue.issueId" class="preflight-issue-evidence">
                    <summary>查看依据 <span>{{ activeIssueEvidence.length }}</span></summary>
                    <ul>
                      <li v-for="evidence in activeIssueEvidence" :key="evidence.evidenceId">
                        <div>
                          <strong>{{ evidenceSourceLabels[evidence.sourceType] }}</strong>
                          <time>{{ formatVideoTimecode(evidence.startMs) }}–{{ formatVideoTimecode(evidence.endMs) }}</time>
                        </div>
                        <p>{{ evidence.content }}</p>
                      </li>
                    </ul>
                  </details>
                  <div v-if="activeIssue.userDisposition === 'IGNORED'" class="preflight-ignored-note">
                    <strong>已暂不采纳</strong>
                    <p v-if="activeIssue.ignoreReason">{{ activeIssue.ignoreReason }}</p>
                  </div>
                  <div v-else-if="openIssueIgnoreId === activeIssue.issueId" class="preflight-inline-reason">
                    <label for="screening-ignore-reason">暂不采纳原因</label>
                    <textarea
                      id="screening-ignore-reason"
                      ref="issueIgnoreInput"
                      v-model="issueIgnoreReasons[activeIssue.issueId]"
                      maxlength="500"
                      rows="3"
                      placeholder="例如：这段停顿用来留出读字幕的时间"
                      :disabled="preflightBusy"
                    ></textarea>
                    <div>
                      <button
                        type="button"
                        class="preflight-text-button"
                        :disabled="preflightBusy"
                        @click="toggleIssueIgnore(activeIssue.issueId)"
                      >
                        取消
                      </button>
                      <button
                        type="button"
                        class="preflight-compact-primary"
                        :disabled="preflightBusy"
                        @click="saveIssueDisposition(activeIssue.issueId, 'IGNORED')"
                      >
                        确认暂不采纳
                      </button>
                    </div>
                  </div>
                  <p v-if="!audienceScreeningCompleted" class="preflight-report-empty">补全观众试映后可以确认问题。</p>
                  <p v-if="preflightError" class="preflight-processing-error" role="alert">{{ preflightError }}</p>
                </div>
              </div>

              <template v-else>
                <p class="preflight-report-desc">
                  三类视角基于同一份试映证据生成，实际的观众反应可在发布后查看。
                </p>
                <div class="preflight-audience-grid preflight-audience-grid--modal">
                  <article
                    v-for="screening in audienceScreenings"
                    :key="screening.screeningId"
                    class="preflight-audience-card"
                    :data-persona="screening.personaType"
                  >
                    <header>
                      <span>{{ personaLabel(screening.personaType) }}</span>
                      <small>置信度 {{ Math.round(screening.confidence * 100) }}%</small>
                    </header>
                    <p>{{ screening.overallReaction }}</p>
                    <dl>
                      <div>
                        <dt>可能感兴趣</dt>
                        <dd>{{ screening.interestPoints.join('；') || '暂无明确兴趣点' }}</dd>
                      </div>
                      <div>
                        <dt>可能困惑</dt>
                        <dd>{{ screening.confusionPoints.join('；') || '暂无明显困惑' }}</dd>
                      </div>
                      <div>
                        <dt>可能离开</dt>
                        <dd>{{ screening.dropRisks.join('；') || '暂无明显流失点' }}</dd>
                      </div>
                    </dl>
                  </article>
                </div>
              </template>
            </div>

            <footer v-if="reportModal === 'issue' && activeIssue" class="preflight-issue-footer">
              <div
                v-if="issueNavigation.length > 1"
                class="preflight-issue-navigation"
                role="group"
                aria-label="切换试映问题"
              >
                <button
                  type="button"
                  class="preflight-text-button"
                  :disabled="activeIssuePosition <= 0 || preflightBusy"
                  @click="navigateIssue(-1)"
                >
                  <ChevronLeft :size="15" aria-hidden="true" />上一条
                </button>
                <span aria-live="polite">{{ activeIssuePosition + 1 }} / {{ issueNavigation.length }}</span>
                <button
                  type="button"
                  class="preflight-text-button"
                  :disabled="activeIssuePosition >= issueNavigation.length - 1 || preflightBusy"
                  @click="navigateIssue(1)"
                >
                  下一条<ChevronRight :size="15" aria-hidden="true" />
                </button>
              </div>
              <div v-if="audienceScreeningCompleted" class="preflight-issue-decisions">
                <span v-if="activeIssue.userDisposition === 'ACCEPTED'" class="preflight-issue-saved" role="status">
                  <Check :size="15" aria-hidden="true" />已加入修改清单
                </span>
                <button
                  v-if="activeIssue.userDisposition !== 'IGNORED'"
                  type="button"
                  class="preflight-text-button"
                  :disabled="preflightBusy"
                  :aria-expanded="openIssueIgnoreId === activeIssue.issueId"
                  @click="toggleIssueIgnore(activeIssue.issueId)"
                >
                  暂不采纳
                </button>
                <button
                  v-if="activeIssue.userDisposition !== 'ACCEPTED'"
                  type="button"
                  class="preflight-primary"
                  :disabled="preflightBusy"
                  @click="saveIssueDisposition(activeIssue.issueId, 'ACCEPTED')"
                >
                  {{ activeIssue.userDisposition === 'IGNORED' ? '恢复到修改清单' : '加入修改清单' }}
                </button>
              </div>
            </footer>
            <footer v-else class="preflight-modal-actions">
              <button type="button" class="preflight-primary" @click="closeReportModal">关闭</button>
            </footer>
          </section>
        </div>
      </Transition>
    </Teleport>

    <footer class="preflight-privacy-note">
      <strong>隐私边界</strong>
      <span>原片使用私有存储和短时读取签名；媒体只由你主动删除，不会按时间自动清理。</span>
    </footer>
  </section>
</template>

<style scoped>
.preflight-studio {
  --lab-ink: #102235;
  --lab-cyan: var(--bili-blue);
  position: relative;
  overflow: hidden;
  background:
    linear-gradient(90deg, rgba(0, 174, 236, 0.045) 1px, transparent 1px),
    linear-gradient(rgba(0, 174, 236, 0.045) 1px, transparent 1px), var(--surface);
  background-size: 28px 28px;
}

.preflight-studio::before {
  position: absolute;
  top: 0;
  right: 0;
  width: 220px;
  height: 6px;
  content: '';
  background: linear-gradient(90deg, var(--lab-cyan), var(--bili-pink));
}

.preflight-hero {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--s7);
  padding-bottom: var(--s6);
  border-bottom: 1px solid var(--border-strong);
}

.preflight-hero h3 {
  margin-bottom: var(--s2);
  color: var(--lab-ink);
  font-size: var(--fs-display);
  letter-spacing: 0;
}

.preflight-hero p {
  max-width: 680px;
  margin-bottom: 0;
  color: var(--muted);
  line-height: 1.75;
}

.preflight-limit-plate {
  display: grid;
  min-width: 138px;
  padding: var(--s4);
  color: #fff;
  background: var(--lab-ink);
  border-radius: var(--r-sm);
  box-shadow: 8px 8px 0 rgba(0, 174, 236, 0.14);
}

.preflight-limit-plate span,
.preflight-limit-plate small {
  color: rgba(255, 255, 255, 0.68);
  font-family: var(--font-code);
  font-size: var(--fs-2xs);
  letter-spacing: 0;
}

.preflight-limit-plate strong {
  margin: 4px 0;
  font-family: var(--font-code);
  font-size: var(--fs-3xl);
}

.preflight-route li {
  display: flex;
  min-width: 0;
  align-items: center;
  gap: 7px;
  color: var(--muted);
}

.preflight-route li:not(:last-child)::after {
  min-width: 0;
  height: 1px;
  flex: 1;
  margin-inline: 5px;
  background: var(--border-strong);
  content: '';
}

.preflight-phase-mark {
  display: grid;
  width: 24px;
  height: 24px;
  flex: 0 0 auto;
  place-items: center;
  border: 1px solid var(--border-strong);
  border-radius: 50%;
  background: var(--surface);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}

.preflight-route [aria-current] {
  color: var(--ink);
  font-weight: var(--fw-semibold);
}

.preflight-route [aria-current] .preflight-phase-mark {
  border-color: var(--accent);
  background: var(--accent);
  color: white;
}

.preflight-route .is-done .preflight-phase-mark {
  border-color: var(--accent-ring);
  background: var(--accent-tint);
  color: var(--accent-strong);
}

.screening-feedback {
  display: inline-flex;
  flex-shrink: 0;
  align-items: center;
  gap: 5px;
}

.screening-original {
  display: grid;
  gap: 9px;
  margin-bottom: 22px;
}

.screening-original h4 {
  margin: 0;
  color: var(--ink);
  font-size: 14px;
  font-weight: var(--fw-semibold);
}

.screening-original video {
  display: block;
  width: 100%;
  max-height: min(42dvh, 386px);
  aspect-ratio: 16 / 9;
  border-radius: var(--r-sm);
  background: #171e29;
  object-fit: contain;
}

.screening-original p {
  margin: 0;
  color: var(--muted);
  font-size: 13px;
}

.screening-original-error {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 9px;
  padding: 10px 12px;
  border: 1px solid var(--border);
  border-radius: var(--r-sm);
  background: var(--surface-sub);
}

.preflight-file-card,
.preflight-meter-card {
  position: relative;
  padding: var(--s6);
  background: rgba(255, 255, 255, 0.92);
  border: 1px solid var(--border-strong);
  border-radius: var(--r);
  box-shadow: var(--sh-sm);
}

.preflight-file-card h4,
.preflight-meter-card h4 {
  margin: 0 0 var(--s2);
  color: var(--lab-ink);
  font-size: var(--fs-lg);
}

.preflight-card-head p,
.preflight-meter-head p {
  margin: 0;
  color: var(--muted);
  font-size: var(--fs-sm);
  line-height: 1.6;
}

.preflight-version-field span {
  display: block;
  margin-bottom: var(--s2);
  color: var(--muted);
  font-size: var(--fs-xs);
  font-weight: var(--fw-semibold);
}

.preflight-version-field input {
  min-width: 0;
  padding: 11px 12px;
  color: var(--ink);
  background: var(--surface-sub);
  border: 1px solid var(--border-strong);
  border-radius: var(--r-sm);
  outline: none;
}

.preflight-version-field input:focus {
  border-color: var(--lab-cyan);
  box-shadow: 0 0 0 3px var(--accent-ring);
}

.preflight-primary,
.preflight-secondary,
.preflight-ghost {
  min-height: 44px;
  padding: 10px 16px;
  border-radius: var(--r-sm);
  cursor: pointer;
}

.preflight-primary {
  color: #fff;
  background: var(--lab-ink);
  border: 1px solid var(--lab-ink);
}

.preflight-work-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(320px, 0.85fr);
  gap: var(--s4);
}

.preflight-card-head,
.preflight-meter-head,
.preflight-meter-meta,
.preflight-actions,
.preflight-privacy-note {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--s3);
}

.preflight-version-field {
  display: block;
  margin-top: var(--s5);
}

.preflight-version-field input {
  width: 100%;
}

.preflight-dropzone {
  display: grid;
  place-items: center;
  width: 100%;
  min-height: 160px;
  margin-top: var(--s3);
  padding: var(--s5);
  color: var(--ink);
  background:
    repeating-linear-gradient(135deg, rgba(0, 174, 236, 0.04) 0 8px, transparent 8px 16px),
    var(--surface-sub);
  border: 1px dashed rgba(0, 138, 197, 0.45);
  border-radius: var(--r-sm);
  cursor: pointer;
  transition:
    border-color var(--dur-fast) ease,
    transform var(--dur-fast) ease,
    background var(--dur-fast) ease;
}

.preflight-dropzone:hover:not(:disabled) {
  background-color: rgba(0, 174, 236, 0.05);
  border-color: var(--lab-cyan);
  transform: translateY(-1px);
}

.preflight-dropzone small {
  max-width: 100%;
  margin-top: 5px;
  overflow: hidden;
  color: var(--muted);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.preflight-hidden-input {
  display: none;
}

.preflight-resume-note,
.preflight-status-copy {
  margin: var(--s3) 0 0;
  color: var(--muted);
  font-size: var(--fs-xs);
  line-height: 1.6;
}

.preflight-meter-head strong {
  color: var(--lab-ink);
  font-family: var(--font-code);
  font-size: var(--fs-3xl);
}

.preflight-progress-track {
  height: 10px;
  margin: var(--s7) 0 var(--s2);
  overflow: hidden;
  background: #dfe8ef;
  border-radius: var(--r-xs);
}

.preflight-progress-track span {
  display: block;
  width: 0;
  height: 100%;
  background: linear-gradient(90deg, var(--lab-cyan), var(--bili-pink));
  transition: width var(--dur-base) ease;
}

.preflight-meter-meta {
  color: var(--muted);
  font-family: var(--font-code);
  font-size: var(--fs-2xs);
}

.preflight-actions {
  justify-content: flex-start;
  margin-top: var(--s6);
}

.preflight-secondary {
  color: var(--lab-ink);
  background: var(--accent-tint);
  border: 1px solid rgba(0, 138, 197, 0.24);
}

.preflight-ghost-action {
  min-height: 44px;
  padding: 10px 16px;
  color: var(--lab-ink);
  background: #fff;
  border: 1px solid var(--border-strong);
  border-radius: var(--r-sm);
  cursor: pointer;
}

.preflight-danger-action {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  min-height: 44px;
  padding: 10px 14px;
  color: var(--danger);
  background: #fff;
  border: 1px solid rgba(220, 38, 38, 0.3);
  border-radius: var(--r-sm);
  font: inherit;
  font-weight: var(--fw-semibold);
  cursor: pointer;
}

.preflight-danger-action:hover:not(:disabled) {
  background: rgba(220, 38, 38, 0.06);
  border-color: rgba(220, 38, 38, 0.5);
}

.preflight-primary:focus-visible,
.preflight-secondary:focus-visible,
.preflight-ghost:focus-visible,
.preflight-ghost-action:focus-visible,
.preflight-danger-action:focus-visible,
.preflight-modal-close:focus-visible {
  outline: 3px solid var(--accent-ring);
  outline-offset: 2px;
}

.preflight-ghost {
  color: var(--danger);
  background: transparent;
  border: 1px solid rgba(220, 38, 38, 0.2);
}

button:disabled {
  cursor: not-allowed;
  opacity: 0.48;
}

.preflight-result-dock {
  display: grid;
  grid-column: 1 / -1;
  grid-template-columns: 42px minmax(0, 1fr) auto;
  align-items: center;
  gap: var(--s4);
  min-height: 104px;
  padding: var(--s4) var(--s5);
  overflow: visible;
  background: rgba(255, 255, 255, 0.94);
  border: 1px solid var(--border-strong);
  border-radius: var(--r);
}

.preflight-result-dock.is-success {
  background: linear-gradient(90deg, rgba(22, 163, 74, 0.09), rgba(0, 174, 236, 0.05));
  border-color: rgba(22, 163, 74, 0.22);
}

.preflight-result-dock.is-working {
  border-color: rgba(0, 138, 197, 0.28);
}

.preflight-result-dock.is-error {
  background: rgba(220, 38, 38, 0.055);
  border-color: rgba(220, 38, 38, 0.2);
}

.preflight-result-icon {
  display: grid;
  place-items: center;
  width: 42px;
  height: 42px;
  color: var(--muted);
  background: var(--surface-sub);
  border-radius: 50%;
  font-family: var(--font-code);
  font-weight: var(--fw-bold);
}

.is-success .preflight-result-icon {
  color: #fff;
  background: var(--ok);
}

.is-working .preflight-result-icon {
  color: var(--accent-strong);
  background: var(--accent-tint);
}

.is-error .preflight-result-icon {
  color: #fff;
  background: var(--danger);
}

.preflight-result-copy {
  min-width: 0;
}

.preflight-result-copy small {
  display: block;
  margin-bottom: 2px;
  color: var(--muted);
  font-size: var(--fs-2xs);
  font-weight: var(--fw-bold);
  letter-spacing: 0.08em;
  overflow-wrap: anywhere;
}

.preflight-result-copy strong {
  color: var(--lab-ink);
  font-size: var(--fs-md);
}

.preflight-result-copy p {
  margin: 3px 0 0;
  color: var(--muted);
  font-size: var(--fs-xs);
  line-height: 1.45;
  overflow-wrap: anywhere;
}

.is-error .preflight-result-copy p {
  color: #991b1b;
}

.preflight-result-actions,
.preflight-modal-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: var(--s2);
}

.preflight-result-backdrop {
  --lab-ink: #102235;
  --lab-cyan: var(--bili-blue);
  z-index: var(--z-overlay);
}

.preflight-result-modal {
  grid-template-rows: auto minmax(0, 1fr) auto;
  width: min(720px, 100%);
  outline: none;
  border-top: 4px solid var(--lab-cyan);
}

.preflight-modal-kicker {
  margin: 0 0 4px;
  color: var(--accent-strong);
  font-family: var(--font-code);
  font-size: var(--fs-2xs);
  font-weight: var(--fw-bold);
  letter-spacing: 0.08em;
}

.preflight-modal-close {
  display: grid;
  flex: 0 0 auto;
  place-items: center;
  width: 44px;
  height: 44px;
  color: var(--muted);
  background: var(--surface-sub);
  border: 1px solid var(--border);
  border-radius: 50%;
  cursor: pointer;
  font-size: var(--fs-2xl);
  line-height: 1;
}

.preflight-modal-body {
  display: grid;
  gap: var(--s4);
}

.preflight-modal-status {
  display: flex;
  align-items: center;
  gap: var(--s3);
  padding: var(--s4);
  background: linear-gradient(90deg, rgba(22, 163, 74, 0.09), rgba(0, 174, 236, 0.05));
  border: 1px solid rgba(22, 163, 74, 0.2);
  border-radius: var(--r-sm);
}

.preflight-modal-status > span {
  display: grid;
  flex: 0 0 36px;
  place-items: center;
  width: 36px;
  height: 36px;
  color: #fff;
  background: var(--ok);
  border-radius: 50%;
}

.preflight-modal-status p,
.preflight-modal-next-step {
  margin: 3px 0 0;
  color: var(--muted);
  font-size: var(--fs-sm);
  line-height: 1.6;
}

.preflight-result-facts,
.preflight-modal-probe dl {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: var(--s3);
  margin: 0;
}

.preflight-result-facts > div,
.preflight-modal-probe dl > div {
  min-width: 0;
  padding: var(--s3);
  background: var(--surface-sub);
  border: 1px solid var(--border);
  border-radius: var(--r-sm);
}

.preflight-result-facts dt,
.preflight-modal-probe dt {
  color: var(--muted);
  font-size: var(--fs-2xs);
}

.preflight-result-facts dd,
.preflight-modal-probe dd {
  margin: 4px 0 0;
  color: var(--ink);
  font-family: var(--font-code);
  overflow-wrap: anywhere;
}

.preflight-modal-probe {
  display: grid;
  gap: var(--s3);
}

.preflight-modal-probe dl {
  grid-template-columns: repeat(5, minmax(0, 1fr));
}

.preflight-modal-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--s3);
}

.preflight-modal-section-head span {
  color: var(--accent-strong);
  font-family: var(--font-code);
  font-size: var(--fs-2xs);
  font-weight: var(--fw-bold);
}

.preflight-modal-next-step {
  padding: var(--s4);
  background: var(--surface-sub);
  border-left: 3px solid var(--lab-cyan);
}

.preflight-modal-actions {
  padding-top: var(--s3);
  border-top: 1px solid var(--border);
}

.preflight-modal-enter-active,
.preflight-modal-leave-active {
  transition: opacity var(--dur-fast) ease;
}

.preflight-modal-enter-active :is(.preflight-result-modal, .preflight-report-modal),
.preflight-modal-leave-active :is(.preflight-result-modal, .preflight-report-modal) {
  transition:
    opacity var(--dur-fast) ease,
    transform var(--dur-fast) ease;
}

.preflight-modal-enter-from,
.preflight-modal-leave-to,
.preflight-modal-enter-from :is(.preflight-result-modal, .preflight-report-modal),
.preflight-modal-leave-to :is(.preflight-result-modal, .preflight-report-modal) {
  opacity: 0;
}

.preflight-modal-enter-from :is(.preflight-result-modal, .preflight-report-modal),
.preflight-modal-leave-to :is(.preflight-result-modal, .preflight-report-modal) {
  transform: translateY(12px) scale(0.985);
}

.preflight-privacy-note {
  align-items: flex-start;
  justify-content: flex-start;
  margin-top: var(--s5);
  padding-top: var(--s4);
  color: var(--muted);
  border-top: 1px solid var(--border);
  font-size: var(--fs-xs);
  line-height: 1.6;
}

.preflight-privacy-note strong {
  flex: 0 0 auto;
  color: var(--ink);
}

.preflight-deleted-note {
  margin: 0;
  padding: var(--s4);
  color: var(--muted);
  background: var(--surface-sub);
  border: 1px solid var(--border);
  border-radius: var(--r-sm);
  line-height: 1.6;
}

.preflight-processing-panel,
.preflight-review-panel {
  position: relative;
  display: grid;
  grid-column: 1 / -1;
  gap: var(--s4);
  padding: var(--s6);
  overflow: hidden;
  background: #fff;
  border: 1px solid var(--border-strong);
  border-radius: var(--r);
}

.preflight-review-panel {
  position: relative;
  display: grid;
  grid-column: 1 / -1;
  gap: var(--s4);
  padding: var(--s6);
  background: #fff;
  border: 1px solid var(--border-strong);
  border-radius: var(--r);
}

.preflight-focus-field {
  display: grid;
  gap: var(--s2);
}

.preflight-focus-field span,
.preflight-provider-consent span {
  color: var(--muted);
  font-size: var(--fs-xs);
  font-weight: var(--fw-semibold);
}

.preflight-focus-field textarea {
  width: 100%;
  padding: var(--s3);
  resize: vertical;
  color: var(--ink);
  background: var(--surface-sub);
  border: 1px solid var(--border-strong);
  border-radius: var(--r-sm);
  font: inherit;
}

.preflight-provider-consent {
  display: flex;
  align-items: flex-start;
  gap: var(--s2);
}

.preflight-provider-consent input {
  width: 18px;
  height: 18px;
  margin: 0;
  accent-color: var(--lab-cyan);
}

.preflight-review-facts {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: var(--s2);
  margin: 0;
}

.preflight-review-facts > div {
  min-width: 0;
  padding: var(--s3);
  background: var(--surface-sub);
  border: 1px solid var(--border);
  border-radius: var(--r-sm);
}

.preflight-review-facts dt {
  color: var(--muted);
  font-size: var(--fs-2xs);
}

.preflight-review-facts dd {
  margin: 5px 0 0;
  overflow-wrap: anywhere;
  font-family: var(--font-code);
  font-size: var(--fs-xs);
}

.preflight-report {
  display: grid;
  gap: var(--s5);
  min-width: 0;
  padding-bottom: var(--s4);
  border-bottom: 1px solid var(--border);
}

.preflight-report-head {
  display: grid;
  gap: var(--s3);
}

.preflight-report-heading {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--s2);
}

.preflight-report-heading h4 {
  margin: 0;
  color: var(--ink);
  font-size: 19px;
  font-weight: 600;
}

.preflight-report-heading p {
  margin: 3px 0 0;
  color: var(--muted);
  font-size: var(--fs-xs);
  overflow-wrap: anywhere;
}

.preflight-executive-summary {
  margin: 0;
  padding: 10px 12px;
  border-left: 2px solid var(--accent);
  background: var(--accent-tint);
  color: var(--text);
  font-size: var(--fs-sm);
  line-height: 1.75;
  white-space: pre-line;
  overflow-wrap: anywhere;
}

.preflight-completion-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--s4);
  padding: var(--s4);
  background: rgba(112, 213, 250, 0.09);
  border: 1px solid rgba(112, 213, 250, 0.32);
  border-radius: var(--r-sm);
}

.preflight-completion-card div {
  display: grid;
  gap: 5px;
}

.preflight-completion-card strong {
  color: var(--ink);
  font-size: var(--fs-base);
}

.preflight-completion-card p {
  margin: 0;
  color: var(--text);
  font-size: var(--fs-xs);
}

.preflight-audience-section,
.preflight-issue-section,
.preflight-edit-section {
  display: grid;
  gap: var(--s3);
  min-width: 0;
}

.preflight-section-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--s3);
}

.preflight-report h5 {
  margin: 0;
  color: var(--ink);
  font-size: var(--fs-md);
  font-weight: 600;
}

.preflight-edit-section h5 span {
  margin-inline-start: 5px;
  color: var(--muted);
  font-size: var(--fs-xs);
  font-weight: 400;
}

.preflight-edit-handoff {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.preflight-issue-filters {
  display: flex;
  flex-wrap: wrap;
  gap: 3px;
  padding: 3px;
  border: 1px solid var(--border);
  border-radius: var(--r-sm);
  background: var(--surface-sub);
}

.preflight-issue-filters button {
  flex: 1 0 auto;
  min-height: 34px;
  padding: 0 6px;
  border: 1px solid transparent;
  border-radius: var(--r-xs);
  background: none;
  color: var(--muted);
  font: inherit;
  font-size: var(--fs-xs);
  white-space: nowrap;
  cursor: pointer;
}

.preflight-issue-filters button[aria-pressed='true'] {
  border-color: var(--border);
  background: var(--surface);
  color: var(--accent-strong);
  font-weight: 600;
}

.preflight-issue-filters button:hover {
  color: var(--accent-strong);
}

.preflight-issue-filters span {
  font-variant-numeric: tabular-nums;
}

.preflight-audience-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: var(--s3);
}

.preflight-audience-card {
  display: grid;
  align-content: start;
  gap: var(--s3);
  min-width: 0;
  padding: var(--s4);
  background: rgba(255, 255, 255, 0.065);
  border: 1px solid rgba(255, 255, 255, 0.14);
  border-top: 3px solid #70d5fa;
  border-radius: var(--r-sm);
}

.preflight-audience-card[data-persona='TARGET'] {
  border-top-color: #ffcf78;
}

.preflight-audience-card[data-persona='CORE_FAN'] {
  border-top-color: #ff8faf;
}

.preflight-audience-card header,
.preflight-edit-card header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--s2);
}

.preflight-audience-card header span {
  color: #fff;
  font-weight: var(--fw-bold);
}

.preflight-audience-card header small {
  color: #93a8ba;
  font-family: var(--font-code);
  font-size: var(--fs-2xs);
}

.preflight-audience-card > p {
  margin: 0;
  color: #e0e9f0;
  font-size: var(--fs-xs);
  line-height: 1.65;
}

.preflight-audience-card dl {
  display: grid;
  gap: var(--s2);
  margin: 0;
}

.preflight-audience-card dl div {
  padding-top: var(--s2);
  border-top: 1px solid rgba(255, 255, 255, 0.1);
}

.preflight-audience-card dt {
  color: #70d5fa;
  font-size: var(--fs-2xs);
  font-weight: var(--fw-bold);
}

.preflight-audience-card dd {
  margin: 4px 0 0;
  color: #b8c7d3;
  font-size: var(--fs-2xs);
  line-height: 1.55;
}

.preflight-issue-list {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  border-top: 1px solid var(--border);
}

.preflight-edit-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--s2);
  padding-top: var(--s2);
  border-top: 1px solid rgba(255, 255, 255, 0.1);
}

.preflight-compact-primary,
.preflight-text-button {
  min-height: 30px;
  padding: 6px 11px;
  border-radius: var(--r-pill);
  font: inherit;
  font-size: var(--fs-2xs);
  font-weight: var(--fw-bold);
  cursor: pointer;
}

.preflight-compact-primary {
  color: #102235;
  background: #70d5fa;
  border: 1px solid #70d5fa;
}

.preflight-text-button {
  color: #c8d7e3;
  background: transparent;
  border: 1px solid rgba(255, 255, 255, 0.22);
}

.preflight-compact-primary:hover:not(:disabled) {
  background: #fff;
  border-color: #fff;
}

.preflight-text-button:hover:not(:disabled) {
  color: #fff;
  border-color: rgba(255, 255, 255, 0.5);
}

.preflight-compact-primary:disabled,
.preflight-text-button:disabled {
  cursor: not-allowed;
  opacity: 0.55;
}

.preflight-inline-reason {
  display: grid;
  gap: var(--s2);
  padding: var(--s3);
  background: var(--surface-sub);
  border: 1px solid var(--border);
  border-radius: var(--r-sm);
}

.preflight-inline-reason textarea {
  width: 100%;
  min-height: 62px;
  box-sizing: border-box;
  padding: 9px 10px;
  resize: vertical;
  color: var(--ink);
  background: var(--surface);
  border: 1px solid var(--border-strong);
  border-radius: var(--r-sm);
  font: inherit;
  font-size: var(--fs-xs);
  line-height: 1.5;
}

.preflight-inline-reason textarea:focus {
  border-color: var(--accent);
  outline: 2px solid var(--accent-ring);
}

.preflight-inline-reason > div {
  display: flex;
  justify-content: flex-end;
  gap: var(--s2);
}

.preflight-edit-list {
  display: grid;
  gap: var(--s2);
}

.preflight-edit-card {
  display: grid;
  gap: var(--s2);
  padding: var(--s4);
  color: #dce7ee;
  background: rgba(4, 13, 22, 0.28);
  border: 1px solid rgba(255, 255, 255, 0.13);
  border-radius: var(--r-sm);
}

.preflight-edit-card[data-status='IN_PROGRESS'] {
  border-color: rgba(112, 213, 250, 0.5);
}

.preflight-edit-card[data-status='COMPLETED'] {
  opacity: 0.72;
}

.preflight-edit-card[data-status='IGNORED'] {
  border-style: dashed;
}

.preflight-edit-card header > div {
  display: flex;
  align-items: center;
  gap: var(--s2);
}

.preflight-edit-card header span {
  color: #70d5fa;
  font-size: var(--fs-2xs);
  font-weight: var(--fw-bold);
}

.preflight-edit-card header time {
  color: #93a8ba;
  font-family: var(--font-code);
  font-size: var(--fs-2xs);
}

.preflight-edit-card h6,
.preflight-edit-card p {
  margin: 0;
}

.preflight-edit-card h6 {
  color: #fff;
  font-size: var(--fs-base);
}

.preflight-edit-card p,
.preflight-edit-card > small {
  color: #b8c7d3;
  font-size: var(--fs-2xs);
  line-height: 1.6;
}

.preflight-edit-note {
  color: #ffcf78 !important;
}

.preflight-human-review {
  color: #ffcf78;
}

.preflight-issue-seek {
  width: fit-content;
  padding: 0;
  color: #70d5fa;
  background: transparent;
  border: 0;
  font: inherit;
  font-size: var(--fs-2xs);
  font-weight: var(--fw-bold);
  cursor: pointer;
}

.preflight-issue-seek:hover {
  color: #fff;
}

.preflight-issue-seek:focus-visible {
  outline: 2px solid #70d5fa;
  outline-offset: 3px;
}

.preflight-report-empty {
  margin: 0;
  color: #cbd6e0;
}

.preflight-transcript-list {
  display: grid;
  gap: var(--s3);
  padding-top: var(--s4);
  border-top: 1px solid var(--border);
}

.preflight-transcript-list ol {
  display: grid;
  gap: var(--s2);
  margin: 0;
  padding: 0;
  list-style: none;
}

.preflight-transcript-list li {
  display: grid;
  grid-template-columns: 110px minmax(0, 1fr);
  gap: var(--s3);
  padding: var(--s3);
  background: var(--surface-sub);
  border-radius: var(--r-sm);
}

.preflight-transcript-list time {
  color: var(--accent-strong);
  font-family: var(--font-code);
  font-size: var(--fs-2xs);
}

.preflight-transcript-list p {
  margin: 0;
  line-height: 1.6;
}

.preflight-processing-head,
.preflight-processing-status-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--s4);
}

.preflight-processing-head h4 {
  margin: 0 0 var(--s2);
  color: var(--lab-ink);
  font-size: var(--fs-xl);
}

.preflight-processing-head p {
  margin: 0;
  color: var(--muted);
  font-size: var(--fs-sm);
}

.preflight-processing-options {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--s3);
}

.preflight-processing-options label {
  display: grid;
  gap: var(--s2);
  min-width: 0;
}

.preflight-processing-options label > span {
  color: var(--muted);
  font-size: var(--fs-xs);
  font-weight: var(--fw-semibold);
}

.preflight-processing-options select {
  width: 100%;
  min-height: 44px;
  padding: 9px 10px;
  color: var(--ink);
  background: var(--surface-sub);
  border: 1px solid var(--border-strong);
  border-radius: var(--r-sm);
}

.preflight-processing-options select:focus-visible {
  outline: 3px solid var(--accent-ring);
  outline-offset: 2px;
}

.preflight-processing-options .preflight-check-option {
  display: flex;
  align-items: center;
  min-height: 44px;
  margin-top: 22px;
  padding: 9px 10px;
  background: var(--surface-sub);
  border: 1px solid var(--border-strong);
  border-radius: var(--r-sm);
}

.preflight-check-option input {
  width: 18px;
  height: 18px;
  margin: 0;
  accent-color: var(--lab-cyan);
}

.preflight-cost-strip {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 1px;
  overflow: hidden;
  color: #fff;
  background: rgba(255, 255, 255, 0.15);
  border: 1px solid var(--lab-ink);
  border-radius: var(--r-sm);
}

.preflight-cost-strip > div {
  display: grid;
  gap: 4px;
  min-width: 0;
  padding: var(--s4);
  background: var(--lab-ink);
}

.preflight-cost-strip span {
  color: rgba(255, 255, 255, 0.65);
  font-size: var(--fs-2xs);
}

.preflight-cost-strip strong {
  overflow-wrap: anywhere;
  font-family: var(--font-code);
  font-size: var(--fs-md);
}

.preflight-cost-note,
.preflight-processing-error {
  margin: 0;
  font-size: var(--fs-xs);
  line-height: 1.6;
}

.preflight-cost-note {
  color: var(--muted);
}

.preflight-processing-error {
  color: var(--danger);
}

.preflight-processing-status {
  padding: var(--s4);
  background: var(--surface-sub);
  border-left: 3px solid var(--lab-cyan);
}

.preflight-processing-status .preflight-progress-track {
  margin: var(--s3) 0;
}

.preflight-processing-status-head {
  align-items: center;
}

.preflight-processing-status-head span {
  color: var(--muted);
  font-family: var(--font-code);
  font-size: var(--fs-xs);
}

.preflight-signal-strip {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: var(--s2);
  margin: 0;
}

.preflight-signal-strip > div {
  min-width: 0;
  padding: var(--s3);
  background: var(--surface-sub);
  border: 1px solid var(--border);
  border-radius: var(--r-sm);
}

.preflight-signal-strip dt {
  color: var(--muted);
  font-size: var(--fs-2xs);
}

.preflight-signal-strip dd {
  margin: 4px 0 0;
  color: var(--ink);
  font-family: var(--font-code);
  font-size: var(--fs-sm);
}

.preflight-preview-result {
  display: grid;
  gap: var(--s3);
}

.preflight-preview-result video {
  width: 100%;
  max-height: min(56dvh, 560px);
  aspect-ratio: 16 / 9;
  border-radius: var(--r-sm);
  background: #08121d;
  object-fit: contain;
}

.preflight-frame-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--s3);
}

.preflight-frame-grid figure {
  position: relative;
  min-width: 0;
  aspect-ratio: 16 / 9;
  margin: 0;
  overflow: hidden;
  background: var(--surface-sub);
  border: 1px solid var(--border);
  border-radius: var(--r-sm);
}

.preflight-frame-grid img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.preflight-frame-grid figcaption {
  position: absolute;
  right: 6px;
  bottom: 6px;
  padding: 3px 6px;
  color: #fff;
  background: rgba(8, 18, 29, 0.82);
  border-radius: var(--r-xs);
  font-family: var(--font-code);
  font-size: var(--fs-2xs);
}

@media (max-width: 860px) {
  .preflight-work-grid {
    grid-template-columns: 1fr;
  }

  .preflight-hero {
    flex-direction: column;
  }

  .preflight-limit-plate {
    width: 100%;
  }

  .preflight-result-dock {
    min-height: 168px;
    grid-template-columns: 42px minmax(0, 1fr);
  }

  .preflight-result-actions {
    grid-column: 1 / -1;
    justify-content: flex-start;
  }

  .preflight-processing-options,
  .preflight-cost-strip,
  .preflight-signal-strip,
  .preflight-review-facts,
  .preflight-audience-grid,
  .preflight-frame-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 560px) {
  .preflight-hero h3 {
    font-size: var(--fs-3xl);
  }

  .preflight-route {
    align-items: flex-start;
    flex-direction: column;
  }

  .preflight-route i {
    width: 1px;
    height: 18px;
    margin-left: 20px;
  }

  .preflight-result-dock {
    min-height: 164px;
    grid-template-columns: 36px minmax(0, 1fr);
    gap: var(--s2);
  }

  .preflight-result-icon {
    width: 36px;
    height: 36px;
  }

  .preflight-result-actions,
  .preflight-modal-actions {
    width: 100%;
  }

  .preflight-result-actions > button,
  .preflight-modal-actions > button {
    flex: 1;
  }

  .preflight-result-facts {
    grid-template-columns: 1fr;
  }

  .preflight-modal-probe dl {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .preflight-processing-panel {
    padding: var(--s4);
  }

  .preflight-review-panel {
    padding: var(--s4);
  }

  .preflight-processing-options,
  .preflight-cost-strip,
  .preflight-signal-strip,
  .preflight-review-facts,
  .preflight-audience-grid,
  .preflight-issue-list,
  .preflight-frame-grid {
    grid-template-columns: 1fr;
  }

  .preflight-processing-head {
    flex-direction: column;
  }

  .preflight-completion-card {
    align-items: flex-start;
    flex-direction: column;
  }

  .preflight-completion-card > button {
    width: 100%;
  }

  .preflight-transcript-list li {
    grid-template-columns: 1fr;
  }
}

@media (prefers-reduced-motion: reduce) {
  .preflight-modal-enter-active,
  .preflight-modal-leave-active,
  .preflight-modal-enter-active :is(.preflight-result-modal, .preflight-report-modal),
  .preflight-modal-leave-active :is(.preflight-result-modal, .preflight-report-modal) {
    transition: none;
  }
}

/* 成片试映是高频操作面板，使用稳定的白底层级，避免实验室海报式装饰干扰状态判断。 */
.preflight-studio {
  --lab-ink: var(--ink);
  --lab-cyan: var(--accent);
  background: var(--surface);
  background-image: none;
}

.preflight-studio::before {
  display: none;
}

.preflight-hero {
  gap: var(--s5);
  padding-bottom: var(--s4);
  border-bottom-color: var(--border);
}

.preflight-hero h3 {
  font-size: var(--fs-2xl);
}

.preflight-limit-plate {
  min-width: 132px;
  color: var(--ink);
  background: var(--surface-sub);
  border: 1px solid var(--border);
  box-shadow: none;
}

.preflight-limit-plate span,
.preflight-limit-plate small {
  color: var(--muted);
}

.preflight-file-card,
.preflight-meter-card,
.preflight-processing-panel,
.preflight-review-panel {
  background: var(--surface);
  border-color: var(--border);
  box-shadow: none;
}

.preflight-dropzone {
  gap: 6px;
  padding: 16px;
  border-color: var(--border-strong);
  background: var(--surface-sub);
}

.preflight-dropzone > svg {
  color: var(--accent);
  pointer-events: none;
}

.preflight-dropzone:hover:not(:disabled),
.preflight-dropzone.is-dragging {
  background: var(--accent-tint);
  border-color: var(--accent);
  transform: none;
}

@container workspace (max-width: 540px) {
  .studio-screening-header {
    flex-wrap: wrap;
  }

  .studio-screening-header > div {
    min-width: 0;
    flex: 1;
  }

  .studio-screening-header:has(.screening-feedback) > div {
    flex-basis: 100%;
  }

  .preflight-route li {
    gap: 4px;
  }
  .preflight-route li::after {
    display: none;
  }
  .preflight-phase-mark {
    width: 19px;
    height: 19px;
    font-size: 11px;
  }
}

.preflight-progress-track span {
  background: var(--accent);
}

.preflight-result-dock,
.preflight-result-dock.is-success,
.preflight-modal-status {
  background: var(--surface-sub);
  background-image: none;
}

/* 右栏自己带内边距：全局重置把面板 padding 压成上下 22px，内容会贴着栏边。 */
body .workbench-content .creator-workbench-shell .preflight-review-panel {
  padding: var(--s5) var(--s5) var(--s7);
}

/* 观众反馈原来是个 details，全局规则给它加了 18px 外边距和上下边框；放进窄栏后
   这组留白会把一屏切成两段，这里直接取消。 */
body .workbench-content .creator-workbench-shell .preflight-audience-section {
  margin: 0;
  padding: 0;
  border: 0;
}

.preflight-completion-card {
  background: var(--accent-tint);
  border-color: rgba(53, 91, 219, 0.18);
}

.preflight-report-empty {
  color: var(--muted);
}

/* ── 三类观众：右栏只留三行摘要，完整反馈进弹窗 ─────────────── */
.preflight-audience-summary {
  display: grid;
  gap: var(--s2);
  margin: 0;
  padding: 0;
  list-style: none;
}

.preflight-audience-summary li {
  display: grid;
  grid-template-columns: minmax(0, 1fr) max-content;
  gap: 2px var(--s2);
  padding: 9px var(--s3) 10px;
  background: var(--surface-sub);
  border: 1px solid var(--border);
  border-left: 3px solid var(--accent);
  border-radius: var(--r-sm);
}

.preflight-audience-summary li[data-persona='TARGET'] {
  border-left-color: var(--warn);
}

.preflight-audience-summary li[data-persona='CORE_FAN'] {
  border-left-color: var(--ok);
}

.preflight-persona {
  color: var(--ink);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
}

.preflight-audience-summary p {
  display: -webkit-box;
  grid-column: 1 / -1;
  margin: 2px 0 0;
  overflow: hidden;
  color: var(--text);
  font-size: var(--fs-xs);
  line-height: 1.6;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 2;
}

/* ── 问题确认：单列可点行，详情与决策在弹窗里 ──────────────── */
.preflight-issue-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--s3);
  width: 100%;
  padding: var(--s3) 8px;
  color: var(--text);
  background: transparent;
  border: 0;
  border-bottom: 1px solid var(--border);
  cursor: pointer;
  font: inherit;
  text-align: left;
  transition:
    background-color var(--dur-fast) ease,
    border-color var(--dur-fast) ease;
}

.preflight-issue-row:hover {
  background: var(--surface-sub);
  border-color: var(--border-strong);
}

.preflight-issue-row-main {
  display: grid;
  gap: 3px;
  min-width: 0;
}

.preflight-issue-row-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--s2);
  color: var(--muted);
  font-family: var(--font-code);
  font-size: var(--fs-2xs);
}

.preflight-issue-row-meta b {
  color: var(--danger);
  font-family: var(--font-body);
  font-size: var(--fs-2xs);
  font-weight: var(--fw-semibold);
}

.preflight-issue-row[data-severity='MEDIUM'] .preflight-issue-row-meta b,
.preflight-issue-row[data-severity='LOW'] .preflight-issue-row-meta b {
  color: var(--warn);
}

.preflight-issue-row strong {
  display: -webkit-box;
  overflow: hidden;
  color: var(--ink);
  font-size: var(--fs-sm);
  font-weight: var(--fw-medium);
  line-height: 1.45;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 2;
}

.preflight-issue-row-state {
  color: var(--faint);
  font-size: var(--fs-2xs);
}

.preflight-issue-row[data-disposition='ACCEPTED'] .preflight-issue-row-state {
  color: var(--ok);
}

.preflight-issue-row[data-disposition='IGNORED'] .preflight-issue-row-state {
  color: var(--muted);
}

.preflight-issue-row-arrow {
  flex: none;
  color: var(--faint);
}

/* 全局规则给这两个列表加了 520px 内部滚动，栏里再套一层滚动相当于两个滚动条抢鼠标；
   在同一栏里滚动整栏就够了。 */
body .workbench-content .creator-workbench-shell
  :is(.preflight-issue-list, .preflight-edit-list) {
  max-height: none;
  overflow: visible;
}

/* ── 修改清单：浅色卡片，动作行贴底对齐 ────────────────────── */
body .workbench-content .creator-workbench-shell .preflight-edit-card {
  padding: var(--s3) var(--s4);
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--r-sm);
}

.preflight-edit-card {
  color: var(--text);
  background: var(--surface);
  border-color: var(--border);
}

.preflight-edit-card[data-status='IN_PROGRESS'] {
  border-color: var(--accent);
}

.preflight-edit-card h6 {
  color: var(--ink);
  font-size: var(--fs-sm);
  font-weight: var(--fw-medium);
}

.preflight-edit-card p,
.preflight-edit-card > small {
  color: var(--muted);
  font-size: var(--fs-xs);
}

.preflight-edit-card header span {
  color: var(--accent);
}

.preflight-edit-card header time {
  color: var(--faint);
}

.preflight-edit-note {
  color: var(--warn) !important;
}

.preflight-issue-seek {
  color: var(--accent);
}

.preflight-issue-seek:hover {
  color: var(--accent-hover);
}

.preflight-issue-seek:focus-visible {
  outline: 2px solid var(--accent);
}

.preflight-human-review {
  color: var(--warn);
}

/* 文字按钮原本是白底上的浅灰字（几乎不可见），改成正文色 + 实边 */
.preflight-text-button {
  color: var(--muted);
  border-color: var(--border-strong);
}

.preflight-text-button:hover:not(:disabled) {
  color: var(--ink);
  border-color: var(--muted);
}

.preflight-compact-primary {
  color: #fff;
  background: var(--accent);
  border-color: var(--accent);
}

.preflight-compact-primary:hover:not(:disabled) {
  color: #fff;
  background: var(--accent-hover);
  border-color: var(--accent-hover);
}

/* ── 详情弹窗 ──────────────────────────────────────────────── */
.preflight-report-modal {
  display: flex;
  flex-direction: column;
  width: min(720px, calc(100vw - 32px));
  max-height: min(90dvh, 790px);
  overflow: hidden;
  outline: none;
}

.preflight-issue-modal {
  width: min(1040px, calc(100vw - 32px));
}

.preflight-report-modal h3 {
  overflow-wrap: anywhere;
}

.preflight-report-modal h3:focus {
  outline: none;
}

.preflight-report-modal .creator-result-modal-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
}

/* 正文沿用弹窗自身的 18px 内边距：单独再加 24px 会让正文比标题多缩进一截。 */
.preflight-report-modal-body {
  display: grid;
  align-content: start;
  gap: var(--s4);
  padding: var(--s1) var(--s2) 0 0;
}

.preflight-issue-sheet {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--s4);
}

@media (min-width: 740px) {
  .preflight-issue-modal .preflight-issue-sheet {
    grid-template-columns: minmax(0, 1.2fr) minmax(0, 1fr);
    gap: var(--s6);
  }

  .preflight-issue-modal .screening-clip {
    position: sticky;
    top: 0;
    align-self: start;
  }
}

.preflight-issue-notes {
  display: grid;
  align-content: start;
  gap: var(--s3);
  min-width: 0;
  padding-bottom: var(--s2);
}

.preflight-issue-facts {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 12px;
  color: var(--muted);
  font-size: var(--fs-xs);
}

.preflight-report-desc {
  margin: 0;
  color: var(--text);
  font-size: var(--fs-base);
  line-height: 1.72;
  overflow-wrap: anywhere;
}

.preflight-report-suggest {
  display: grid;
  gap: 6px;
  padding: var(--s3) var(--s4);
  background: var(--accent-tint);
  border: 1px solid rgba(53, 91, 219, 0.16);
  border-radius: var(--r-sm);
}

.preflight-report-suggest h4 {
  margin: 0;
  color: var(--accent-strong);
  font-size: var(--fs-xs);
  font-weight: var(--fw-semibold);
}

.preflight-report-suggest p {
  margin: 0;
  color: var(--ink);
  font-size: var(--fs-sm);
  line-height: 1.7;
  overflow-wrap: anywhere;
}

.preflight-issue-evidence {
  border-block: 1px solid var(--border);
}

.preflight-issue-evidence summary {
  padding: var(--s3) 0;
  color: var(--ink);
  font-size: var(--fs-sm);
  cursor: pointer;
}

.preflight-issue-evidence summary span,
.preflight-issue-evidence time {
  color: var(--muted);
  font-size: var(--fs-xs);
}

.preflight-issue-evidence ul {
  display: grid;
  gap: var(--s3);
  margin: 0;
  padding: 0 0 var(--s3);
  list-style: none;
}

.preflight-issue-evidence li {
  padding-inline-start: var(--s3);
  border-inline-start: 2px solid var(--border);
  overflow-wrap: anywhere;
}

.preflight-issue-evidence li div {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 4px var(--s2);
  font-size: var(--fs-xs);
}

.preflight-issue-evidence li p {
  margin: 4px 0 0;
  color: var(--text);
  font-size: var(--fs-sm);
  line-height: 1.6;
}

.preflight-issue-footer,
.preflight-issue-decisions,
.preflight-issue-navigation {
  display: flex;
  align-items: center;
  gap: var(--s2);
}

.preflight-issue-footer {
  flex: none;
  flex-wrap: wrap;
  justify-content: space-between;
  margin-top: var(--s2);
  padding-top: var(--s3);
  border-top: 1px solid var(--border);
}

.preflight-issue-decisions {
  flex-wrap: wrap;
  justify-content: flex-end;
  margin-inline-start: auto;
}

.preflight-issue-navigation span {
  color: var(--muted);
  font-size: var(--fs-xs);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.preflight-issue-saved {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  color: var(--ok);
  font-size: var(--fs-xs);
}

@media (max-width: 560px) {
  .preflight-report-modal .creator-result-modal-head {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto;
    align-items: start;
    gap: var(--s2);
  }

  .preflight-issue-navigation {
    flex: 1;
    justify-content: space-between;
  }

  .preflight-issue-decisions {
    flex-basis: 100%;
  }
}

.preflight-ignored-note strong {
  color: var(--warn);
  font-size: var(--fs-sm);
}

.preflight-ignored-note p {
  margin: 0;
  color: var(--text);
  font-size: var(--fs-sm);
  line-height: 1.6;
}

/* 弹窗里的三类观众卡片恢复成浅色，单列纵向排 */
.preflight-audience-grid--modal {
  grid-template-columns: minmax(0, 1fr);
}

.preflight-audience-card {
  background: var(--surface);
  border-color: var(--border);
  border-top-color: var(--accent);
}

.preflight-audience-card[data-persona='TARGET'] {
  border-top-color: var(--warn);
}

.preflight-audience-card[data-persona='CORE_FAN'] {
  border-top-color: var(--ok);
}

.preflight-audience-card header span {
  color: var(--ink);
}

.preflight-audience-card header small {
  color: var(--muted);
}

.preflight-audience-card > p {
  color: var(--text);
}

.preflight-audience-card dl div {
  border-top-color: var(--border);
}

.preflight-audience-card dt {
  color: var(--accent);
}

.preflight-audience-card dd {
  color: var(--text);
}

.preflight-modal-status,
.preflight-result-dock.is-success {
  border-color: rgba(22, 128, 59, 0.22);
}

@media (max-width: 560px) {
  .preflight-hero h3 {
    font-size: var(--fs-2xl);
  }
}
</style>
