<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ChevronLeft, ChevronRight, Search, ThumbsUp } from '@lucide/vue'
import { getCreatorFeedbackItems } from '@/features/creator/api/creator'
import { errorText } from '@/shared/utils/error'
import type { CreatorFeedbackDashboard, CreatorFeedbackItemsPage } from '@/features/creator/types/creator'

const props = defineProps<{ taskId: string; dashboard: CreatorFeedbackDashboard | null }>()
const sources = [
  { value: '', label: '全部' },
  { value: 'COMMENT', label: '评论' },
  { value: 'DANMAKU', label: '弹幕' },
] as const
type FeedbackSource = (typeof sources)[number]['value']
const source = ref<FeedbackSource>('')
const heading = ref<HTMLElement | null>(null)
const searchInput = ref('')
const query = ref('')
const includeNoise = ref(true)
const byLikes = ref(false)
const page = ref(1)
const result = ref<CreatorFeedbackItemsPage | null>(null)
const loading = ref(false)
const error = ref('')
const expandedItemId = ref('')
const pageCount = computed(() => result.value ? Math.ceil(result.value.total / result.value.size) : 0)
const hasFilter = computed(() => Boolean(source.value || query.value || !includeNoise.value))
const count = new Intl.NumberFormat('zh-CN')
let request: AbortController | undefined

async function load() {
  request?.abort()
  const controller = new AbortController()
  request = controller
  loading.value = true
  error.value = ''
  expandedItemId.value = ''
  try {
    const data = await getCreatorFeedbackItems(props.taskId, {
      sourceType: source.value || undefined,
      query: query.value || undefined,
      includeNoise: includeNoise.value,
      byLikes: byLikes.value,
      page: page.value,
    }, controller.signal)
    if (!controller.signal.aborted) result.value = data
  } catch (failure) {
    if (!controller.signal.aborted) error.value = errorText(failure, '原始反馈读取失败')
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}

watch([() => props.taskId, source, query, includeNoise, byLikes, page], () => void load(), { immediate: true })
watch(() => props.dashboard?.recentItems[0]?.itemId, () => {
  // 导入会替换本地数据，保留当前筛选，从第一页重新读取。
  if (page.value === 1) void load()
  else page.value = 1
})
onBeforeUnmount(() => request?.abort())

function setSource(value: FeedbackSource) {
  source.value = value
  if (value === 'DANMAKU') byLikes.value = false
  page.value = 1
}

function applySearch() {
  query.value = searchInput.value.trim()
  page.value = 1
}

function clearSearch() {
  searchInput.value = ''
  applySearch()
}

function setPage(next: number) {
  page.value = next
  heading.value?.focus()
}
</script>

<template>
  <section class="feedback-evidence" aria-labelledby="feedback-evidence-heading" :aria-busy="loading">
    <header class="feedback-evidence-head">
      <h4 id="feedback-evidence-heading" ref="heading" tabindex="-1">原始反馈</h4>
      <form class="feedback-evidence-search" role="search" aria-label="搜索原始反馈" @submit.prevent="applySearch">
        <label>
          <Search :size="16" aria-hidden="true" />
          <input v-model="searchInput" type="search" aria-label="搜索评论和弹幕原文" placeholder="搜索原文" maxlength="120" />
        </label>
        <button type="submit" class="creator-secondary-action">搜索</button>
      </form>
    </header>

    <div class="feedback-evidence-tools">
      <div class="feedback-evidence-sources" role="group" aria-label="反馈类型">
        <button v-for="option in sources" :key="option.value" type="button"
          :aria-pressed="source === option.value" @click="setSource(option.value)">
          {{ option.label }}
        </button>
      </div>
      <div class="feedback-evidence-options">
        <label><input v-model="includeNoise" type="checkbox" @change="page = 1" />显示低信息项</label>
        <label v-if="source !== 'DANMAKU'"><input v-model="byLikes" type="checkbox" @change="page = 1" />高赞优先</label>
      </div>
    </div>

    <div v-if="error && !loading" class="feedback-evidence-state">
      <p role="alert">{{ error }}</p>
      <button type="button" class="creator-secondary-action" @click="load">重试</button>
    </div>
    <p v-else-if="loading" class="feedback-evidence-state" role="status">正在读取原始反馈…</p>
    <template v-else-if="result">
      <div class="feedback-evidence-count">
        <span role="status">{{ count.format(result.total) }} 条{{ hasFilter ? '匹配' : '反馈' }}</span>
        <button v-if="query" type="button" class="feedback-evidence-text" @click="clearSearch">清除搜索</button>
      </div>
      <p v-if="!result.items.length" class="feedback-evidence-state">
        {{ hasFilter ? '没有找到匹配的反馈。' : '读取或导入后，评论和弹幕会显示在这里。' }}
      </p>
      <ul v-else class="feedback-evidence-list" aria-label="原始反馈列表">
        <li v-for="item in result.items" :key="item.itemId">
          <div class="feedback-evidence-meta">
            <strong :data-source="item.sourceType">{{ item.sourceLabel }}</strong>
            <span v-if="item.occurTimeText">
              {{ item.sourceType === 'DANMAKU' ? '片中 ' : '' }}{{ item.occurTimeText }}
            </span>
            <span v-if="item.noise">低信息</span>
            <span v-if="item.likeCount !== null" class="feedback-evidence-likes">
              <ThumbsUp :size="13" aria-hidden="true" />{{ count.format(item.likeCount) }} 赞
            </span>
          </div>
          <p :class="{ 'is-collapsed': item.content.length > 280 && expandedItemId !== item.itemId }">{{ item.content }}</p>
          <button v-if="item.content.length > 280" type="button" class="feedback-evidence-text"
            :aria-expanded="expandedItemId === item.itemId"
            @click="expandedItemId = expandedItemId === item.itemId ? '' : item.itemId">
            {{ expandedItemId === item.itemId ? '收起原文' : '展开原文' }}
          </button>
        </li>
      </ul>
      <nav v-if="pageCount > 1" class="feedback-evidence-pagination" aria-label="反馈分页">
        <button type="button" class="creator-secondary-action" :disabled="result.page <= 1" @click="setPage(result.page - 1)">
          <ChevronLeft :size="15" aria-hidden="true" />上一页
        </button>
        <span>{{ result.page }} / {{ pageCount }}</span>
        <button type="button" class="creator-secondary-action" :disabled="result.page >= pageCount" @click="setPage(result.page + 1)">
          下一页<ChevronRight :size="15" aria-hidden="true" />
        </button>
      </nav>
    </template>
  </section>
</template>

<style scoped>
.feedback-evidence {
  min-width: 0;
  padding: clamp(15px, 2vw, 24px);
  border: 1px solid var(--border);
  border-radius: var(--r-lg);
  background: var(--surface);
}

.feedback-evidence h4 {
  margin: 0;
  color: var(--ink);
  font-size: var(--fs-md);
}

.feedback-evidence-head,
.feedback-evidence-tools,
.feedback-evidence-count,
.feedback-evidence-pagination {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
}

.feedback-evidence-search {
  display: flex;
  gap: 8px;
  width: min(100%, 390px);
}

.feedback-evidence-search label {
  position: relative;
  flex: 1;
  min-width: 0;
  color: var(--muted);
}

.feedback-evidence-search label svg {
  position: absolute;
  inset-block-start: 50%;
  inset-inline-start: 10px;
  transform: translateY(-50%);
  pointer-events: none;
}

.feedback-evidence .feedback-evidence-search input {
  width: 100%;
  padding-inline-start: 33px;
}

.feedback-evidence-tools { margin-top: 16px; }
.feedback-evidence-sources,
.feedback-evidence-options,
.feedback-evidence-options label,
.feedback-evidence-likes {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.feedback-evidence-sources { gap: 4px; }
.feedback-evidence-sources button {
  min-height: 34px;
  padding: 0 12px;
  border: 1px solid transparent;
  border-radius: var(--r-xs);
  background: transparent;
  color: var(--muted);
  cursor: pointer;
}

.feedback-evidence-sources button[aria-pressed='true'] {
  border-color: var(--accent-ring);
  background: var(--accent-tint);
  color: var(--accent-strong);
}

.feedback-evidence-options { column-gap: 13px; font-size: var(--fs-xs); color: var(--muted); }
.feedback-evidence-options input { accent-color: var(--accent); }
.feedback-evidence-count { margin-top: 11px; }
.feedback-evidence-count,
.feedback-evidence-state { color: var(--muted); font-size: var(--fs-sm); }
.feedback-evidence-state { margin: 14px 0 0; }
.feedback-evidence-state p { margin: 0 0 8px; }

.feedback-evidence-text {
  min-height: 30px;
  padding: 0 3px;
  border: 0;
  background: transparent;
  color: var(--accent-strong);
  font-size: var(--fs-xs);
  cursor: pointer;
}

.feedback-evidence-text:hover { text-decoration: underline; }
.feedback-evidence-list {
  display: grid;
  margin: 8px 0 0;
  padding: 0;
  list-style: none;
}

.feedback-evidence-list li {
  min-width: 0;
  padding: 13px 2px;
  border-top: 1px solid var(--border);
}

.feedback-evidence-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px 11px;
  color: var(--muted);
  font-size: var(--fs-xs);
  font-variant-numeric: tabular-nums;
}

.feedback-evidence-meta strong { color: var(--ink); }
.feedback-evidence-meta strong[data-source='DANMAKU'] { color: var(--accent-strong); }
.feedback-evidence-likes { margin-inline-start: auto; gap: 5px; }
.feedback-evidence-list p {
  margin: 4px 0 0;
  color: var(--ink);
  font-size: var(--fs-sm);
  line-height: 1.65;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.feedback-evidence-list p.is-collapsed {
  display: -webkit-box;
  overflow: hidden;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 4;
}

.feedback-evidence-pagination {
  justify-content: center;
  padding-top: 12px;
  border-top: 1px solid var(--border);
  color: var(--muted);
  font-size: var(--fs-xs);
}
</style>
