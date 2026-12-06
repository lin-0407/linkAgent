<script setup lang="ts">
import { computed } from 'vue'
import { AlertTriangle, RefreshCw } from '@lucide/vue'
import type { BillingSettings, RuntimeToggle } from '@/features/settings/types/settings'

const props = defineProps<{
  toggles: RuntimeToggle[]
  billing: BillingSettings | null
  savingKey: string
  loading: boolean
  error: string
  refreshingRate: boolean
}>()

const emit = defineEmits<{
  toggle: [key: string, enabled: boolean]
  refreshRate: []
  load: []
}>()

const enabledCount = computed(() => props.toggles.filter((toggle) => toggle.enabled).length)

function numberValue(value: number | string): number {
  const parsed = typeof value === 'number' ? value : Number(value)
  return Number.isFinite(parsed) ? parsed : Number.NaN
}

function rateText(value: number | string): string {
  const parsed = numberValue(value)
  return Number.isFinite(parsed) ? parsed.toFixed(4) : '—'
}

function money(value: number | string): string {
  const parsed = numberValue(value)
  if (!Number.isFinite(parsed)) return '—'
  return parsed < 0.1 ? parsed.toFixed(4) : parsed.toFixed(2)
}

const sourceText: Record<string, string> = {
  LIVE: '实时接口',
  CACHED: '上次获取',
  CONFIG_FALLBACK: '配置回退',
}

/** 后端给的是 ISO instant，直接显示会带 Z 和 T；这里转成本地时间，解析失败则原样显示。 */
function formatTime(value: string): string {
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return value
  const pad = (part: number) => String(part).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`
}

// 「更新于 从未成功获取」读起来是病句，从未取到值时直接换一句。
const updatedText = computed(() => {
  const value = props.billing?.fetchedAt
  if (!value || value === '尚未获取') return '尚未成功获取'
  return `更新于 ${formatTime(value)}`
})
</script>

<template>
  <section class="st-pane">
    <header class="st-pane-head">
      <div class="st-pane-heading">
        <h3>制作与付费</h3>
        <p class="st-pane-desc">
          控制 AI 视频、配音等付费能力是否可用。开关保存后立即对后续制作生效；费用为估算值，以供应商账单为准。
        </p>
      </div>
      <div class="st-pane-actions">
        <button type="button" class="st-btn" :disabled="loading" @click="emit('load')">
          <RefreshCw :size="14" :stroke-width="1.8" aria-hidden="true" />
          {{ loading ? '刷新中…' : '刷新' }}
        </button>
      </div>
    </header>

    <div class="st-pane-body">
      <div v-if="error" class="st-alert st-alert--error">
        <strong>设置加载失败</strong>
        <span>{{ error }}</span>
      </div>

      <article class="st-card">
        <div class="st-card-head">
          <div class="st-card-heading">
            <strong>付费能力</strong>
            <span>共 {{ toggles.length }} 项，已开启 {{ enabledCount }} 项。</span>
          </div>
        </div>

        <div v-if="loading && toggles.length === 0" class="st-card-body">
          <p class="st-note">正在读取设置状态…</p>
        </div>
        <div v-else-if="toggles.length === 0" class="st-card-body">
          <p class="st-note">当前部署没有可切换的付费能力。</p>
        </div>
        <div v-else class="st-list">
          <div v-for="toggle in toggles" :key="toggle.key" class="st-row">
            <div class="st-row-main">
              <div class="st-row-name">
                {{ toggle.name }}
                <span class="st-row-key">{{ toggle.key }}</span>
                <span class="st-badge" :class="toggle.enabled ? 'st-badge--on' : ''">
                  {{ toggle.locked ? '不可用' : toggle.enabled ? '已开启' : '已关闭' }}
                </span>
              </div>
              <p class="st-row-desc">{{ toggle.description }}</p>
              <p v-if="toggle.locked" class="st-row-note">
                <AlertTriangle :size="12" :stroke-width="2" aria-hidden="true" />
                {{ toggle.lockedReason }}
              </p>
            </div>
            <div class="st-row-controls">
              <span v-if="savingKey === toggle.key" class="st-note">保存中</span>
              <button
                type="button"
                class="st-switch"
                role="switch"
                :aria-checked="toggle.enabled"
                :disabled="savingKey === toggle.key || toggle.locked"
                :aria-label="toggle.locked ? toggle.lockedReason : toggle.name"
                @click="emit('toggle', toggle.key, !toggle.enabled)"
              >
                <i aria-hidden="true"></i>
              </button>
            </div>
          </div>
        </div>
      </article>

      <article v-if="billing" class="st-card">
        <div class="st-card-head">
          <div class="st-card-heading">
            <strong>汇率与费用参考</strong>
            <span>公开参考汇率，不等于银行成交价或供应商账单。</span>
          </div>
          <div class="st-card-actions">
            <button
              type="button"
              class="st-btn st-btn--sm"
              :disabled="refreshingRate"
              @click="emit('refreshRate')"
            >
              {{ refreshingRate ? '获取中…' : '刷新汇率' }}
            </button>
          </div>
        </div>

        <div class="st-card-body">
          <div class="st-rate">
            <b class="st-rate-value">1 USD ≈ ¥{{ rateText(billing.usdToCny) }}</b>
            <span class="st-badge" :class="billing.stale ? 'st-badge--warn' : 'st-badge--on'">
              {{ sourceText[billing.source] ?? billing.source }}
            </span>
            <span class="st-note">{{ updatedText }}</span>
          </div>

          <div v-if="billing.lastError" class="st-alert st-alert--error st-mt-3">
            <strong>汇率刷新失败</strong>
            <span>
              {{ billing.lastError }}<template v-if="billing.lastFailureAt">
                · 上次尝试 {{ formatTime(billing.lastFailureAt) }}</template>
            </span>
            <span class="st-note">失败后系统会静默 60 秒再自动重试；点右上角「刷新汇率」可立即重试。</span>
          </div>
          <p v-else class="st-alert st-mt-3" :class="{ 'st-alert--error': billing.stale }">
            {{ billing.note }}
          </p>
        </div>

        <table class="st-table">
          <thead>
            <tr>
              <th>能力</th>
              <th>单位</th>
              <th>参考区间</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="range in billing.ranges" :key="range.key">
              <td>{{ range.name }}</td>
              <td>{{ range.unit }}</td>
              <td class="st-num">¥{{ money(range.lowCny) }} – ¥{{ money(range.highCny) }}</td>
            </tr>
          </tbody>
        </table>

        <div class="st-card-body">
          <p class="st-note">
            区间按配置单价 × 当前汇率估算，上限为 1.5 倍；实际金额以供应商结算为准。
          </p>
        </div>
      </article>
    </div>
  </section>
</template>
