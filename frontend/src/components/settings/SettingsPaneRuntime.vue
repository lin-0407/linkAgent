<script setup lang="ts">
import { computed } from 'vue'
import { AlertTriangle, RefreshCw } from '@lucide/vue'
import type { RuntimeToggle, RuntimeValue } from '@/types/settings'

const props = defineProps<{
  toggles: RuntimeToggle[]
  values: RuntimeValue[]
  savingKey: string
  loading: boolean
  error: string
}>()

const emit = defineEmits<{
  toggle: [key: string, enabled: boolean]
  valueChange: [key: string, value: string]
  load: []
}>()

const enabledCount = computed(() => props.toggles.filter((toggle) => toggle.enabled).length)

function handleValueChange(key: string, event: Event) {
  const target = event.target
  if (target instanceof HTMLSelectElement) {
    emit('valueChange', key, target.value)
  }
}
</script>

<template>
  <section class="st-pane">
    <header class="st-pane-head">
      <div class="st-pane-heading">
        <h3>运行期开关</h3>
        <p class="st-pane-desc">
          后端运行期配置，切换后立即生效，不需要重启。这里改的是服务行为，不是界面偏好。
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
            <strong>开关</strong>
            <span>已开启 {{ enabledCount }} / {{ toggles.length }}。</span>
          </div>
        </div>

        <div v-if="loading && toggles.length === 0" class="st-card-body">
          <p class="st-note">正在读取设置状态…</p>
        </div>
        <div v-else-if="toggles.length === 0" class="st-card-body">
          <p class="st-note">当前部署没有可切换的运行期开关。</p>
        </div>
        <div v-else class="st-list">
          <div v-for="toggle in toggles" :key="toggle.key" class="st-row">
            <div class="st-row-main">
              <div class="st-row-name">
                {{ toggle.name }}
                <span class="st-row-key">{{ toggle.key }}</span>
                <span class="st-badge" :class="toggle.locked ? 'st-badge--warn' : toggle.enabled ? 'st-badge--on' : ''">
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

      <article v-if="values.length" class="st-card">
        <div class="st-card-head">
          <div class="st-card-heading">
            <strong>枚举值</strong>
            <span>切换即时写入后端运行期配置。</span>
          </div>
        </div>
        <div class="st-list">
          <div v-for="setting in values" :key="setting.key" class="st-row">
            <div class="st-row-main">
              <div class="st-row-name">
                {{ setting.name }}
                <span class="st-row-key">{{ setting.key }}</span>
              </div>
              <p class="st-row-desc">{{ setting.description }}</p>
            </div>
            <div class="st-row-controls">
              <select
                class="st-select"
                :value="setting.value"
                :disabled="savingKey === setting.key"
                :aria-label="setting.name"
                @change="handleValueChange(setting.key, $event)"
              >
                <option v-for="option in setting.options" :key="option" :value="option">{{ option }}</option>
              </select>
            </div>
          </div>
        </div>
      </article>
    </div>
  </section>
</template>
