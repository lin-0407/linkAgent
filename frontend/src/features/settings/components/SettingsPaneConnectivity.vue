<script setup lang="ts">
import { Activity } from '@lucide/vue'
import type { ConnectivityItem } from '@/features/settings/types/settings'

defineProps<{
  items: ConnectivityItem[]
  loading: boolean
  error: string
}>()

const emit = defineEmits<{
  check: []
}>()

const statusText: Record<string, string> = {
  UP: '可用',
  DOWN: '异常',
  DISABLED: '未启用',
  UNKNOWN: '未知',
}

function badgeClass(status: string) {
  if (status === 'UP') return 'st-badge--ok'
  if (status === 'DOWN') return 'st-badge--danger'
  return ''
}
</script>

<template>
  <section class="st-pane">
    <header class="st-pane-head">
      <div class="st-pane-heading">
        <h3>连通性检测</h3>
        <p class="st-pane-desc">
          主动探测 MySQL、Redis、向量库与模型 Bean 的实际连通情况。检测会访问真实依赖，耗时通常在一秒内。
        </p>
      </div>
      <div class="st-pane-actions">
        <button type="button" class="st-btn st-btn--primary" :disabled="loading" @click="emit('check')">
          <Activity :size="14" :stroke-width="1.8" aria-hidden="true" />
          {{ loading ? '检测中…' : '检测连接' }}
        </button>
      </div>
    </header>

    <div class="st-pane-body">
      <div v-if="error" class="st-alert st-alert--error">
        <strong>检测失败</strong>
        <span>{{ error }}</span>
      </div>

      <div v-if="items.length" class="st-stats">
        <article v-for="item in items" :key="item.key" class="st-stat">
          <span class="st-stat-label">
            <span class="st-stat-name">{{ item.name }}</span>
            <span class="st-badge" :class="badgeClass(item.status)">
              <i class="st-dot" aria-hidden="true"></i>
              {{ statusText[item.status] ?? item.status }}
            </span>
          </span>
          <p class="st-stat-desc">{{ item.message }}</p>
        </article>
      </div>

      <div v-else class="st-card">
        <div class="st-card-body">
          <div class="st-empty">
            <span class="st-empty-icon">
              <Activity :size="18" :stroke-width="1.7" aria-hidden="true" />
            </span>
            <strong>还没有检测结果</strong>
            <p>点击右上角“检测连接”，查看 MySQL、Redis、向量库与模型 Bean 的实时状态。</p>
          </div>
        </div>
      </div>
    </div>
  </section>
</template>
