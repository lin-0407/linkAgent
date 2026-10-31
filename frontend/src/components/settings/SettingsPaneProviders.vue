<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { KeyRound, RefreshCw, Save } from '@lucide/vue'
import { get, post } from '@/api/http'
import { errorText } from '@/utils/error'

type Settings = {
  revision: number
  restartRequired: boolean
  encryptionAvailable: boolean
  videoKeyConfigured: boolean
  dashScopeKeyConfigured: boolean
  loadError: string | null
  videoProvider: string
  videoBaseUrl: string
  videoModel: string
  videoDurationsSeconds: number[]
  videoUsdPerSecond: number
  voiceModel: string
  voiceName: string
  voiceUsdPerMillionCharacters: number
}

const emit = defineEmits<{ changed: [] }>()

const state = ref<Settings | null>(null)
const busy = ref(false)
const error = ref('')
const notice = ref('')
const durations = ref('')

const form = reactive({
  videoProvider: 'compatible',
  videoBaseUrl: '',
  videoModel: '',
  videoApiKey: '',
  videoUsdPerSecond: 0.1,
  voiceModel: '',
  voiceName: '',
  voiceUsdPerMillionCharacters: 28,
  dashScopeApiKey: '',
})

async function load() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const value = await get<Settings>('/settings/creation-providers')
    state.value = value
    Object.assign(form, {
      videoProvider: value.videoProvider,
      videoBaseUrl: value.videoBaseUrl,
      videoModel: value.videoModel,
      videoUsdPerSecond: Number(value.videoUsdPerSecond),
      voiceModel: value.voiceModel,
      voiceName: value.voiceName,
      voiceUsdPerMillionCharacters: Number(value.voiceUsdPerMillionCharacters),
    })
    durations.value = value.videoDurationsSeconds.join(', ')
  } catch (reason) {
    error.value = errorText(reason, '制作配置读取失败')
  } finally {
    busy.value = false
  }
}

async function save() {
  if (!state.value || busy.value) return
  const values = durations.value
    .split(/[,，\s]+/)
    .filter(Boolean)
    .map(Number)
  if (
    !values.length ||
    values.length > 12 ||
    values.some((v) => !Number.isInteger(v) || v < 1 || v > 60)
  ) {
    error.value = '支持时长请填写 1 到 60 秒的整数，以逗号分隔。'
    return
  }
  if (!window.confirm('保存这些制作配置后，需要重启后端才能继续发起制作或试映。确定保存吗？')) return
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    state.value = await post<Settings>('/settings/creation-providers', {
      ...form,
      expectedRevision: state.value.revision,
      videoDurationsSeconds: [...new Set(values)].sort((a, b) => a - b),
    })
    form.videoApiKey = ''
    form.dashScopeApiKey = ''
    notice.value = '已保存。请重启后端让配置生效，再打开设置中的配音或 AI 视频开关。'
    emit('changed')
  } catch (reason) {
    error.value = errorText(reason, '制作配置保存失败，请刷新核对配置后再试')
  } finally {
    busy.value = false
  }
}

onMounted(() => {
  void load()
})
</script>

<template>
  <section class="st-pane">
    <header class="st-pane-head">
      <div class="st-pane-heading">
        <h3>模型与密钥</h3>
        <p class="st-pane-desc">
          部署者设置：AI 视频与配音使用哪家供应商、哪个模型、什么价格上界。保存不会调用供应商，也不会产生费用。
        </p>
      </div>
      <div class="st-pane-actions">
        <button type="button" class="st-btn" :disabled="busy" @click="load">
          <RefreshCw :size="14" :stroke-width="1.8" aria-hidden="true" />
          {{ busy && !state ? '读取中…' : '重新读取' }}
        </button>
        <button
          type="submit"
          form="creation-providers-form"
          class="st-btn st-btn--primary"
          :disabled="busy || !state"
        >
          <Save :size="14" :stroke-width="1.8" aria-hidden="true" />
          {{ busy && state ? '保存中…' : '保存配置' }}
        </button>
      </div>
    </header>

    <div class="st-pane-body">
      <div v-if="error" class="st-alert st-alert--error" role="alert">
        <strong>操作失败</strong>
        <span>{{ error }}</span>
      </div>
      <div v-if="notice" class="st-alert st-alert--success" role="status">
        <strong>已保存</strong>
        <span>{{ notice }}</span>
      </div>
      <div v-if="state?.restartRequired" class="st-alert st-alert--info" role="status">
        <strong>配置尚未生效</strong>
        <span>需要重启后端。{{ state.loadError }}</span>
      </div>
      <div v-if="state && !state.encryptionAvailable" class="st-alert">
        <strong>密钥加密未配置</strong>
        <span>
          后端尚未配置密钥加密项 <span class="st-code">LINKAGENT_AES_KEY</span>。现在可以保存模型参数，
          但新增密钥必须先完成该部署配置。
        </span>
      </div>

      <div v-if="!state && busy" class="st-card">
        <div class="st-card-body">
          <p class="st-note">正在读取制作配置…</p>
        </div>
      </div>

      <form v-if="state" id="creation-providers-form" class="st-form" @submit.prevent="save">
        <article class="st-card">
          <div class="st-card-head">
            <div class="st-card-heading">
              <strong>AI 视频</strong>
              <span>异步任务适配协议；填写地址本身不能保证模型兼容。</span>
            </div>
          </div>
          <div class="st-card-body">
            <div class="st-grid-2">
              <label class="st-field">
                <span class="st-label">供应商标识</span>
                <input
                  v-model.trim="form.videoProvider"
                  class="st-input"
                  required
                  pattern="[A-Za-z0-9._-]{1,80}"
                  maxlength="80"
                  placeholder="compatible"
                />
                <span class="st-hint">字母、数字与 . _ - ，用于标识适配器。</span>
              </label>

              <label class="st-field">
                <span class="st-label">模型</span>
                <input v-model.trim="form.videoModel" class="st-input" maxlength="128" placeholder="模型名称" />
              </label>

              <label class="st-field st-field--wide">
                <span class="st-label">服务地址</span>
                <input
                  v-model.trim="form.videoBaseUrl"
                  type="url"
                  class="st-input"
                  maxlength="512"
                  placeholder="https://api.example.com/v1"
                />
              </label>

              <label class="st-field">
                <span class="st-label">
                  API 密钥
                  <span class="st-badge" :class="state.videoKeyConfigured ? 'st-badge--ok' : ''">
                    {{ state.videoKeyConfigured ? '已配置' : '未配置' }}
                  </span>
                </span>
                <input
                  v-model="form.videoApiKey"
                  type="password"
                  class="st-input"
                  autocomplete="new-password"
                  maxlength="512"
                  :disabled="!state.encryptionAvailable"
                  placeholder="留空保留原密钥"
                />
              </label>

              <label class="st-field">
                <span class="st-label">价格上界（美元 / 秒）</span>
                <input
                  v-model.number="form.videoUsdPerSecond"
                  type="number"
                  class="st-input"
                  required
                  min="0.00000001"
                  step="0.00000001"
                />
                <span class="st-hint">用于预算记账估值，不代表真实账单。</span>
              </label>

              <label class="st-field st-field--wide">
                <span class="st-label">支持时长（秒）</span>
                <input
                  v-model="durations"
                  class="st-input"
                  required
                  placeholder="5, 10"
                  aria-describedby="durations-hint"
                />
                <span id="durations-hint" class="st-hint">1 到 60 秒的整数，逗号分隔，最多 12 个。</span>
              </label>
            </div>
          </div>
        </article>

        <article class="st-card">
          <div class="st-card-head">
            <div class="st-card-heading">
              <strong>配音与转写</strong>
              <span>配音、转写和视频体检共用同一个 DashScope 密钥。</span>
            </div>
          </div>
          <div class="st-card-body">
            <div class="st-grid-2">
              <label class="st-field">
                <span class="st-label">配音模型</span>
                <input v-model.trim="form.voiceModel" class="st-input" required maxlength="128" />
              </label>

              <label class="st-field">
                <span class="st-label">音色</span>
                <input v-model.trim="form.voiceName" class="st-input" required maxlength="128" />
              </label>

              <label class="st-field">
                <span class="st-label">价格上界（美元 / 百万字）</span>
                <input
                  v-model.number="form.voiceUsdPerMillionCharacters"
                  type="number"
                  class="st-input"
                  required
                  min="0.00000001"
                  step="0.00000001"
                />
              </label>

              <label class="st-field">
                <span class="st-label">
                  DashScope 密钥
                  <span class="st-badge" :class="state.dashScopeKeyConfigured ? 'st-badge--ok' : ''">
                    {{ state.dashScopeKeyConfigured ? '已配置' : '未配置' }}
                  </span>
                </span>
                <input
                  v-model="form.dashScopeApiKey"
                  type="password"
                  class="st-input"
                  autocomplete="new-password"
                  maxlength="512"
                  :disabled="!state.encryptionAvailable"
                  placeholder="留空保留原密钥"
                />
              </label>
            </div>
          </div>
        </article>

        <div class="st-form-foot">
          <p class="st-note">
            价格是预算记账估值，真实费用以供应商账单为准。密钥使用项目现有加密方式保存。
          </p>
          <div class="st-form-foot-actions">
            <button type="submit" class="st-btn st-btn--primary" :disabled="busy">
              <KeyRound :size="14" :stroke-width="1.8" aria-hidden="true" />
              {{ busy ? '保存中…' : '保存（重启后生效）' }}
            </button>
          </div>
        </div>
      </form>
    </div>
  </section>
</template>
