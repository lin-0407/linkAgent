<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { errorText } from '@/shared/utils/error'
import { RefreshCw } from '@lucide/vue'
import { useRouter } from 'vue-router'
import { listCreatorTasks } from '@/features/creator/api/creator'
import PageHeader from '@/shared/components/PageHeader.vue'
import BilibiliAccountPanel from '@/features/creator/components/BilibiliAccountPanel.vue'
import BvBindingPanel from '@/features/creator/components/BvBindingPanel.vue'
import LinkedVideoGrid from '@/features/creator/components/LinkedVideoGrid.vue'
import { useCreatorStore } from '@/features/creator/stores/creatorStore'
import { statusLabel } from '@/features/creator/composables/creatorWorkspaceUtils'
import { useAssistantBusinessRefresh } from '@/shared/composables/useAssistantBusinessRefresh'
import type {
  BilibiliAccount,
  CreatorTaskSummary,
} from '@/features/creator/types/creator'

const router = useRouter()
const creatorStore = useCreatorStore()

// 当前绑定的 B 站 UID — 账号加载成功后设置
const currentUid = ref<string | null>(null)
// 同步完成后调用视频网格公开的 refresh，不通过重建整页来刷新数据。
const videoGrid = ref<InstanceType<typeof LinkedVideoGrid> | null>(null)
const tasks = ref<CreatorTaskSummary[]>([])
const selectedBindTaskId = ref('')
const loadingTasks = ref(false)
const taskError = ref('')
const bindingRefreshKey = ref(0)

onMounted(loadTasks)
useAssistantBusinessRefresh(['tasks.', 'bilibili.', 'feedback.', 'review.', 'screening.'], async () => {
  await loadTasks()
  await videoGrid.value?.refresh()
})

watch(selectedBindTaskId, () => {
  // 全局助手与页面的绑定目标保持一致，不能继续读取上一个创作任务。
  creatorStore.setSelectedTaskId(selectedBindTaskId.value || null)
})

async function loadTasks() {
  loadingTasks.value = true
  taskError.value = ''
  try {
    tasks.value = await listCreatorTasks(50)
    // 响应到达时再读取当前选择，避免刷新期间的用户切换被旧快照覆盖。
    const currentTaskId = selectedBindTaskId.value
    const nextTaskId = tasks.value.some((task) => task.taskId === currentTaskId)
      ? currentTaskId
      : (tasks.value[0]?.taskId ?? '')
    selectedBindTaskId.value = nextTaskId
    bindingRefreshKey.value += 1
  } catch (e) {
    taskError.value = errorText(e, '读取任务列表失败')
  } finally {
    loadingTasks.value = false
  }
}

/** 带上任务和目标步骤，创作台仍会按服务端状态执行自身门禁。 */
async function returnToPreflight() {
  const taskId = selectedBindTaskId.value
  if (!taskId) return
  creatorStore.setSelectedTaskId(taskId)
  creatorStore.setRestoredTaskId(taskId)
  creatorStore.setActiveInteractiveTaskId(null)
  creatorStore.setActiveStep('preflight')
  await router.push({
    name: 'creator',
    query: { taskId, step: 'preflight' },
  })
}

/** 账号就绪回调 */
function onAccountReady(account: BilibiliAccount | null) {
  currentUid.value = account?.bilibiliUid || null
}

/** 同步完成后立即刷新卡片，避免用户手动刷新浏览器。 */
function onSyncCompleted() {
  bindingRefreshKey.value += 1
  void videoGrid.value?.refresh()
}

function onVideoBound() {
  void videoGrid.value?.refresh()
}
</script>

<template>
  <div class="video-analysis-page">
    <PageHeader title="视频分析" description="绑定已发布的视频，打开对应项目的观众反馈和复盘。" />

    <BilibiliAccountPanel
      @account-ready="onAccountReady"
      @sync-completed="onSyncCompleted"
    />

    <section v-if="currentUid" class="video-binding-section">
      <header class="video-binding-header">
        <div>
          <h3>发布后绑定视频</h3>
        </div>
        <button
          type="button"
          class="creator-btn creator-btn-secondary"
          :disabled="loadingTasks"
          @click="loadTasks"
        >
          <RefreshCw :size="16" :stroke-width="1.8" aria-hidden="true" />
          {{ loadingTasks ? '读取中...' : '刷新任务' }}
        </button>
      </header>

      <p v-if="taskError" class="video-binding-error">{{ taskError }}</p>

      <template v-else-if="tasks.length > 0">
        <label class="video-binding-task-field" for="video-binding-task">
          <span>关联项目</span>
          <select id="video-binding-task" v-model="selectedBindTaskId">
            <option v-for="task in tasks" :key="task.taskId" :value="task.taskId">
              {{ task.taskName || '未命名项目' }}（{{ statusLabel(task.status) }}）
            </option>
          </select>
        </label>

        <BvBindingPanel
          v-if="selectedBindTaskId"
          :key="[selectedBindTaskId, bindingRefreshKey].join(':')"
          :task-id="selectedBindTaskId"
          :bilibili-uid="currentUid"
          @bound="onVideoBound"
          @open-screening="returnToPreflight"
        />
      </template>

      <p v-else class="video-binding-empty">
        这里会列出可关联的项目。请先在创作台创建项目并完成成片试映。
      </p>
    </section>

    <LinkedVideoGrid
      v-if="currentUid"
      ref="videoGrid"
      :bilibili-uid="currentUid"
    />
  </div>
</template>

<style scoped>
.video-analysis-page {
  max-width: 1280px;
  margin: 0 auto;
  padding: 22px 24px 72px;
}

.video-binding-section {
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--r);
  margin-bottom: 20px;
  padding: 16px 20px 4px;
}

.video-binding-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 16px;
}

.video-binding-header h3 {
  margin: 0 0 6px;
  font-size: var(--fs-md);
  font-weight: 600;
  color: var(--ink);
}

.video-binding-empty,
.video-binding-error {
  margin: 0;
  font-size: var(--fs-sm);
  line-height: 1.6;
  color: var(--creator-muted-ink, var(--muted));
}

.video-binding-error {
  color: var(--danger);
  margin-bottom: 12px;
}

.video-binding-task-field {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-bottom: 14px;
}

.video-binding-task-field span {
  font-size: var(--fs-sm);
  color: var(--creator-muted-ink, var(--muted));
}

.video-binding-task-field select {
  border: 1px solid var(--border-strong);
  border-radius: var(--r-sm);
  background: var(--surface);
  color: var(--ink);
  font-size: var(--fs-base);
  min-height: 44px;
  padding: 0 12px;
}

.video-binding-task-field select:focus {
  border-color: var(--accent);
  outline: none;
  box-shadow: 0 0 0 3px var(--accent-ring);
}

.video-binding-header .creator-btn {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  min-height: 44px;
}

.video-binding-empty {
  padding-bottom: 16px;
}

/* 响应式 */
@media (max-width: 640px) {
  .video-analysis-page {
    padding: 20px 16px 48px;
  }

  .video-analysis-header h2 {
    font-size: var(--fs-xl);
  }

  .video-binding-header {
    flex-direction: column;
  }

}
</style>
