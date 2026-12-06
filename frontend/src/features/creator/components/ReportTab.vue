<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { ArrowLeft, ArrowUpRight, ChevronDown, ClipboardList, Download, FilePenLine, History, RotateCw } from '@lucide/vue'
import { ApiError } from '@/shared/api/http'
import { errorText } from '@/shared/utils/error'
import {
  exportCreatorReportMarkdown,
  getCreatorCompetitorReport,
  getCreatorReport,
  getCreatorReportHistory,
  listCreatorReportHistory,
} from '@/features/creator/api/creator'
import CreatorNextEpisodeModal from '@/features/creator/components/CreatorNextEpisodeModal.vue'
import CreatorFeedbackQuotes from '@/features/creator/components/CreatorFeedbackQuotes.vue'
import CreatorStageState from '@/features/creator/components/CreatorStageState.vue'
import { formatDate, getRecordText, parseJsonArray } from '@/features/creator/composables/creatorWorkspaceUtils'
import { quotesForFeedbackAction, readFeedbackQuotes, type FeedbackQuote } from '@/features/creator/composables/feedbackQuotes'
import { useCreatorWorkspaceShell } from '@/features/creator/composables/useCreatorWorkspaceContext'
import type { CreatorReport, CreatorReportHistoryPage, CreatorReportHistorySummary } from '@/features/creator/types/creator'

const props = defineProps<{ createNextEpisode: (taskName: string, idea: string) => Promise<boolean> }>()
const emit = defineEmits<{ continueFeedback: [] }>()
const {
  selectedTask, selectedTaskId, feedbackReport, overallReviewJob, isReviewBusy,
  isGeneratingOverall: isAnalyzingCreatorReport, latestOverallReport, startOverallReview,
} = useCreatorWorkspaceShell()
const creatorReport = ref<CreatorReport | null>(null)
const historicalReport = ref<CreatorReport | null>(null)
const selectedHistory = ref<CreatorReportHistorySummary | null>(null)
const history = ref<CreatorReportHistoryPage>({ items: [], total: 0, page: 1, size: 10 })
const recentHistory = ref<CreatorReportHistorySummary[]>([])
const reportHeading = ref<HTMLElement | null>(null)
const hasValidCompetitorReport = ref(false)
const isLoadingReport = ref(false)
const isExportingCreatorReport = ref(false)
const isLoadingHistory = ref(false)
const pendingHistoryId = ref('')
const reportLoadError = ref('')
const reportError = ref('')
const historyError = ref('')
const nextEpisodeOpen = ref(false)
const nextEpisodeName = ref('')
const nextEpisodeSeed = ref('')
const nextEpisodeError = ref('')
const isCreatingNextEpisode = ref(false)
let loadSequence = 0
let historySequence = 0
let detailSequence = 0
let disposed = false

const hasFeedbackReport = computed(() => feedbackReport.value?.parseStatus === 'PARSED')
const canGenerateCreatorReport = computed(
  () => hasFeedbackReport.value && ['FEEDBACK_ANALYZED', 'COMPETITOR_ANALYZED', 'ANALYZED'].includes(selectedTask.value?.status || ''),
)
const generationTitle = computed(() => {
  if (overallReviewJob.value?.status === 'QUEUED') return '等待生成复盘'
  if (overallReviewJob.value?.status === 'RUNNING') return '正在整理这期复盘'
  return '正在提交复盘请求'
})
const generationIssue = computed(() => {
  const job = overallReviewJob.value
  return job?.status === 'FAILED' || job?.status === 'SUPERSEDED' ? job.errorMessage : ''
})
const validReport = computed(() => {
  const report = historicalReport.value || creatorReport.value
  return report?.parseStatus === 'PARSED' ? report : null
})
const hasLatestReport = computed(() => creatorReport.value?.parseStatus === 'PARSED')
const reportVersion = computed(() =>
  selectedHistory.value ?? recentHistory.value.find((item) => item.historyId === validReport.value?.reportId),
)
const reportDate = computed(() => reportVersion.value?.createTime || validReport.value?.updateTime || '')
const reportScope = computed(() => {
  const included = reportVersion.value?.hasCompetitor
  return included == null ? '' : included ? '含竞品分析' : '自身视频复盘'
})
const sourceProject = computed(() => selectedTask.value?.taskName || '当前项目')

const priorityLabels = new Map([
  ['HIGH', '高优先级'],
  ['MEDIUM', '中优先级'],
  ['LOW', '低优先级'],
])
const feedbackQuotes = computed(() => readFeedbackQuotes(validReport.value?.evidenceSources))
const nextActions = computed(() => parseJsonArray(validReport.value?.nextActionSuggestions)
  .map((value, index) => {
    const suggestion = typeof value === 'string' ? value : getRecordText(value, 'suggestion')
    const priority = getRecordText(value, 'priority').trim()
    return {
      index,
      suggestion: suggestion.trim() || formatReportValue(value),
      canUse: Boolean(suggestion.trim()),
      reason: getRecordText(value, 'reason').trim(),
      priority: priorityLabels.get(priority.toUpperCase()) ?? priority,
      quotes: quotesForFeedbackAction(value, feedbackQuotes.value),
    }
  })
  .filter((action) => action.suggestion),
)

const reportFieldLabels = new Map([
  ['titleConclusion', '标题结论'],
  ['descriptionConclusion', '简介结论'],
  ['tagAndPartitionConclusion', '标签与分区结论'],
  ['riskReminder', '风险提醒'],
  ['benchmarkConclusion', '对标结论'],
  ['ownAdvantages', '本视频优势'],
  ['ownDisadvantages', '本视频短板'],
  ['differentiationStrategy', '差异化策略'],
  ['point', '问题点'],
  ['impact', '影响'],
  ['action', '处理建议'],
  ['suggestion', '动作建议'],
  ['reason', '依据'],
  ['priority', '优先级'],
  ['title', '标题'],
  ['topic', '选题'],
  ['target', '目标'],
])

// 分析字段已有 JSON 结构。旧报告中的普通文本也照常展示，保留代码与路径中的反斜杠。
function formatReportValue(value: unknown): string {
  if (value == null) return ''
  if (Array.isArray(value)) return value.map(formatReportValue).filter(Boolean).join('\n')
  if (typeof value === 'object') {
    return Object.entries(value).flatMap(([key, field]) => {
      const text = formatReportValue(field)
      if (!text) return []
      const label = reportFieldLabels.get(key) ?? key
      return [text.includes('\n') ? `${label}\n${text}` : `${label}　${text}`]
    }).join('\n')
  }
  return typeof value === 'boolean' ? value ? '是' : '否' : String(value).trim()
}

const reportSections = computed(() => {
  const report = validReport.value
  if (!report) return []
  const sections = [
    { title: '核心卖点', value: report.coreSellingPoints },
    { title: '标题与简介', value: report.titleDescriptionReview },
    { title: '竞品对照', value: report.competitorComparison },
    { title: '争议与误解', value: report.controversyAndMisunderstanding },
    { title: '创作偏好', value: report.creatorPreferenceInsight },
  ]
  return sections.map(({ title, value }) => ({
    title,
    items: parseJsonArray(value).map(formatReportValue).filter(Boolean),
  })).filter((section) => section.items.length)
})

watch(selectedTaskId, loadReportData, { immediate: true })
watch(latestOverallReport, (report) => {
  if (!report || report.taskId !== selectedTaskId.value) return
  ++loadSequence
  creatorReport.value = report
  isLoadingReport.value = false
  reportLoadError.value = ''
  reportError.value = ''
  void loadHistory(1)
})
watch([selectedTaskId, () => feedbackReport.value?.reportId], ([taskId, reportId], [previousTask, previousReport]) => {
  if (!taskId || taskId !== previousTask || !previousReport || previousReport === reportId) return
  // 后台读取写入新样本后，服务端作废最新报告。正在查看的历史快照可以继续使用。
  ++loadSequence
  creatorReport.value = null
  isLoadingReport.value = false
  hasValidCompetitorReport.value = false
  reportLoadError.value = ''
  reportError.value = ''
  void loadHistory(1)
})
onBeforeUnmount(() => {
  disposed = true
  ++loadSequence
  ++historySequence
  ++detailSequence
})

async function loadReportData() {
  const taskId = selectedTaskId.value
  const sequence = ++loadSequence
  ++detailSequence
  pendingHistoryId.value = ''
  creatorReport.value = null
  historicalReport.value = null
  selectedHistory.value = null
  reportError.value = ''
  reportLoadError.value = ''
  hasValidCompetitorReport.value = false
  nextEpisodeOpen.value = false
  nextEpisodeName.value = ''
  nextEpisodeSeed.value = ''
  history.value = { items: [], total: 0, page: 1, size: 10 }
  recentHistory.value = []
  if (!taskId) return
  isLoadingReport.value = true
  void loadHistory(1)
  void getCreatorCompetitorReport(taskId).then((report) => {
    if (sequence === loadSequence) hasValidCompetitorReport.value = report.parseStatus === 'PARSED'
  }).catch(() => {})
  try {
    const loadedReport = await getCreatorReport(taskId)
    if (sequence === loadSequence) creatorReport.value = loadedReport
  } catch (error) {
    if (sequence !== loadSequence || (error instanceof ApiError && error.status === 404)) return
    reportLoadError.value = errorText(error, '复盘暂时无法读取')
  } finally {
    if (sequence === loadSequence) isLoadingReport.value = false
  }
}

async function loadHistory(page: number) {
  const taskId = selectedTaskId.value
  const sequence = ++historySequence
  if (!taskId) return
  isLoadingHistory.value = true
  historyError.value = ''
  try {
    const result = await listCreatorReportHistory(taskId, page)
    if (selectedTaskId.value === taskId && historySequence === sequence) {
      history.value = result
      if (result.page === 1) recentHistory.value = result.items
    }
  } catch (error) {
    if (selectedTaskId.value === taskId && historySequence === sequence)
      historyError.value = errorText(error, '复盘历史加载失败')
  } finally {
    if (historySequence === sequence) isLoadingHistory.value = false
  }
}

async function viewHistory(item: CreatorReportHistorySummary) {
  const taskId = selectedTaskId.value
  if (!taskId) return
  if (item.historyId === creatorReport.value?.reportId) {
    returnToLatest()
    await focusReport()
    return
  }
  const sequence = ++detailSequence
  pendingHistoryId.value = item.historyId
  historyError.value = ''
  try {
    const report = await getCreatorReportHistory(taskId, item.historyId)
    if (selectedTaskId.value !== taskId || detailSequence !== sequence) return
    historicalReport.value = report
    selectedHistory.value = item
    await focusReport()
  } catch (error) {
    if (selectedTaskId.value === taskId && detailSequence === sequence)
      historyError.value = errorText(error, '复盘历史读取失败')
  } finally {
    if (detailSequence === sequence) pendingHistoryId.value = ''
  }
}

function returnToLatest() {
  ++detailSequence
  pendingHistoryId.value = ''
  historicalReport.value = null
  selectedHistory.value = null
}

async function focusReport() {
  await nextTick()
  reportHeading.value?.focus()
}

async function runCreatorReportAnalyze() {
  if (!canGenerateCreatorReport.value || isReviewBusy.value) return
  reportError.value = ''
  await startOverallReview()
}

async function downloadCreatorReportMarkdown() {
  const taskId = selectedTaskId.value
  if (!taskId || !hasLatestReport.value || selectedHistory.value || isExportingCreatorReport.value) return
  isExportingCreatorReport.value = true
  reportError.value = ''
  try {
    const { blob, filename } = await exportCreatorReportMarkdown(taskId)
    if (disposed || selectedTaskId.value !== taskId) return
    const url = URL.createObjectURL(blob)
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = filename || `creator-report-${taskId}.md`
    anchor.click()
    URL.revokeObjectURL(url)
  } catch (error) {
    if (!disposed && selectedTaskId.value === taskId) reportError.value = errorText(error, '总体复盘导出失败')
  } finally {
    isExportingCreatorReport.value = false
  }
}

function useSuggestion(suggestion: string, reason: string, quotes: FeedbackQuote[]) {
  const source = `参考项目「${sourceProject.value}」${reportDate.value ? ` ${formatDate(reportDate.value)} 的` : '的'}复盘建议`
  const sourceQuotes = quotes.map((quote) =>
    [`「${[quote.label, quote.context].filter(Boolean).join(' · ')}」`, quote.content].join('\n'),
  )
  nextEpisodeName.value = suggestion.split(/\r?\n/, 1)[0] ?? ''
  nextEpisodeSeed.value = [
    suggestion,
    [source, reason].filter(Boolean).join('\n'),
    sourceQuotes.length ? ['观众原文（供参考）', ...sourceQuotes].join('\n\n') : '',
  ].filter(Boolean).join('\n\n')
  nextEpisodeError.value = ''
  nextEpisodeOpen.value = true
}

async function submitNextEpisode(taskName: string, idea: string) {
  if (!nextEpisodeOpen.value || isCreatingNextEpisode.value || !taskName || !idea) return
  isCreatingNextEpisode.value = true
  nextEpisodeError.value = ''
  try {
    if (await props.createNextEpisode(taskName, idea)) {
      nextEpisodeOpen.value = false
      nextEpisodeSeed.value = ''
    }
  } catch (error) {
    if (!disposed) nextEpisodeError.value = errorText(error, '未能创建下一期项目，可以重试')
  } finally {
    isCreatingNextEpisode.value = false
  }
}
</script>

<template>
  <section class="creator-section creator-overall-report" aria-labelledby="overall-report-title">
    <div class="review-header">
      <h3 id="overall-report-title" ref="reportHeading" tabindex="-1">总体复盘</h3>
      <div v-if="selectedTaskId" class="review-actions">
        <button
          v-if="hasLatestReport && !selectedHistory"
          type="button"
          class="creator-secondary-action"
          :disabled="isExportingCreatorReport"
          @click="downloadCreatorReportMarkdown"
        >
          <Download :size="15" aria-hidden="true" />
          {{ isExportingCreatorReport ? '正在导出…' : '导出 Markdown' }}
        </button>
        <button
          v-if="validReport && canGenerateCreatorReport && !isAnalyzingCreatorReport"
          type="button"
          class="creator-secondary-action"
          :disabled="isReviewBusy || isLoadingReport"
          @click="runCreatorReportAnalyze"
        >
          <FilePenLine :size="15" aria-hidden="true" />
          {{ hasLatestReport ? '重新生成' : '生成复盘' }}
        </button>
        <button
          type="button"
          class="creator-secondary-action review-refresh"
          aria-label="刷新复盘数据"
          title="刷新复盘数据"
          :disabled="isLoadingReport || isAnalyzingCreatorReport"
          @click="loadReportData"
        ><RotateCw :size="15" aria-hidden="true" /></button>
      </div>
    </div>

    <div v-if="selectedHistory" class="review-history-banner">
      <span><History :size="16" aria-hidden="true" />正在查看历史复盘</span>
      <button type="button" class="creator-secondary-action" @click="returnToLatest(); focusReport()">
        <ArrowLeft :size="15" aria-hidden="true" />返回最新复盘
      </button>
    </div>
    <p v-if="reportError" class="review-error" role="alert">{{ reportError }}</p>
    <p v-if="validReport && isAnalyzingCreatorReport" class="review-generation-status" role="status">
      {{ generationTitle }}。可以离开此页，生成会继续。
    </p>
    <p v-else-if="validReport && generationIssue" class="review-error" role="alert">{{ generationIssue }}</p>
    <CreatorStageState
      v-if="!validReport"
      :state="isLoadingReport || isAnalyzingCreatorReport ? 'running' : reportLoadError || generationIssue ? 'error' : 'waiting'"
      :title="
        isLoadingReport ? '正在读取复盘'
          : isAnalyzingCreatorReport ? generationTitle
            : reportLoadError ? '复盘暂时无法读取'
              : generationIssue && canGenerateCreatorReport ? '这次复盘未生成'
                : canGenerateCreatorReport ? '反馈已就绪，可以生成复盘' : '先分析这期视频的反馈'
      "
      :description="
        (isAnalyzingCreatorReport ? '可以离开此页，生成会继续。' : '') || reportLoadError || generationIssue ||
        (canGenerateCreatorReport
          ? '结合发布资料、观众反馈和已有的竞品分析，整理本期结论和下一步建议。'
          : '回到观众反馈完成分析后，即可生成总体复盘。')
      "
    >
      <template v-if="!isLoadingReport && !isAnalyzingCreatorReport" #actions>
        <button v-if="reportLoadError" type="button" class="creator-secondary-action" @click="loadReportData">
          重新读取
        </button>
        <button
          v-else-if="canGenerateCreatorReport"
          type="button"
          class="creator-primary-button"
          :disabled="isReviewBusy"
          @click="runCreatorReportAnalyze"
        >{{ generationIssue ? '重新生成' : '生成复盘' }}</button>
        <button v-else type="button" class="creator-secondary-action" @click="emit('continueFeedback')">
          前往观众反馈 <ArrowUpRight :size="15" aria-hidden="true" />
        </button>
      </template>
    </CreatorStageState>
    <ul v-if="!validReport && !isLoadingReport && !reportLoadError" class="review-inputs" aria-label="当前复盘资料">
      <li>{{ hasFeedbackReport ? '反馈已分析' : '反馈待分析' }}</li>
      <li>{{ hasValidCompetitorReport ? '竞品已分析' : '竞品分析可选' }}</li>
    </ul>

    <template v-if="validReport">
      <section class="review-lead" aria-labelledby="overall-conclusion-title">
        <header>
          <h4 id="overall-conclusion-title">总体结论</h4>
          <div class="review-meta">
            <time v-if="reportDate" :datetime="reportDate">{{ formatDate(reportDate) }}</time>
            <span v-if="reportScope">{{ reportScope }}</span>
          </div>
        </header>
        <p>{{ validReport.overallConclusion }}</p>
      </section>

      <div class="review-reading-grid" :class="{ 'has-actions': nextActions.length }">
        <section v-if="nextActions.length" class="review-next" aria-labelledby="review-next-title">
          <h4 id="review-next-title">下一步建议</h4>
          <ul class="review-action-list">
            <li v-for="action in nextActions" :key="action.index">
              <span v-if="action.priority" class="review-priority">{{ action.priority }}</span>
              <h5>{{ action.suggestion }}</h5>
              <p v-if="action.reason">{{ action.reason }}</p>
              <CreatorFeedbackQuotes :quotes="action.quotes" />
              <button
                v-if="action.canUse"
                type="button"
                class="creator-secondary-action review-idea-action"
                :aria-label="`用这条建议构思下一期，${action.suggestion}`"
                @click="useSuggestion(action.suggestion, action.reason, action.quotes)"
              >构思下一期 <ArrowUpRight :size="15" aria-hidden="true" /></button>
            </li>
          </ul>
        </section>

        <section class="review-observations" aria-label="本期观察">
          <section v-if="validReport.audienceFeedbackSummary">
            <h4>观众反馈</h4>
            <p>{{ validReport.audienceFeedbackSummary }}</p>
          </section>
          <section v-if="validReport.contentSummary">
            <h4>内容回顾</h4>
            <p>{{ validReport.contentSummary }}</p>
          </section>
        </section>
      </div>

      <details v-if="reportSections.length" class="review-disclosure">
        <summary><ClipboardList :size="17" aria-hidden="true" />复盘明细 <ChevronDown :size="16" aria-hidden="true" /></summary>
        <div class="review-details">
          <section v-for="section in reportSections" :key="section.title">
            <h4>{{ section.title }}</h4>
            <ul>
              <li v-for="(item, index) in section.items" :key="index">{{ item }}</li>
            </ul>
          </section>
        </div>
      </details>
    </template>

    <details v-if="history.total || historyError || isLoadingHistory" class="review-disclosure review-history" :open="!validReport">
      <summary>
        <History :size="17" aria-hidden="true" />复盘历史
        <span v-if="history.total">{{ history.total }} 份</span>
        <ChevronDown :size="16" aria-hidden="true" />
      </summary>
      <p v-if="historyError" class="review-error" role="alert">{{ historyError }}</p>
      <p v-if="isLoadingHistory" class="review-history-loading" role="status">正在读取历史复盘…</p>
      <ul v-if="history.items.length" class="review-history-list">
        <li v-for="item in history.items" :key="item.historyId">
          <button
            type="button"
            :aria-pressed="validReport?.reportId === item.historyId"
            :disabled="isLoadingReport || pendingHistoryId === item.historyId"
            class="review-history-item"
            @click="viewHistory(item)"
          >
            <span>
              <time :datetime="item.createTime">{{ formatDate(item.createTime) }}</time>
              <span v-if="item.historyId === creatorReport?.reportId">最新</span>
              <span v-if="item.hasCompetitor != null">{{ item.hasCompetitor ? '含竞品分析' : '自身视频复盘' }}</span>
            </span>
            <strong>{{ item.overallConclusion }}</strong>
            <ArrowUpRight :size="16" aria-hidden="true" />
          </button>
        </li>
      </ul>
      <nav v-if="history.total > history.size" class="review-history-pages" aria-label="复盘历史分页">
        <button
          type="button"
          class="creator-secondary-action"
          :disabled="isLoadingHistory || history.page <= 1"
          @click="loadHistory(history.page - 1)"
        >上一页</button>
        <span>第 {{ history.page }} 页</span>
        <button
          type="button"
          class="creator-secondary-action"
          :disabled="isLoadingHistory || history.page * history.size >= history.total"
          @click="loadHistory(history.page + 1)"
        >下一页</button>
      </nav>
    </details>

    <CreatorNextEpisodeModal
      :open="nextEpisodeOpen"
      :source-project="sourceProject"
      :seed-name="nextEpisodeName"
      :seed="nextEpisodeSeed"
      :loading="isCreatingNextEpisode"
      :error="nextEpisodeError"
      @close="nextEpisodeOpen = false"
      @submit="submitNextEpisode"
    />
  </section>
</template>

<style scoped>
.review-generation-status { margin: 0; color: var(--muted); font-size: var(--fs-sm); }
.creator-overall-report {
  container: overall-review / inline-size;
  display: grid;
  gap: 20px;
  color: var(--ink);
  overflow-wrap: anywhere;
}

.review-header,
.review-lead header,
.review-meta,
.review-actions,
.review-inputs,
.review-history-banner,
.review-history-banner span,
.review-history-pages {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 14px;
}

.review-header,
.review-lead header,
.review-history-banner { justify-content: space-between; }
.review-header h3 { margin: 0; font-size: 19px; font-weight: var(--fw-semibold); }
.review-header h3:focus { outline: none; }
.review-actions { gap: 8px; }
.review-actions button { gap: 7px; min-height: 36px; }
body .review-actions .review-refresh { width: 36px; padding-inline: 0; }

.review-inputs {
  margin: 0;
  padding: 0;
  list-style: none;
  color: var(--muted);
  font-size: 13px;
}

.review-inputs li + li,
.review-meta span { padding-inline-start: 12px; border-inline-start: 1px solid var(--border-strong); }

.review-lead {
  min-width: 0;
  padding: clamp(17px, 3cqi, 28px);
  border: 1px solid var(--border);
  border-radius: var(--r-md);
  background: var(--surface-sub);
}

.review-lead h4,
.review-next h4,
.review-observations h4,
.review-details h4 {
  margin: 0;
  font-size: 15px;
  font-weight: var(--fw-semibold);
}

.review-meta { color: var(--muted); font-size: 12px; }
.review-lead p {
  margin: 11px 0 0;
  color: var(--ink);
  font-size: clamp(16px, 2.2cqi, 23px);
  line-height: 1.62;
  white-space: pre-wrap;
}

.review-reading-grid { display: grid; gap: 24px; align-items: start; }
.review-reading-grid > * { min-width: 0; }
.review-next h4 { margin: 0 0 12px; }

.review-action-list {
  list-style: none;
  margin: 0;
  padding: 0;
  border: 1px solid var(--border);
  border-radius: var(--r-md);
}

.review-action-list li { padding: 15px 16px; }
.review-action-list li + li { border-top: 1px solid var(--border); }
.review-priority {
  display: inline-block;
  margin-bottom: 5px;
  color: var(--muted);
  font-size: 12px;
}

.review-action-list h5 {
  margin: 0;
  color: var(--ink);
  font-size: 15px;
  line-height: 1.55;
  white-space: pre-wrap;
}

.review-action-list p,
.review-observations p {
  margin: 6px 0 0;
  color: var(--muted);
  font-size: 13px;
  line-height: 1.72;
  white-space: pre-wrap;
}

body .review-action-list .review-idea-action { gap: 6px; min-height: 34px; margin-top: 11px; }
.review-observations { display: grid; gap: 16px; }
.review-observations section + section { padding-top: 16px; border-top: 1px solid var(--border); }

.review-disclosure { border-top: 1px solid var(--border); }
.review-disclosure + .review-disclosure { margin-top: -20px; }
.review-disclosure summary {
  display: grid;
  grid-template-columns: auto auto 1fr auto;
  justify-content: start;
  align-items: center;
  gap: 9px;
  padding: 14px 0;
  color: var(--ink);
  font-weight: var(--fw-medium);
  list-style: none;
  cursor: pointer;
}

.review-disclosure summary::-webkit-details-marker { display: none; }
.review-disclosure summary > svg { color: var(--muted); }
.review-disclosure summary > svg:last-child { grid-column: 4; }
.review-disclosure[open] summary > svg:last-child { transform: rotate(180deg); }
.review-disclosure summary span { color: var(--muted); font-size: 12px; font-weight: normal; }
.review-details { display: grid; gap: 16px; margin: 0 0 18px; }
.review-details ul,
.review-history-list { margin: 6px 0 0; padding: 0; list-style: none; }
.review-details li { color: var(--muted); font-size: 13px; line-height: 1.72; white-space: pre-wrap; }
.review-details li + li { margin-top: 8px; }
.review-history-list { display: grid; gap: 8px; }
.review-history-item {
  display: grid;
  width: 100%;
  grid-template-columns: minmax(0, 1fr) auto;
  gap: 5px 12px;
  padding: 10px 12px;
  border: 1px solid var(--border);
  border-radius: var(--r-sm);
  background: var(--surface);
  color: var(--ink);
  text-align: left;
  cursor: pointer;
}
.review-history-item > span { display: flex; flex-wrap: wrap; gap: 6px 12px; color: var(--muted); font-size: 12px; }
.review-history-item strong { grid-column: 1; font-size: 13px; font-weight: var(--fw-medium); }
.review-history-item svg { grid-area: 1 / 2 / 3 / 3; align-self: center; color: var(--muted); }
.review-history-item:hover:enabled,
.review-history-item[aria-pressed='true'] { background: var(--surface-sub); border-color: var(--border-strong); }
.review-history-item:disabled { cursor: wait; opacity: 0.7; }
.review-history-banner {
  padding: 9px 12px;
  border: 1px solid var(--border);
  border-radius: var(--r-sm);
  color: var(--muted);
  font-size: 13px;
}
.review-history-pages { margin: 10px 0 18px; color: var(--muted); font-size: 13px; }
.review-history-loading,
.review-error { margin: 0; }
.review-error { color: var(--danger); }

@container overall-review (min-width: 740px) {
  .review-reading-grid.has-actions { grid-template-columns: minmax(0, 1.18fr) minmax(0, 1fr); }
  .review-reading-grid.has-actions .review-observations { padding-left: 24px; border-left: 1px solid var(--border); }
  .review-details { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 22px; }
}
</style>
