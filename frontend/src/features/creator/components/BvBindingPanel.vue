<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { CircleCheck, ExternalLink, Film } from '@lucide/vue'
import {
  bindBvToTask,
  getPostPublishReadiness,
  getTaskVideoBinding,
  verifyTaskVideoBinding,
} from '@/features/creator/api/creator'
import { formatBindingVersion, formatVideoTimecode } from '@/features/creator/composables/creatorWorkspaceUtils'
import type { PostPublishReadiness, TaskVideoBinding } from '@/features/creator/types/creator'
import { ApiError } from '@/shared/api/http'
import { errorText } from '@/shared/utils/error'

const props = defineProps<{ taskId: string; bilibiliUid?: string | null; readOnly?: boolean }>()
const emit = defineEmits<{
  bound: [binding: TaskVideoBinding]
  bindingReady: [binding: TaskVideoBinding | null]
  openScreening: []
}>()

const binding = ref<TaskVideoBinding | null>(null)
const readiness = ref<PostPublishReadiness | null>(null)
const loading = ref(true)
const saving = ref(false)
const verifying = ref(false)
const editing = ref(false)
const input = ref<HTMLInputElement | null>(null)
const bvInput = ref('')
const inputError = ref('')
const requestError = ref('')
const loadError = ref('')
let disposed = false

const busy = computed(() => loading.value || saving.value || verifying.value)
const saved = computed(() => binding.value && !editing.value ? binding.value : null)
const version = computed(() => saved.value ? saved.value.version : readiness.value?.version)
const bvid = computed(() => parseBvid(bvInput.value))
const canEdit = computed(() => !props.readOnly && readiness.value?.ready && Boolean(readiness.value.version))
const canVerify = computed(() => !props.readOnly && saved.value?.publishedVersionId &&
  ['WAITING_VERIFY', 'VIDEO_NOT_FOUND'].includes(saved.value.bindingStatus) && saved.value.bilibiliUid === props.bilibiliUid,
)
const verificationTitle = computed(() => {
  switch (saved.value?.bindingStatus) {
    case 'BOUND': return saved.value.videoTitle || '已绑定视频'
    case 'UID_MISMATCH': return '视频不属于当前 B 站账号'
    case 'VIDEO_NOT_FOUND': return verifying.value ? '正在核对视频归属…' : '暂时找不到这条视频'
    default: return verifying.value ? '正在核对视频归属…' : 'BV 已保存，待核对'
  }
})

function parseBvid(value: string) {
  const text = value.trim()
  const match = /^BV([0-9A-Za-z]{10})$/i.exec(text)
  if (match) return `BV${match[1]}`
  try {
    const url = new URL(text.startsWith('http://') || text.startsWith('https://') ? text : `https://${text}`)
    if (!['bilibili.com', 'www.bilibili.com', 'm.bilibili.com'].includes(url.hostname)) return ''
    const path = /^\/video\/BV([0-9A-Za-z]{10})\/?$/i.exec(url.pathname)
    return path ? `BV${path[1]}` : ''
  } catch {
    return ''
  }
}

function videoUrl(id: string) {
  return `https://www.bilibili.com/video/${encodeURIComponent(id)}/`
}

async function readBinding() {
  try {
    return await getTaskVideoBinding(props.taskId)
  } catch (failure) {
    if (failure instanceof ApiError && failure.status === 404) return null
    throw failure
  }
}

async function loadContext() {
  loading.value = true
  loadError.value = ''
  const [stored, target] = await Promise.allSettled([readBinding(), getPostPublishReadiness(props.taskId)])
  if (disposed) return
  if (stored.status === 'fulfilled') {
    binding.value = stored.value
    emit('bindingReady', stored.value)
  } else {
    loadError.value = errorText(stored.reason, '暂时无法读取绑定状态')
  }
  if (target.status === 'fulfilled') readiness.value = target.value
  else if (!loadError.value) loadError.value = errorText(target.reason, '暂时无法核对成片版本')
  loading.value = false
}

function applyBinding(result: TaskVideoBinding) {
  binding.value = result
  editing.value = false
  emit('bindingReady', result)
  if (result.bindingStatus === 'BOUND') emit('bound', result)
}

async function recoverBinding(id: string, versionId: string) {
  const stored = await readBinding().catch(() => null)
  return !disposed && stored?.bvid === id && stored.publishedVersionId === versionId ? stored : null
}

async function verifySaved(target: TaskVideoBinding) {
  const versionId = target.publishedVersionId
  if (!versionId || verifying.value || disposed) return
  verifying.value = true
  requestError.value = ''
  try {
    const result = await verifyTaskVideoBinding(props.taskId, target.bvid, versionId)
    if (!disposed) applyBinding(result)
  } catch (failure) {
    // 请求返回前已完成核对时，重新读取已保存的结果即可恢复页面。
    const restored = await recoverBinding(target.bvid, versionId)
    if (disposed) return
    if (restored && restored.bindingStatus !== target.bindingStatus) applyBinding(restored)
    else {
      requestError.value = failure instanceof ApiError && failure.status >= 400 && failure.status < 500
        ? errorText(failure, '暂时无法核对这条视频，请重试')
        : '暂时无法从 B 站读取这条视频，可以稍后重新核对。'
    }
    if (!restored && failure instanceof ApiError && failure.status === 409) await loadContext()
  } finally {
    verifying.value = false
  }
}

async function handleBind() {
  const versionId = readiness.value?.version?.versionId
  const uid = props.bilibiliUid
  const id = bvid.value
  if (!canEdit.value || !versionId || !uid || busy.value) return
  if (!id) {
    inputError.value = /\bb23\.tv\//i.test(bvInput.value)
      ? '打开短链接后，复制浏览器里的视频地址。'
      : '请输入 BV 号，或粘贴 B 站视频页面的地址。'
    input.value?.focus()
    return
  }
  saving.value = true
  requestError.value = ''
  let result: TaskVideoBinding | null = null
  try {
    result = await bindBvToTask(props.taskId, {
      userId: 'default', bilibiliUid: uid, bvid: id, expectedVersionId: versionId,
    })
  } catch (failure) {
    if (failure instanceof ApiError && failure.status >= 400 && failure.status < 500) {
      requestError.value = errorText(failure, '暂时无法保存 BV')
      if (failure.status === 409) await loadContext()
    } else {
      result = await recoverBinding(id, versionId)
      if (!result && !disposed) requestError.value = errorText(failure, '暂时无法确认是否已保存，请重试')
    }
  } finally {
    saving.value = false
  }
  if (!result || disposed) return
  applyBinding(result)
  if (result.bindingStatus === 'WAITING_VERIFY' && result.bvid === id && result.publishedVersionId === versionId) {
    await verifySaved(result)
  }
}

async function editBinding() {
  if (!saved.value || busy.value) return
  bvInput.value = saved.value.bvid
  requestError.value = ''
  editing.value = true
  await nextTick()
  input.value?.focus()
}

onMounted(loadContext)
onBeforeUnmount(() => { disposed = true })
</script>

<template>
  <section class="published-binding" aria-labelledby="published-binding-heading" :aria-busy="busy">
    <header>
      <h4 id="published-binding-heading">绑定已发布视频</h4>
      <p v-if="!saved">把已经发到 B 站的视频关联到这版成片。</p>
    </header>

    <div v-if="version" class="published-binding-version">
      <Film :size="20" aria-hidden="true" />
      <div>
        <strong>{{ formatBindingVersion(version) }}</strong>
        <span v-if="version.originalFileName">{{ version.originalFileName }}</span>
      </div>
      <time v-if="version.durationMs">{{ formatVideoTimecode(Math.round(version.durationMs / 1000) * 1000) }}</time>
    </div>

    <div v-if="loadError" class="published-binding-warning" role="alert">
      <p>{{ loadError }}</p>
      <button type="button" class="creator-secondary-action" :disabled="busy" @click="loadContext">重新读取</button>
    </div>

    <template v-if="saved">
      <div class="published-binding-status" role="status">
        <CircleCheck v-if="saved.bindingStatus === 'BOUND'" :size="20" aria-hidden="true" />
        <div>
          <strong>{{ verificationTitle }}</strong>
          <a :href="videoUrl(saved.bvid)" target="_blank" rel="noopener noreferrer">
            {{ saved.bvid }} <ExternalLink :size="13" aria-hidden="true" />
          </a>
        </div>
      </div>
      <p v-if="saved.bindingStatus !== 'BOUND' && saved.verifyMessage" class="published-binding-note">{{ saved.verifyMessage }}</p>
      <p v-if="!saved.publishedVersionId" class="published-binding-note">这条历史记录还没有明确的成片版本。</p>
      <p v-if="bilibiliUid && saved.bindingStatus !== 'BOUND' && saved.bilibiliUid !== bilibiliUid" class="published-binding-note">
        账号 UID 已更新，请重新确认这条视频。
      </p>
      <div v-if="!readOnly && saved.bindingStatus !== 'BOUND'" class="published-binding-actions">
        <button v-if="canVerify" type="button" class="creator-primary-button" :disabled="busy" @click="verifySaved(saved)">
          {{ verifying ? '正在核对…' : '核对这个 BV' }}
        </button>
        <button type="button" class="creator-secondary-action" :disabled="busy" @click="editBinding">
          {{ saved.publishedVersionId ? '修改 BV' : '重新确认版本' }}
        </button>
      </div>
    </template>

    <p v-else-if="loading" role="status" class="published-binding-note">正在核对成片版本和绑定状态…</p>

    <template v-else-if="!loadError">
      <div v-if="!readiness?.ready || !version" class="published-binding-warning">
        <p>{{ readiness?.blockingReason || '请先完成这版成片的试映。' }}</p>
        <button type="button" class="creator-secondary-action" @click="emit('openScreening')">返回成片试映</button>
      </div>
      <p v-else-if="readOnly" class="published-binding-note">进入项目的观众反馈阶段后可以绑定。</p>
      <p v-else-if="!bilibiliUid" class="published-binding-note">添加 B 站 UID 后就可以关联视频。</p>
      <form v-else class="published-binding-form" @submit.prevent="handleBind">
        <label for="published-video-bv">
          <span>BV 号或 B 站视频链接</span>
          <input id="published-video-bv" ref="input" v-model="bvInput" class="creator-input" type="text"
            autocomplete="off" autocapitalize="off" spellcheck="false" placeholder="粘贴 BV 号或视频长链接"
            :aria-invalid="Boolean(inputError)" :aria-describedby="inputError ? 'published-video-bv-error' : undefined"
            :disabled="busy" @input="inputError = ''; requestError = ''" />
        </label>
        <div class="published-binding-actions">
          <button type="submit" class="creator-primary-button" :disabled="busy || !bvInput.trim()">
            {{ saving ? '正在保存…' : '绑定并核对' }}
          </button>
          <button v-if="editing" type="button" class="creator-secondary-action" :disabled="busy" @click="editing = false; inputError = ''; requestError = ''">取消</button>
        </div>
        <p v-if="inputError" id="published-video-bv-error" role="alert" class="published-binding-error">{{ inputError }}</p>
        <div class="published-binding-meta">
          <span>账号 UID {{ bilibiliUid }}</span>
          <a v-if="bvid" :href="videoUrl(bvid)" target="_blank" rel="noopener noreferrer">
            在 B 站查看 <ExternalLink :size="13" aria-hidden="true" />
          </a>
        </div>
      </form>
    </template>

    <p v-if="requestError" role="alert" class="published-binding-error">{{ requestError }}</p>
  </section>
</template>

<style scoped>
.published-binding {
  display: grid;
  gap: 16px;
  max-width: 720px;
  min-width: 0;
  padding: clamp(16px, 3vw, 24px);
  border: 1px solid var(--border);
  border-radius: var(--r-lg);
  background: var(--surface);
}

.published-binding h4 { margin: 0; color: var(--ink); font-size: 18px; font-weight: 600; }
.published-binding header p,
.published-binding-note,
.published-binding-warning p { margin: 5px 0 0; color: var(--muted); font-size: 13px; line-height: 1.65; }

.published-binding-version,
.published-binding-status {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}

.published-binding-version { padding: 11px 13px; background: var(--surface-sub); border-radius: var(--r-sm); }
.published-binding-version svg { flex: none; color: var(--accent); }
.published-binding-version > div,
.published-binding-status > div { display: grid; flex: 1; min-width: 0; gap: 3px; overflow-wrap: anywhere; }
.published-binding-version strong,
.published-binding-status strong { color: var(--ink); font-size: 14px; font-weight: 600; }
.published-binding-version span, .published-binding-version time { color: var(--muted); font-size: 12px; }
.published-binding-version time { flex: none; font-variant-numeric: tabular-nums; }
.published-binding-status > svg { flex: none; color: var(--ok); }

.published-binding-form {
  display: grid;
  grid-template-columns: minmax(0, 1fr) max-content;
  align-items: end;
  gap: 8px 10px;
}

.published-binding-form label { display: grid; gap: 6px; color: var(--text); font-size: 13px; }
.published-binding-form input { min-width: 0; width: 100%; }
.published-binding-actions { display: flex; flex-wrap: wrap; gap: 8px; }
.published-binding-meta { display: flex; justify-content: space-between; flex-wrap: wrap; gap: 6px; color: var(--muted); font-size: 12px; }
.published-binding-form > :is(p, .published-binding-meta) { grid-column: 1 / -1; }
.published-binding a { display: inline-flex; align-items: center; gap: 4px; justify-self: start; color: var(--accent-strong); }
.published-binding-status a { font-size: 13px; }
.published-binding-error { margin: 0; color: var(--danger); font-size: 13px; overflow-wrap: anywhere; }
.published-binding-warning { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; }
.published-binding-warning p { flex: 1 1 200px; margin: 0; }

@media (max-width: 560px) {
  .published-binding-form { grid-template-columns: minmax(0, 1fr); }
  .published-binding-form .published-binding-actions { order: 2; }
  .published-binding-form .published-binding-actions > button[type='submit'] { flex: 1; }
}
</style>
