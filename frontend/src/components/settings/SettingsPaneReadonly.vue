<script setup lang="ts">
import type { ReadonlySetting } from '@/types/settings'

defineProps<{
  settings: ReadonlySetting[]
}>()
</script>

<template>
  <section class="st-pane">
    <header class="st-pane-head">
      <div class="st-pane-heading">
        <h3>只读状态</h3>
        <p class="st-pane-desc">
          当前部署实际生效的取值，由后端环境变量与配置决定，不能在面板内修改。修改需要调整部署配置后重启。
        </p>
      </div>
    </header>

    <div class="st-pane-body">
      <div v-if="settings.length === 0" class="st-card">
        <div class="st-card-body">
          <div class="st-empty">
            <p>没有读取到只读状态项。请刷新设置，或确认后端已暴露对应配置。</p>
          </div>
        </div>
      </div>

      <div v-else class="st-stats">
        <article v-for="item in settings" :key="item.key" class="st-stat">
          <span class="st-stat-label">
            {{ item.name }}
            <span class="st-stat-key">{{ item.key }}</span>
          </span>
          <b class="st-stat-value">{{ item.value }}</b>
          <p class="st-stat-desc">{{ item.description }}</p>
        </article>
      </div>
    </div>
  </section>
</template>
