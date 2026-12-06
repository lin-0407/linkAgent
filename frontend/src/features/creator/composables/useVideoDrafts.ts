import { computed, onBeforeUnmount, onMounted, ref, watch, type Ref } from 'vue'
import {
  cancelVideoDraft,
  creationKey,
  readVideoDrafts,
  resumeVideoDraft,
  startVideoDraft,
} from '@/features/creator/api/creationProduction'
import type { VideoDraft, VideoDraftWorkspace, VideoDraftRequest } from '@/features/creator/types/creationProduction'
import { ApiError } from '@/shared/api/http'
import { errorText } from '@/shared/utils/error'

type DraftSubmission = { task: string; input: VideoDraftRequest; key: string }
const draftRequestKey = (task: string) => `video-draft-request:${task}`
const rejectedWithoutExecution = new Set([400, 401, 403, 404, 405, 409, 413, 422])

function storedSubmission(task: string): DraftSubmission | null {
  try {
    const saved = JSON.parse(sessionStorage.getItem(draftRequestKey(task)) || 'null') as DraftSubmission | null
    return saved?.task === task && typeof saved.key === 'string' && saved.key.length > 0 &&
      Number.isInteger(saved.input?.expectedWorkspaceRevision) && Array.isArray(saved.input?.assetIds)
      ? saved
      : null
  } catch {
    return null
  }
}

export function useVideoDrafts(taskId: Ref<string>) {
  const workspace = ref<VideoDraftWorkspace | null>(null)
  const pendingSubmission = ref<DraftSubmission | null>(null)
  const actionError = ref('')
  const readError = ref('')
  const error = computed(() => actionError.value || readError.value)
  const busy = ref(false)
  const loading = ref(false)
  const latest = computed(() => workspace.value?.versions[0] ?? null)
  const running = computed(() => Boolean(latest.value &&
    ['PREPARING', 'EXECUTING', 'CANCEL_REQUESTED'].includes(latest.value.status)))
  let generation = 0
  let readVersion = 0
  let timer: ReturnType<typeof setTimeout> | undefined
  let reading: Promise<void> | null = null
  const current = (task: string, token: number) => task === taskId.value && token === generation

  function clearPending(attempt: DraftSubmission) {
    if (pendingSubmission.value?.key !== attempt.key) return
    pendingSubmission.value = null
    try {
      sessionStorage.removeItem(draftRequestKey(attempt.task))
    } catch {
      /* 服务端已知的结果不依赖本机缓存。 */
    }
  }

  async function refresh(force = false) {
    const task = taskId.value
    const token = generation
    if (!task) return
    if (reading && !force) return reading
    const version = ++readVersion
    const request = (async () => {
      try {
        const result = await readVideoDrafts(task)
        if (!current(task, token) || version !== readVersion) return
        workspace.value = result
        readError.value = ''
        const pending = pendingSubmission.value
        if (pending && result.versions.some((draft) => draft.requestKey === pending.key)) {
          clearPending(pending)
          actionError.value = ''
        }
      } catch (reason) {
        if (current(task, token) && version === readVersion)
          readError.value = errorText(reason, '视频制作进度读取失败')
      }
    })()
    reading = request
    try {
      await request
    } finally {
      if (reading === request) reading = null
    }
  }

  function resumePolling() {
    if (timer) clearTimeout(timer)
    if (!taskId.value || document.hidden) return
    const token = generation
    const delay = readError.value ? 10000 : running.value || pendingSubmission.value ? 2500 : 12000
    timer = setTimeout(async () => {
      await refresh()
      if (token === generation) resumePolling()
    }, delay)
  }

  function updateVersion(draft: VideoDraft) {
    const existing = workspace.value
    if (!existing) return
    // 保留试映带回来的旧版本，以及浏览器正在看的顺序。
    workspace.value = {
      ...existing,
      versions: [draft, ...existing.versions.filter((item) => item.draftId !== draft.draftId)],
    }
  }

  async function submit(attempt: DraftSubmission) {
    const { task, input, key } = attempt
    const token = generation
    if (!current(task, token) || busy.value) return false
    busy.value = true
    actionError.value = ''
    try {
      const accepted = await startVideoDraft(task, input, key)
      if (!current(task, token)) return false
      clearPending(attempt)
      updateVersion(accepted)
      await refresh(true)
      return current(task, token)
    } catch (reason) {
      if (!current(task, token)) return false
      await refresh(true)
      if (!current(task, token)) return false
      if (workspace.value?.versions.some((draft) => draft.requestKey === key)) return true
      if (reason instanceof ApiError && rejectedWithoutExecution.has(reason.status)) clearPending(attempt)
      actionError.value = errorText(reason, '视频制作提交结果待确认')
      return false
    } finally {
      if (current(task, token)) {
        busy.value = false
        resumePolling()
      }
    }
  }

  async function start(input: VideoDraftRequest) {
    const task = taskId.value
    if (!task || busy.value || pendingSubmission.value) return false
    // 请求送出前保存原文与请求键。失联时只能用这一份重试，避免把超时当成新的制作授权。
    const attempt: DraftSubmission = { task, input: structuredClone(input), key: creationKey() }
    pendingSubmission.value = attempt
    try {
      sessionStorage.setItem(draftRequestKey(task), JSON.stringify(attempt))
    } catch {
      /* 本机存储不可用时，当前页面仍保留原请求。 */
    }
    return submit(attempt)
  }

  async function retrySubmission() {
    const attempt = pendingSubmission.value
    if (!attempt || busy.value) return false
    const token = generation
    await refresh(true)
    if (!current(attempt.task, token)) return false
    if (!pendingSubmission.value) return true
    return submit(attempt)
  }

  async function changeDraft(kind: 'resume' | 'cancel') {
    const task = taskId.value
    const currentWorkspace = workspace.value
    const draft = latest.value
    const token = generation
    if (!task || !currentWorkspace || !draft || busy.value) return
    busy.value = true
    actionError.value = ''
    try {
      const updated = kind === 'resume'
        ? await resumeVideoDraft(task, draft.draftId, currentWorkspace.runtime.workspaceRevision)
        : await cancelVideoDraft(task, draft.draftId)
      if (!current(task, token)) return
      updateVersion(updated)
      await refresh(true)
    } catch (reason) {
      if (!current(task, token)) return
      await refresh(true)
      if (current(task, token) && latest.value?.draftId === draft.draftId && latest.value.status === draft.status)
        actionError.value = errorText(reason, kind === 'resume' ? '暂时未能继续制作，请重试' : '暂时未能结束制作，请重试')
    } finally {
      if (current(task, token)) {
        busy.value = false
        resumePolling()
      }
    }
  }

  async function refreshWhenVisible() {
    if (document.hidden) {
      if (timer) clearTimeout(timer)
      return
    }
    const token = generation
    await refresh()
    if (token === generation) resumePolling()
  }

  watch(taskId, async (task) => {
    const token = ++generation
    if (timer) clearTimeout(timer)
    reading = null
    workspace.value = null
    actionError.value = ''
    readError.value = ''
    busy.value = false
    pendingSubmission.value = task ? storedSubmission(task) : null
    loading.value = Boolean(task)
    if (!task) return
    await refresh()
    if (token !== generation) return
    loading.value = false
    resumePolling()
  }, { immediate: true, flush: 'sync' })
  onMounted(() => {
    document.addEventListener('visibilitychange', refreshWhenVisible)
    window.addEventListener('focus', refreshWhenVisible)
  })
  onBeforeUnmount(() => {
    generation++
    if (timer) clearTimeout(timer)
    document.removeEventListener('visibilitychange', refreshWhenVisible)
    window.removeEventListener('focus', refreshWhenVisible)
  })
  return {
    workspace, latest, running, error, busy, loading, pendingSubmission, refresh, start, retrySubmission,
    resume: () => changeDraft('resume'),
    cancel: () => changeDraft('cancel'),
  }
}
