import { computed, reactive, ref, watch } from 'vue'
import type { Ref } from 'vue'
import { ApiError } from '@/shared/api/http'
import {
  cancelCreatorFeedbackFetch,
  chatCreatorFeedback,
  enqueueCreatorFeedbackFetch,
  getCurrentCreatorFeedbackFetch,
  getCreatorFeedback,
  getCreatorFeedbackClassification,
  getCreatorFeedbackDashboard,
  getCreatorFeedbackEvidenceIndexStatus,
  getCreatorFeedbackReport,
  importCreatorFeedbackFile,
  rebuildCreatorFeedbackEvidenceIndex,
  retryCreatorFeedbackClassification,
  saveCreatorFeedback,
} from '@/features/creator/api/creator'
import { creationKey } from '@/features/creator/api/creationProduction'
import type {
  CreatorFeedback,
  CreatorFeedbackChatPayload,
  CreatorFeedbackChatResult,
  CreatorFeedbackChatTurn,
  CreatorFeedbackDashboard,
  CreatorFeedbackEvidenceIndexResult,
  CreatorFeedbackEvidenceIndexStatus,
  CreatorFeedbackFetchJob,
  CreatorFeedbackFetchPayload,
  CreatorFeedbackFetchResult,
  CreatorFeedbackImportResult,
  CreatorFeedbackReport,
  CreatorFeedbackSavePayload,
} from '@/features/creator/types/creator'
import {
  clampScriptNumber,
  extractBvid,
  hasText,
} from '@/features/creator/composables/creatorWorkspaceUtils'

let turnCounter = 0
function nextTurnId() {
  return `turn-${Date.now()}-${++turnCounter}`
}

export function isActiveFeedbackFetch(job: CreatorFeedbackFetchJob | null | undefined) {
  return job?.status === 'QUEUED' || job?.status === 'RUNNING' || job?.status === 'IMPORTING'
}

export function useCreatorFeedback(
  selectedTaskId: Ref<string>,
  canEnterFeedback: Ref<boolean>,
  errorRef: Ref<string>,
  successRef: Ref<string>,
  onFeedbackReplaced: (taskId: string) => Promise<void>,
  isAnalyzingFeedback: Ref<boolean>,
) {
  let requestVersion = 0
  let fetchSubmission: { signature: string; key: string } | null = null

  // ── 状态 ──
  const feedback = ref<CreatorFeedback | null>(null)
  const feedbackDashboard = ref<CreatorFeedbackDashboard | null>(null)
  const isRetryingClassification = ref(false)
  const feedbackReport = ref<CreatorFeedbackReport | null>(null)
  const feedbackChatResult = ref<CreatorFeedbackChatResult | null>(null)
  const feedbackChatTurns = ref<CreatorFeedbackChatTurn[]>([])
  const feedbackFetchResult = ref<CreatorFeedbackFetchResult | null>(null)
  const feedbackFetchJob = ref<CreatorFeedbackFetchJob | null>(null)
  const feedbackImportFile = ref<File | null>(null)
  const feedbackImportWarnings = ref<string[]>([])
  const feedbackEvidenceIndexStatus = ref<CreatorFeedbackEvidenceIndexStatus | null>(null)
  const feedbackEvidenceIndexWarnings = ref<string[]>([])

  // forms
  const feedbackForm = reactive({
    commentSamples: '',
    danmakuSamples: '',
    extraContext: '',
  })

  const feedbackChatForm = reactive({ question: '' })

  const feedbackScriptForm = reactive({
    bvInput: '',
    maxComments: 50,
    maxRepliesPerComment: 20,
    maxDanmaku: 500,
    format: 'both' as 'json' | 'both',
  })
  const savedFeedbackFormSnapshot = ref(feedbackFormSnapshot())
  const submittedScriptFormSnapshot = reactive(currentFeedbackScriptForm())

  // UI
  const isFeedbackChatDrawerOpen = ref(false)

  // loading
  const isSavingFeedback = ref(false)
  const isImportingFeedback = ref(false)
  const isSubmittingFeedbackFetch = ref(false)
  const isStoppingFeedbackFetch = ref(false)
  const activeFeedbackFetch = computed(() => isActiveFeedbackFetch(feedbackFetchJob.value))
  const isFetchingFeedback = computed(() => isSubmittingFeedbackFetch.value || activeFeedbackFetch.value)
  const isAskingFeedbackChat = ref(false)
  const isRebuildingFeedbackEvidenceIndex = ref(false)
  const isLoadingFeedbackEvidenceIndexStatus = ref(false)

  // ── 计算 ──

  const hasFeedbackSampleInput = computed(
    () => hasText(feedbackForm.commentSamples) || hasText(feedbackForm.danmakuSamples),
  )

  const canRunFeedbackAnalyze = computed(() =>
    Boolean(
      canEnterFeedback.value &&
        !isSavingFeedback.value &&
        !isImportingFeedback.value &&
        !isFetchingFeedback.value &&
        !isAnalyzingFeedback.value &&
        (feedback.value ||
          (feedbackDashboard.value &&
            feedbackDashboard.value.commentCount + feedbackDashboard.value.danmakuCount > 0)),
    ),
  )

  const canAskFeedbackChat = computed(() =>
    Boolean(
      selectedTaskId.value &&
        feedbackReport.value &&
        hasText(feedbackChatForm.question) &&
        !isAskingFeedbackChat.value,
    ),
  )

  const feedbackDashboardWarnings = computed(() => {
    const warnings = [...feedbackImportWarnings.value, ...(feedbackDashboard.value?.warnings ?? [])]
    return Array.from(new Set(warnings))
  })

  const feedbackScriptBv = computed(() => extractBvid(feedbackScriptForm.bvInput))
  const hasUnsavedTaskFeedbackInput = computed(() =>
    Boolean(
      feedbackFormSnapshot() !== savedFeedbackFormSnapshot.value ||
        feedbackChatForm.question.trim() ||
        feedbackImportFile.value ||
        feedbackScriptFormSnapshot() !== JSON.stringify(submittedScriptFormSnapshot),
    ),
  )

  // ── 工具 ──
  function showError(error: unknown) {
    errorRef.value = error instanceof Error ? error.message : '请求失败'
  }

  function beginRequest() {
    errorRef.value = ''
    successRef.value = ''
  }

  function isCurrentRequest(taskId: string, version: number) {
    return selectedTaskId.value === taskId && requestVersion === version
  }

  function hasPendingFeedbackMutation() {
    return isSavingFeedback.value ||
      isImportingFeedback.value ||
      isFetchingFeedback.value ||
      isAnalyzingFeedback.value
  }

  async function optionalRequest<T>(request: () => Promise<T>): Promise<T | null> {
    try { return await request() } catch { return null }
  }

  async function refreshFeedbackClassification(signal: AbortSignal) {
    const taskId = selectedTaskId.value
    const version = requestVersion
    const snapshot = feedbackDashboard.value
    const current = snapshot?.classification
    if (!taskId || !snapshot || !current) return
    const stillCurrent = () =>
      !signal.aborted && isCurrentRequest(taskId, version) && feedbackDashboard.value === snapshot &&
      !isSavingFeedback.value && !isImportingFeedback.value && !isFetchingFeedback.value && !isRetryingClassification.value
    if (!stillCurrent()) return
    try {
      const status = await getCreatorFeedbackClassification(taskId, signal)
      if (!stillCurrent()) return
      if (!status || status.jobId !== current.jobId || status.classifiedCount !== current.classifiedCount) {
        const refreshed = await getCreatorFeedbackDashboard(taskId, signal)
        if (stillCurrent()) feedbackDashboard.value = refreshed
      } else if (status.status !== current.status) {
        feedbackDashboard.value = { ...snapshot, classification: status }
      }
    } catch (error) {
      if (stillCurrent() && error instanceof ApiError && error.status === 404) feedbackDashboard.value = null
      // 短时断线保留上次进度，由页面下一次轮询恢复。
    }
  }

  async function retryFeedbackClassification() {
    const taskId = selectedTaskId.value
    const snapshot = feedbackDashboard.value
    if (!taskId || !snapshot || snapshot.classification?.status !== 'USING_RULES' ||
        !canEnterFeedback.value || hasPendingFeedbackMutation() || isRetryingClassification.value) return
    const version = requestVersion
    isRetryingClassification.value = true
    beginRequest()
    try {
      const status = await retryCreatorFeedbackClassification(taskId)
      if (isCurrentRequest(taskId, version) && feedbackDashboard.value === snapshot) {
        feedbackDashboard.value = { ...snapshot, classification: status }
      }
    } catch (error) {
      if (isCurrentRequest(taskId, version)) showError(error)
    } finally {
      if (requestVersion === version) isRetryingClassification.value = false
    }
  }

  // ── 方法 ──

  /** 任务切换时按后端状态恢复反馈数据，避免页面表单成为第二份结果来源。 */
  async function loadFeedbackData(taskId: string, includeReport = false) {
    const version = requestVersion
    const originalJob = feedbackFetchJob.value
    // 先读作业回执。若采集已完成，后面的明细请求就能看到同一批已经提交的数据。
    const loadedJob = await optionalRequest(() => getCurrentCreatorFeedbackFetch(taskId))
    if (!isCurrentRequest(taskId, version) || feedbackFetchJob.value !== originalJob) return
    const loadedFeedback = await optionalRequest(() => getCreatorFeedback(taskId))
    if (!isCurrentRequest(taskId, version)) return
    feedback.value = loadedFeedback

    const loadedDashboard = await optionalRequest(() => getCreatorFeedbackDashboard(taskId))
    if (!isCurrentRequest(taskId, version)) return
    feedbackDashboard.value = loadedDashboard

    if (includeReport) {
      const loadedReport = await optionalRequest(() => getCreatorFeedbackReport(taskId))
      if (!isCurrentRequest(taskId, version)) return
      feedbackReport.value = loadedReport
    }
    if (feedbackFetchJob.value !== originalJob) return
    feedbackFetchJob.value = loadedJob ?? null
    feedbackFetchResult.value = loadedJob?.result ?? null
    feedbackImportWarnings.value = loadedJob?.result?.warnings ?? []
  }

  /** 从已填充的表单手动保存反馈样例 */
  async function submitFeedback(): Promise<CreatorFeedback | null> {
    const taskId = selectedTaskId.value
    if (!taskId || !canEnterFeedback.value || hasPendingFeedbackMutation()) return null
    const version = requestVersion
    isSavingFeedback.value = true
    beginRequest()
    try {
      const payload: CreatorFeedbackSavePayload = {}
      if (hasText(feedbackForm.commentSamples)) payload.commentSamples = feedbackForm.commentSamples
      if (hasText(feedbackForm.danmakuSamples)) payload.danmakuSamples = feedbackForm.danmakuSamples
      if (hasText(feedbackForm.extraContext)) payload.extraContext = feedbackForm.extraContext
      const result = await saveCreatorFeedback(taskId, payload)
      if (!isCurrentRequest(taskId, version)) return null
      feedback.value = result
      feedbackReport.value = null
      clearFeedbackChatState()
      feedbackDashboard.value = null
      feedbackFetchJob.value = null
      feedbackFetchResult.value = null
      fetchSubmission = null
      feedbackImportWarnings.value = []
      savedFeedbackFormSnapshot.value = feedbackFormSnapshot()
      return result
    } catch (error) {
      if (isCurrentRequest(taskId, version)) showError(error)
      return null
    } finally {
      if (requestVersion === version) isSavingFeedback.value = false
    }
  }

  function handleFeedbackFileChange(event: Event) {
    const input = event.target as HTMLInputElement
    feedbackImportFile.value = input.files?.[0] ?? null
    feedbackImportWarnings.value = []
  }

  async function importFeedbackFile(): Promise<CreatorFeedbackImportResult | null> {
    const taskId = selectedTaskId.value
    const file = feedbackImportFile.value
    if (!taskId || !canEnterFeedback.value || !file || hasPendingFeedbackMutation()) return null
    const version = requestVersion
    isImportingFeedback.value = true
    beginRequest()
    try {
      const result = await importCreatorFeedbackFile(taskId, file)
      if (!isCurrentRequest(taskId, version)) return null
      feedbackFetchResult.value = null
      feedbackFetchJob.value = null
      fetchSubmission = null
      feedbackReport.value = null
      clearFeedbackChatState()
      feedbackImportWarnings.value = result.warnings ?? []

      const loadedFeedback = await optionalRequest(() => getCreatorFeedback(taskId))
      if (!isCurrentRequest(taskId, version)) return null
      feedback.value = loadedFeedback

      const loadedDashboard = await optionalRequest(() => getCreatorFeedbackDashboard(taskId))
      if (!isCurrentRequest(taskId, version)) return null
      feedbackDashboard.value = loadedDashboard
      feedbackImportFile.value = null
      return result
    } catch (error) {
      if (isCurrentRequest(taskId, version)) showError(error)
      return null
    } finally {
      if (requestVersion === version) isImportingFeedback.value = false
    }
  }

  async function fetchFeedbackByBv() {
    const taskId = selectedTaskId.value
    if (!taskId || !canEnterFeedback.value || hasPendingFeedbackMutation()) return
    if (!feedbackScriptBv.value) {
      errorRef.value = '请先输入有效 BV 号或视频链接。'
      return
    }
    const version = requestVersion
    const previousJobId = feedbackFetchJob.value?.jobId
    const payload: CreatorFeedbackFetchPayload = {
      bvInput: feedbackScriptBv.value,
      maxComments: clampScriptNumber(feedbackScriptForm.maxComments, 0, 500),
      maxRepliesPerComment: clampScriptNumber(feedbackScriptForm.maxRepliesPerComment, 0, 100),
      maxDanmaku: clampScriptNumber(feedbackScriptForm.maxDanmaku, 0, 2000),
      format: feedbackScriptForm.format,
    }
    const signature = JSON.stringify(payload)
    const submission = fetchSubmission?.signature === signature ? fetchSubmission : { signature, key: creationKey() }
    fetchSubmission = submission
    const submittedForm = currentFeedbackScriptForm()
    isSubmittingFeedbackFetch.value = true
    beginRequest()
    try {
      const job = await enqueueCreatorFeedbackFetch(taskId, payload, submission.key).catch(async (error: unknown) => {
        if (!isCurrentRequest(taskId, version)) throw error
        const current = await optionalRequest(() => getCurrentCreatorFeedbackFetch(taskId))
        if (current && (current.jobId !== previousJobId || isActiveFeedbackFetch(current))) return current
        throw error
      })
      await applyFetchJob(taskId, version, job)
      if (!isCurrentRequest(taskId, version)) return
      Object.assign(submittedScriptFormSnapshot, submittedForm)
      fetchSubmission = null
    } catch (error) {
      if (isCurrentRequest(taskId, version)) showError(error)
    } finally {
      if (requestVersion === version) isSubmittingFeedbackFetch.value = false
    }
  }

  async function applyFetchJob(taskId: string, version: number, job: CreatorFeedbackFetchJob | null, signal?: AbortSignal) {
    const previous = feedbackFetchJob.value
    const stillCurrent = () =>
      !signal?.aborted && isCurrentRequest(taskId, version) && feedbackFetchJob.value === previous
    if (!stillCurrent()) return
    if (job?.jobId === previous?.jobId && job?.status === previous?.status) return

    const completed = job?.status === 'COMPLETED' ? job.result : null
    const replaced = !job || Boolean(completed && completed.commentCount + completed.danmakuCount > 0)
    if (replaced) {
      const [loadedFeedback, loadedDashboard] = await Promise.all([
        getCreatorFeedback(taskId, signal),
        job
          ? getCreatorFeedbackDashboard(taskId, signal)
          : optionalRequest(() => getCreatorFeedbackDashboard(taskId, signal)),
      ])
      if (!stillCurrent()) return
      feedback.value = loadedFeedback
      feedbackDashboard.value = loadedDashboard
      feedbackReport.value = null
      clearFeedbackChatState()
    }
    if (completed || !job) {
      feedbackFetchResult.value = completed
      feedbackImportWarnings.value = completed?.warnings ?? []
    }
    feedbackFetchJob.value = job
    if (replaced) await onFeedbackReplaced(taskId)
  }

  async function cancelFeedbackFetch() {
    const taskId = selectedTaskId.value
    const job = feedbackFetchJob.value
    if (!taskId || !job || !isActiveFeedbackFetch(job) || isStoppingFeedbackFetch.value) return
    const version = requestVersion
    isStoppingFeedbackFetch.value = true
    beginRequest()
    try {
      const stopped = await cancelCreatorFeedbackFetch(taskId, job.jobId)
      if (feedbackFetchJob.value?.jobId === job.jobId) await applyFetchJob(taskId, version, stopped)
    } catch (error) {
      if (isCurrentRequest(taskId, version)) showError(error)
    } finally {
      if (requestVersion === version) isStoppingFeedbackFetch.value = false
    }
  }

  watch([selectedTaskId, () => feedbackFetchJob.value?.jobId, activeFeedbackFetch], ([taskId, jobId, active], _, onCleanup) => {
    if (!taskId || !jobId || !active) return
    const controller = new AbortController()
    const version = requestVersion
    let timer: number
    async function refresh() {
      try {
        const current = await getCurrentCreatorFeedbackFetch(taskId, controller.signal)
        await applyFetchJob(taskId, version, current ?? null, controller.signal)
      } catch {
        // 连接恢复后继续查询原作业，短时断线不会再次提交读取。
      }
      if (!controller.signal.aborted) timer = window.setTimeout(refresh, 1600)
    }
    timer = window.setTimeout(refresh, 900)
    onCleanup(() => {
      controller.abort()
      window.clearTimeout(timer)
    })
  })

  function applyAnalysisResult(report: CreatorFeedbackReport) {
    feedbackReport.value = report
    clearFeedbackChatState()
  }

  async function askChat(): Promise<CreatorFeedbackChatResult | null> {
    const taskId = selectedTaskId.value
    if (!canAskFeedbackChat.value) return null
    const version = requestVersion
    const turn: CreatorFeedbackChatTurn = {
      id: nextTurnId(),
      question: feedbackChatForm.question.trim(),
      result: null,
      status: 'PENDING',
    }
    feedbackChatTurns.value = [...feedbackChatTurns.value, turn]
    feedbackChatForm.question = ''
    isAskingFeedbackChat.value = true
    beginRequest()

    try {
      const payload: CreatorFeedbackChatPayload = { question: turn.question }
      const result = await chatCreatorFeedback(taskId, payload)
      if (!isCurrentRequest(taskId, version)) return null
      updateFeedbackChatTurn(turn.id, { result, status: 'DONE' })
      feedbackChatResult.value = result
      return result
    } catch (error) {
      if (!isCurrentRequest(taskId, version)) return null
      const message = error instanceof Error ? error.message : String(error)
      updateFeedbackChatTurn(turn.id, { status: 'FAILED', errorMessage: message })
      showError(error)
      return null
    } finally {
      if (requestVersion === version) isAskingFeedbackChat.value = false
    }
  }

  function updateFeedbackChatTurn(turnId: string, patch: Partial<CreatorFeedbackChatTurn>) {
    feedbackChatTurns.value = feedbackChatTurns.value.map((t) =>
      t.id === turnId ? { ...t, ...patch } : t,
    )
  }

  function clearFeedbackChatState(clearQuestion = true) {
    feedbackChatTurns.value = []
    feedbackChatResult.value = null
    if (clearQuestion) feedbackChatForm.question = ''
  }

  async function loadEvidenceIndexStatus(): Promise<CreatorFeedbackEvidenceIndexStatus | null> {
    const taskId = selectedTaskId.value
    if (!taskId || isLoadingFeedbackEvidenceIndexStatus.value) return null
    const version = requestVersion
    isLoadingFeedbackEvidenceIndexStatus.value = true
    try {
      const result = await getCreatorFeedbackEvidenceIndexStatus(taskId)
      if (!isCurrentRequest(taskId, version)) return null
      feedbackEvidenceIndexStatus.value = result
      feedbackEvidenceIndexWarnings.value = []
      return result
    } catch (error) {
      if (isCurrentRequest(taskId, version)) showError(error)
      return null
    } finally {
      if (requestVersion === version) isLoadingFeedbackEvidenceIndexStatus.value = false
    }
  }

  async function rebuildEvidenceIndex(): Promise<CreatorFeedbackEvidenceIndexResult | null> {
    const taskId = selectedTaskId.value
    if (
      !taskId ||
      !canEnterFeedback.value ||
      hasPendingFeedbackMutation() ||
      isRebuildingFeedbackEvidenceIndex.value
    ) return null
    const version = requestVersion
    isRebuildingFeedbackEvidenceIndex.value = true
    beginRequest()
    try {
      const result = await rebuildCreatorFeedbackEvidenceIndex(taskId, {})
      if (!isCurrentRequest(taskId, version)) return null
      feedbackEvidenceIndexWarnings.value = result.warnings ?? []
      // 重建接口只返回本次处理统计，额外回读状态才能让弹窗展示最新的待索引和失败数量。
      const status = await optionalRequest(() => getCreatorFeedbackEvidenceIndexStatus(taskId))
      if (!isCurrentRequest(taskId, version)) return null
      if (status) {
        feedbackEvidenceIndexStatus.value = status
      }
      clearFeedbackChatState(false)
      successRef.value = '证据索引重建已触发，可在反馈分析弹窗查看最新状态。'
      return result
    } catch (error) {
      if (isCurrentRequest(taskId, version)) showError(error)
      return null
    } finally {
      if (requestVersion === version) isRebuildingFeedbackEvidenceIndex.value = false
    }
  }

  function resetFeedbackData() {
    requestVersion += 1
    feedback.value = null
    feedbackDashboard.value = null
    isRetryingClassification.value = false
    feedbackReport.value = null
    feedbackFetchResult.value = null
    feedbackFetchJob.value = null
    fetchSubmission = null
    feedbackImportFile.value = null
    feedbackImportWarnings.value = []
    feedbackEvidenceIndexStatus.value = null
    feedbackEvidenceIndexWarnings.value = []
    feedbackForm.commentSamples = ''
    feedbackForm.danmakuSamples = ''
    feedbackForm.extraContext = ''
    feedbackScriptForm.bvInput = ''
    feedbackScriptForm.maxComments = 50
    feedbackScriptForm.maxRepliesPerComment = 20
    feedbackScriptForm.maxDanmaku = 500
    feedbackScriptForm.format = 'both'
    savedFeedbackFormSnapshot.value = feedbackFormSnapshot()
    Object.assign(submittedScriptFormSnapshot, currentFeedbackScriptForm())
    isFeedbackChatDrawerOpen.value = false
    clearFeedbackChatState()
    isSavingFeedback.value = false
    isImportingFeedback.value = false
    isSubmittingFeedbackFetch.value = false
    isStoppingFeedbackFetch.value = false
    isAskingFeedbackChat.value = false
    isRebuildingFeedbackEvidenceIndex.value = false
    isLoadingFeedbackEvidenceIndexStatus.value = false
  }

  return {
    // 状态
    feedback, feedbackDashboard, feedbackReport, isRetryingClassification,
    feedbackChatResult, feedbackChatTurns, feedbackFetchResult, feedbackFetchJob,
    feedbackImportFile, feedbackImportWarnings,
    feedbackEvidenceIndexStatus, feedbackEvidenceIndexWarnings,
    feedbackForm, feedbackChatForm, feedbackScriptForm,
    isFeedbackChatDrawerOpen,
    isSavingFeedback, isImportingFeedback, isFetchingFeedback, isSubmittingFeedbackFetch, isStoppingFeedbackFetch,
    isAnalyzingFeedback, isAskingFeedbackChat,
    isRebuildingFeedbackEvidenceIndex, isLoadingFeedbackEvidenceIndexStatus,
    // 计算
    hasFeedbackSampleInput, canRunFeedbackAnalyze, canAskFeedbackChat,
    feedbackDashboardWarnings, feedbackScriptBv, hasUnsavedTaskFeedbackInput,
    // 方法
    loadFeedbackData, resetFeedbackData, submitFeedback,
    refreshFeedbackClassification, retryFeedbackClassification,
    handleFeedbackFileChange, importFeedbackFile,
    fetchFeedbackByBv, cancelFeedbackFetch, applyAnalysisResult, askChat,
    loadEvidenceIndexStatus, rebuildEvidenceIndex,
  }

  function feedbackFormSnapshot() {
    return JSON.stringify({
      commentSamples: feedbackForm.commentSamples,
      danmakuSamples: feedbackForm.danmakuSamples,
      extraContext: feedbackForm.extraContext,
    })
  }

  function feedbackScriptFormSnapshot() {
    return JSON.stringify(currentFeedbackScriptForm())
  }

  function currentFeedbackScriptForm() {
    // BV 号由已绑定的视频回填，只有这里可编辑的读取选项才算未保存输入。
    return {
      maxComments: feedbackScriptForm.maxComments,
      maxRepliesPerComment: feedbackScriptForm.maxRepliesPerComment,
      maxDanmaku: feedbackScriptForm.maxDanmaku,
      format: feedbackScriptForm.format,
    }
  }
}
