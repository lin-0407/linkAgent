<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import {
  ArrowLeft,
  ArrowRight,
  Check,
  ChevronDown,
  CircleAlert,
  Download,
  Film,
  LoaderCircle,
  Paperclip,
  Pencil,
  Play,
  RotateCw,
  SlidersHorizontal,
  X,
} from '@lucide/vue'
import { createInteractiveTask, getInteractiveTask, uploadContextDocuments } from '@/features/creator/api/creator'
import { executionDownload } from '@/features/creator/api/creationProduction'
import { useVideoDrafts } from '@/features/creator/composables/useVideoDrafts'
import { useCreationAssets } from '@/features/creator/composables/useCreationAssets'
import { formatVideoTimecode } from '@/features/creator/composables/creatorWorkspaceUtils'
import { useCreatorStore } from '@/features/creator/stores/creatorStore'
import { errorText } from '@/shared/utils/error'
import type { CreatorProjectName, InteractiveTask } from '@/features/creator/types/creator'
import type { CreationAsset, DraftForScreening, VideoDraft } from '@/features/creator/types/creationProduction'
import type { ScreeningDraftEdit } from '@/features/creator/types/media'

const MAX_REVISION_CHARS = 8000

const props = withDefaults(
  defineProps<{
    resumeTaskId?: string
    taskTitle?: string
    preferredDraftId?: string
    hasScreeningWorkspace?: boolean
    mediaEnabled?: boolean
    skippingToPreflight?: boolean
  }>(),
  { resumeTaskId: '', taskTitle: '', preferredDraftId: '', hasScreeningWorkspace: false, mediaEnabled: false, skippingToPreflight: false },
)
const emit = defineEmits<{
  taskCreated: [taskId: string]
  pendingUploadChange: [pending: boolean]
  confirmed: [taskId: string]
  skipToPreflight: [taskId: string]
  sendToScreening: [taskId: string, draft: DraftForScreening]
  returnToScreening: [taskId: string]
  rename: [project: CreatorProjectName]
}>()
const AiCreationConsole = defineAsyncComponent(() => import('./AiCreationConsole.vue'))
const store = useCreatorStore()
const taskId = ref(''),
  task = ref<InteractiveTask | null>(null)
const idea = ref(store.newInteractiveTaskDraft.idea),
  feedback = ref('')
const budget = ref<number | ''>(store.newVideoCreationDraft ? store.newVideoCreationDraft.budgetLimitCny ?? '' : 20),
  duration = ref<number | ''>(store.newVideoCreationDraft
    ? store.newVideoCreationDraft.targetDurationMs == null ? '' : store.newVideoCreationDraft.targetDurationMs / 1000
    : 60),
  working = ref(false),
  restoring = ref(false),
  restoreError = ref(''),
  localError = ref('')
const advanced = ref(false),
  selectedDraftId = ref<string | null>(null),
  previewUrl = ref(''),
  previewPoster = ref(''),
  previewError = ref(''),
  previewLoading = ref(false),
  playbackSeconds = ref<number | null>(null),
  player = ref<HTMLVideoElement | null>(null)
const downloadName = ref(''),
  downloadError = ref('')
const files = ref<File[]>([]),
  uploadInput = ref<HTMLInputElement | null>(null),
  conversation = ref<HTMLElement | null>(null)
const dragDepth = ref(0)
const planningButton = ref<HTMLButtonElement | null>(null)
const planningUploading = ref(false)
const confirmEnding = ref(false)
const audioRoles = ref<Record<string, 'MUSIC' | 'NARRATION'>>({})
const p = useVideoDrafts(taskId),
  library = useCreationAssets(taskId)
const { workspace, latest, running, busy, loading, error, pendingSubmission } = p
const savedRevision = computed(() => store.videoRevisionDrafts[taskId.value])
const selected = computed(() => {
  const draftId = selectedDraftId.value ?? (savedRevision.value?.baseDraftId || workspace.value?.currentScreeningDraftId)
  return workspace.value?.versions.find((version) => version.draftId === draftId) ?? latest.value
})
const selectedDraftIsInScreening = computed(() =>
  Boolean(selected.value && selected.value.draftId === workspace.value?.currentScreeningDraftId),
)
const revisionBase = computed(() => {
  const pinned = savedRevision.value?.baseDraftId
  return pinned ? workspace.value?.versions.find((draft) => draft.draftId === pinned) ?? null : latest.value
})
const revisionBaseUnavailable = computed(() => Boolean(savedRevision.value?.baseDraftId && workspace.value && !revisionBase.value))
const screeningEdits = computed(() =>
  [...(savedRevision.value?.screeningEdits[revisionBase.value?.draftId ?? ''] ?? [])]
    .sort((first, next) => first.startMs - next.startMs || first.endMs - next.endMs),
)
const revisionInstruction = computed(() => {
  const edits = screeningEdits.value.map((edit) =>
    `${editRange(edit)} ${edit.title}\n${edit.action}\n完成标准 ${edit.targetOutcome}`,
  )
  return [feedback.value.trim(), edits.length ? `试映修改\n${edits.join('\n\n')}` : ''].filter(Boolean).join('\n\n')
})
const revisionNotes = computed(() => (workspace.value?.versions ?? []).filter((version) => version.instruction).reverse())
const heading = computed(
  () => props.taskTitle || (task.value ? task.value.taskName || '视频初稿' : '新建视频'),
)
const selectedAssetIds = ref<string[]>([])
const availableAssets = computed(() => library.assets.value.filter(
  (asset) => asset.status === 'READY' && !(asset.metadata.generated as { kind?: string } | undefined)?.kind,
))
const selectedAssets = computed(() => availableAssets.value.filter((asset) => selectedAssetIds.value.includes(asset.assetId)))
const tooManyAssets = computed(() => selectedAssets.value.length > 32)
let assetSelectionTaskId = '', knownReadyAssetIds = new Set<string>()

function syncAssetSelection() {
  const id = taskId.value
  if (!id) return
  const readyIds = availableAssets.value.map((asset) => asset.assetId)
  if (assetSelectionTaskId !== id) {
    selectedAssetIds.value = (store.videoCreationAssetSelections[id] ?? readyIds).filter((assetId) => readyIds.includes(assetId))
    assetSelectionTaskId = id
  } else {
    selectedAssetIds.value = [...new Set([
      ...selectedAssetIds.value.filter((assetId) => readyIds.includes(assetId)),
      ...readyIds.filter((assetId) => !knownReadyAssetIds.has(assetId)),
    ])]
  }
  knownReadyAssetIds = new Set(readyIds)
  saveAssetSelection()
}
function saveAssetSelection() {
  if (taskId.value) store.setVideoCreationAssets(taskId.value, selectedAssetIds.value)
}
watch(library.assets, () => {
  // 等首次真实素材读取完成再恢复选择，切任务时的空数组不能覆盖该任务的本机选择。
  if (assetSelectionTaskId === taskId.value) syncAssetSelection()
}, { flush: 'sync' })
const pendingUpload = computed(
  () => files.value.length > 0 || library.busy.value || working.value || planningUploading.value,
)
const editingLocked = computed(
  () =>
    working.value ||
    busy.value ||
    restoring.value ||
    !!restoreError.value ||
    loading.value ||
    props.skippingToPreflight,
)
const locked = computed(() => editingLocked.value || running.value)
const waiting = computed(() => latest.value?.status === 'WAITING_USER')
const preparation = computed(() => workspace.value?.preparation ?? null)
const composition = computed(() => {
  const execution = latest.value?.execution
  return preparation.value?.phase === 'COMPOSITION' && (!execution || ['QUEUED', 'SAMPLE'].includes(execution.stage))
})
const retryingCancelled = computed(() => latest.value?.status === 'CANCELLED' &&
  revisionBase.value?.draftId === latest.value.draftId)
const canStart = computed(
  () =>
    !locked.value && !pendingSubmission.value && !tooManyAssets.value && !revisionBaseUnavailable.value &&
    (taskId.value
      ? !latest.value || ['COMPLETED', 'CANCELLED'].includes(latest.value.status)
      : idea.value.trim().length > 0) &&
    (retryingCancelled.value || !latest.value || !!revisionInstruction.value) &&
    revisionInstruction.value.length <= MAX_REVISION_CHARS,
)
const phases = ['整理内容与分镜', '制作与合成', '初稿可看']
const phaseIndex = computed(() => {
  if (latest.value?.status === 'PREPARING') return composition.value ? 1 : 0
  if (latest.value?.status === 'EXECUTING') return 1
  return -1
})
const budgetSummary = computed(() => workspace.value?.runtime.budget)
const moneyFormatter = new Intl.NumberFormat('zh-CN', {
  style: 'currency',
  currency: 'CNY',
  minimumFractionDigits: 2,
  maximumFractionDigits: 6,
})
const latestPlayable = computed(() => workspace.value?.versions.find((version) => version.execution?.previewAvailable))
const previewQualityIssues = computed(
  () => selected.value?.execution?.quality?.filter((issue) => issue.message) ?? [],
)
const submitLabel = computed(() => {
  if (working.value || busy.value) return '正在准备制作…'
  if (retryingCancelled.value) return latestPlayable.value ? '重新制作' : '重新制作初稿'
  return latest.value ? '制作新版' : '制作第一版'
})
let generation = 0,
  previewGeneration = 0,
  disposed = false
let previewRetried = false
let resumePlaybackAt = 0

function statusLabel(version: VideoDraft) {
  switch (version.status) {
    case 'PREPARING':
      if (composition.value && preparation.value?.draftId === version.draftId) return '分镜已完成，等待合成'
      return preparation.value?.draftId === version.draftId && preparation.value.status === 'QUEUED'
        ? '等待分镜准备'
        : '正在整理内容与分镜'
    case 'EXECUTING':
      switch (version.execution?.stage) {
        case 'VOICE': return '正在制作配音与字幕'
        case 'VIDEO': return '正在准备视频画面'
        case 'SAMPLE':
        case 'FULL': return '正在合成视频'
        default: return '正在制作视频'
      }
    case 'WAITING_USER': return composition.value && preparation.value?.draftId === version.draftId ? '合成暂停' : '制作暂停'
    case 'CANCEL_REQUESTED': return '正在结束制作'
    case 'COMPLETED': return version.execution?.previewAvailable ? '可以观看' : '初稿文件不可用'
    case 'CANCELLED': return '制作已结束'
    default: return '正在读取制作状态'
  }
}

function selectVersion(draftId: string) {
  // 选中旧版时保持正在看的版本。回到最新版后才继续跟随制作状态。
  selectedDraftId.value = draftId === latest.value?.draftId ? '' : draftId
}

function chooseRevisionBase(draft: VideoDraft) {
  store.setVideoRevisionBase(taskId.value, draft.draftId === latest.value?.draftId ? '' : draft.draftId)
  selectVersion(draft.draftId)
}

function removeScreeningEdit(editTaskId: string) {
  if (!taskId.value || !revisionBase.value) return
  store.setVideoScreeningEdits(taskId.value, revisionBase.value.draftId,
    screeningEdits.value.filter((edit) => edit.editTaskId !== editTaskId))
}

function sendSelectedDraft() {
  const draft = selected.value
  if (!taskId.value || !workspace.value || !draft?.execution?.previewAvailable || draft.status !== 'COMPLETED') return
  if (selectedDraftIsInScreening.value) {
    emit('returnToScreening', taskId.value)
    return
  }
  emit('sendToScreening', taskId.value, {
    draftId: draft.draftId,
    version: draft.version,
    workspaceRevision: workspace.value.runtime.workspaceRevision,
  })
}

function durationLabel(seconds: number) {
  const rounded = Math.floor(seconds)
  return `${Math.floor(rounded / 60)}:${String(rounded % 60).padStart(2, '0')}`
}

function editRange(edit: ScreeningDraftEdit) {
  return `${formatVideoTimecode(edit.startMs)}–${formatVideoTimecode(edit.endMs)}`
}

function savedVideoSettings(id = taskId.value || props.resumeTaskId) {
  return id ? store.videoCreationDrafts[id] : store.newVideoCreationDraft
}
function saveVideoSettings() {
  // 空输入也保留，不能因另一项尚未填写就丢掉刚改的预算，或刷新后擅自恢复默认金额。
  const amount = budget.value === '' ? null : Number(budget.value)
  const seconds = duration.value === '' ? null : Number(duration.value)
  if ((amount !== null && !Number.isFinite(amount)) ||
      (seconds !== null && !Number.isFinite(seconds))) return
  store.setVideoCreationDraft(taskId.value || props.resumeTaskId || null, {
    budgetLimitCny: amount,
    targetDurationMs: seconds === null ? null : Math.round(seconds * 1000),
  })
}

watch(pendingUpload, (value) => emit('pendingUploadChange', value), { immediate: true })
watch(idea, (value) => {
  if (!taskId.value) store.setNewInteractiveTaskDraft(value, '未分类')
})
watch(feedback, (value) => {
  if (taskId.value) store.setInteractiveTaskDraft(taskId.value, { feedbackDraft: value })
})
watch(latest, async (value, previous) => {
  const changed = value?.draftId !== previous?.draftId || value?.status !== previous?.status
  const element = conversation.value
  const following = !element || element.scrollHeight - element.scrollTop - element.clientHeight < 80
  if (
    value?.targetDurationMs && !savedVideoSettings() &&
    (value.draftId !== previous?.draftId ||
      (value.status === 'COMPLETED' && previous?.status !== 'COMPLETED'))
  )
    duration.value = value.targetDurationMs / 1000
  if (value?.draftId !== previous?.draftId || !value || ['COMPLETED', 'CANCELLED', 'CANCEL_REQUESTED'].includes(value.status))
    confirmEnding.value = false
  if (!changed || (!following && value?.draftId === previous?.draftId)) return
  await nextTick()
  conversation.value?.scrollTo({ top: conversation.value.scrollHeight })
})
watch(
  () => props.resumeTaskId,
  (id) => {
    if (id === taskId.value) return
    void restoreTask(id)
  },
  { immediate: true },
)
watch(
  () => workspace.value?.runtime.budget?.limitCny,
  (value) => {
    if (value != null && !savedVideoSettings()) budget.value = Number(value)
  },
)
watch(
  [taskId, () => selected.value?.draftId, () => selected.value?.execution?.executionId, () => selected.value?.execution?.previewAvailable],
  () => {
    previewRetried = false
    resumePlaybackAt = 0
    downloadError.value = ''
    void loadPreview()
  },
)

async function restoreTask(id = props.resumeTaskId) {
  const token = ++generation
  taskId.value = ''
  task.value = null
  feedback.value = ''
  files.value = []
  audioRoles.value = {}
  selectedDraftId.value = props.preferredDraftId || null
  selectedAssetIds.value = []
  assetSelectionTaskId = ''
  knownReadyAssetIds = new Set()
  restoreError.value = ''
  localError.value = ''
  restoring.value = !!id
  const settings = savedVideoSettings(id)
  budget.value = settings ? settings.budgetLimitCny ?? '' : 20
  duration.value = settings ? (settings.targetDurationMs == null ? '' : settings.targetDurationMs / 1000) : 60
  if (!id) {
    idea.value = store.newInteractiveTaskDraft.idea
    return
  }
  try {
    const restored = await getInteractiveTask(id)
    if (token !== generation || disposed) return
    task.value = restored
    taskId.value = id
    idea.value = restored.idea
    feedback.value = store.interactiveTaskDrafts[id]?.feedbackDraft ?? ''
    await library.refresh()
    if (token === generation && !disposed) syncAssetSelection()
  } catch (reason) {
    if (token === generation && !disposed) restoreError.value = errorText(reason, '创作恢复失败')
  } finally {
    if (token === generation && !disposed) restoring.value = false
  }
}

async function returnFromPlanning() {
  advanced.value = false
  planningUploading.value = false
  await nextTick()
  planningButton.value?.focus()
}

async function ensureTask() {
  if (taskId.value) return taskId.value
  const created = await createInteractiveTask({ idea: idea.value.trim(), videoType: '未分类' })
  if (disposed) return ''
  // 任务创建与费用受理是两步；先迁移输入，接口失败后仍能恢复刚才选择的金额。
  if (store.newVideoCreationDraft)
    store.setVideoCreationDraft(created.taskId, store.newVideoCreationDraft)
  task.value = created
  taskId.value = created.taskId
  store.clearNewInteractiveTaskDraft()
  emit('taskCreated', created.taskId)
  return created.taskId
}
function selectFiles(event: Event) {
  const input = event.target as HTMLInputElement
  addFiles(Array.from(input.files ?? []))
  input.value = ''
}
function kind(file: File): CreationAsset['kind'] | null {
  if (file.type.startsWith('image/') || /\.(png|jpe?g|webp)$/i.test(file.name)) return 'IMAGE'
  if (file.type.startsWith('video/') || /\.(mp4|mov|webm)$/i.test(file.name)) return 'VIDEO_CLIP'
  if (file.type.startsWith('audio/') || /\.(wav|mp3|m4a|flac)$/i.test(file.name)) return 'MUSIC'
  return null
}
const fileKey = (file: File) => `${file.name}:${file.size}:${file.lastModified}`
function addFiles(incoming: File[]) {
  if (locked.value) return
  const known = new Set(files.value.map(fileKey))
  const rejected: string[] = []
  for (const file of incoming) {
    if (known.has(fileKey(file))) continue
    if (!file.size || (!kind(file) && !/\.(pdf|docx|txt|md|html)$/i.test(file.name))) {
      rejected.push(file.name)
      continue
    }
    files.value.push(file)
    known.add(fileKey(file))
  }
  localError.value = rejected.length ? `以下文件为空或格式不受支持。${rejected.join('、')}` : ''
}

function removeFile(file: File) {
  files.value = files.value.filter((item) => item !== file)
  delete audioRoles.value[fileKey(file)]
}

function onDragEnter(event: DragEvent) {
  if (!locked.value && event.dataTransfer?.types.includes('Files')) dragDepth.value++
}

function onDragOver(event: DragEvent) {
  if (!event.dataTransfer?.types.includes('Files')) return
  event.preventDefault()
  event.dataTransfer.dropEffect = locked.value ? 'none' : 'copy'
}

function onDrop(event: DragEvent) {
  dragDepth.value = 0
  if (!event.dataTransfer?.files.length) return
  event.preventDefault()
  addFiles(Array.from(event.dataTransfer.files))
}

async function makeVideo() {
  if (!canStart.value) return
  const inputBase = revisionBase.value?.draftId ?? null
  const instruction = revisionInstruction.value
  working.value = true
  localError.value = ''
  const token = generation
  const check = () => {
    if (disposed || token !== generation) throw new DOMException('任务已切换', 'AbortError')
  }
  try {
    const id = await ensureTask()
    check()
    if (!id) return
    const uploadedAssets: { file: File; assetId: string }[] = []
    for (const file of [...files.value]) {
      const assetKind = audioRoles.value[fileKey(file)] ?? kind(file)
      if (assetKind) {
        const assetId = await library.upload(file, assetKind)
        check()
        if (library.error.value) throw new Error(library.error.value)
        if (!assetId) throw new Error(`素材“${file.name}”的上传结果未确认，请重试`)
        uploadedAssets.push({ file, assetId })
      } else {
        task.value = await uploadContextDocuments(id, [file])
        check()
        files.value = files.value.filter((pending) => pending !== file)
      }
    }
    await library.refresh()
    check()
    syncAssetSelection()
    const deadline = Date.now() + 180000
    // 只等待这次明确添加的素材，历史失败或未完成的上传不应永久锁住整个任务。
    while (library.assets.value.some((asset) =>
      uploadedAssets.some((uploaded) => uploaded.assetId === asset.assetId) && !['READY', 'CANCELLED', 'FAILED'].includes(asset.status),
    )) {
      if (Date.now() > deadline) throw new Error('素材仍在准备，进度已保存。准备完成后可继续制作。')
      await new Promise((resolve) => setTimeout(resolve, 1000))
      check()
      await library.refresh()
      check()
    }
    for (const { file, assetId } of uploadedAssets) {
      const asset = library.assets.value.find((item) => item.assetId === assetId)
      // 未成功的文件继续留在输入区，重试或明确移除前不能悄悄漏用。
      if (asset?.status !== 'READY')
        throw new Error(`素材“${file.name}”未准备完成：${asset?.failureMessage || '已取消或暂不可用，请重试或移除文件'}`)
      if (!selectedAssetIds.value.includes(assetId)) selectedAssetIds.value.push(assetId)
      files.value = files.value.filter((pending) => pending !== file)
    }
    saveAssetSelection()
    await p.refresh()
    check()
    if (!workspace.value) throw new Error(error.value || '制作工作区读取失败，请重试')
    if (revisionBaseUnavailable.value || inputBase !== (revisionBase.value?.draftId ?? null)) {
      throw new Error('项目已更新，请确认改版依据后重试')
    }
    if (tooManyAssets.value) throw new Error('本次素材超过32份，请在已提供的素材中取消部分选择后再制作')
    const success = await p.start({
      expectedWorkspaceRevision: workspace.value.runtime.workspaceRevision,
      baseDraftId: inputBase,
      instruction,
      budgetLimitCny: Number(budget.value),
      targetDurationMs: Math.round(Number(duration.value) * 1000),
      assetIds: selectedAssets.value.map((asset) => asset.assetId),
    })
    check()
    if (success) {
      feedback.value = ''
      if (inputBase && savedRevision.value?.screeningEdits[inputBase]?.length) store.setVideoScreeningEdits(id, inputBase, [])
      if (savedRevision.value?.baseDraftId) store.setVideoRevisionBase(id, '')
      selectedDraftId.value = ''
    }
  } catch (reason) {
    if (!disposed && token === generation) localError.value = errorText(reason, '视频制作未能开始')
  } finally {
    if (!disposed && token === generation) working.value = false
  }
}
async function loadPreview() {
  const token = ++previewGeneration,
    version = selected.value,
    id = taskId.value
  previewUrl.value = ''
  previewPoster.value = ''
  previewError.value = ''
  playbackSeconds.value = null
  previewLoading.value = !!id && !!version?.execution?.previewAvailable
  if (!id || !version?.execution?.previewAvailable) return
  const executionId = version.execution.executionId
  // 封面属于可选的预览资源，它读不到时仍应加载视频。
  void executionDownload(id, executionId, 'cover.png').then(({ url }) => {
    if (token === previewGeneration && !disposed) previewPoster.value = url
  }).catch(() => {})
  try {
    const signed = await executionDownload(id, executionId, 'video.mp4')
    if (token === previewGeneration && !disposed) {
      previewUrl.value = signed.url
    }
  } catch (reason) {
    if (token === previewGeneration && !disposed)
      previewError.value = errorText(reason, '视频暂时无法加载，可重试')
  } finally {
    if (token === previewGeneration && !disposed) previewLoading.value = false
  }
}
async function onPlaybackError(event: Event) {
  if (event.currentTarget !== player.value) return
  if (previewRetried) {
    previewUrl.value = ''
    previewError.value = '视频加载失败，请重新加载视频。'
    return
  }
  previewRetried = true
  resumePlaybackAt = player.value?.currentTime ?? 0
  await loadPreview()
}
function onVideoMetadata() {
  const video = player.value
  if (!video || !Number.isFinite(video.duration)) return
  playbackSeconds.value = video.duration
  if (resumePlaybackAt > 0) {
    video.currentTime = Math.min(resumePlaybackAt, video.duration)
    resumePlaybackAt = 0
  }
}

function retryPreview() {
  previewRetried = false
  void loadPreview()
}

async function endDraft() {
  confirmEnding.value = false
  await p.cancel()
}

async function continueDraft() {
  confirmEnding.value = false
  await p.resume()
}

async function download(name: string) {
  const version = selected.value
  const id = taskId.value
  if (!version?.execution || downloadName.value) return
  downloadName.value = name
  downloadError.value = ''
  try {
    const signed = await executionDownload(id, version.execution.executionId, name)
    if (disposed) return
    const link = document.createElement('a')
    link.href = signed.url
    link.target = '_blank'
    link.rel = 'noopener'
    link.download = name
    link.click()
  } catch (reason) {
    if (!disposed && id === taskId.value && version.draftId === selected.value?.draftId)
      downloadError.value = errorText(reason, '下载失败，请重试')
  } finally {
    downloadName.value = ''
  }
}
function beforeUnload(event: BeforeUnloadEvent) {
  if (pendingUpload.value) {
    event.preventDefault()
    event.returnValue = ''
  }
}
window.addEventListener('beforeunload', beforeUnload)
onBeforeUnmount(() => {
  disposed = true
  generation++
  previewGeneration++
  window.removeEventListener('beforeunload', beforeUnload)
  emit('pendingUploadChange', false)
})
</script>

<template>
  <div v-if="advanced" class="video-chat-advanced">
    <button type="button" class="vc-action" @click="returnFromPlanning">
      <ArrowLeft :size="16" aria-hidden="true" />返回视频创作
    </button>
    <AiCreationConsole
      :resume-task-id="taskId"
      :skipping-to-preflight="skippingToPreflight"
      @task-created="emit('taskCreated', $event)"
      @confirmed="emit('confirmed', $event)"
      @skip-to-preflight="emit('skipToPreflight', $event)"
      @pending-upload-change="planningUploading = $event"
    />
  </div>

  <section v-else class="video-chat" aria-labelledby="vc-heading">
    <header class="vc-header">
      <div class="vc-title">
        <div class="vc-title-row">
          <h1 id="vc-heading" :title="heading">{{ heading }}</h1>
          <button v-if="taskId && task" type="button" class="vc-rename" aria-label="重命名项目" title="重命名项目"
            @click="emit('rename', { taskId, taskName: heading })">
            <Pencil :size="16" :stroke-width="1.7" aria-hidden="true" />
          </button>
        </div>
        <p v-if="!resumeTaskId && !task">写下想做的内容，先制作一版可以观看的视频。</p>
        <p v-else-if="restoring || loading" role="status">正在恢复作品…</p>
      </div>
      <div class="vc-header-tools">
        <a v-if="latest" class="vc-action vc-preview-jump" href="#video-monitor">
          <Film :size="16" aria-hidden="true" />查看预览
        </a>
        <button
          v-if="taskId && mediaEnabled"
          type="button"
          class="vc-action"
          :disabled="hasScreeningWorkspace ? editingLocked : locked"
          @click="hasScreeningWorkspace ? emit('returnToScreening', taskId) : emit('skipToPreflight', taskId)"
        >
          {{ hasScreeningWorkspace ? '返回成片试映' : '已有成片' }}
        </button>
        <button
          ref="planningButton"
          type="button"
          class="vc-action"
          :disabled="locked"
          @click="advanced = true"
        >
          <SlidersHorizontal :size="15" aria-hidden="true" />策划工具
        </button>
      </div>
    </header>

    <div v-if="restoreError" class="vc-notice is-error" role="alert">
      <CircleAlert :size="17" aria-hidden="true" />
      <p>{{ restoreError }}</p>
      <button type="button" class="vc-action" @click="restoreTask()">
        <RotateCw :size="15" aria-hidden="true" />重新读取
      </button>
    </div>

    <div class="vc-grid">
      <section class="vc-panel vc-compose" aria-labelledby="vc-compose-heading">
        <header class="vc-panel-header">
          <h2 id="vc-compose-heading">{{ latest ? '修改意见' : '创作稿' }}</h2>
          <div v-if="revisionBase || revisionBaseUnavailable" class="vc-revision-base">
            <span v-if="revisionBase" class="vc-meta">新版基于 V{{ revisionBase.version }}</span>
            <button v-if="latest && revisionBase?.draftId !== latest.draftId" type="button"
              class="vc-text-action" :disabled="locked" @click="chooseRevisionBase(latest)">
              改用最新版 V{{ latest.version }}
            </button>
          </div>
        </header>

        <section v-if="pendingSubmission" class="vc-recovery" aria-label="待确认的制作提交">
          <div role="status">
            <h3>制作请求待确认</h3>
            <p>重试会沿用原要求和 {{ moneyFormatter.format(pendingSubmission.input.budgetLimitCny) }} 的累计预算。</p>
          </div>
          <p v-if="error" class="vc-recovery-error" role="alert">{{ error }}</p>
          <div class="vc-recovery-actions">
            <button type="button" class="vc-action is-continue" :disabled="busy || working" @click="p.retrySubmission">
              <RotateCw :size="15" aria-hidden="true" />重试同一次提交
            </button>
          </div>
        </section>
        <section v-else-if="latest && waiting" class="vc-recovery" aria-label="制作需要处理">
          <div role="status">
            <h3>V{{ latest.version }} {{ composition ? '合成暂停' : '制作暂停' }}</h3>
            <p v-if="latest.message">{{ latest.message }}</p>
            <p v-if="composition">本版分镜已完成并保存。</p>
            <p v-else-if="preparation?.savedScenes">已保存 {{ preparation.savedScenes }} 幕分镜。</p>
            <p v-if="preparation?.blocker && preparation.blocker !== latest.message">{{ preparation.blocker }}</p>
            <p v-if="preparation?.resumable && budgetSummary" id="vc-resume-budget">
              本版继续沿用已确认的 {{ moneyFormatter.format(budgetSummary.limitCny) }} 累计预算。
            </p>
          </div>
          <p v-if="error" class="vc-recovery-error" role="alert">{{ error }}</p>
          <div v-if="confirmEnding" class="vc-ending">
            <p>结束 V{{ latest.version }} 的制作？已发生的费用仍会计入预算。</p>
            <div>
              <button type="button" class="vc-action" @click="confirmEnding = false">返回</button>
              <button type="button" class="vc-action is-destructive" :disabled="busy" @click="endDraft">确认结束制作</button>
            </div>
          </div>
          <div v-else class="vc-recovery-actions">
            <button
              v-if="preparation?.resumable"
              type="button"
              class="vc-action is-continue"
              :disabled="busy"
              aria-describedby="vc-resume-budget"
              @click="continueDraft"
            >{{ composition ? '继续合成' : '继续本版' }}<ArrowRight :size="15" aria-hidden="true" /></button>
            <button type="button" class="vc-action" :disabled="busy" @click="confirmEnding = true">结束本次制作</button>
          </div>
        </section>

        <details v-if="task" class="vc-history" :open="!screeningEdits.length">
          <summary><ChevronDown :size="15" aria-hidden="true" />{{ latest ? '修改记录' : '创作要求' }}</summary>
          <div ref="conversation" class="vc-notes" aria-label="已保存的创作要求">
            <article class="vc-note">
              <h3>原始想法</h3>
              <p>{{ task.idea }}</p>
            </article>
            <article v-for="version in revisionNotes" :key="version.draftId" class="vc-note">
              <h3>V{{ version.version }} 的修改意见</h3>
              <p>{{ version.instruction }}</p>
            </article>
          </div>
        </details>

        <form class="vc-form" @submit.prevent="makeVideo">
          <p v-if="revisionBaseUnavailable" class="vc-field-error" role="status">暂时无法读取选中的初稿。</p>
          <details v-if="screeningEdits.length" class="vc-screening-edits" open>
            <summary>
              <ChevronDown :size="15" aria-hidden="true" />
              <span>试映修改</span><small>{{ screeningEdits.length }} 项</small>
            </summary>
            <ul aria-label="带入的试映修改" tabindex="0">
              <li v-for="edit in screeningEdits" :key="edit.editTaskId">
                <div>
                  <time>{{ editRange(edit) }}</time>
                  <strong>{{ edit.title }}</strong>
                  <p>{{ edit.action }}</p>
                  <small>{{ edit.targetOutcome }}</small>
                </div>
                <button type="button" :disabled="editingLocked" :aria-label="`移除${edit.title}`" @click="removeScreeningEdit(edit.editTaskId)">
                  <X :size="15" aria-hidden="true" />
                </button>
              </li>
            </ul>
          </details>
          <label class="vc-label" :for="task ? 'video-feedback' : 'video-idea'">
            {{ running || waiting ? '下一版的修改意见' : task && latest && !screeningEdits.length ? '这版想怎么改' : task ? '补充要求' : '视频想法' }}
          </label>
          <div
            class="vc-editor"
            :class="{ 'is-dragging': dragDepth > 0 }"
            @dragenter="onDragEnter"
            @dragover="onDragOver"
            @dragleave="dragDepth = Math.max(0, dragDepth - 1)"
            @drop="onDrop"
          >
            <textarea
              v-if="!task"
              id="video-idea"
              v-model="idea"
              rows="5"
              maxlength="3000"
              :disabled="locked"
              placeholder="我想拍一条雨后散步的短片。从屋檐滴水拍到路口车流，尽量保留环境声。"
            />
            <textarea
              v-else
              id="video-feedback"
              v-model="feedback"
              rows="3"
              :maxlength="MAX_REVISION_CHARS"
              :disabled="editingLocked"
              :placeholder="latest ? '比如把开头缩短，或者用我补充的照片替换某个镜头。' : '也可以直接开始制作第一版。'"
            />
            <div class="vc-editor-tools">
              <input
                ref="uploadInput"
                type="file"
                multiple
                hidden
                accept="image/png,image/jpeg,image/webp,video/mp4,video/quicktime,video/webm,audio/*,.pdf,.docx,.txt,.md,.html"
                @change="selectFiles"
              />
              <button type="button" class="vc-attach" :disabled="locked" @click="uploadInput?.click()">
                <Paperclip :size="16" aria-hidden="true" />添加素材
              </button>
              <span v-if="dragDepth > 0">松开即可添加素材</span>
              <span v-else-if="!locked" class="vc-drop-hint">也可把文件拖到这里</span>
            </div>
            <ul v-if="files.length" class="vc-files" aria-label="待上传文件">
              <li v-for="file in files" :key="fileKey(file)">
                <span :title="file.name">{{ file.name }}</span>
                <select
                  v-if="kind(file) === 'MUSIC'"
                  v-model="audioRoles[fileKey(file)]"
                  :aria-label="`${file.name}的音频用途`"
                  :disabled="locked"
                >
                  <option :value="undefined">配乐或环境声</option>
                  <option value="NARRATION">旁白录音</option>
                </select>
                <button
                  type="button"
                  :disabled="locked"
                  :aria-label="`移除${file.name}`"
                  @click="removeFile(file)"
                >
                  <X :size="15" aria-hidden="true" />
                </button>
              </li>
            </ul>
          </div>
          <p v-if="revisionInstruction.length > MAX_REVISION_CHARS" class="vc-field-error" role="alert">
            修改意见超过 {{ MAX_REVISION_CHARS }} 字，请缩短补充要求或移除部分试映修改。
          </p>

          <details
            v-if="library.assets.value.length || task?.uploadedDocuments.length"
            class="vc-assets"
            :open="tooManyAssets || undefined"
          >
            <summary>
              <ChevronDown :size="15" aria-hidden="true" />
              <span>已上传素材和资料</span>
              <small v-if="availableAssets.length">已选 {{ selectedAssets.length }} / {{ availableAssets.length }}</small>
            </summary>
            <ul class="vc-asset-list">
              <li v-for="asset in library.assets.value" :key="asset.assetId">
                <label v-if="availableAssets.some((item) => item.assetId === asset.assetId)">
                  <input
                    v-model="selectedAssetIds"
                    type="checkbox"
                    :value="asset.assetId"
                    :disabled="locked"
                    @change="saveAssetSelection"
                  />
                  <span>{{ asset.fileName }}</span>
                </label>
                <template v-else>
                  <span>{{ asset.fileName }}</span>
                  <small>{{ asset.status === 'FAILED' ? '准备失败' : asset.status === 'CANCELLED' ? '已移除' : asset.status === 'READY' ? '制作产物' : '正在准备' }}</small>
                </template>
              </li>
              <li v-for="doc in task?.uploadedDocuments" :key="doc.documentId">
                <span>{{ doc.fileName }}</span><small>参考资料</small>
              </li>
            </ul>
          </details>

          <p v-if="tooManyAssets" class="vc-field-error" role="alert">
            本次最多选用 32 份素材，请取消部分勾选。
          </p>

          <div class="vc-options">
            <label class="vc-option">
              <span>目标时长</span>
              <span class="vc-number">
                <input
                  v-model.number="duration"
                  aria-label="目标时长（秒）"
                  type="number"
                  inputmode="decimal"
                  min="1"
                  max="7200"
                  step="0.001"
                  required
                  :disabled="locked"
                  @input="saveVideoSettings"
                /><span>秒</span>
              </span>
            </label>
            <label class="vc-option">
              <span>累计预算上限</span>
              <span class="vc-number">
                <input
                  v-model.number="budget"
                  aria-label="本任务累计预算上限（元）"
                  type="number"
                  inputmode="decimal"
                  min="0.01"
                  max="10000"
                  step="0.000001"
                  required
                  :disabled="locked"
                  @input="saveVideoSettings"
                /><span>元</span>
              </span>
            </label>
          </div>

          <dl v-if="budgetSummary" class="vc-budget">
            <div><dt>已用</dt><dd>{{ moneyFormatter.format(budgetSummary.knownCny) }}</dd></div>
            <div v-if="budgetSummary.reservedCny > 0">
              <dt>制作预留</dt><dd>{{ moneyFormatter.format(budgetSummary.reservedCny) }}</dd>
            </div>
            <div v-if="budgetSummary.unknownCny > 0" class="is-attention">
              <dt>待核实</dt><dd>{{ moneyFormatter.format(budgetSummary.unknownCny) }}</dd>
            </div>
          </dl>

          <p v-if="localError || (error && !pendingSubmission && !waiting)" class="vc-notice is-error" role="alert">
            <CircleAlert :size="17" aria-hidden="true" />{{ localError || error }}
          </p>
          <p v-if="working && library.progress.value" class="vc-work-status" role="status">
            <LoaderCircle :size="16" class="vc-spin" aria-hidden="true" />{{ library.progress.value }}
          </p>

          <div v-if="latest && running && !pendingSubmission" class="vc-ending">
            <template v-if="confirmEnding">
              <p>结束 V{{ latest.version }} 的制作？已发生的费用仍会计入预算，已有视频版本会保留。</p>
              <div>
                <button type="button" class="vc-action" @click="confirmEnding = false">返回</button>
                <button type="button" class="vc-action is-destructive" @click="endDraft">确认结束制作</button>
              </div>
            </template>
            <button
              v-else
              type="button"
              class="vc-action"
              :disabled="busy || working || latest.status === 'CANCEL_REQUESTED'"
              @click="confirmEnding = true"
            >
              {{ latest.status === 'CANCEL_REQUESTED' ? '正在结束制作…' : '结束本次制作' }}
            </button>
          </div>
          <div v-else-if="!waiting && !pendingSubmission" class="vc-submit">
            <button
              class="vc-primary"
              type="submit"
              :disabled="!canStart"
              :aria-describedby="!locked ? 'vc-authorization' : undefined"
            >
              <LoaderCircle v-if="working || busy" :size="16" class="vc-spin" aria-hidden="true" />
              {{ submitLabel }}
              <ArrowRight v-if="!working && !busy" :size="17" aria-hidden="true" />
            </button>
            <p id="vc-authorization">
              {{ retryingCancelled && !revisionInstruction
                ? `沿用 V${revisionBase?.version} 的创作要求，按上方累计预算制作。`
                : '点击制作即授权使用上方累计预算。' }}
            </p>
          </div>
        </form>

        <slot name="start-actions" />
      </section>

      <section id="video-monitor" class="vc-panel vc-screening" aria-labelledby="vc-screening-heading" tabindex="-1">
        <header class="vc-panel-header">
          <h2 id="vc-screening-heading">放映台</h2>
          <span v-if="selected" class="vc-meta">
            初稿 V{{ selected.version }}<template v-if="playbackSeconds !== null"> / {{ durationLabel(playbackSeconds) }}</template>
          </span>
        </header>
        <div class="vc-display">
          <video
            v-if="previewUrl"
            ref="player"
            :key="selected?.draftId"
            :src="previewUrl"
            :poster="previewPoster || undefined"
            controls
            playsinline
            preload="metadata"
            :aria-label="`视频初稿 V${selected?.version}`"
            @error="onPlaybackError"
            @loadedmetadata="onVideoMetadata"
          />
          <div v-else class="vc-display-placeholder" role="status">
            <LoaderCircle v-if="previewLoading || (running && selected === latest)" :size="28" class="vc-spin" aria-hidden="true" />
            <CircleAlert v-else-if="previewError || selected?.status === 'WAITING_USER'" :size="28" aria-hidden="true" />
            <Film v-else :size="28" :stroke-width="1.5" aria-hidden="true" />
            <strong>
              {{ previewError ? '预览暂不可用' : previewLoading ? '正在载入视频' : selected ? statusLabel(selected) : '等待第一版视频' }}
            </strong>
            <button v-if="previewError" type="button" class="vc-display-retry" @click="retryPreview">
              <RotateCw :size="15" aria-hidden="true" />重新加载
            </button>
            <span v-else-if="!selected && !restoring && !loading">完成制作后，可以在这里播放和下载。</span>
          </div>
        </div>
        <p v-if="previewError" class="vc-field-error" role="alert">{{ previewError }}</p>
        <div v-if="selected?.execution?.previewAvailable" class="vc-downloads" aria-label="视频初稿操作">
          <button
            v-if="mediaEnabled && selected.status === 'COMPLETED'"
            type="button"
            class="vc-action vc-send-to-screening"
            :disabled="selectedDraftIsInScreening ? editingLocked : locked"
            @click="sendSelectedDraft"
          >
            <Film :size="15" aria-hidden="true" />{{ selectedDraftIsInScreening ? `继续 V${selected.version} 试映` : `用 V${selected.version} 试映` }}
          </button>
          <button
            v-if="selected.status === 'COMPLETED' && selected.draftId !== revisionBase?.draftId"
            type="button"
            class="vc-action"
            :disabled="locked"
            @click="chooseRevisionBase(selected)"
          >
            基于 V{{ selected.version }} 改版
          </button>
          <button type="button" class="vc-action" :disabled="!!downloadName" @click="download('video.mp4')">
            <LoaderCircle v-if="downloadName === 'video.mp4'" :size="15" class="vc-spin" aria-hidden="true" />
            <Download v-else :size="15" aria-hidden="true" />下载视频
          </button>
          <button type="button" class="vc-action" :disabled="!!downloadName" @click="download('subtitles.srt')">
            <LoaderCircle v-if="downloadName === 'subtitles.srt'" :size="15" class="vc-spin" aria-hidden="true" />
            下载字幕
          </button>
        </div>
        <p v-if="downloadError" class="vc-field-error" role="alert">{{ downloadError }}</p>

        <div v-if="workspace?.versions.length" class="vc-version-section">
          <h3>版本</h3>
          <div class="vc-versions" role="group" aria-label="视频版本">
            <button
              v-for="version in workspace.versions"
              :key="version.draftId"
              type="button"
              class="vc-version"
              :class="{ active: selected?.draftId === version.draftId }"
              :aria-pressed="selected?.draftId === version.draftId"
              :title="statusLabel(version)"
              @click="selectVersion(version.draftId)"
            >
              <Play v-if="version.execution?.previewAvailable" :size="13" aria-hidden="true" />
              <span>V{{ version.version }}</span>
              <small v-if="version.draftId === latest?.draftId && workspace.versions.length > 1">最新</small>
            </button>
          </div>
        </div>

        <section v-if="latest && phaseIndex >= 0" class="vc-progress" aria-label="制作进度">
          <div role="status">
            <strong>V{{ latest.version }} 制作进度</strong>
            <span>{{ statusLabel(latest) }}</span>
            <button
              v-if="latestPlayable && selected?.draftId !== latestPlayable.draftId"
              type="button"
              class="vc-text-action"
              @click="selectVersion(latestPlayable.draftId)"
            >
              观看 V{{ latestPlayable.version }}
            </button>
          </div>
          <ol>
            <li
              v-for="(phase, i) in phases"
              :key="phase"
              :class="{ 'is-finished': i < phaseIndex }"
              :aria-current="i === phaseIndex ? 'step' : undefined"
            >
              <span class="vc-phase-mark"><Check v-if="i < phaseIndex" :size="12" aria-hidden="true" /></span>
              {{ phase }}
            </li>
          </ol>
          <p v-if="preparation?.savedScenes" class="vc-progress-saved">已保存 {{ preparation.savedScenes }} 幕分镜</p>
        </section>

        <details
          v-if="previewQualityIssues.length"
          class="vc-review"
          :open="selected?.execution?.qualityPassed === false || undefined"
        >
          <summary>
            <ChevronDown :size="15" aria-hidden="true" />
            {{ selected?.execution?.qualityPassed === false ? '成片质量检查发现问题' : '成片质量检查' }}
          </summary>
          <ul><li v-for="(issue, i) in previewQualityIssues" :key="i">{{ issue.message }}</li></ul>
        </details>

        <template v-if="selected?.status === 'COMPLETED'">
          <details v-if="selected.creativeChoices.length" class="vc-review" open>
            <summary><ChevronDown :size="15" aria-hidden="true" />这一版的处理</summary>
            <ul><li v-for="(item, i) in selected.creativeChoices" :key="i">{{ item }}</li></ul>
          </details>
          <details v-if="selected.reviewNotes.length" class="vc-review" open>
            <summary><ChevronDown :size="15" aria-hidden="true" />可以再调整的地方</summary>
            <ul><li v-for="(item, i) in selected.reviewNotes" :key="i">{{ item }}</li></ul>
          </details>
        </template>
      </section>
    </div>
  </section>
</template>

<style scoped>
.video-chat {
  container: video-desk / inline-size;
  max-width: 1450px;
  margin-inline: auto;
  padding: clamp(22px, 3.4cqi, 48px);
  color: var(--text);
}

.vc-header,
.vc-header-tools,
.vc-panel-header,
.vc-editor-tools,
.vc-downloads {
  display: flex;
  align-items: center;
}

.vc-header {
  justify-content: space-between;
  gap: 16px 22px;
  margin-bottom: 26px;
}

.vc-header-tools,
.vc-downloads {
  flex: 0 0 auto;
  flex-wrap: wrap;
  gap: 8px;
}

.vc-title {
  min-width: 0;
}

.vc-title-row {
  display: flex;
  align-items: baseline;
  gap: 8px;
}

.vc-rename {
  display: inline-grid;
  flex: 0 0 34px;
  width: 34px;
  height: 34px;
  place-items: center;
  padding: 0;
  border: 0;
  border-radius: var(--r-sm);
  background: transparent;
  color: var(--muted);
  cursor: pointer;
}

.vc-rename:hover { background: var(--surface-sub); color: var(--accent); }
.vc-rename:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }

.vc-title h1 {
  display: -webkit-box;
  margin: 0;
  overflow: hidden;
  color: var(--ink);
  font-family: var(--font-display);
  font-size: clamp(26px, 3.25cqi, 37px);
  font-weight: 670;
  line-height: 1.22;
  letter-spacing: -0.025em;
  overflow-wrap: anywhere;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 2;
}

.vc-title p {
  margin: 8px 0 0;
  color: var(--muted);
  font-size: 14px;
}

.vc-action,
.vc-attach,
.vc-primary,
.vc-text-action,
.vc-display-retry {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 7px;
  padding: 0 12px;
  border-radius: var(--r-xs);
  font-size: 13px;
  line-height: 1.35;
  text-decoration: none;
  cursor: pointer;
}

.vc-action {
  min-height: 36px;
  border: 1px solid var(--border-strong);
  background: var(--surface);
  color: var(--ink);
}

.vc-action:hover:enabled,
a.vc-action:hover {
  border-color: var(--accent-ring);
  background: var(--accent-tint);
  color: var(--accent-strong);
}

.vc-action:disabled,
.vc-editor :is(textarea, button):disabled {
  opacity: 0.55;
}

.vc-preview-jump {
  display: none;
}

.vc-grid {
  display: grid;
  grid-template-columns: minmax(320px, 0.86fr) minmax(0, 1.14fr);
  align-items: start;
  gap: clamp(16px, 2.4cqi, 29px);
}

.vc-panel {
  min-width: 0;
  padding: clamp(16px, 1.9cqi, 24px);
  border: 1px solid var(--border);
  border-radius: var(--r-lg);
  background: var(--surface);
}

.vc-panel-header {
  justify-content: space-between;
  gap: 9px;
  margin-bottom: 15px;
}

.vc-panel-header h2 {
  margin: 0;
  color: var(--ink);
  font-size: var(--fs-md);
  font-weight: var(--fw-semibold);
  line-height: 1.35;
}

.vc-meta {
  color: var(--muted);
  font-size: var(--fs-xs);
  font-variant-numeric: tabular-nums;
}

.vc-form {
  display: grid;
  gap: 13px;
}

.vc-revision-base {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
}

.vc-revision-base .vc-text-action {
  font-size: var(--fs-xs);
}

.vc-screening-edits {
  min-width: 0;
  border: 1px solid var(--border);
  border-radius: var(--r-sm);
  background: var(--surface-sub);
}

.vc-screening-edits summary {
  display: flex;
  align-items: center;
  gap: 8px;
  min-height: 42px;
  padding: 7px 12px;
  color: var(--ink);
  font-size: 13px;
  font-weight: var(--fw-semibold);
  cursor: pointer;
  list-style: none;
}

.vc-screening-edits summary::-webkit-details-marker { display: none; }
.vc-screening-edits:not([open]) summary svg { transform: rotate(-90deg); }

.vc-screening-edits summary small {
  margin-inline-start: auto;
  font-weight: normal;
}

.vc-screening-edits ul {
  max-block-size: 224px;
  margin: 0;
  padding: 0 12px;
  overflow: auto;
  list-style: none;
}

.vc-screening-edits li {
  display: flex;
  align-items: start;
  justify-content: space-between;
  gap: 6px;
  padding: 10px 0;
  border-top: 1px solid var(--border);
  overflow-wrap: anywhere;
  font-size: 13px;
}

.vc-screening-edits time {
  display: block;
  margin-bottom: 3px;
  color: var(--accent-strong);
  font-size: var(--fs-xs);
  font-variant-numeric: tabular-nums;
}

.vc-screening-edits p { margin: 4px 0; }
.vc-screening-edits small { color: var(--muted); }

.vc-screening-edits button {
  display: grid;
  flex: 0 0 34px;
  width: 34px;
  height: 34px;
  place-items: center;
  border: 0;
  border-radius: var(--r-xs);
  background: transparent;
  color: var(--muted);
  cursor: pointer;
}

.vc-screening-edits button:hover:enabled {
  background: var(--surface);
  color: var(--ink);
}

.vc-label,
.vc-option > span:first-child {
  color: var(--text);
  font-size: 13px;
  font-weight: var(--fw-medium);
}

.vc-label {
  display: block;
  margin-bottom: -5px;
}

.vc-editor {
  overflow: hidden;
  border: 1px solid var(--border-strong);
  border-radius: 10px;
}

.vc-editor:focus-within,
.vc-editor.is-dragging {
  border-color: var(--accent);
  box-shadow: 0 0 0 2px var(--accent-ring);
}

.vc-editor.is-dragging {
  background: var(--accent-tint);
}

.workbench-app .vc-editor textarea {
  display: block;
  width: 100%;
  min-height: 108px;
  padding: 12px 13px 4px;
  border: 0;
  outline: 0;
  background: transparent;
  color: var(--ink);
  font-size: 15px;
  line-height: 1.72;
  resize: vertical;
  box-shadow: none;
}

.vc-editor textarea::placeholder {
  color: var(--muted);
  opacity: 0.86;
}

.vc-editor-tools {
  justify-content: space-between;
  gap: 8px;
  padding: 5px 8px;
  color: var(--muted);
  font-size: 12px;
}

.vc-attach {
  min-height: 32px;
  flex-shrink: 0;
  padding-inline: 7px;
  border: 0;
  background: transparent;
  color: var(--text);
}

.vc-attach:hover:enabled {
  background: var(--surface-sub);
  color: var(--accent);
}

.vc-files,
.vc-asset-list {
  display: grid;
  gap: 5px;
  margin: 0;
  padding: 7px;
  list-style: none;
}

.vc-files {
  border-top: 1px solid var(--border);
}

.vc-files li,
.vc-asset-list li,
.vc-asset-list label {
  display: flex;
  min-width: 0;
  align-items: center;
  gap: 8px;
}

.vc-files li {
  padding: 2px 4px 2px 8px;
  border-radius: var(--r-xs);
  background: var(--surface-sub);
  font-size: 12px;
}

.vc-files li > span,
.vc-asset-list li span {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.vc-files select {
  max-width: 110px;
  margin-left: auto;
  padding: 3px 4px;
  border: 1px solid var(--border);
  border-radius: 4px;
  background: var(--surface);
  color: var(--text);
  font-size: 12px;
}

.vc-files li > button {
  display: grid;
  width: 30px;
  min-height: 28px;
  flex-shrink: 0;
  place-items: center;
  margin-left: auto;
  padding: 0;
  border: 0;
  border-radius: 4px;
  background: none;
  color: var(--muted);
  cursor: pointer;
}

.vc-files select + button {
  margin-left: 0;
}

.vc-files button:hover:enabled {
  color: var(--danger);
  background: #fae9e9;
}

.vc-assets {
  border-bottom: 1px solid var(--border);
  font-size: 12px;
}

.vc-assets summary,
.vc-history summary,
.vc-review summary {
  display: flex;
  min-height: 35px;
  align-items: center;
  gap: 7px;
  color: var(--ink);
  font-weight: var(--fw-medium);
  list-style: none;
  cursor: pointer;
}

:is(.vc-assets, .vc-history, .vc-review) summary::-webkit-details-marker {
  display: none;
}

:is(.vc-assets, .vc-history, .vc-review):not([open]) summary svg {
  transform: rotate(-90deg);
}

.vc-assets :is(summary, li) small {
  margin-left: auto;
  color: var(--muted);
  font-size: 12px;
  white-space: nowrap;
}

.vc-asset-list {
  max-height: 180px;
  padding: 0 2px 8px;
  overflow: auto;
}

.vc-asset-list input {
  margin-inline: 0 2px;
  accent-color: var(--accent);
}

.vc-history {
  margin-bottom: 13px;
  font-size: 12px;
}

.vc-notes {
  display: grid;
  max-height: 230px;
  gap: 13px;
  margin: 0;
  padding: 12px 14px;
  overflow: auto;
  border-left: 2px solid var(--border-strong);
  background: var(--surface-sub);
  scrollbar-gutter: stable;
}

.vc-note h3 {
  margin: 0 0 3px;
  color: var(--muted);
  font-size: 12px;
  font-weight: var(--fw-medium);
}

.vc-note p {
  margin: 0;
  font-size: 14px;
  line-height: 1.65;
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}

.vc-options {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}

.vc-option {
  display: grid;
  min-width: 0;
  gap: 5px;
}

.vc-number {
  display: flex;
  min-height: 40px;
  align-items: center;
  gap: 5px;
  padding: 0 10px;
  border: 1px solid var(--border-strong);
  border-radius: var(--r-xs);
  color: var(--muted);
  font-size: 13px;
}

.vc-number:focus-within {
  border-color: var(--accent);
}

.workbench-app .vc-number input {
  width: 100%;
  min-width: 0;
  padding: 8px 0;
  border: 0;
  background: transparent;
  color: var(--ink);
  font-size: 15px;
  font-variant-numeric: tabular-nums;
}

.workbench-app .vc-number input:focus-visible {
  outline-offset: 0;
}

.vc-number > span {
  flex-shrink: 0;
}

.vc-budget {
  display: flex;
  flex-wrap: wrap;
  gap: 2px 13px;
  margin: -3px 0 0;
  color: var(--muted);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}

.vc-budget div {
  display: flex;
  gap: 5px;
}

.vc-budget dd {
  margin: 0;
  color: var(--ink);
}

.vc-budget .is-attention :is(dt, dd) {
  color: var(--warn);
}

.vc-submit {
  display: grid;
  gap: 7px;
  padding-top: 3px;
}

.vc-primary {
  min-height: 44px;
  border: 1px solid transparent;
  background: var(--accent);
  color: white;
  font-size: 14px;
  font-weight: var(--fw-semibold);
}

.vc-primary:hover:enabled {
  background: var(--accent-hover);
}

.video-chat .vc-primary:disabled {
  border-color: var(--border);
  background: var(--surface-sub);
  color: var(--muted);
  opacity: 1;
}

.vc-submit p,
.vc-recovery {
  display: grid;
  gap: 10px;
  padding: 13px 14px;
  border: 1px solid var(--border);
  border-radius: var(--r-sm);
  background: var(--surface-sub);
}

.vc-recovery h3 {
  margin: 0 0 5px;
  color: var(--ink);
  font-size: 14px;
}

.vc-recovery p,
.vc-progress-saved {
  margin: 4px 0 0;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.65;
  overflow-wrap: anywhere;
}

.vc-recovery p.vc-recovery-error { color: var(--danger); }
.vc-recovery-actions { display: flex; flex-wrap: wrap; gap: 7px; }
.vc-recovery-actions .is-continue {
  border-color: var(--accent);
  background: var(--accent);
  color: white;
}
.vc-recovery-actions .is-continue:hover:enabled {
  background: var(--accent-hover);
  color: white;
}

.vc-ending p {
  margin: 0;
  color: var(--muted);
  font-size: 12px;
}

.vc-ending {
  display: grid;
  gap: 8px;
  justify-items: start;
}

.vc-ending > div {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.vc-ending .is-destructive {
  border-color: #eccaca;
  color: var(--danger);
}

.vc-ending .is-destructive:hover:enabled {
  background: #fae9e9;
  color: var(--danger);
}

.vc-compose :deep(.studio-start-actions) {
  margin-top: 14px;
  padding-top: 9px;
  border-top: 1px solid var(--border);
}

.vc-compose :deep(.studio-start-actions:not(:has(button:not(.studio-compact-action)))) {
  display: none;
}

.vc-display {
  position: relative;
  display: grid;
  width: 100%;
  aspect-ratio: 16 / 9;
  overflow: hidden;
  border-radius: 8px;
  background: #171e29;
  color: #f2f5f9;
}

.vc-display video {
  width: 100%;
  height: 100%;
  min-height: 0;
  object-fit: contain;
  background: #0c1017;
}

.vc-display-placeholder {
  position: relative;
  display: flex;
  min-height: 0;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 9px;
  padding: 15px;
  text-align: center;
}

.vc-display-placeholder::before {
  position: absolute;
  inset: 16px;
  pointer-events: none;
  background:
    linear-gradient(#647386, #647386) top left / 18px 1px no-repeat,
    linear-gradient(#647386, #647386) top left / 1px 18px no-repeat,
    linear-gradient(#647386, #647386) top right / 18px 1px no-repeat,
    linear-gradient(#647386, #647386) top right / 1px 18px no-repeat,
    linear-gradient(#647386, #647386) bottom left / 18px 1px no-repeat,
    linear-gradient(#647386, #647386) bottom left / 1px 18px no-repeat,
    linear-gradient(#647386, #647386) bottom right / 18px 1px no-repeat,
    linear-gradient(#647386, #647386) bottom right / 1px 18px no-repeat;
  opacity: 0.75;
  content: '';
}

.vc-display-placeholder > svg {
  color: #a5b7ce;
}

.vc-display-placeholder strong {
  color: inherit;
  font-size: 15px;
  font-weight: var(--fw-semibold);
}

.vc-display-placeholder span {
  color: #b7c2d0;
  font-size: 12px;
}

.vc-display-retry {
  min-height: 32px;
  border: 1px solid #5e6c81;
  background: #293446;
  color: #f3f6fb;
}

.vc-display-retry:hover {
  background: #344258;
}

.vc-downloads {
  margin-top: 12px;
}

.vc-downloads .vc-action {
  min-height: 32px;
}

.vc-downloads .vc-send-to-screening {
  border-color: var(--accent-ring);
  color: var(--accent-strong);
  background: var(--accent-tint);
  font-weight: var(--fw-medium);
}

.vc-version-section {
  display: flex;
  min-width: 0;
  align-items: center;
  gap: 12px;
  margin-top: 15px;
  padding-top: 12px;
  border-top: 1px solid var(--border);
}

.vc-version-section h3 {
  flex-shrink: 0;
  margin: 0;
  color: var(--muted);
  font-size: 12px;
  font-weight: var(--fw-medium);
}

.vc-versions {
  display: flex;
  min-width: 0;
  gap: 6px;
  padding: 4px;
  overflow-x: auto;
}

.vc-version {
  display: flex;
  min-width: 45px;
  min-height: 34px;
  flex: 0 0 auto;
  align-items: center;
  justify-content: center;
  gap: 5px;
  padding: 3px 9px;
  border: 1px solid var(--border);
  border-radius: var(--r-xs);
  background: var(--surface-sub);
  color: var(--muted);
  font-size: 13px;
  font-weight: var(--fw-medium);
  cursor: pointer;
}

.vc-version.active,
.vc-version:hover {
  border-color: var(--accent-ring);
  background: var(--accent-tint);
  color: var(--accent-strong);
}

.vc-version small {
  font-size: 11px;
  font-weight: var(--fw-body);
}

.vc-progress {
  margin-top: 13px;
  padding: 13px 12px 11px;
  border-radius: var(--r-sm);
  background: var(--surface-sub);
}

.vc-progress > div {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 4px 9px;
  color: var(--muted);
  font-size: 12px;
}

.vc-progress strong {
  color: var(--ink);
  font-weight: var(--fw-semibold);
}

.vc-text-action {
  min-height: 26px;
  margin-left: auto;
  padding-inline: 4px;
  border: 0;
  background: none;
  color: var(--accent-strong);
}

.vc-text-action:hover {
  text-decoration: underline;
}

.vc-progress ol {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 5px;
  margin: 10px 0 0;
  padding: 0;
  list-style: none;
}

.vc-progress li {
  position: relative;
  display: grid;
  justify-items: center;
  gap: 5px;
  color: var(--muted);
  font-size: 11px;
  line-height: 1.4;
  text-align: center;
}

.vc-progress li + li::before {
  position: absolute;
  top: 7px;
  right: calc(50% + 12px);
  width: calc(100% - 19px);
  height: 1px;
  background: var(--border-strong);
  content: '';
}

.vc-phase-mark {
  display: grid;
  width: 15px;
  height: 15px;
  place-items: center;
  border: 1px solid var(--border-strong);
  border-radius: 50%;
}

.vc-progress .is-finished .vc-phase-mark {
  border-color: var(--accent-ring);
  background: var(--accent-tint);
  color: var(--accent);
}

.vc-progress [aria-current] {
  color: var(--accent-strong);
  font-weight: var(--fw-semibold);
}

.vc-progress [aria-current] .vc-phase-mark {
  border: 4px solid var(--accent);
  background: var(--surface);
}

.vc-review {
  margin-top: 11px;
  padding-top: 6px;
  border-top: 1px solid var(--border);
}

.vc-review summary {
  font-size: 13px;
}

.vc-review ul {
  display: grid;
  gap: 5px;
  margin: 1px 0 7px;
  padding-left: 23px;
  font-size: 13px;
  line-height: 1.68;
  overflow-wrap: anywhere;
}

.vc-notice,
.vc-work-status {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  margin: 0;
  padding: 9px 11px;
  border-radius: var(--r-xs);
  background: var(--surface-sub);
  color: var(--text);
  font-size: 13px;
  overflow-wrap: anywhere;
}

.video-chat > .vc-notice {
  align-items: center;
  margin-bottom: 15px;
}

.vc-notice > :is(svg, button),
.vc-work-status > svg {
  flex-shrink: 0;
}

.vc-notice > svg,
.vc-work-status > svg {
  margin-top: 2px;
}

.vc-notice p {
  margin: 0;
}

.vc-notice .vc-action {
  margin-left: auto;
}

.vc-notice.is-error {
  background: #fbebeb;
  color: #a43232;
}

.vc-notice.is-warning {
  margin-top: 13px;
  background: #fcf3e5;
  color: #81511d;
}

.vc-field-error {
  margin: 6px 0 0;
  color: var(--danger);
  font-size: 13px;
  overflow-wrap: anywhere;
}

.vc-spin {
  animation: vc-spin 1s linear infinite;
}

@keyframes vc-spin {
  to { transform: rotate(360deg); }
}

.video-chat-advanced {
  display: grid;
  grid-template-rows: auto minmax(0, 1fr);
  min-height: 100%;
  gap: 9px;
  padding: 16px;
  background: var(--surface);
}

.video-chat-advanced > button {
  justify-self: start;
}

@container video-desk (max-width: 770px) {
  .vc-grid {
    grid-template-columns: minmax(0, 1fr);
  }

  .vc-preview-jump {
    display: inline-flex;
  }
}

@container video-desk (max-width: 545px) {
  .vc-header {
    flex-direction: column;
    align-items: flex-start;
    margin-bottom: 17px;
  }

  .vc-header-tools {
    max-width: 100%;
  }

  .vc-display-placeholder::before {
    inset: 10px;
  }

  .vc-drop-hint {
    display: none;
  }
}

@container workspace (max-width: 650px) {
  .video-chat {
    padding: 20px 14px 28px;
  }

  .vc-compose :deep(.studio-start-actions:not(:has(button:not(.studio-compact-action)))) {
    display: flex;
  }
}
</style>
