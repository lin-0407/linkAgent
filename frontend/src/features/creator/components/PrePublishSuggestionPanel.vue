<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import SuggestionRejectPanel from '@/features/creator/components/SuggestionRejectPanel.vue'
import { useCreatorWorkspaceContext, useCreatorWorkspaceShell } from '@/features/creator/composables/useCreatorWorkspaceContext'
import {
  contextSaveKey,
  formatValue,
  getLatestWorkflowFailedStep,
  getRecordText,
  parseJsonArray,
} from '@/features/creator/composables/creatorWorkspaceUtils'
import type {
  CreatorContextTermType,
  CreatorEventType,
  CreatorRejectReason,
} from '@/features/creator/types/creator'

type SuggestionItem = {
  content: string
  viewerPsychology?: string
  clickReason?: string
  trustRisk?: string
  bestScenario?: string
  reason?: string
  risk?: string
}

type SuggestionKind = 'title' | 'tag'

const { feedbackEvent } = useCreatorWorkspaceContext()
const {
  suggestion,
  hasConfirmedPrePublish,
  isAnalyzingPrePublish,
  canConfirmPrePublish,
  isConfirmingPrePublish,
  confirmPrePublishResult,
  isActiveStepReadOnly,
  selectedTaskId,
  isSavingCreatorContextTerm,
  savingContextTermKey,
  saveContextTermFromSuggestion,
  hasPrePublishPreferenceModeSnapshot,
  lastPreferenceModeLabel,
  lastPreferenceModeNote,
  workflowSteps,
} = useCreatorWorkspaceShell()

const suggestionPanelBodyRef = ref<HTMLDivElement | null>(null)
const acceptedTitleContents = ref<Set<string>>(new Set())
const acceptedTagContents = ref<Set<string>>(new Set())

const sellingPoints = computed(() => parseJsonArray(suggestion.value?.sellingPoints))
const riskPoints = computed(() => parseJsonArray(suggestion.value?.riskPoints))
const titleSuggestions = computed(() => parseJsonArray(suggestion.value?.titleSuggestions))
const actionableRevisionPlan = computed(() =>
  parseJsonArray(suggestion.value?.actionableRevisionPlan),
)
const tagSuggestions = computed(() => parseJsonArray(suggestion.value?.tagSuggestions))

const currentWorkflowFailedStep = computed(() => getLatestWorkflowFailedStep(workflowSteps.value))

const titleCards = computed<SuggestionItem[]>(() =>
  titleSuggestions.value.map((raw) => ({
    content: getRecordText(raw, 'title') || formatValue(raw),
    viewerPsychology: getRecordText(raw, 'viewerPsychology') || undefined,
    clickReason: getRecordText(raw, 'clickReason') || undefined,
    trustRisk: getRecordText(raw, 'trustRisk') || undefined,
    bestScenario: getRecordText(raw, 'bestScenario') || undefined,
    reason: getRecordText(raw, 'reason') || undefined,
    risk: getRecordText(raw, 'risk') || undefined,
  })),
)

const tagCards = computed<SuggestionItem[]>(() =>
  tagSuggestions.value.map((raw) => ({ content: formatValue(raw) })),
)

/**
 * 标题与标签都用「点选一条 → 该区块底部出现操作条」的同一套交互。
 * 之前每条候选各带一排按钮，三条标题就把面板撑满；现在按钮只属于当前选中项。
 */
const selectedTitleIndex = ref<number | null>(null)
const selectedTagIndex = ref<number | null>(null)
const titleRejectOpen = ref(false)
const tagRejectOpen = ref(false)
const copyNotice = ref<string | null>(null)

const selectedTitle = computed(() =>
  selectedTitleIndex.value === null ? null : (titleCards.value[selectedTitleIndex.value] ?? null),
)
const selectedTag = computed(() =>
  selectedTagIndex.value === null ? null : (tagCards.value[selectedTagIndex.value] ?? null),
)

/** 选中标题后才展开它的判断依据，避免每条候选都挂一段灰字 */
const selectedTitleMeta = computed(() => {
  const item = selectedTitle.value
  if (!item) return []
  return [
    { label: '观众心理', value: item.viewerPsychology },
    { label: '点击理由', value: item.clickReason },
    { label: '信任风险', value: item.trustRisk },
    { label: '适用场景', value: item.bestScenario },
    { label: '推荐理由', value: item.reason },
    { label: '风险', value: item.risk },
  ].filter((row): row is { label: string; value: string } => Boolean(row.value))
})

const canGiveFeedback = computed(
  () => !isActiveStepReadOnly.value && !isConfirmingPrePublish.value,
)

/** 三个附录分节默认收起；用按钮 + v-show 而不是 details，避免全局 details 样式改写行内的字号与间距 */
const openFolds = ref<Record<'plan' | 'audience' | 'basis', boolean>>({
  plan: false,
  audience: false,
  basis: false,
})

function toggleFold(key: 'plan' | 'audience' | 'basis') {
  openFolds.value[key] = !openFolds.value[key]
}

const panelStatus = computed(() => {
  if (hasConfirmedPrePublish.value) {
    return '已采用'
  }
  if (currentWorkflowFailedStep.value) {
    return suggestion.value ? '新版生成失败' : '生成失败'
  }
  if (isAnalyzingPrePublish.value && suggestion.value) {
    return '正在生成新版'
  }
  if (suggestion.value) {
    return '待采用'
  }
  return isAnalyzingPrePublish.value ? '正在生成' : '暂无方案'
})

const statusTone = computed(() => {
  if (hasConfirmedPrePublish.value) return 'is-confirmed'
  if (currentWorkflowFailedStep.value) return 'is-failed'
  if (isAnalyzingPrePublish.value) return 'is-running'
  if (suggestion.value) return 'is-pending'
  return 'is-idle'
})

const preferenceSnapshotNote = computed(() => {
  if (!hasPrePublishPreferenceModeSnapshot.value) {
    return '历史结果未保存偏好使用方式；重新生成后会记录。'
  }
  return lastPreferenceModeNote.value
})

async function resetSuggestionScroll() {
  await nextTick()
  if (suggestionPanelBodyRef.value) {
    suggestionPanelBodyRef.value.scrollTop = 0
  }
}

// 新方案替换旧方案时清空局部采纳标记并回到顶部，避免相同文案和滚动位置沿用上一轮。
watch(
  () => suggestion.value?.suggestionId,
  () => {
    acceptedTitleContents.value = new Set()
    acceptedTagContents.value = new Set()
    selectedTitleIndex.value = null
    selectedTagIndex.value = null
    titleRejectOpen.value = false
    tagRejectOpen.value = false
    copyNotice.value = null
    void resetSuggestionScroll()
  },
)

watch(isAnalyzingPrePublish, (isAnalyzing, wasAnalyzing) => {
  if (wasAnalyzing && !isAnalyzing && suggestion.value) {
    void resetSuggestionScroll()
  }
})

async function confirmPlan() {
  if (isActiveStepReadOnly.value) {
    return
  }
  await confirmPrePublishResult()
}

function selectTitle(index: number) {
  selectedTitleIndex.value = index
  titleRejectOpen.value = false
}

function selectTag(index: number) {
  selectedTagIndex.value = index
  tagRejectOpen.value = false
}

async function acceptSuggestion(kind: SuggestionKind, item: SuggestionItem, rank: number) {
  const eventType: Extract<CreatorEventType, 'TITLE_ACCEPTED' | 'TAG_ACCEPTED'> =
    kind === 'title' ? 'TITLE_ACCEPTED' : 'TAG_ACCEPTED'
  const accepted = await feedbackEvent.reportAccept(
    eventType,
    selectedTaskId.value,
    item.content,
    rank,
  )
  if (accepted) {
    const acceptedContents = kind === 'title' ? acceptedTitleContents : acceptedTagContents
    acceptedContents.value.add(item.content)
  }
}

async function acceptSelected(kind: SuggestionKind) {
  const index = kind === 'title' ? selectedTitleIndex.value : selectedTagIndex.value
  if (index === null) return
  const item = kind === 'title' ? titleCards.value[index] : tagCards.value[index]
  if (!item || isAccepted(kind, item.content)) return
  await acceptSuggestion(kind, item, index + 1)
}

function rejectSelected(kind: SuggestionKind, reason: CreatorRejectReason, reasonText: string) {
  const index = kind === 'title' ? selectedTitleIndex.value : selectedTagIndex.value
  if (index === null) return
  const item = kind === 'title' ? titleCards.value[index] : tagCards.value[index]
  if (!item) return
  const eventType: Extract<CreatorEventType, 'TITLE_REJECTED' | 'TAG_REJECTED'> =
    kind === 'title' ? 'TITLE_REJECTED' : 'TAG_REJECTED'
  void feedbackEvent.reportReject(
    eventType,
    selectedTaskId.value,
    item.content,
    reason,
    reasonText,
    index + 1,
  )
  if (kind === 'title') {
    titleRejectOpen.value = false
  } else {
    tagRejectOpen.value = false
  }
}

function isAccepted(kind: SuggestionKind, content: string) {
  return kind === 'title'
    ? acceptedTitleContents.value.has(content)
    : acceptedTagContents.value.has(content)
}

function saveSuggestionContext(
  term: string,
  termType: CreatorContextTermType,
  evidenceText?: string,
) {
  void saveContextTermFromSuggestion(term, termType, evidenceText)
}

function saveSelectedTitle() {
  const item = selectedTitle.value
  if (!item) return
  saveSuggestionContext(item.content, 'TITLE_PATTERN', item.reason || item.clickReason)
}

function saveSelectedTag() {
  const item = selectedTag.value
  if (!item) return
  saveSuggestionContext(item.content, 'KEYWORD', '来自发布前优化的标签建议')
}

let copyTimer: ReturnType<typeof setTimeout> | undefined

async function copyText(text: string | null | undefined, noticeKey: string) {
  if (!text) return
  try {
    await navigator.clipboard.writeText(text)
    copyNotice.value = noticeKey
    if (copyTimer) clearTimeout(copyTimer)
    copyTimer = setTimeout(() => {
      copyNotice.value = null
    }, 2000)
  } catch {
    // 浏览器在非 HTTPS 或失焦时会拒绝剪贴板写入，删除这条提示比弹错误更安静。
  }
}

function copyAllTags() {
  void copyText(
    tagCards.value.map((item) => item.content).join(' '),
    'tag-all',
  )
}

onBeforeUnmount(() => {
  if (copyTimer) clearTimeout(copyTimer)
})
</script>

<template>
  <section class="publish-plan" aria-label="发布方案">
    <header class="plan-head">
      <h2>发布方案</h2>
      <span class="plan-badge" :class="statusTone">{{ panelStatus }}</span>
    </header>

    <div v-if="suggestion" ref="suggestionPanelBodyRef" class="plan-body">
      <p v-if="currentWorkflowFailedStep" class="plan-alert">
        新版生成未完成，当前保留上一轮方案。失败步骤：{{ currentWorkflowFailedStep.stepName || '未知步骤' }}。
      </p>

      <!-- 01 标题 -->
      <section class="plan-row" aria-label="标题建议">
        <header class="plan-row-head">
          <span class="plan-row-index" aria-hidden="true">01</span>
          <span class="plan-row-label">标题</span>
          <span class="plan-row-note">
            {{ titleCards.length ? `${titleCards.length} 个候选` : '未解析到建议' }}
          </span>
        </header>

        <div class="plan-row-body">
          <ul v-if="titleCards.length" class="plan-choice-list">
            <li v-for="(item, index) in titleCards" :key="`${suggestion.suggestionId}-title-${index}`">
              <button
                type="button"
                class="plan-choice"
                :class="{
                  'is-selected': selectedTitleIndex === index,
                  'is-accepted': acceptedTitleContents.has(item.content),
                }"
                :aria-pressed="selectedTitleIndex === index"
                @click="selectTitle(index)"
              >
                <span class="plan-choice-rank" aria-hidden="true">{{ index + 1 }}</span>
                <span class="plan-choice-text">{{ item.content }}</span>
                <span v-if="index === 0" class="plan-choice-tag">推荐</span>
                <span v-if="acceptedTitleContents.has(item.content)" class="plan-choice-tag is-ok">
                  已采纳
                </span>
              </button>

              <dl
                v-if="selectedTitleIndex === index && selectedTitleMeta.length"
                class="plan-meta"
              >
                <div v-for="row in selectedTitleMeta" :key="row.label" class="plan-meta-row">
                  <dt>{{ row.label }}</dt>
                  <dd>{{ row.value }}</dd>
                </div>
              </dl>

              <template v-if="selectedTitleIndex === index">
                <div class="plan-action-bar">
                  <div class="plan-action-buttons">
                    <template v-if="canGiveFeedback">
                      <button
                        type="button"
                        class="creator-secondary-action creator-mini-button"
                        :disabled="
                          acceptedTitleContents.has(item.content) ||
                          feedbackEvent.isReporting(item.content, 'TITLE_ACCEPTED')
                        "
                        @click="acceptSelected('title')"
                      >
                        {{ acceptedTitleContents.has(item.content) ? '已采纳' : '采纳' }}
                      </button>
                    </template>
                    <button
                      type="button"
                      class="creator-ghost-button creator-mini-button"
                      @click="copyText(item.content, 'title')"
                    >
                      {{ copyNotice === 'title' ? '已复制' : '复制' }}
                    </button>
                    <button
                      v-if="canGiveFeedback && !acceptedTitleContents.has(item.content)"
                      type="button"
                      class="creator-ghost-button creator-mini-button"
                      @click="titleRejectOpen = !titleRejectOpen"
                    >
                      {{ titleRejectOpen ? '收起反馈' : '不太好' }}
                    </button>
                    <button
                      v-if="canGiveFeedback"
                      type="button"
                      class="creator-ghost-button creator-mini-button"
                      :disabled="
                        isSavingCreatorContextTerm &&
                        savingContextTermKey === contextSaveKey(item.content, 'TITLE_PATTERN')
                      "
                      @click="saveSelectedTitle"
                    >
                      存为标题套路
                    </button>
                  </div>
                </div>

                <SuggestionRejectPanel
                  v-if="titleRejectOpen && !acceptedTitleContents.has(item.content)"
                  @submit="(reason, reasonText) => rejectSelected('title', reason, reasonText)"
                  @cancel="titleRejectOpen = false"
                />
              </template>
            </li>
          </ul>

          <p v-if="!selectedTitle && titleCards.length" class="plan-hint">
            {{ canGiveFeedback ? '点选一条标题，可采纳、复制或存为标题套路' : '点选一条标题后可复制' }}
          </p>
        </div>
      </section>

      <!-- 02 简介 -->
      <section class="plan-row" aria-label="简介建议">
        <header class="plan-row-head">
          <span class="plan-row-index" aria-hidden="true">02</span>
          <span class="plan-row-label">简介</span>
          <button
            v-if="suggestion.descriptionSuggestion"
            type="button"
            class="plan-row-action"
            @click="copyText(suggestion.descriptionSuggestion, 'desc')"
          >
            {{ copyNotice === 'desc' ? '已复制' : '复制' }}
          </button>
        </header>
        <div class="plan-row-body">
          <p class="plan-text">
            {{ suggestion.descriptionSuggestion || '未解析到简介建议' }}
          </p>
        </div>
      </section>

      <!-- 03 标签与分区 -->
      <section class="plan-row" aria-label="标签与分区建议">
        <header class="plan-row-head">
          <span class="plan-row-index" aria-hidden="true">03</span>
          <span class="plan-row-label">标签与分区</span>
          <span class="plan-row-note">
            {{ tagCards.length ? `${tagCards.length} 个标签` : '未解析到建议' }}
          </span>
          <div v-if="tagCards.length || suggestion.partitionSuggestion" class="plan-row-tools">
            <button
              v-if="suggestion.partitionSuggestion"
              type="button"
              class="plan-partition"
              :title="`点击复制分区名：${suggestion.partitionSuggestion}`"
              @click="copyText(suggestion.partitionSuggestion, 'partition')"
            >
              <span>分区</span>{{ suggestion.partitionSuggestion }}<i
                v-if="copyNotice === 'partition'"
                class="plan-partition-flash"
              >已复制</i>
            </button>
            <button
              v-if="tagCards.length"
              type="button"
              class="plan-row-action"
              @click="copyAllTags"
            >
              {{ copyNotice === 'tag-all' ? '已复制' : '复制全部' }}
            </button>
          </div>
        </header>

        <div class="plan-row-body">
          <ul v-if="tagCards.length" class="plan-chip-row">
            <li v-for="(item, index) in tagCards" :key="`${suggestion.suggestionId}-tag-${index}`">
              <button
                type="button"
                class="plan-chip"
                :class="{
                  'is-selected': selectedTagIndex === index,
                  'is-accepted': acceptedTagContents.has(item.content),
                }"
                :aria-pressed="selectedTagIndex === index"
                @click="selectTag(index)"
              >
                <span v-if="acceptedTagContents.has(item.content)" class="plan-chip-check" aria-hidden="true">✓</span>
                {{ item.content }}
              </button>
            </li>
          </ul>

          <div v-if="selectedTag" class="plan-action-bar">
            <div class="plan-action-buttons">
              <template v-if="canGiveFeedback">
                <button
                  type="button"
                  class="creator-secondary-action creator-mini-button"
                  :disabled="
                    acceptedTagContents.has(selectedTag.content) ||
                    feedbackEvent.isReporting(selectedTag.content, 'TAG_ACCEPTED')
                  "
                  @click="acceptSelected('tag')"
                >
                  {{ acceptedTagContents.has(selectedTag.content) ? '已采纳' : '采纳' }}
                </button>
              </template>
              <button
                type="button"
                class="creator-ghost-button creator-mini-button"
                @click="copyText(selectedTag.content, 'tag')"
              >
                {{ copyNotice === 'tag' ? '已复制' : '复制' }}
              </button>
              <button
                v-if="canGiveFeedback && !acceptedTagContents.has(selectedTag.content)"
                type="button"
                class="creator-ghost-button creator-mini-button"
                @click="tagRejectOpen = !tagRejectOpen"
              >
                {{ tagRejectOpen ? '收起反馈' : '不太好' }}
              </button>
              <button
                v-if="canGiveFeedback"
                type="button"
                class="creator-ghost-button creator-mini-button"
                :disabled="
                  isSavingCreatorContextTerm &&
                  savingContextTermKey === contextSaveKey(selectedTag.content, 'KEYWORD')
                "
                @click="saveSelectedTag"
              >
                存为关键词
              </button>
            </div>
          </div>
          <p v-else-if="tagCards.length" class="plan-hint">
            {{ canGiveFeedback ? '点选标签，可采纳、复制或存为关键词' : '点选标签后可复制' }}
          </p>

          <SuggestionRejectPanel
            v-if="tagRejectOpen && selectedTag && !acceptedTagContents.has(selectedTag.content)"
            @submit="(reason, reasonText) => rejectSelected('tag', reason, reasonText)"
            @cancel="tagRejectOpen = false"
          />
        </div>
      </section>

      <!-- 04 修改计划 -->
      <section class="plan-row plan-fold">
        <h3 class="plan-row-head">
          <button
            type="button"
            class="plan-fold-toggle"
            :aria-expanded="openFolds.plan"
            aria-controls="plan-fold-plan"
            @click="toggleFold('plan')"
          >
            <span class="plan-row-index" aria-hidden="true">04</span>
            <span class="plan-row-label">可执行修改计划</span>
            <span class="plan-row-note">
              {{ actionableRevisionPlan.length ? `${actionableRevisionPlan.length} 条` : '未解析' }}
            </span>
            <span class="plan-fold-caret" aria-hidden="true"></span>
          </button>
        </h3>
        <div v-show="openFolds.plan" id="plan-fold-plan" class="plan-row-body">
          <p v-if="actionableRevisionPlan.length === 0" class="plan-empty">未解析到可执行修改计划</p>
          <div v-else class="plan-plan-list">
            <article
              v-for="(item, index) in actionableRevisionPlan"
              :key="index"
              class="plan-plan-item"
            >
              <strong>
                {{
                  getRecordText(item, 'target') ||
                  getRecordText(item, 'priority') ||
                  formatValue(item)
                }}
              </strong>
              <p v-if="getRecordText(item, 'problem')">
                <b>问题</b>{{ getRecordText(item, 'problem') }}
              </p>
              <p v-if="getRecordText(item, 'action')">
                <b>动作</b>{{ getRecordText(item, 'action') }}
              </p>
              <p v-if="getRecordText(item, 'expectedEffect')">
                <b>预期</b>{{ getRecordText(item, 'expectedEffect') }}
              </p>
            </article>
          </div>
        </div>
      </section>

      <!-- 05 受众与风险 -->
      <section class="plan-row plan-fold">
        <h3 class="plan-row-head">
          <button
            type="button"
            class="plan-fold-toggle"
            :aria-expanded="openFolds.audience"
            aria-controls="plan-fold-audience"
            @click="toggleFold('audience')"
          >
            <span class="plan-row-index" aria-hidden="true">05</span>
            <span class="plan-row-label">受众、卖点与风险</span>
            <span class="plan-fold-caret" aria-hidden="true"></span>
          </button>
        </h3>
        <div v-show="openFolds.audience" id="plan-fold-audience" class="plan-row-body">
          <div class="plan-kv-grid">
            <div class="plan-kv">
              <span>目标受众</span>
              <p>{{ suggestion.audienceProfile || '未解析到受众判断' }}</p>
              <button
                v-if="suggestion.audienceProfile && canGiveFeedback"
                type="button"
                class="plan-inline-action"
                :disabled="isSavingCreatorContextTerm || isConfirmingPrePublish"
                @click="saveSuggestionContext(suggestion.audienceProfile, 'AUDIENCE_CONCERN', '来自发布前优化的目标受众判断')"
              >
                存为观众关注点
              </button>
            </div>
            <div class="plan-kv">
              <span>观众钩子</span>
              <p>{{ suggestion.audienceHook || '未解析到观众钩子' }}</p>
              <button
                v-if="suggestion.audienceHook && canGiveFeedback"
                type="button"
                class="plan-inline-action"
                :disabled="isSavingCreatorContextTerm || isConfirmingPrePublish"
                @click="saveSuggestionContext(suggestion.audienceHook, 'AUDIENCE_CONCERN', '来自发布前优化的观众钩子判断')"
              >
                存为观众关注点
              </button>
            </div>
            <div class="plan-kv">
              <span>核心卖点</span>
              <ul v-if="sellingPoints.length > 0">
                <li v-for="(item, index) in sellingPoints" :key="index">{{ formatValue(item) }}</li>
              </ul>
              <p v-else>未解析到核心卖点</p>
            </div>
            <div class="plan-kv">
              <span>风险点</span>
              <ul v-if="riskPoints.length > 0">
                <li v-for="(item, index) in riskPoints" :key="index">{{ formatValue(item) }}</li>
              </ul>
              <p v-else>未解析到风险点</p>
            </div>
          </div>
        </div>
      </section>

      <!-- 06 方案依据 -->
      <section class="plan-row plan-fold">
        <h3 class="plan-row-head">
          <button
            type="button"
            class="plan-fold-toggle"
            :aria-expanded="openFolds.basis"
            aria-controls="plan-fold-basis"
            @click="toggleFold('basis')"
          >
            <span class="plan-row-index" aria-hidden="true">06</span>
            <span class="plan-row-label">方案依据与本轮语境</span>
            <span class="plan-fold-caret" aria-hidden="true"></span>
          </button>
        </h3>
        <div v-show="openFolds.basis" id="plan-fold-basis" class="plan-row-body">
          <div class="plan-kv-grid">
            <div class="plan-kv">
              <span>内容摘要</span>
              <p>{{ suggestion.contentSummary || '未解析到摘要' }}</p>
            </div>
            <div class="plan-kv">
              <span>创作者困境</span>
              <p>{{ suggestion.creatorDilemma || '未解析到创作者困境' }}</p>
            </div>
            <div class="plan-kv">
              <span>内容定位</span>
              <p>{{ suggestion.contentPositioning || '未解析到内容定位' }}</p>
            </div>
            <div class="plan-kv">
              <span>偏好使用方式</span>
              <p v-if="hasPrePublishPreferenceModeSnapshot" class="plan-kv-strong">
                {{ lastPreferenceModeLabel }}
              </p>
              <p v-else class="plan-kv-strong">未记录生成方式</p>
              <p>{{ preferenceSnapshotNote }}</p>
            </div>
          </div>
        </div>
      </section>
    </div>

    <footer v-if="suggestion && !hasConfirmedPrePublish" class="plan-footer">
      <button
        type="button"
        class="creator-primary-button"
        :disabled="isActiveStepReadOnly || !canConfirmPrePublish || isConfirmingPrePublish || isAnalyzingPrePublish"
        @click="confirmPlan"
      >
        {{ isConfirmingPrePublish ? '确认中…' : '采用本轮方案' }}
      </button>
    </footer>
  </section>
</template>

<style scoped>
/* ── 发布方案面板 ──
   这个面板不是一张卡片，而是右侧工作区里的一份可阅读文档：
   去掉描边/圆角/投影，标题栏 + 编号分节 + 选中态操作条。
   类名统一走 plan- 前缀，绕开 creator-studio.css 里对旧 suggestion-* 的高权重覆盖。 */
.publish-plan {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-width: 0;
  min-height: 0;
  background: var(--surface);
}

.plan-head {
  display: flex;
  flex: none;
  align-items: center;
  justify-content: space-between;
  gap: var(--s3);
  min-height: 58px;
  padding: 14px 28px;
  border-bottom: 1px solid var(--border);
}

.plan-head h2 {
  margin: 0;
  color: var(--ink);
  font-size: var(--fs-md);
  font-weight: var(--fw-semibold);
  line-height: 1.4;
}

.plan-badge {
  flex: none;
  padding: 3px 10px;
  color: var(--muted);
  background: var(--surface-sub);
  border: 1px solid var(--border);
  border-radius: var(--r-pill);
  font-size: var(--fs-xs);
  font-weight: var(--fw-medium);
  line-height: 1.5;
}

.plan-badge.is-pending {
  color: var(--accent-strong);
  background: var(--accent-tint);
  border-color: transparent;
}

.plan-badge.is-running {
  color: var(--accent-strong);
  background: var(--accent-tint);
  border-color: transparent;
}

.plan-badge.is-confirmed {
  color: var(--ok);
  background: var(--surface-sub);
  border-color: var(--border);
}

.plan-badge.is-failed {
  color: var(--danger);
  border-color: var(--border);
}

.plan-body {
  flex: 1 1 auto;
  min-height: 0;
  padding: 0 28px 28px;
  overflow-x: hidden;
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-color: rgba(104, 117, 136, 0.4) transparent;
  scrollbar-width: thin;
}

.plan-body::-webkit-scrollbar {
  width: 8px;
}

.plan-body::-webkit-scrollbar-thumb {
  background: rgba(104, 117, 136, 0.4);
  background-clip: content-box;
  border: 2px solid transparent;
  border-radius: var(--r-pill);
}

/* 分节：编号 + 标签 + 计量，下面一条发丝线 */
.plan-row {
  display: block;
  padding: 22px 0;
  border-bottom: 1px solid var(--border);
}

.plan-row:last-child {
  border-bottom: 0;
}

.plan-row-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--s2);
  margin: 0;
}

.plan-row-index {
  color: var(--muted);
  font-size: var(--fs-2xs);
  font-variant-numeric: tabular-nums;
  line-height: 1.4;
}

.plan-row-label {
  color: var(--ink);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
  line-height: 1.4;
}

.plan-row-note {
  color: var(--muted);
  font-size: var(--fs-xs);
  line-height: 1.4;
}

.plan-row-tools {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--s2);
  margin-left: auto;
}

.plan-row-action {
  margin-left: auto;
  padding: 2px 0;
  color: var(--muted);
  background: none;
  border: 0;
  font-family: inherit;
  font-size: var(--fs-xs);
  line-height: 1.5;
  cursor: pointer;
  transition: color var(--dur-fast) var(--ease);
}

.plan-row-tools .plan-row-action {
  margin-left: 0;
}

.plan-row-action:hover {
  color: var(--accent);
}

.plan-row-action:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 3px;
  border-radius: var(--r-xs);
}

.plan-row-body {
  margin-top: 14px;
}

/* 标题候选：整行可点，选中后在其下方展开判断依据 */
.plan-choice-list {
  display: grid;
  gap: var(--s2);
  margin: 0;
  padding: 0;
  list-style: none;
}

.plan-choice {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  width: 100%;
  padding: 11px 12px;
  text-align: left;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 10px;
  cursor: pointer;
  transition:
    border-color var(--dur-fast) var(--ease),
    background var(--dur-fast) var(--ease);
}

.plan-choice:hover {
  border-color: var(--border-strong);
}

.plan-choice:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
}

.plan-choice.is-selected {
  background: var(--accent-tint);
  border-color: var(--accent);
}

.plan-choice.is-accepted {
  border-color: var(--ok);
}

.plan-choice-rank {
  display: inline-flex;
  flex: none;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  margin-top: 2px;
  color: var(--muted);
  background: var(--surface-sub);
  border-radius: var(--r-xs);
  font-size: var(--fs-2xs);
  font-variant-numeric: tabular-nums;
  line-height: 1;
}

.plan-choice.is-selected .plan-choice-rank {
  color: var(--accent-strong);
  background: var(--surface);
}

.plan-choice-text {
  flex: 1 1 auto;
  min-width: 0;
  color: var(--ink);
  font-size: var(--fs-base);
  font-weight: var(--fw-medium);
  line-height: 1.55;
  overflow-wrap: anywhere;
}

.plan-choice-tag {
  flex: none;
  color: var(--accent-strong);
  font-size: var(--fs-2xs);
  font-weight: var(--fw-medium);
  line-height: 1.9;
  white-space: nowrap;
}

.plan-choice-tag.is-ok {
  color: var(--ok);
}

.plan-meta {
  display: grid;
  gap: 6px;
  margin: var(--s2) 0 0 40px;
  padding: 10px 12px;
  background: var(--surface-sub);
  border-radius: var(--r-sm);
}

.plan-meta-row {
  display: grid;
  grid-template-columns: 62px minmax(0, 1fr);
  gap: 10px;
}

.plan-meta-row dt {
  color: var(--muted);
  font-size: var(--fs-xs);
  line-height: 1.6;
}

.plan-meta-row dd {
  margin: 0;
  color: var(--text);
  font-size: var(--fs-xs);
  line-height: 1.6;
  overflow-wrap: anywhere;
}

/* 选中后的操作条：只服务当前那一条，贴着右侧收窄，不在左半边留一条空色带 */
.plan-action-bar {
  display: flex;
  width: fit-content;
  max-width: 100%;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--s2);
  margin: 10px 0 0 auto;
  padding: 6px;
  background: var(--surface-sub);
  border: 1px solid var(--border);
  border-radius: 10px;
}

.plan-action-buttons {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-left: auto;
}

.plan-hint {
  margin: 10px 0 0;
  color: var(--muted);
  font-size: var(--fs-xs);
  line-height: 1.5;
}

.plan-empty {
  margin: 0;
  color: var(--muted);
  font-size: var(--fs-sm);
  line-height: 1.6;
}

.plan-text {
  margin: 0;
  max-width: 76ch;
  color: var(--text);
  font-size: var(--fs-base);
  line-height: 1.75;
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}

/* 分区名做成可点击复制的胶囊，和标签区分开颜色层级 */
.plan-partition {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  max-width: 100%;
  min-height: 24px;
  padding: 0 10px;
  color: var(--accent-strong);
  background: var(--accent-tint);
  border: 1px solid transparent;
  border-radius: var(--r-pill);
  font-family: inherit;
  font-size: var(--fs-xs);
  font-weight: var(--fw-medium);
  line-height: 1.4;
  cursor: pointer;
  transition: border-color var(--dur-fast) var(--ease);
}

.plan-partition > span {
  color: var(--muted);
  font-weight: var(--fw-body);
}

.plan-partition:hover {
  border-color: var(--accent-ring);
}

.plan-partition:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
}

.plan-partition-flash {
  color: var(--muted);
  font-style: normal;
  font-weight: var(--fw-body);
}

.plan-chip-row {
  display: flex;
  flex-wrap: wrap;
  gap: var(--s2);
  margin: 0;
  padding: 0;
  list-style: none;
}

.plan-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  max-width: 100%;
  min-height: 30px;
  padding: 0 12px;
  color: var(--text);
  background: var(--surface-sub);
  border: 1px solid var(--border);
  border-radius: var(--r-pill);
  font-family: inherit;
  font-size: var(--fs-sm);
  font-weight: var(--fw-medium);
  line-height: 1.2;
  text-align: left;
  overflow-wrap: anywhere;
  cursor: pointer;
  transition:
    color var(--dur-fast) var(--ease),
    background var(--dur-fast) var(--ease),
    border-color var(--dur-fast) var(--ease);
}

.plan-chip:hover {
  color: var(--ink);
  border-color: var(--border-strong);
}

.plan-chip:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
}

.plan-chip.is-selected {
  color: var(--ink);
  background: var(--surface);
  border-color: var(--accent);
}

.plan-chip.is-accepted {
  color: var(--accent-strong);
  background: var(--accent-tint);
  border-color: var(--accent-ring);
}

.plan-chip-check {
  color: var(--accent);
  font-size: var(--fs-xs);
}

/* 折叠分节：整行是按钮，箭头在右端 */
.plan-fold-toggle {
  display: flex;
  width: 100%;
  align-items: center;
  gap: var(--s2);
  padding: 0;
  text-align: left;
  background: none;
  border: 0;
  font-family: inherit;
  cursor: pointer;
}

.plan-fold-toggle:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 4px;
  border-radius: var(--r-xs);
}

.plan-fold-caret {
  width: 7px;
  height: 7px;
  margin: 0 6px 3px auto;
  border-right: 1.5px solid var(--muted);
  border-bottom: 1.5px solid var(--muted);
  transform: rotate(45deg);
  transition: transform var(--dur-fast) var(--ease);
}

.plan-fold-toggle[aria-expanded='true'] .plan-fold-caret {
  margin-bottom: 0;
  margin-top: 3px;
  transform: rotate(225deg);
}

.plan-plan-list {
  display: grid;
  gap: 14px;
}

.plan-plan-item {
  display: grid;
  gap: 4px;
  padding-left: 12px;
  border-left: 2px solid var(--border);
}

.plan-plan-item strong {
  color: var(--ink);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
  line-height: 1.5;
}

.plan-plan-item p {
  margin: 0;
  color: var(--text);
  font-size: var(--fs-sm);
  line-height: 1.65;
  overflow-wrap: anywhere;
}

.plan-plan-item p b {
  margin-right: 8px;
  color: var(--muted);
  font-weight: var(--fw-body);
}

.plan-kv-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 18px 28px;
}

.plan-kv {
  display: grid;
  align-content: start;
  gap: 4px;
  min-width: 0;
}

.plan-kv > span {
  color: var(--muted);
  font-size: var(--fs-xs);
  line-height: 1.5;
}

.plan-kv > p {
  margin: 0;
  color: var(--text);
  font-size: var(--fs-sm);
  line-height: 1.65;
  overflow-wrap: anywhere;
}

.plan-kv > p.plan-kv-strong {
  color: var(--ink);
  font-weight: var(--fw-medium);
}

.plan-kv > ul {
  display: grid;
  gap: 3px;
  margin: 0;
  padding-left: 16px;
  color: var(--text);
  font-size: var(--fs-sm);
  line-height: 1.65;
}

.plan-inline-action {
  justify-self: start;
  padding: 0;
  color: var(--muted);
  background: none;
  border: 0;
  font-family: inherit;
  font-size: var(--fs-xs);
  line-height: 1.6;
  cursor: pointer;
  transition: color var(--dur-fast) var(--ease);
}

.plan-inline-action:hover {
  color: var(--accent);
}

.plan-inline-action:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
  border-radius: var(--r-xs);
}

.plan-inline-action:disabled {
  color: var(--faint);
  cursor: default;
}

.plan-alert {
  margin: 20px 0 0;
  padding: 10px 12px;
  color: var(--danger);
  background: var(--surface-sub);
  border-left: 2px solid var(--danger);
  border-radius: 0 var(--r-sm) var(--r-sm) 0;
  font-size: var(--fs-xs);
  line-height: 1.6;
  overflow-wrap: anywhere;
}

.plan-footer {
  display: flex;
  flex: none;
  justify-content: flex-end;
  padding: 12px 28px;
  border-top: 1px solid var(--border);
  background: var(--surface);
}

.plan-footer .creator-primary-button {
  min-height: 44px;
}

@media (max-width: 860px) {
  .plan-head,
  .plan-footer {
    padding-inline: 20px;
  }

  .plan-body {
    padding: 0 20px 24px;
  }

  .plan-kv-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

@media (max-width: 820px) {
  .plan-action-buttons :deep(.creator-mini-button),
  .plan-footer .creator-primary-button {
    min-height: 44px;
  }

  .plan-chip,
  .plan-partition {
    min-height: 40px;
    padding-inline: 14px;
  }
}

@media (max-width: 640px) {
  .plan-head,
  .plan-footer {
    padding-inline: 16px;
  }

  .plan-body {
    padding: 0 16px 20px;
  }

  .plan-row {
    padding: 18px 0;
  }

  .plan-meta {
    margin-left: 0;
  }

  .plan-meta-row {
    grid-template-columns: minmax(0, 1fr);
    gap: 2px;
  }

  .plan-row-tools {
    margin-left: 0;
    width: 100%;
  }

  .plan-action-bar {
    width: 100%;
    margin-left: 0;
  }

  .plan-choice-text {
    font-size: var(--fs-sm);
  }
}

@media (prefers-reduced-motion: reduce) {
  .plan-choice,
  .plan-chip,
  .plan-fold-caret,
  .plan-row-action,
  .plan-inline-action,
  .plan-partition {
    transition: none;
  }
}
</style>
