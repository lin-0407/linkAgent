<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { MessageCircle, MessageSquareText, MonitorPlay, Paperclip, Play, Send, SlidersHorizontal, X } from '@lucide/vue'
import { createInteractiveTask, getInteractiveTask, uploadContextDocuments } from '@/api/creator'
import { executionDownload } from '@/api/creationProduction'
import { useVideoDrafts } from '@/composables/creator/useVideoDrafts'
import { useCreationAssets } from '@/composables/creator/useCreationAssets'
import { useCreatorStore } from '@/stores/creatorStore'
import { errorText } from '@/utils/error'
import type { InteractiveTask } from '@/types/creator'
import type { CreationAsset } from '@/types/creationProduction'

const props = withDefaults(
  defineProps<{ resumeTaskId?: string; skippingToPreflight?: boolean }>(),
  { resumeTaskId: '', skippingToPreflight: false },
)
const emit = defineEmits<{
  taskCreated: [taskId: string]
  pendingUploadChange: [pending: boolean]
  confirmed: [taskId: string]
  skipToPreflight: [taskId: string]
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
  localError = ref('')
const advanced = ref(false),
  selectedDraftId = ref(''),
  previewUrl = ref(''),
  previewError = ref('')
const files = ref<File[]>([]),
  uploadInput = ref<HTMLInputElement | null>(null),
  conversation = ref<HTMLElement | null>(null)
const audioRoles = ref<Record<string, 'MUSIC' | 'NARRATION'>>({})
const p = useVideoDrafts(taskId),
  library = useCreationAssets(taskId)
const { workspace, latest, running, busy, loading, error } = p
const selected = computed(
  () => workspace.value?.versions.find((v) => v.draftId === selectedDraftId.value) ?? latest.value,
)
const versionsInOrder = computed(() => [...(workspace.value?.versions ?? [])].reverse())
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
const pendingUpload = computed(() => files.value.length > 0 || library.busy.value || working.value)
const locked = computed(
  () =>
    working.value ||
    busy.value ||
    restoring.value ||
    loading.value ||
    running.value ||
    props.skippingToPreflight,
)
const canStart = computed(
  () =>
    !locked.value && !tooManyAssets.value &&
    (taskId.value
      ? !latest.value || ['COMPLETED', 'CANCELLED'].includes(latest.value.status)
      : idea.value.trim().length > 0) &&
    (!latest.value || !!feedback.value.trim()),
)
const statusText = computed(() => {
  const value = latest.value
  if (!value) return '先做出来，再一起调整'
  if (value.status === 'PREPARING') return '正在组织内容和画面'
  if (value.status === 'EXECUTING')
    return value.execution?.stage === 'VOICE' ? '正在制作配音和字幕' : '正在制作视频'
  if (value.status === 'WAITING_USER') return '制作暂停，需要处理'
  if (value.status === 'CANCEL_REQUESTED') return '正在结束制作'
  return value.status === 'COMPLETED'
    ? `V${value.version} 已完成，可以观看`
    : '制作已结束，可以继续调整'
})
let generation = 0,
  previewGeneration = 0,
  disposed = false
let signedUntil = 0,
  previewRetried = false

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
  if (value?.draftId !== previous?.draftId) selectedDraftId.value = value?.draftId ?? ''
  if (
    value?.targetDurationMs && !savedVideoSettings() &&
    (value.draftId !== previous?.draftId ||
      (value.status === 'COMPLETED' && previous?.status !== 'COMPLETED'))
  )
    duration.value = value.targetDurationMs / 1000
  if (value?.instruction && value.instruction === feedback.value.trim()) feedback.value = ''
  if (!changed || (!following && value?.draftId === previous?.draftId)) return
  await nextTick()
  conversation.value?.scrollTo({ top: conversation.value.scrollHeight, behavior: 'smooth' })
})
watch(
  () => props.resumeTaskId,
  async (id) => {
    if (id === taskId.value) return
    const token = ++generation
    taskId.value = ''
    task.value = null
    feedback.value = ''
    files.value = []
    selectedAssetIds.value = []
    assetSelectionTaskId = ''
    knownReadyAssetIds = new Set()
    previewUrl.value = ''
    localError.value = ''
    const settings = savedVideoSettings(id)
    budget.value = settings ? settings.budgetLimitCny ?? '' : 20
    duration.value = settings ? settings.targetDurationMs == null ? '' : settings.targetDurationMs / 1000 : 60
    if (!id) {
      idea.value = store.newInteractiveTaskDraft.idea
      return
    }
    restoring.value = true
    try {
      const restored = await getInteractiveTask(id)
      if (token !== generation || disposed) return
      task.value = restored
      idea.value = restored.idea
      taskId.value = id
      feedback.value = store.interactiveTaskDrafts[id]?.feedbackDraft ?? ''
      await library.refresh()
      if (token === generation && !disposed) syncAssetSelection()
    } catch (reason) {
      if (token === generation && !disposed) localError.value = errorText(reason, '创作恢复失败')
    } finally {
      if (token === generation && !disposed) restoring.value = false
    }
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
  () => `${selected.value?.draftId}:${selected.value?.execution?.previewAvailable}`,
  () => {
    previewRetried = false
    void loadPreview()
  },
)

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
  files.value.push(...Array.from(input.files ?? []))
  input.value = ''
}
function kind(file: File): CreationAsset['kind'] | null {
  if (file.type.startsWith('image/') || /\.(png|jpe?g|webp)$/i.test(file.name)) return 'IMAGE'
  if (file.type.startsWith('video/') || /\.(mp4|mov|webm)$/i.test(file.name)) return 'VIDEO_CLIP'
  if (file.type.startsWith('audio/') || /\.(wav|mp3|m4a|flac)$/i.test(file.name)) return 'MUSIC'
  return null
}
const fileKey = (file: File) => `${file.name}:${file.size}:${file.lastModified}`
async function makeVideo() {
  if (!canStart.value) return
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
    if (tooManyAssets.value) throw new Error('本次素材超过32份，请在已提供的素材中取消部分选择后再制作')
    const success = await p.start({
      expectedWorkspaceRevision: workspace.value.runtime.workspaceRevision,
      baseDraftId: latest.value?.draftId ?? null,
      instruction: feedback.value.trim(),
      budgetLimitCny: Number(budget.value),
      targetDurationMs: Math.round(Number(duration.value) * 1000),
      assetIds: selectedAssets.value.map((asset) => asset.assetId),
    })
    check()
    if (success) feedback.value = ''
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
  previewError.value = ''
  if (!id || !version?.execution?.previewAvailable) return
  try {
    const signed = await executionDownload(id, version.execution.executionId, 'video.mp4')
    if (token === previewGeneration && !disposed) {
      previewUrl.value = signed.url
      signedUntil = Date.parse(signed.expiresAt)
    }
  } catch (reason) {
    if (token === previewGeneration && !disposed)
      previewError.value = errorText(reason, '视频暂时无法加载，可重试')
  }
}
async function onPlaybackError() {
  if (previewRetried) {
    previewError.value = '视频加载失败，请重新加载视频。'
    return
  }
  previewRetried = true
  await loadPreview()
}
function onPlayback() {
  if (Date.now() > signedUntil - 15000) void loadPreview()
}
async function download(name: string) {
  const version = selected.value
  if (!version?.execution) return
  try {
    const signed = await executionDownload(taskId.value, version.execution.executionId, name)
    if (disposed) return
    const link = document.createElement('a')
    link.href = signed.url
    link.target = '_blank'
    link.rel = 'noopener'
    link.download = name
    link.click()
  } catch (reason) {
    localError.value = errorText(reason, '下载失败，请重试')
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
    <button type="button" @click="advanced = false">返回视频创作</button>
    <AiCreationConsole
      :resume-task-id="taskId"
      :skipping-to-preflight="skippingToPreflight"
      @task-created="emit('taskCreated', $event)"
      @confirmed="emit('confirmed', $event)"
      @skip-to-preflight="emit('skipToPreflight', $event)"
      @pending-upload-change="emit('pendingUploadChange', $event)"
    />
  </div>
  <section v-else class="video-chat" :class="{ 'has-video': !!latest }" aria-label="视频创作">
    <header class="vc-header">
      <div class="vc-header-copy">
        <h2>{{ task ? '一起把这条视频做完' : '把想法变成第一版视频' }}</h2>
        <p>{{ statusText }}</p>
      </div>
      <div class="vc-header-tools">
        <button
          v-if="taskId && !locked"
          type="button"
          class="vc-tool-button"
          @click="emit('skipToPreflight', taskId)"
        >
          已有成片
        </button>
        <button type="button" class="vc-tool-button" :disabled="locked" @click="advanced = true">
          <SlidersHorizontal :size="15" :stroke-width="1.8" aria-hidden="true" />策划工具
        </button>
      </div>
    </header>

    <div class="vc-grid">
      <!-- 左卡片：创作想法 -->
      <section class="vc-card vc-idea-card" aria-label="创作想法">
        <template v-if="!task">
          <div class="vc-card-head">
            <MessageSquareText :size="16" :stroke-width="1.8" aria-hidden="true" />
            <span>创作想法</span>
          </div>
          <h3 class="vc-idea-title">想做什么样的视频?</h3>
          <p class="vc-idea-hint">说说主题、风格，或者先给我一个模糊的想法。</p>
        </template>

        <div v-else ref="conversation" class="vc-messages" aria-live="polite">
          <article class="vc-message is-user">
            <span>你的想法</span>
            <p>{{ task.idea }}</p>
          </article>
          <template v-for="version in versionsInOrder" :key="version.draftId">
            <article v-if="version.instruction" class="vc-message is-user">
              <span>你的修改意见</span>
              <p>{{ version.instruction }}</p>
            </article>
            <article class="vc-message is-agent">
              <span>视频 V{{ version.version }}</span>
              <template v-if="version.status === 'COMPLETED'">
                <p>这一版已经做好了。先看视频，哪里不合适，直接告诉我。</p>
                <button type="button" @click="selectedDraftId = version.draftId">
                  <Play :size="14" />观看 V{{ version.version }}
                </button>
              </template>
              <p v-else-if="version.status === 'WAITING_USER'">
                {{ version.message || '制作遇到实际问题，请结束本次制作后重试。' }}
              </p>
              <p v-else-if="version.status === 'CANCELLED'">这次制作已结束，之前的版本保留。</p>
              <p v-else>
                {{ version.draftId === latest?.draftId ? statusText : '进度已保存' }}，完成后会显示可播放的视频。
              </p>
            </article>
          </template>
          <p v-if="restoring || loading" class="vc-muted">正在恢复作品和制作进度…</p>
        </div>

        <form class="vc-form" @submit.prevent="makeVideo">
          <p v-if="localError || error" class="vc-error" role="alert">
            {{ localError || error }}
          </p>
          <p v-if="library.progress.value && working" class="vc-muted" role="status">
            {{ library.progress.value }}
          </p>
          <div v-if="files.length" class="vc-files">
            <span v-for="(file, index) in files" :key="fileKey(file)"
              >{{ file.name
              }}<select
                v-if="kind(file) === 'MUSIC'"
                v-model="audioRoles[fileKey(file)]"
                :aria-label="`${file.name}的音频用途`"
                :disabled="working"
              >
                <option :value="undefined">配乐或环境声</option>
                <option value="NARRATION">旁白录音</option></select
              ><button
                type="button"
                :disabled="working"
                :aria-label="`移除${file.name}`"
                @click="files.splice(index, 1)"
              >
                <X :size="13" /></button
            ></span>
          </div>
          <details
            v-if="library.assets.value.length || task?.uploadedDocuments.length"
            class="vc-assets"
            :open="tooManyAssets || undefined"
          >
            <summary>已提供的素材和资料</summary>
            <p>本次选用 {{ selectedAssets.length }} / 32 份素材，共 {{ availableAssets.length }} 份可用；取消勾选会保留原文件。</p>
            <div class="vc-asset-list">
              <p v-for="asset in library.assets.value" :key="asset.assetId" class="vc-asset-row">
                <label v-if="availableAssets.some((item) => item.assetId === asset.assetId)">
                  <input v-model="selectedAssetIds" type="checkbox" :value="asset.assetId"
                    :aria-label="`本次使用${asset.fileName}`" :disabled="locked" @change="saveAssetSelection" />
                  {{ asset.fileName }}
                </label>
                <span v-else>{{ asset.fileName }}</span> ·
                {{
                  asset.status === 'READY'
                    ? '可使用'
                    : asset.status === 'FAILED'
                      ? '准备失败，本次不使用；可重新添加文件'
                      : asset.status === 'CANCELLED'
                        ? '已移除，本次不使用'
                        : '正在准备'
                }}
              </p>
              <p v-for="doc in task?.uploadedDocuments" :key="doc.documentId">{{ doc.fileName }}</p>
            </div>
          </details>
          <p v-if="availableAssets.length > selectedAssets.length" class="vc-muted">
            还有 {{ availableAssets.length - selectedAssets.length }} 份可用素材未选用，可展开上方列表调整。
          </p>
          <p v-if="tooManyAssets" class="vc-error" role="alert">
            本次已选择 {{ selectedAssets.length }} 份素材，最多32份；请取消部分勾选后制作。
          </p>

          <label class="sr-only" :for="task ? 'video-feedback' : 'video-idea'">{{
            task ? '修改意见' : '视频想法'
          }}</label>
          <div class="vc-input-box">
            <textarea
              v-if="!task"
              id="video-idea"
              v-model="idea"
              rows="4"
              maxlength="3000"
              :disabled="locked"
              placeholder="例如：想做一个月亮维修员的小故事，氛围安静一点，其他细节你来定。"
            />
            <textarea
              v-else
              id="video-feedback"
              v-model="feedback"
              rows="3"
              maxlength="8000"
              :disabled="locked"
              :placeholder="
                latest
                  ? '看完后告诉我怎么改，也可以补充图片、视频或资料…'
                  : '可以继续补充，也可以直接开始制作第一版…'
              "
            />
            <div class="vc-input-foot">
              <input
                ref="uploadInput"
                type="file"
                multiple
                hidden
                accept="image/png,image/jpeg,image/webp,video/mp4,video/quicktime,video/webm,audio/*,.pdf,.docx,.txt,.md,.html"
                @change="selectFiles"
              />
              <button type="button" class="vc-attach" :disabled="locked" @click="uploadInput?.click()">
                <Paperclip :size="15" :stroke-width="1.8" aria-hidden="true" />添加素材
              </button>
              <span class="vc-resize-corner" aria-hidden="true"></span>
            </div>
          </div>

          <div class="vc-options">
            <label>
              累计预算上限
              <input
                v-model.number="budget"
                aria-label="本任务累计预算上限"
                type="number"
                required
                min="0.01"
                max="10000"
                step="0.01"
                :disabled="locked"
                @input="saveVideoSettings"
              />
              元
            </label>
            <span class="vc-option-divider" aria-hidden="true"></span>
            <label>
              目标时长
              <input
                v-model.number="duration"
                aria-label="目标时长"
                type="number"
                required
                min="1"
                max="7200"
                :disabled="locked"
                @input="saveVideoSettings"
              />
              秒
            </label>
          </div>

          <div class="vc-submit-row">
            <button
              v-if="latest && !['COMPLETED', 'CANCELLED'].includes(latest.status)"
              type="button"
              class="vc-cancel"
              :disabled="busy || working"
              @click="p.cancel()"
            >
              {{ latest.status === 'CANCEL_REQUESTED' ? '正在结束…' : '结束本次制作' }}
            </button>
            <button v-else class="vc-primary" type="submit" :disabled="!canStart">
              <Send :size="16" :stroke-width="1.9" aria-hidden="true" />{{
                working || busy ? '正在准备…' : latest ? '按反馈制作新版' : '制作第一版视频'
              }}
            </button>
          </div>
          <p class="vc-footnote">点击制作即授权在累计预算内制作，进度自动保存。</p>

          <div class="vc-card-divider" aria-hidden="true"></div>
          <slot name="start-actions" />
        </form>
      </section>

      <!-- 右卡片：视频预览 -->
      <aside class="vc-card vc-preview-card" aria-label="视频版本与改进说明">
        <header class="vc-card-head vc-preview-head">
          <div class="vc-card-head-title">
            <MonitorPlay :size="16" :stroke-width="1.8" aria-hidden="true" /><span>视频预览</span>
          </div>
          <select
            v-if="workspace?.versions.length"
            v-model="selectedDraftId"
            aria-label="选择视频版本"
          >
            <option
              v-for="version in workspace.versions"
              :key="version.draftId"
              :value="version.draftId"
            >
              V{{ version.version }}{{ version.status === 'COMPLETED' ? ' · 已完成' : '' }}
            </option>
          </select>
        </header>

        <div class="vc-preview-stage">
          <video
            v-if="previewUrl"
            :key="previewUrl"
            :src="previewUrl"
            controls
            playsinline
            preload="metadata"
            aria-label="完整视频初稿"
            @error="onPlaybackError"
            @play="onPlayback"
          />
          <div v-else class="vc-preview-empty">
            <span class="vc-play-ring" aria-hidden="true"><Play :size="22" :stroke-width="1.6" /></span>
            <strong>{{ selected ? `视频 V${selected.version}` : '第一版视频会出现在这里' }}</strong>
            <span>{{
              selected?.status === 'COMPLETED'
                ? '正在加载视频…'
                : latest
                  ? statusText
                  : '先制作一版，再根据实际画面一起调整'
            }}</span>
          </div>
        </div>
        <p v-if="previewError" class="vc-error" role="alert">{{ previewError }}</p>

        <div v-if="selected?.execution?.previewAvailable" class="vc-downloads">
          <button type="button" @click="download('video.mp4')">下载视频</button>
          <button type="button" @click="download('subtitles.srt')">下载字幕</button>
          <button type="button" @click="loadPreview">重新加载视频</button>
        </div>
        <template v-if="selected?.status === 'COMPLETED'">
          <section v-if="selected.creativeChoices.length" class="vc-review">
            <h4>这一版的处理</h4>
            <p v-for="(item, index) in selected.creativeChoices" :key="index">{{ item }}</p>
          </section>
          <section class="vc-review">
            <h4>看完可以再改的地方</h4>
            <p v-for="(item, index) in selected.reviewNotes" :key="index">{{ item }}</p>
            <small>这些是修改参考，可以直接继续观看和制作。</small>
          </section>
        </template>

        <div class="vc-preview-foot">
          <MessageCircle :size="15" :stroke-width="1.8" aria-hidden="true" />生成后可直接观看，再提出修改意见。
        </div>
      </aside>
    </div>
  </section>
</template>

<style scoped>
.video-chat {
  --vc-line: #e7e9f0;
  --vc-blue: #355bdb;
  --vc-blue-dark: #284ac2;
  --vc-blue-soft: #e9edfa;
  display: flex;
  width: 100%;
  max-width: 1280px;
  flex-direction: column;
  gap: 20px;
  margin: 0 auto;
  color: var(--ink);
}
.video-chat-advanced > button {
  margin-bottom: 12px;
  padding: 6px 12px;
  border: 1px solid var(--vc-line);
  border-radius: 8px;
  background: #fff;
  color: var(--accent);
  font-size: 12px;
  cursor: pointer;
}

/* 页面标题行 */
.vc-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
}
.vc-header-copy {
  min-width: 0;
}
.vc-header h2 {
  margin: 0;
  color: var(--ink);
  font-size: 20px;
  font-weight: 650;
  line-height: 1.35;
  letter-spacing: -0.4px;
}
.vc-header p {
  margin: 5px 0 0;
  color: var(--muted);
  font-size: 12px;
}
.vc-header-tools {
  display: flex;
  flex-shrink: 0;
  align-items: center;
  gap: 8px;
  padding-top: 2px;
}
.vc-tool-button {
  display: inline-flex;
  height: 34px;
  align-items: center;
  justify-content: center;
  gap: 7px;
  padding: 0 13px;
  border: 1px solid var(--vc-line);
  border-radius: 8px;
  background: #fff;
  color: var(--text);
  font-size: 12px;
  white-space: nowrap;
  cursor: pointer;
}
.vc-tool-button:hover:enabled {
  border-color: var(--vc-blue);
  color: var(--vc-blue);
}
.vc-tool-button:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

/* 双卡片 */
.vc-grid {
  display: grid;
  grid-template-columns: minmax(320px, 0.88fr) minmax(360px, 1.12fr);
  align-items: stretch;
  gap: 18px;
}
.vc-preview-card {
  display: flex;
  flex-direction: column;
}
.vc-card {
  min-width: 0;
  padding: 20px;
  border: 1px solid var(--vc-line);
  border-radius: 12px;
  background: #fff;
  box-shadow: 0 1px 3px rgb(28 38 66 / 3%);
}
.vc-card-head {
  display: flex;
  align-items: center;
  gap: 8px;
  color: var(--ink);
  font-size: 13px;
  font-weight: 600;
}
.vc-card-head svg {
  color: var(--text);
}
.vc-idea-title {
  margin: 20px 0 0;
  color: var(--ink);
  font-size: 17px;
  font-weight: 650;
  line-height: 1.4;
}
.vc-idea-hint {
  margin: 7px 0 0;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.6;
}
.vc-form {
  display: grid;
  gap: 12px;
  margin-top: 18px;
}

/* 输入框 + 内嵌添加素材 */
.vc-input-box {
  border: 1px solid var(--border-strong);
  border-radius: 9px;
  background: #fff;
  transition: border-color 0.15s, box-shadow 0.15s;
}
.vc-input-box:focus-within {
  border-color: var(--vc-blue);
  box-shadow: 0 0 0 3px rgb(53 91 219 / 10%);
}
.vc-input-box textarea {
  display: block;
  width: 100%;
  min-height: 92px;
  padding: 12px 14px 4px;
  border: 0;
  border-radius: 9px 9px 0 0;
  background: transparent;
  color: var(--ink);
  font: inherit;
  font-size: 12px;
  line-height: 1.7;
  resize: vertical;
  outline: none;
}
.vc-input-box textarea::placeholder {
  color: #9aa1af;
}
.vc-input-foot {
  display: flex;
  align-items: center;
  padding: 2px 12px 8px;
}
.vc-attach {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 5px 7px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--text);
  font-size: 12px;
  cursor: pointer;
}
.vc-attach:hover:enabled {
  color: var(--vc-blue);
  background: var(--vc-blue-soft);
}
.vc-attach:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
.vc-resize-corner {
  width: 10px;
  height: 10px;
  margin-left: auto;
  border-right: 1.5px solid #c3c9d5;
  border-bottom: 1.5px solid #c3c9d5;
  border-bottom-right-radius: 2px;
}

/* 预算与时长 */
.vc-options {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
  margin-top: 2px;
}
.vc-options label {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  color: var(--text);
  font-size: 12px;
  white-space: nowrap;
}
.vc-options input {
  width: 62px;
  height: 32px;
  padding: 0 8px;
  border: 1px solid var(--border-strong);
  border-radius: 7px;
  background: #fff;
  color: var(--ink);
  font: inherit;
  font-size: 12px;
  text-align: center;
  outline: none;
}
.vc-options input:focus {
  border-color: var(--vc-blue);
}
.vc-option-divider {
  width: 1px;
  height: 20px;
  background: var(--vc-line);
}

/* 主按钮 */
.vc-submit-row {
  display: flex;
  gap: 8px;
  margin-top: 4px;
}
.vc-primary {
  display: flex;
  width: 100%;
  height: 44px;
  align-items: center;
  justify-content: center;
  gap: 9px;
  border: 0;
  border-radius: 9px;
  background: var(--vc-blue);
  color: #fff;
  font: inherit;
  font-size: 14px;
  font-weight: 600;
  cursor: pointer;
}
.vc-primary:hover:enabled {
  background: var(--vc-blue-dark);
}
.vc-primary:disabled {
  background: #8b9cdb;
  cursor: not-allowed;
}
.vc-cancel {
  width: 100%;
  height: 44px;
  border: 1px solid var(--vc-line);
  border-radius: 9px;
  background: #fff;
  color: var(--text);
  font-size: 13px;
  cursor: pointer;
}
.vc-footnote {
  margin: -2px 0 0;
  color: var(--faint);
  font-size: 11px;
  text-align: center;
  line-height: 1.6;
}
.vc-card-divider {
  height: 1px;
  margin: 4px 0 0;
  background: var(--vc-line);
}

/* 错误 / 提示 / 素材 */
.vc-error {
  margin: 0;
  padding: 8px 10px;
  border-radius: 7px;
  background: #fdecec;
  color: var(--danger);
  font-size: 12px;
  line-height: 1.6;
}
.vc-muted {
  margin: 0;
  color: var(--muted);
  font-size: 11px;
  line-height: 1.6;
}
.vc-files {
  display: grid;
  gap: 6px;
}
.vc-files > span {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  padding: 6px 9px;
  border: 1px solid var(--vc-line);
  border-radius: 7px;
  font-size: 11px;
}
.vc-files :is(select, button) {
  border: 1px solid var(--vc-line);
  border-radius: 5px;
  background: #fff;
  color: var(--text);
  font-size: 11px;
  cursor: pointer;
}
.vc-assets {
  border: 1px solid var(--vc-line);
  border-radius: 7px;
  padding: 8px 10px;
  font-size: 11px;
  color: var(--muted);
}
.vc-assets > summary {
  cursor: pointer;
  color: var(--text);
}
.vc-assets p {
  margin: 6px 0 0;
  line-height: 1.6;
}
.vc-asset-list {
  max-height: 150px;
  overflow: auto;
}
.vc-asset-row label {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

/* 已有任务后的对话记录 */
.vc-messages {
  display: grid;
  gap: 10px;
  max-height: 220px;
  margin-bottom: 14px;
  padding-right: 4px;
  overflow: auto;
}
.vc-message {
  padding: 10px 12px;
  border-radius: 9px;
  font-size: 12px;
  line-height: 1.7;
}
.vc-message.is-user {
  background: #f4f6fb;
}
.vc-message.is-agent {
  background: var(--vc-blue-soft);
}
.vc-message > span {
  display: block;
  margin-bottom: 4px;
  color: var(--muted);
  font-size: 10px;
}
.vc-message p {
  margin: 0;
  color: var(--ink);
}
.vc-message button {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  margin-top: 8px;
  padding: 4px 9px;
  border: 0;
  border-radius: 6px;
  background: #fff;
  color: var(--vc-blue);
  font-size: 11px;
  cursor: pointer;
}

/* 右卡片：预览 */
.vc-preview-head {
  justify-content: space-between;
}
.vc-card-head-title {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}
.vc-preview-head select {
  max-width: 150px;
  height: 28px;
  padding: 0 6px;
  border: 1px solid var(--vc-line);
  border-radius: 6px;
  background: #fff;
  color: var(--text);
  font-size: 11px;
}
.vc-preview-stage {
  display: flex;
  min-height: 250px;
  flex: 1 1 auto;
  align-items: center;
  justify-content: center;
  margin-top: 16px;
  border-radius: 9px;
  background: var(--vc-blue-soft);
  overflow: hidden;
}
.vc-preview-stage video {
  display: block;
  width: 100%;
  max-height: 320px;
  background: #111827;
}
.vc-preview-empty {
  display: grid;
  justify-items: center;
  gap: 10px;
  padding: 36px 18px;
  text-align: center;
}
.vc-play-ring {
  display: grid;
  width: 52px;
  height: 52px;
  place-items: center;
  margin-bottom: 6px;
  border: 2px solid #a7b2d8;
  border-radius: 50%;
  color: #8b98c6;
}
.vc-preview-empty strong {
  color: var(--ink);
  font-size: 15px;
  font-weight: 650;
}
.vc-preview-empty > span:last-child {
  color: #7c859a;
  font-size: 12px;
}
.vc-preview-foot {
  display: flex;
  align-items: center;
  gap: 7px;
  margin-top: auto;
  padding-top: 16px;
  color: var(--muted);
  font-size: 12px;
}
.vc-downloads {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 12px;
}
.vc-downloads button {
  padding: 5px 10px;
  border: 1px solid var(--vc-line);
  border-radius: 6px;
  background: #fff;
  color: var(--text);
  font-size: 11px;
  cursor: pointer;
}
.vc-downloads button:hover {
  color: var(--vc-blue);
  border-color: var(--vc-blue);
}
.vc-review {
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px solid var(--vc-line);
}
.vc-review h4 {
  margin: 0 0 6px;
  font-size: 12px;
  font-weight: 600;
}
.vc-review p {
  margin: 4px 0;
  color: var(--text);
  font-size: 11px;
  line-height: 1.6;
}
.vc-review small {
  color: var(--faint);
  font-size: 10px;
}

@media (max-width: 1080px) {
  .vc-grid {
    grid-template-columns: minmax(0, 1fr);
  }
  .vc-preview-stage {
    min-height: 220px;
  }
}
@media (max-width: 640px) {
  .vc-card {
    padding: 16px;
  }
  .vc-header {
    flex-direction: column;
    align-items: flex-start;
  }
  .vc-header h2 {
    font-size: 18px;
  }
}
</style>
