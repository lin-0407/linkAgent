<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { ArrowRight, ChevronDown, ExternalLink, LoaderCircle, RefreshCw } from '@lucide/vue'
import BilibiliAccountPanel from '@/features/creator/components/BilibiliAccountPanel.vue'
import BvBindingPanel from '@/features/creator/components/BvBindingPanel.vue'
import FeedbackEvidencePanel from '@/features/creator/components/FeedbackEvidencePanel.vue'
import CreatorFeedbackQuotes from '@/features/creator/components/CreatorFeedbackQuotes.vue'
import { useCreatorWorkspaceShell } from '@/features/creator/composables/useCreatorWorkspaceContext'
import { isActiveFeedbackFetch } from '@/features/creator/composables/useCreatorFeedback'
import { formatBindingVersion, getRecordText, parseJsonArray } from '@/features/creator/composables/creatorWorkspaceUtils'
import { quotesForFeedbackAction, readFeedbackQuotes } from '@/features/creator/composables/feedbackQuotes'
import type { BilibiliAccount, TaskVideoBinding } from '@/features/creator/types/creator'

const {
  openGuidanceEditor,
  feedbackDashboard,
  isRetryingClassification,
  refreshFeedbackClassification,
  retryFeedbackClassification,
  feedbackFetchResult,
  feedbackFetchJob,
  isSubmittingFeedbackFetch,
  isStoppingFeedbackFetch,
  cancelFeedbackFetch,
  feedbackReport,
  feedbackAnalysisJob,
  isReviewBusy,
  hasReportHistory,
  openResultModal,
  canEnterFeedback,
  feedbackImportFile,
  feedbackImportWarnings,
  isImportingFeedback,
  isFetchingFeedback,
  importFeedbackFile,
  hasFeedbackSampleInput,
  isSavingFeedback,
  submitFeedback,
  canRunFeedbackAnalyze,
  runFeedbackAnalyze,
  isAnalyzingFeedback,
  feedbackScriptBv,
  fetchFeedbackByBv,
  feedbackScriptForm,
  selectedTaskId,
  handleFeedbackFileChange,
  feedbackForm,
  feedbackAnalyzeForm,
  feedback,
  formatDate,
  isActiveStepReadOnly,
} = useCreatorWorkspaceShell()
const emit = defineEmits<{ continueReport: []; continueScreening: []; bindingChanged: [] }>()

const bilibiliAccount = ref<BilibiliAccount | null>(null)
const taskVideoBinding = ref<TaskVideoBinding | null>(null)
const feedbackFileInput = ref<HTMLInputElement | null>(null)
const readFeedbackButton = ref<HTMLButtonElement | null>(null)
const bindingRefreshKey = ref(0)
const feedbackBindingReady = computed(() => taskVideoBinding.value?.bindingStatus === 'BOUND')
const feedbackBvMatchesBinding = computed(
  () => feedbackBindingReady.value && feedbackScriptBv.value === taskVideoBinding.value?.bvid,
)
const canUpdateFeedback = computed(() =>
  !isActiveStepReadOnly.value && canEnterFeedback.value &&
  !isFetchingFeedback.value && !isImportingFeedback.value && !isSavingFeedback.value && !isAnalyzingFeedback.value,
)
const canRead = computed(() => canUpdateFeedback.value && feedbackBvMatchesBinding.value)
const publishedUrl = computed(() => {
  const bvid = taskVideoBinding.value?.bvid
  return bvid && /^BV[0-9A-Za-z]{10}$/.test(bvid) ? 'https://www.bilibili.com/video/' + bvid + '/' : ''
})
const metrics = computed(() => {
  const dashboard = feedbackDashboard.value
  if (!dashboard) return []
  const counts = [
    { label: '播放', value: dashboard.metric?.viewCount },
    { label: '评论', value: dashboard.commentCount },
    { label: '弹幕', value: dashboard.danmakuCount },
  ]
  return counts.filter((item) => item.value != null)
})
const feedbackReadAt = computed(() => feedbackDashboard.value?.recentItems[0]?.createTime)
const isReadPending = computed(() => isActiveFeedbackFetch(feedbackFetchJob.value))
const emptyRead = computed(() => {
  const result = feedbackFetchJob.value?.result
  return Boolean(result && result.commentCount + result.danmakuCount === 0)
})
const fetchStatusText = computed(() => {
  if (isSubmittingFeedbackFetch.value) return '正在提交读取请求…'
  const job = feedbackFetchJob.value
  switch (job?.status) {
    case 'QUEUED': return '等待读取 B 站反馈'
    case 'RUNNING': return '正在从 B 站读取反馈'
    case 'IMPORTING': return '正在保存评论和弹幕'
    case 'FAILED': return '这次读取未完成'
    case 'CANCELED': return '读取已停止'
    case 'COMPLETED':
      if (emptyRead.value) return '本次读到 0 条评论和弹幕'
      return job.result?.warnings.length ? '已保存本次读取结果，采集有提示' : ''
    default: return ''
  }
})
const classification = computed(() => feedbackDashboard.value?.classification)
const classificationText = computed(() => {
  const progress = classification.value
  if (!progress) return ''
  const counts = `${formatCount.format(progress.classifiedCount)} / ${formatCount.format(progress.totalCount)} 条`
  switch (progress.status) {
    case 'QUEUED': return '已导入，等待分类'
    case 'RUNNING': return `模型分类中 · ${counts}`
    case 'COMPLETED': return '模型分类完成'
    case 'USING_RULES': return progress.classifiedCount > 0
      ? `已分类 ${counts}，其余按关键词分类`
      : '模型分类未完成，已按关键词分类'
  }
})
const parsedReport = computed(() => feedbackReport.value?.parseStatus === 'PARSED' ? feedbackReport.value : null)
const analysisStatusText = computed(() => {
  if (feedbackAnalysisJob.value?.status === 'QUEUED') return '等待分析评论和弹幕'
  if (feedbackAnalysisJob.value?.status === 'RUNNING') return '正在分析评论和弹幕'
  return '正在提交分析请求'
})
const analysisIssue = computed(() => {
  const job = feedbackAnalysisJob.value
  return job?.status === 'FAILED' || job?.status === 'SUPERSEDED' ? job.errorMessage : ''
})
const feedbackQuotes = computed(() => readFeedbackQuotes(parsedReport.value?.evidenceSources))
const nextActions = computed(() =>
  parseJsonArray(parsedReport.value?.feedbackActionPlan)
    .map((item) => ({
      action: typeof item === 'string' ? item : getRecordText(item, 'action'),
      expectedResult: getRecordText(item, 'expectedResult'),
      quotes: quotesForFeedbackAction(item, feedbackQuotes.value),
    }))
    .filter((item) => item.action)
    .slice(0, 2),
)
const formatCount = new Intl.NumberFormat('zh-CN')

watch([selectedTaskId, () => classification.value?.jobId, () => classification.value?.status],
  ([taskId, jobId, status], _, onCleanup) => {
    if (!taskId || !jobId || (status !== 'QUEUED' && status !== 'RUNNING')) return
    const controller = new AbortController()
    let timer: number
    async function refresh() {
      await refreshFeedbackClassification(controller.signal)
      if (!controller.signal.aborted) timer = window.setTimeout(refresh, 2000)
    }
    timer = window.setTimeout(refresh, 1500)
    onCleanup(() => {
      controller.abort()
      window.clearTimeout(timer)
    })
  }, { immediate: true },
)

watch(selectedTaskId, () => {
  // 切换任务时先关闭旧任务的反馈入口，等待新任务绑定状态回读后再开放。
  taskVideoBinding.value = null
})

watch(feedbackImportFile, (file) => {
  if (!file && feedbackFileInput.value) feedbackFileInput.value.value = ''
})

function handleAccountReady(account: BilibiliAccount | null) {
  bilibiliAccount.value = account
}

function handleBindingReady(binding: TaskVideoBinding | null) {
  if (binding && binding.taskId !== selectedTaskId.value) return
  const previous = taskVideoBinding.value
  taskVideoBinding.value = binding
  if (binding) feedbackScriptForm.bvInput = binding.bvid
  if (previous?.bindingId !== binding?.bindingId || previous?.bindingStatus !== binding?.bindingStatus) {
    emit('bindingChanged')
  }
}

async function handleBound(binding: TaskVideoBinding) {
  handleBindingReady(binding)
  await nextTick()
  if (binding.taskId === selectedTaskId.value) readFeedbackButton.value?.focus()
}

function refreshBindingAfterSync() {
  // 在后端同步结束后回读绑定，刷新期间仍可看到已验证的发布信息。
  bindingRefreshKey.value += 1
}
</script>

<template>
  <section class="creator-section creator-feedback-stage">
    <div class="creator-section-head">
      <div>
        <h3>观众反馈</h3>
      </div>
      <div class="creator-action-row">
        <button
          v-if="feedbackDashboard || feedbackFetchResult"
          type="button"
          class="creator-secondary-action"
          @click="openResultModal('feedbackDashboard')"
        >
          数据统计
        </button>
      </div>
    </div>

    <BvBindingPanel
      v-if="selectedTaskId"
      v-show="!feedbackBindingReady"
      :key="[selectedTaskId, bindingRefreshKey].join(':')"
      :task-id="selectedTaskId"
      :bilibili-uid="bilibiliAccount?.bilibiliUid"
      :read-only="isActiveStepReadOnly || !canEnterFeedback"
      @binding-ready="handleBindingReady"
      @bound="handleBound"
      @open-screening="emit('continueScreening')"
    />

    <div v-if="feedbackBindingReady" class="feedback-overview">
      <section class="feedback-overview-card" aria-labelledby="feedback-video-heading">
        <header>
          <h4 id="feedback-video-heading">{{ taskVideoBinding?.videoTitle || '已发布视频' }}</h4>
          <a v-if="publishedUrl" :href="publishedUrl" target="_blank" rel="noopener noreferrer">
            {{ taskVideoBinding?.bvid }}<ExternalLink :size="13" aria-hidden="true" />
          </a>
        </header>
        <p v-if="taskVideoBinding?.version" class="feedback-published-version">
          发布版 {{ formatBindingVersion(taskVideoBinding.version) }}
        </p>
        <dl v-if="metrics.length" class="feedback-metrics">
          <div v-for="metric in metrics" :key="metric.label">
            <dt>{{ metric.label }}</dt><dd>{{ formatCount.format(metric.value ?? 0) }}</dd>
          </div>
        </dl>
        <p v-if="feedbackReadAt" class="feedback-overview-meta" role="status">
          {{ isFetchingFeedback ? '上一批保存于' : '明细更新于' }} {{ formatDate(feedbackReadAt) }}
        </p>
        <p v-else-if="!feedback && !fetchStatusText" class="feedback-overview-meta">等待读取评论和弹幕。</p>
        <div v-if="fetchStatusText" class="feedback-fetch-status" :data-status="feedbackFetchJob?.status">
          <div class="feedback-fetch-status-row">
            <p role="status">
              <LoaderCircle v-if="isFetchingFeedback" :size="15" aria-hidden="true" />
              {{ fetchStatusText }}
            </p>
            <button v-if="isReadPending && !isActiveStepReadOnly" type="button"
              class="feedback-settings-action" :disabled="isStoppingFeedbackFetch"
              @click="cancelFeedbackFetch">
              {{ isStoppingFeedbackFetch ? '正在停止…' : '停止读取' }}
            </button>
            <button v-else-if="feedbackFetchJob?.status === 'COMPLETED' && feedbackFetchJob.result?.warnings.length"
              type="button" class="feedback-settings-action" @click="openResultModal('feedbackDashboard')">查看提示</button>
          </div>
          <p v-if="isReadPending" class="feedback-fetch-detail">可以离开此页，读取会继续。</p>
          <p v-else-if="feedbackFetchJob?.errorMessage" class="feedback-fetch-detail">{{ feedbackFetchJob.errorMessage }}</p>
          <p v-else-if="emptyRead && feedbackDashboard" class="feedback-fetch-detail">当前显示上次保存的明细。</p>
        </div>
        <div v-if="classificationText && !isFetchingFeedback" class="feedback-classification">
          <span role="status">{{ classificationText }}</span>
          <button v-if="classification?.status === 'USING_RULES' && !isActiveStepReadOnly" type="button"
            class="feedback-settings-action" :disabled="isRetryingClassification || !canUpdateFeedback"
            @click="retryFeedbackClassification">
            {{ isRetryingClassification ? '提交中…' : '重试分类' }}
          </button>
        </div>
        <div v-if="!isActiveStepReadOnly && !isFetchingFeedback" class="feedback-overview-actions">
          <button ref="readFeedbackButton" type="button" :class="feedbackDashboard ? 'creator-secondary-action' : 'creator-primary-button'"
            :disabled="!canRead" @click="fetchFeedbackByBv">
            <RefreshCw :size="15" aria-hidden="true" />
            {{ feedbackFetchJob?.status === 'FAILED' || feedbackFetchJob?.status === 'CANCELED'
              ? '重新读取'
              : feedbackDashboard ? '更新反馈' : '从 B 站读取反馈' }}
          </button>
        </div>
        <p v-if="parsedReport && !isActiveStepReadOnly" class="feedback-overview-meta">更新反馈后需要重新分析。</p>
      </section>
      <section class="feedback-overview-card" aria-labelledby="feedback-analysis-heading">
        <header>
          <h4 id="feedback-analysis-heading">反馈分析</h4>
          <button v-if="!isActiveStepReadOnly" type="button" class="feedback-settings-action"
            @click="openGuidanceEditor('feedback')">分析偏好</button>
        </header>
        <div v-if="isAnalyzingFeedback" class="feedback-fetch-status">
          <div class="feedback-fetch-status-row">
            <p role="status"><LoaderCircle :size="15" aria-hidden="true" />{{ analysisStatusText }}</p>
          </div>
          <p class="feedback-fetch-detail">可以离开此页，分析会继续。</p>
        </div>
        <p v-else-if="analysisIssue" class="feedback-analysis-issue" role="alert">{{ analysisIssue }}</p>
        <template v-if="parsedReport">
          <p class="feedback-report-summary">{{ parsedReport.audienceCoreConcern || parsedReport.feedbackSummary }}</p>
          <ul v-if="nextActions.length" class="feedback-next-actions" aria-label="建议动作">
            <li v-for="(action, index) in nextActions" :key="index">
              <strong>{{ action.action }}</strong>
              <small v-if="action.expectedResult">{{ action.expectedResult }}</small>
              <CreatorFeedbackQuotes :quotes="action.quotes" />
            </li>
          </ul>
          <div class="feedback-overview-actions">
            <button type="button" class="creator-secondary-action" @click="openResultModal('feedbackReport')">完整分析</button>
            <button type="button" class="creator-primary-button" @click="emit('continueReport')">
              继续总体复盘<ArrowRight :size="15" aria-hidden="true" />
            </button>
          </div>
        </template>
        <template v-else-if="!isAnalyzingFeedback">
          <p v-if="!analysisIssue" class="feedback-overview-meta">
            {{ isReviewBusy ? '项目已有生成任务，可在总体复盘查看进度。'
              : isFetchingFeedback ? '读取完成后可以分析本次反馈。'
              : canRunFeedbackAnalyze ? '反馈已就绪，可以开始分析。' : '读取或导入反馈后可以分析。' }}
          </p>
          <div v-if="feedbackReport" class="feedback-overview-actions">
            <button type="button" class="creator-secondary-action" @click="openResultModal('feedbackReport')">查看分析记录</button>
          </div>
          <div v-else-if="hasReportHistory" class="feedback-overview-actions">
            <button type="button" class="feedback-settings-action" @click="emit('continueReport')">查看复盘历史</button>
          </div>
        </template>
        <div v-if="!isActiveStepReadOnly && canRunFeedbackAnalyze" class="feedback-overview-actions">
          <button type="button" :class="parsedReport ? 'feedback-settings-action' : 'creator-primary-button'"
            :disabled="isActiveStepReadOnly || !canRunFeedbackAnalyze" @click="runFeedbackAnalyze">
            {{ parsedReport || analysisIssue ? '重新分析' : '分析反馈' }}
          </button>
        </div>
      </section>
    </div>

    <details class="creator-connection-details" :class="{ 'feedback-binding-account': !feedbackBindingReady }"
      :open="!bilibiliAccount && !feedbackBindingReady">
      <summary>
        <ChevronDown :size="15" aria-hidden="true" />
        <strong>B 站账号与同步</strong>
        <span v-if="bilibiliAccount">UID {{ bilibiliAccount.bilibiliUid }}</span>
      </summary>
      <div class="creator-connection-body">
        <BilibiliAccountPanel
          @account-ready="handleAccountReady"
          @sync-completed="refreshBindingAfterSync"
        />
      </div>
    </details>

    <details v-if="feedbackBindingReady && !isActiveStepReadOnly" class="feedback-data-tools">
      <summary>导入与设置</summary>
      <div class="creator-form-grid creator-feedback-form-grid">
        <details class="span-full creator-feedback-import-options">
          <summary>高级采集设置</summary>
          <div class="creator-script-grid">
            <label>
              <span>主楼评论数</span>
              <input
                v-model.number="feedbackScriptForm.maxComments"
                type="number"
                min="0"
                max="500"
                :disabled="isActiveStepReadOnly"
              />
            </label>
            <label>
              <span>每条回复数</span>
              <input
                v-model.number="feedbackScriptForm.maxRepliesPerComment"
                type="number"
                min="0"
                max="100"
                :disabled="isActiveStepReadOnly"
              />
            </label>
            <label>
              <span>弹幕数</span>
              <input
                v-model.number="feedbackScriptForm.maxDanmaku"
                type="number"
                min="0"
                max="2000"
                :disabled="isActiveStepReadOnly"
              />
            </label>
            <label>
              <span>输出格式</span>
              <select v-model="feedbackScriptForm.format" :disabled="isActiveStepReadOnly">
                <option value="both">JSON + TXT</option>
                <option value="json">只输出 JSON</option>
              </select>
            </label>
          </div>
        </details>

        <details class="span-full creator-feedback-import-options" :open="!feedbackDashboard">
          <summary>从文件导入反馈</summary>
          <article class="creator-feedback-file-panel">
            <div>
              <span>上传文件</span>
              <p>导入已经整理好的评论或弹幕文件，支持 JSON/TXT。</p>
            </div>
            <label class="creator-file-field">
              <!-- 切换任务时重建文件输入框，避免浏览器保留上一个任务选择过的本地文件。 -->
              <input
                :key="selectedTaskId"
                ref="feedbackFileInput"
                type="file"
                accept=".json,.txt,application/json,text/plain"
                aria-label="上传评论或弹幕文件"
                :disabled="
                  isActiveStepReadOnly ||
                  !canEnterFeedback ||
                  !feedbackBindingReady ||
                  isImportingFeedback ||
                  isFetchingFeedback ||
                  isSavingFeedback ||
                  isAnalyzingFeedback
                "
                @change="handleFeedbackFileChange"
              />
            </label>
            <button
              type="button"
              class="creator-secondary-action"
              :disabled="
                isActiveStepReadOnly ||
                !canEnterFeedback ||
                !feedbackBindingReady ||
                !feedbackImportFile ||
                isImportingFeedback ||
                isFetchingFeedback ||
                isSavingFeedback ||
                isAnalyzingFeedback
              "
              @click="importFeedbackFile"
            >
              {{ isImportingFeedback ? '导入中...' : '导入文件' }}
            </button>
          </article>
        </details>

        <details class="span-full creator-feedback-optional-panel">
          <summary>
            <span>手动粘贴反馈</span>
            <small>
              <template v-if="hasFeedbackSampleInput">已填写</template>
            </small>
          </summary>
          <div class="creator-feedback-manual-grid">
            <label>
              <span>手动粘贴评论</span>
              <textarea
                v-model="feedbackForm.commentSamples"
                maxlength="20000"
                :disabled="isActiveStepReadOnly"
                placeholder="粘贴已整理的评论样例"
              ></textarea>
            </label>
            <label>
              <span>手动粘贴弹幕</span>
              <textarea
                v-model="feedbackForm.danmakuSamples"
                maxlength="20000"
                :disabled="isActiveStepReadOnly"
                placeholder="粘贴弹幕样例，可换行分隔"
              ></textarea>
            </label>
            <label class="span-full">
              <span>补充背景</span>
              <textarea
                v-model="feedbackForm.extraContext"
                maxlength="500"
                :disabled="isActiveStepReadOnly"
                placeholder="说明样例来源、时间段或反馈场景"
              ></textarea>
            </label>
          </div>
          <div class="creator-feedback-optional-actions">
            <button
              type="button"
              class="creator-secondary-action"
              :disabled="
                isActiveStepReadOnly ||
                !canEnterFeedback ||
                !feedbackBindingReady ||
                !hasFeedbackSampleInput ||
                isSavingFeedback ||
                isFetchingFeedback ||
                isImportingFeedback ||
                isAnalyzingFeedback
              "
              @click="submitFeedback"
            >
              {{ isSavingFeedback ? '保存中...' : '保存手动粘贴' }}
            </button>
          </div>
        </details>

        <details class="span-full creator-feedback-optional-panel">
          <summary>
            <span>本次分析补充要求</span>
            <small>分析重点和输出偏好，默认沿用上方“分析偏好”</small>
          </summary>
          <div class="creator-feedback-manual-grid">
            <label>
              <span>分析重点</span>
              <textarea
                v-model="feedbackAnalyzeForm.analysisFocus"
                maxlength="500"
                :disabled="isActiveStepReadOnly"
                placeholder="如：判断观众是否理解项目价值"
              ></textarea>
            </label>
            <label>
              <span>额外要求</span>
              <textarea
                v-model="feedbackAnalyzeForm.extraRequirement"
                maxlength="500"
                :disabled="isActiveStepReadOnly"
                placeholder="补充报告输出偏好"
              ></textarea>
            </label>
          </div>
        </details>
      </div>
      <p v-if="feedback" class="creator-inline-note">样例更新于 {{ formatDate(feedback.updateTime) }}。</p>
    </details>

    <div v-if="feedbackBindingReady && feedbackImportWarnings.length" class="feedback-import-notice" role="status">
      <p v-for="warning in feedbackImportWarnings" :key="warning">{{ warning }}</p>
    </div>
    <FeedbackEvidencePanel v-if="feedbackBindingReady && selectedTaskId" :key="selectedTaskId"
      :task-id="selectedTaskId" :dashboard="feedbackDashboard" />
  </section>
</template>

<style scoped>
.feedback-overview {
  display: grid;
  grid-template-columns: minmax(0, 0.9fr) minmax(0, 1.1fr);
  gap: 14px;
}

.feedback-overview-card,
.feedback-data-tools {
  min-width: 0;
  padding: clamp(15px, 2vw, 24px);
  border: 1px solid var(--border);
  border-radius: var(--r-lg);
  background: var(--surface);
}

.feedback-overview-card header,
.feedback-overview-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
}

.feedback-overview-card header { justify-content: space-between; }
.feedback-overview-card h4 { margin: 0; color: var(--ink); font-size: var(--fs-md); }
.feedback-published-version { margin: 7px 0 0; color: var(--muted); font-size: var(--fs-xs); }
.feedback-binding-account { max-width: 720px; width: 100%; }
.feedback-overview-card header a {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  color: var(--accent-strong);
  font-size: var(--fs-xs);
}

.feedback-metrics {
  display: flex;
  flex-wrap: wrap;
  gap: 14px 24px;
  margin: 16px 0 12px;
  padding: 13px 0;
  border-block: 1px solid var(--border);
}

.feedback-metrics dt { color: var(--muted); font-size: var(--fs-xs); }
.feedback-metrics dd {
  margin: 2px 0 0;
  color: var(--ink);
  font-size: var(--fs-lg);
  font-weight: var(--fw-semibold);
  font-variant-numeric: tabular-nums;
}

.feedback-overview-meta { margin: 9px 0 0; color: var(--muted); font-size: var(--fs-xs); }
.feedback-fetch-status { margin-top: 10px; padding: 10px 0 1px; border-top: 1px solid var(--border); }
.feedback-fetch-status-row { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 5px 12px; }
.feedback-fetch-status-row p {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 0;
  color: var(--ink);
  font-size: var(--fs-sm);
  font-weight: 600;
}
.feedback-fetch-status-row svg { flex: none; animation: feedback-fetch-spin 1s linear infinite; }
.feedback-fetch-status[data-status='FAILED'] .feedback-fetch-status-row p { color: var(--danger); }
.feedback-fetch-detail { margin: 4px 0 0; color: var(--muted); overflow-wrap: anywhere; font-size: var(--fs-xs); }
.feedback-analysis-issue { margin: 8px 0 0; color: var(--danger); font-size: var(--fs-xs); }
@keyframes feedback-fetch-spin { to { transform: rotate(360deg); } }
@media (prefers-reduced-motion: reduce) { .feedback-fetch-status-row svg { animation: none; } }
.feedback-classification {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 4px 10px;
  margin-top: 7px;
  color: var(--muted);
  font-size: var(--fs-xs);
}
.feedback-overview-actions { margin-top: 12px; }
.feedback-report-summary { margin: 12px 0; color: var(--ink); overflow-wrap: anywhere; }
.feedback-next-actions { display: grid; gap: 8px; margin: 0; padding-inline-start: 18px; }
.feedback-next-actions strong { color: var(--ink); font-weight: var(--fw-medium); font-size: var(--fs-sm); }
.feedback-next-actions small { display: block; color: var(--muted); font-size: var(--fs-xs); }
.feedback-next-actions li { overflow-wrap: anywhere; }

.feedback-settings-action {
  min-height: 29px;
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--accent-strong);
  cursor: pointer;
  font-size: var(--fs-xs);
}

.feedback-settings-action:hover { text-decoration: underline; }
.feedback-settings-action:disabled { opacity: 0.5; cursor: default; }
.feedback-data-tools { padding-block: 12px; }
.feedback-data-tools summary { cursor: pointer; }
.feedback-data-tools > div { margin-top: 10px; }
.feedback-import-notice {
  padding: 8px 12px;
  border-inline-start: 3px solid var(--accent);
  color: var(--muted);
  background: var(--surface-sub);
  font-size: var(--fs-xs);
}
.feedback-import-notice p { margin: 4px 0; }

@media (max-width: 760px) {
  .feedback-overview { grid-template-columns: minmax(0, 1fr); }
}
</style>
