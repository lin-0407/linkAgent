<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { loadMultiAgentRuns, retryMultiAgentRun, type MultiAgentRun } from '@/features/assistant/api/agent'

const props = defineProps<{ sessionId: string; generating: boolean; showErrors: boolean }>()
const emit = defineEmits<{ 'retry-completed': [sessionId: string, answer: string] }>()
const runs = ref<MultiAgentRun[]>([])
const error = ref('')
const actionError = ref('')
const retrying = ref('')
let generation = 0
let requestNumber = 0
let timer: ReturnType<typeof setInterval> | undefined

function label(status: string) {
  const labels: Record<string, string> = {
    PENDING: '等待依赖', RUNNING: '排队或执行中', SUCCESS: '已完成', FAILED: '失败',
    SKIPPED: '已跳过', OUTCOME_UNKNOWN: '结果未确认', SUCCEEDED: '已完成',
    PARTIAL: '部分完成', INTERRUPTED: '已中断',
  }
  return labels[status] || status
}

async function refresh() {
  const session = props.sessionId
  const current = generation
  const request = ++requestNumber
  if (!session) return
  try {
    const value = await loadMultiAgentRuns(session)
    if (current !== generation || session !== props.sessionId || request !== requestNumber) return
    runs.value = value
    error.value = ''
  } catch (e) {
    if (current === generation && request === requestNumber) error.value = (e as Error).message || '执行记录加载失败'
  }
}

async function retry(run: MultiAgentRun) {
  if (retrying.value || props.generating) return
  if (!window.confirm('将重试明确失败的推理节点，并继续之前未执行且依赖已满足的节点，可能产生新的模型或工具费用。确认继续吗？')) return
  const session = props.sessionId
  const current = generation
  retrying.value = run.runId
  actionError.value = ''
  try {
    const result = await retryMultiAgentRun(session, run.runId)
    if (current === generation && result.run.finalAnswer) {
      if (result.historyRecorded) emit('retry-completed', session, result.run.finalAnswer)
      else actionError.value = '重试结果已保存，但未能写入聊天历史，请在执行记录里查看。'
    }
  } catch (e) {
    if (current === generation) actionError.value = `重试请求未完成：${(e as Error).message || '状态未知'}。请先查看执行记录。`
  } finally {
    if (current === generation) {
      retrying.value = ''
      await refresh()
    }
  }
}

watch(() => props.sessionId, () => {
  generation++
  runs.value = []
  error.value = ''
  actionError.value = ''
  retrying.value = ''
  if (timer) clearInterval(timer)
  if (props.sessionId) {
    void refresh()
    timer = setInterval(() => void refresh(), 3000)
  }
}, { immediate: true })
onBeforeUnmount(() => { generation++; if (timer) clearInterval(timer) })
</script>

<template>
  <section v-if="runs.length || (error && showErrors) || actionError" class="multi-runs" aria-label="多任务执行记录">
    <details v-if="runs.length" open>
      <summary>多任务执行记录（{{ runs.length }}）</summary>
      <details v-for="run in runs" :key="run.runId" :open="run.status !== 'SUCCEEDED'">
        <summary>{{ label(run.status) }} · {{ run.userMessage }}</summary>
        <ul>
          <li v-for="node in run.nodes" :key="node.id">
            <div><strong>{{ node.subTask }}</strong><span>{{ label(node.status) }}</span></div>
            <p v-if="node.summary">{{ node.summary }}</p>
            <p v-if="node.error" class="error">{{ node.error }}</p>
          </li>
        </ul>
        <p v-if="run.stopReason" class="note">{{ run.stopReason }}</p>
        <p v-if="run.finalAnswer" class="answer">{{ run.finalAnswer }}</p>
        <p v-if="run.nodes.some(node => node.status === 'OUTCOME_UNKNOWN')" class="note">
          有节点的结果尚未确认，请先核对外部操作和费用；系统不会自动重试这些节点。
        </p>
        <button v-if="run.canRetry" type="button" :disabled="!!retrying || generating" @click="retry(run)">
          {{ retrying === run.runId ? '正在重试…' : '重试可恢复的节点' }}
        </button>
      </details>
    </details>
    <p v-if="error" class="error">{{ error }}</p>
    <p v-if="actionError" class="error">{{ actionError }}</p>
  </section>
</template>

<style scoped>
.multi-runs { display: grid; gap: 8px; margin: 8px 0; font-size: 13px; }
details { border: 1px solid var(--border-color, #d9e0e6); border-radius: 10px; padding: 10px 12px; background: var(--surface, #fff); }
details details { margin-top: 8px; }
summary { cursor: pointer; overflow-wrap: anywhere; font-weight: 600; }
ul { list-style: none; margin: 10px 0; padding: 0; display: grid; gap: 8px; }
li { border-top: 1px solid #e8edf0; padding-top: 7px; }
li div { display: flex; gap: 8px; justify-content: space-between; }
li span { flex-shrink: 0; }
p { margin: 5px 0; white-space: pre-wrap; overflow-wrap: anywhere; }
.error { color: #b42318; }
.note { color: #84520b; }
.answer { max-height: 12em; overflow: auto; }
button { margin-top: 8px; cursor: pointer; }
button:disabled { cursor: not-allowed; opacity: .55; }
</style>
