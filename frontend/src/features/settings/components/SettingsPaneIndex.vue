<script setup lang="ts">
import { onActivated, onBeforeUnmount, onDeactivated, onMounted, reactive } from 'vue'
import { Database, RefreshCw } from '@lucide/vue'
import { errorText } from '@/shared/utils/error'
import {
  getReferenceVideoChunkIndexStatus,
  getReferenceVideoHybridIndexStatus,
  getReferenceVideoIndexStatus,
  getReferenceVideoItemHybridIndexStatus,
  getReferenceVideoItemIndexStatus,
  rebuildReferenceVideoChunkIndex,
  rebuildReferenceVideoHybridIndex,
  rebuildReferenceVideoIndex,
  rebuildReferenceVideoItemHybridIndex,
  rebuildReferenceVideoItemIndex,
} from '@/features/knowledge/api/knowledge'
import type { ReferenceVideoIndexResult, ReferenceVideoIndexStatus } from '@/features/knowledge/types/knowledge'

// 五个索引层各自独立：父表就绪不代表中块或子集合就绪，因此状态、错误、进度全部按层拆分。
// 结构一致的部分交给数据驱动，避免同一套卡片写五遍。

type PanelKey = 'vector' | 'chunk' | 'item' | 'hybrid' | 'childHybrid'

interface PanelState {
  status: ReferenceVideoIndexStatus | null
  loading: boolean
  statusError: string
  indexing: boolean
  result: ReferenceVideoIndexResult | null
  error: string
}

interface IndexGroup {
  key: PanelKey
  title: string
  note: string
  rebuildLabel: string
  indexingLabel: string
  load: () => Promise<ReferenceVideoIndexStatus>
  rebuild: () => Promise<ReferenceVideoIndexResult>
  chips: (status: ReferenceVideoIndexStatus) => { text: string; tone?: 'ok' | 'warn' }[]
}

const GROUPS: IndexGroup[] = [
  {
    key: 'vector',
    title: '向量索引',
    note: '把案例卡片写入向量库供语义检索。需开启 knowledge.rag 并配置 Embedding 与 Milvus；关闭时只显示降级状态，重建不可用。',
    rebuildLabel: '重建索引',
    indexingLabel: '索引中…',
    load: getReferenceVideoIndexStatus,
    rebuild: rebuildReferenceVideoIndex,
    chips: (s) => [
      { text: s.ragEnabled ? 'RAG 已启用' : 'RAG 关闭', tone: s.ragEnabled ? 'ok' : 'warn' },
      { text: s.vectorStoreReady ? '向量库就绪' : '向量库未就绪', tone: s.vectorStoreReady ? 'ok' : 'warn' },
      { text: `检索模式 ${s.retrievalMode === 'VECTOR' ? '向量检索' : 'SQL 检索'}` },
      { text: `已索引 ${s.indexedCount}` },
      { text: `待索引 ${s.pendingCount}` },
      { text: `失败 ${s.failedCount}`, tone: s.failedCount > 0 ? 'warn' : undefined },
      { text: `共 ${s.totalCount}` },
    ],
  },
  {
    key: 'chunk',
    title: '主题中块索引',
    note: '把标题包装、内容定位和观众反馈主题写入中块集合。案例检索的主题优先模式先查这一层，父表已索引不等于中块已索引。',
    rebuildLabel: '重建主题中块索引',
    indexingLabel: '索引中…',
    load: getReferenceVideoChunkIndexStatus,
    rebuild: rebuildReferenceVideoChunkIndex,
    chips: (s) => [
      { text: s.ragEnabled ? 'RAG 已启用' : 'RAG 关闭', tone: s.ragEnabled ? 'ok' : 'warn' },
      { text: s.vectorStoreReady ? '中块向量库就绪' : '中块向量库未就绪', tone: s.vectorStoreReady ? 'ok' : 'warn' },
      { text: `检索模式 ${s.retrievalMode === 'VECTOR' ? '向量检索' : 'SQL 检索'}` },
      { text: `已索引 ${s.indexedCount}` },
      { text: `待索引 ${s.pendingCount}` },
      { text: `失败 ${s.failedCount}`, tone: s.failedCount > 0 ? 'warn' : undefined },
      { text: `共 ${s.totalCount}` },
    ],
  },
  {
    key: 'item',
    title: '子条目索引',
    note: '把优质评论 / 弹幕原文写入独立子集合，作为父子召回的小颗粒召回端。子集合未就绪只影响子召回，不影响案例检索。',
    rebuildLabel: '重建子条目索引',
    indexingLabel: '索引中…',
    load: getReferenceVideoItemIndexStatus,
    rebuild: rebuildReferenceVideoItemIndex,
    chips: (s) => [
      { text: s.ragEnabled ? 'RAG 已启用' : 'RAG 关闭', tone: s.ragEnabled ? 'ok' : 'warn' },
      { text: s.vectorStoreReady ? '子向量库就绪' : '子向量库未就绪', tone: s.vectorStoreReady ? 'ok' : 'warn' },
      { text: `已索引 ${s.indexedCount}` },
      { text: `待索引 ${s.pendingCount}` },
      { text: `失败 ${s.failedCount}`, tone: s.failedCount > 0 ? 'warn' : undefined },
      { text: `共 ${s.totalCount}` },
    ],
  },
  {
    key: 'hybrid',
    title: '原生 hybrid 索引',
    note: '把案例卡片灌入自建 schema 的 hybrid 集合，供 dense 语义 + BM25 关键词混合检索用。整库重灌会 drop 后从 MySQL 重建。',
    rebuildLabel: '重建 hybrid 索引（重灌）',
    indexingLabel: '重灌中…',
    load: getReferenceVideoHybridIndexStatus,
    rebuild: rebuildReferenceVideoHybridIndex,
    chips: (s) => [
      { text: s.ragEnabled ? 'RAG 已启用' : 'RAG 关闭', tone: s.ragEnabled ? 'ok' : 'warn' },
      { text: s.vectorStoreReady ? 'hybrid 库就绪' : 'hybrid 库未就绪', tone: s.vectorStoreReady ? 'ok' : 'warn' },
      { text: `检索模式 ${s.retrievalMode}` },
      { text: `可重灌案例 ${s.totalCount}` },
    ],
  },
  {
    key: 'childHybrid',
    title: '子条目 hybrid 索引',
    note: '把优质评论 / 弹幕原文灌入子 hybrid 集合，hybrid 开启时 small-to-big 子召回走它。整库重灌会 drop 后从 MySQL 重建。',
    rebuildLabel: '重建子 hybrid 索引（重灌）',
    indexingLabel: '重灌中…',
    load: getReferenceVideoItemHybridIndexStatus,
    rebuild: rebuildReferenceVideoItemHybridIndex,
    chips: (s) => [
      { text: s.ragEnabled ? 'RAG 已启用' : 'RAG 关闭', tone: s.ragEnabled ? 'ok' : 'warn' },
      {
        text: s.vectorStoreReady ? '子 hybrid 库就绪' : '子 hybrid 库未就绪',
        tone: s.vectorStoreReady ? 'ok' : 'warn',
      },
      { text: `检索模式 ${s.retrievalMode}` },
      { text: `可重灌子条目 ${s.totalCount}` },
    ],
  },
]

function emptyPanel(): PanelState {
  return { status: null, loading: false, statusError: '', indexing: false, result: null, error: '' }
}

const panels = reactive<Record<PanelKey, PanelState>>({
  vector: emptyPanel(),
  chunk: emptyPanel(),
  item: emptyPanel(),
  hybrid: emptyPanel(),
  childHybrid: emptyPanel(),
})

function panelOf(group: IndexGroup) {
  return panels[group.key]
}

async function loadStatus(group: IndexGroup) {
  const panel = panels[group.key]
  if (panel.loading) return
  panel.loading = true
  panel.statusError = ''
  try {
    panel.status = await group.load()
  } catch (error) {
    panel.statusError = errorText(error, '读取索引状态失败，请稍后重试')
  } finally {
    panel.loading = false
  }
}

async function rebuild(group: IndexGroup) {
  const panel = panels[group.key]
  if (panel.indexing) return
  panel.indexing = true
  panel.error = ''
  panel.result = null
  try {
    panel.result = await group.rebuild()
    await loadStatus(group)
  } catch (error) {
    panel.error = errorText(error, '重建索引失败，请稍后重试')
  } finally {
    panel.indexing = false
  }
}

async function loadAll() {
  await Promise.all(GROUPS.map((group) => loadStatus(group)))
}

let statusTimer: ReturnType<typeof setInterval> | undefined

// 面板被 KeepAlive 缓存后，切走时定时器必须停：否则在别的设置页里还在每 30 秒打五个接口。
function startPolling() {
  if (statusTimer) return
  statusTimer = setInterval(() => {
    if (document.visibilityState === 'hidden') return
    for (const group of GROUPS) {
      const panel = panels[group.key]
      if (!panel.loading) void loadStatus(group)
    }
  }, 30_000)
}

function stopPolling() {
  if (!statusTimer) return
  clearInterval(statusTimer)
  statusTimer = undefined
}

onMounted(() => {
  void loadAll()
  startPolling()
})
onActivated(() => {
  startPolling()
})
onDeactivated(() => {
  stopPolling()
})
onBeforeUnmount(() => {
  stopPolling()
})
</script>

<template>
  <section class="st-pane">
    <header class="st-pane-head">
      <div class="st-pane-heading">
        <h3>知识库索引</h3>
        <p class="st-pane-desc">
          后台自动索引会分批补齐待索引记录，单批大小不限制总处理条数。面板每 30 秒刷新一次状态，失败项可重建重试。
        </p>
      </div>
      <div class="st-pane-actions">
        <button type="button" class="st-btn" @click="loadAll">
          <RefreshCw :size="14" :stroke-width="1.8" aria-hidden="true" />
          刷新全部
        </button>
      </div>
    </header>

    <div class="st-pane-body">
      <article v-for="group in GROUPS" :key="group.key" class="st-card">
        <div class="st-card-head">
          <div class="st-card-heading">
            <strong>{{ group.title }}</strong>
            <span>{{ group.note }}</span>
          </div>
        </div>

        <div class="st-card-body">
          <div v-if="panelOf(group).statusError" class="st-alert st-alert--error">
            <strong>状态加载失败</strong>
            <span>{{ panelOf(group).statusError }}</span>
          </div>

          <div v-else-if="panelOf(group).status" class="st-chip-row">
            <span
              v-for="chip in group.chips(panelOf(group).status!)"
              :key="chip.text"
              class="st-badge"
              :class="chip.tone === 'ok' ? 'st-badge--ok' : chip.tone === 'warn' ? 'st-badge--warn' : ''"
            >
              {{ chip.text }}
            </span>
          </div>

          <p v-else class="st-note">正在读取索引状态…</p>

          <div v-if="panelOf(group).result" class="st-alert st-alert--success st-mt-3">
            <strong>本批处理完成</strong>
            <span>
              本次索引 {{ panelOf(group).result!.indexedCount }} 条<template
                v-if="panelOf(group).result!.failedCount > 0"
              >，失败 {{ panelOf(group).result!.failedCount }} 条</template>。
            </span>
          </div>
          <div v-if="panelOf(group).error" class="st-alert st-alert--error st-mt-3">
            <strong>重建失败</strong>
            <span>{{ panelOf(group).error }}</span>
          </div>
          <ul
            v-if="panelOf(group).result && panelOf(group).result!.warnings.length"
            class="st-note st-warning-list"
          >
            <li v-for="(warning, idx) in panelOf(group).result!.warnings" :key="idx">{{ warning }}</li>
          </ul>
        </div>

        <div class="st-card-foot">
          <button
            type="button"
            class="st-btn st-btn--sm st-btn--quiet"
            :disabled="panelOf(group).loading"
            @click="loadStatus(group)"
          >
            {{ panelOf(group).loading ? '刷新中…' : '刷新状态' }}
          </button>
          <button
            type="button"
            class="st-btn st-btn--sm st-btn--primary"
            :disabled="panelOf(group).indexing || !panelOf(group).status?.vectorStoreReady"
            @click="rebuild(group)"
          >
            <Database :size="13" :stroke-width="1.8" aria-hidden="true" />
            {{ panelOf(group).indexing ? group.indexingLabel : group.rebuildLabel }}
          </button>
        </div>
      </article>
    </div>
  </section>
</template>
