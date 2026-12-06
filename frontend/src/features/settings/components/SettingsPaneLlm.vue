<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { CircleCheck, CircleX, Eye, EyeOff, KeyRound, Plus, RefreshCw } from '@lucide/vue'
import { errorText } from '@/shared/utils/error'
import { useAssistantBusinessRefresh } from '@/shared/composables/useAssistantBusinessRefresh'
import {
  deleteLlmConfig,
  activateTextLlmConfig,
  getCurrentTextModel,
  listLlmConfigs,
  saveLlmConfig,
  testLlmConnectivity,
  useEnvironmentTextModel,
} from '@/features/settings/api/settings'
import type {
  UserLlmConfigRecord,
  CurrentTextModel,
  UserLlmConfigSavePayload,
  UserLlmConfigTestResult,
} from '@/features/settings/types/settings'

const llmConfigs = ref<UserLlmConfigRecord[]>([])
const llmConfigLoading = ref(false)
const llmConfigError = ref('')
const llmConfigSaving = ref('')
const llmConfigTesting = ref('')
const llmConfigActivating = ref('')
const llmConfigNotice = ref('')
const currentTextModel = ref<CurrentTextModel | null>(null)
const testedConfigId = ref('')

const editingLlmConfig = ref<{
  configId: string
  provider: string
  llmBaseUrl: string
  llmApiKey: string
  llmModelName: string
  embeddingBaseUrl: string
  embeddingApiKey: string
  embeddingModelName: string
} | null>(null)

const showLlmKey = ref(false)
const showEmbeddingKey = ref(false)
const llmTestResult = ref<UserLlmConfigTestResult | null>(null)

const PROVIDER_LABELS: Record<string, string> = {
  DEEPSEEK: 'DeepSeek',
  OPENAI: 'OpenAI',
  SILICONFLOW: 'SiliconFlow',
  CUSTOM: '自定义',
}

function busy() {
  return Boolean(
    llmConfigLoading.value ||
      llmConfigSaving.value ||
      llmConfigTesting.value ||
      llmConfigActivating.value,
  )
}

useAssistantBusinessRefresh(['models.'], () => {
  if (!editingLlmConfig.value && !busy()) return loadLlmConfigs()
})

onMounted(() => {
  void loadLlmConfigs()
})

watch(editingLlmConfig, (value) => {
  if (value) {
    showLlmKey.value = false
    showEmbeddingKey.value = false
    llmTestResult.value = null
  }
})

async function loadLlmConfigs() {
  llmConfigLoading.value = true
  llmConfigError.value = ''
  try {
    const [configs, current] = await Promise.all([listLlmConfigs(), getCurrentTextModel()])
    llmConfigs.value = configs
    currentTextModel.value = current
    return true
  } catch (e) {
    llmConfigError.value = errorText(e, '操作失败，请稍后重试')
    return false
  } finally {
    llmConfigLoading.value = false
  }
}

function startEditConfig(config: UserLlmConfigRecord) {
  if (busy()) return
  llmConfigNotice.value = ''
  editingLlmConfig.value = {
    configId: config.configId,
    provider: config.provider,
    llmBaseUrl: config.llmBaseUrl ?? '',
    llmApiKey: '',
    llmModelName: config.llmModelName ?? '',
    embeddingBaseUrl: config.embeddingBaseUrl ?? '',
    embeddingApiKey: '',
    embeddingModelName: config.embeddingModelName ?? '',
  }
}

function startNewConfig() {
  if (busy()) return
  llmConfigNotice.value = ''
  editingLlmConfig.value = {
    configId: '',
    provider: 'DEEPSEEK',
    llmBaseUrl: '',
    llmApiKey: '',
    llmModelName: '',
    embeddingBaseUrl: '',
    embeddingApiKey: '',
    embeddingModelName: '',
  }
}

function cancelEditConfig() {
  editingLlmConfig.value = null
}

async function saveLlmConfigForm() {
  const form = editingLlmConfig.value
  if (!form || !form.provider || busy()) return
  llmConfigSaving.value = form.provider
  llmConfigError.value = ''
  llmConfigNotice.value = ''
  try {
    const payload: UserLlmConfigSavePayload = {
      provider: form.provider,
      llmBaseUrl: form.llmBaseUrl.trim() || undefined,
      llmApiKey: form.llmApiKey.trim() || undefined,
      llmModelName: form.llmModelName.trim() || undefined,
      embeddingBaseUrl: form.embeddingBaseUrl.trim() || undefined,
      embeddingApiKey: form.embeddingApiKey.trim() || undefined,
      embeddingModelName: form.embeddingModelName.trim() || undefined,
    }
    const saved = await saveLlmConfig(payload)
    llmConfigs.value = [...llmConfigs.value.filter((config) => config.configId !== saved.configId), saved]
    if (saved.activeForText) currentTextModel.value = null
    cancelEditConfig()
    await loadLlmConfigs()
    llmConfigNotice.value = saved.activeForText
      ? '已保存当前文本模型的参数，后续调用使用更新后的配置。'
      : '配置已保存。点击“设为当前文本模型”后切换后续文本调用。'
  } catch (e) {
    llmConfigError.value = errorText(e, '操作失败，请稍后重试')
  } finally {
    llmConfigSaving.value = ''
  }
}

async function removeLlmConfig(config: UserLlmConfigRecord) {
  if (busy()) return
  const { configId, provider } = config
  const fallback = config.activeForText ? '删除后，后续文本调用将使用环境配置。' : ''
  if (!confirm(`确定要删除「${PROVIDER_LABELS[provider] ?? provider}」的 API 配置吗？${fallback}`)) return
  llmConfigSaving.value = provider
  llmConfigError.value = ''
  llmConfigNotice.value = ''
  try {
    await deleteLlmConfig(configId)
    llmConfigs.value = llmConfigs.value.filter((item) => item.configId !== configId)
    if (config.activeForText) currentTextModel.value = null
    await loadLlmConfigs()
    llmConfigNotice.value = config.activeForText ? '已删除配置，当前文本模型已恢复为环境配置。' : '配置已删除。'
  } catch (e) {
    llmConfigError.value = errorText(e, '操作失败，请稍后重试')
  } finally {
    llmConfigSaving.value = ''
  }
}

async function activateConfig(config: UserLlmConfigRecord) {
  if (busy() || editingLlmConfig.value || config.activeForText || !config.llmApiKeyMasked) return
  llmConfigActivating.value = config.configId
  llmConfigError.value = ''
  llmConfigNotice.value = ''
  try {
    const active = await activateTextLlmConfig(config.configId)
    llmConfigs.value = llmConfigs.value.map((item) =>
      item.configId === active.configId ? active : { ...item, activeForText: false },
    )
    currentTextModel.value = null
    if (await loadLlmConfigs()) llmConfigNotice.value = '当前文本模型已切换，后续文本调用使用所选配置。'
  } catch (e) {
    llmConfigError.value = errorText(e, '切换文本模型失败')
  } finally {
    llmConfigActivating.value = ''
  }
}

async function selectEnvironmentModel() {
  if (busy() || editingLlmConfig.value || currentTextModel.value?.source !== 'SAVED_CONFIG') return
  llmConfigActivating.value = 'environment'
  llmConfigError.value = ''
  llmConfigNotice.value = ''
  try {
    await useEnvironmentTextModel()
    llmConfigs.value = llmConfigs.value.map((item) => ({ ...item, activeForText: false }))
    currentTextModel.value = null
    if (await loadLlmConfigs()) llmConfigNotice.value = '当前文本模型已恢复为环境配置，已保存配置均保留。'
  } catch (e) {
    llmConfigError.value = errorText(e, '恢复环境配置失败')
  } finally {
    llmConfigActivating.value = ''
  }
}

async function testConfigConnectivity(configId: string) {
  if (busy()) return
  llmConfigTesting.value = configId
  llmConfigError.value = ''
  llmTestResult.value = null
  testedConfigId.value = configId
  try {
    llmTestResult.value = await testLlmConnectivity(configId)
  } catch (e) {
    llmConfigError.value = errorText(e, '操作失败，请稍后重试')
  } finally {
    llmConfigTesting.value = ''
  }
}
</script>

<template>
  <section class="st-pane">
    <header class="st-pane-head">
      <div class="st-pane-heading">
        <h3>API 配置</h3>
        <p class="st-pane-desc">
          按供应商保存文本模型与 Embedding 的地址、密钥和模型名。保存不会自动切换当前文本模型，切换要点“设为当前文本模型”。
        </p>
      </div>
      <div class="st-pane-actions">
        <button type="button" class="st-btn" :disabled="busy()" @click="loadLlmConfigs">
          <RefreshCw :size="14" :stroke-width="1.8" aria-hidden="true" />
          {{ llmConfigLoading ? '加载中…' : '刷新' }}
        </button>
        <button
          type="button"
          class="st-btn st-btn--primary"
          :disabled="busy() || !!editingLlmConfig"
          @click="startNewConfig"
        >
          <Plus :size="14" :stroke-width="2" aria-hidden="true" />
          新增配置
        </button>
      </div>
    </header>

    <div class="st-pane-body">
      <div v-if="llmConfigError" class="st-alert st-alert--error">
        <strong>操作失败</strong>
        <span>{{ llmConfigError }}</span>
      </div>
      <div v-if="llmConfigNotice" class="st-alert st-alert--success" role="status">
        <strong>已完成</strong>
        <span>{{ llmConfigNotice }}</span>
      </div>

      <article class="st-card">
        <div class="st-card-head">
          <div class="st-card-heading">
            <strong>当前文本模型</strong>
            <span>所有文本类调用实际使用的模型与端点，不包含密钥。</span>
          </div>
          <div class="st-card-actions">
            <button
              v-if="currentTextModel?.source === 'SAVED_CONFIG'"
              type="button"
              class="st-btn st-btn--sm"
              :disabled="busy() || !!editingLlmConfig"
              @click="selectEnvironmentModel"
            >
              使用环境配置
            </button>
          </div>
        </div>
        <div class="st-card-body">
          <template v-if="currentTextModel">
            <div class="st-chip-row">
              <span class="st-badge st-badge--on">
                {{ currentTextModel.source === 'ENVIRONMENT'
                  ? '环境配置'
                  : PROVIDER_LABELS[currentTextModel.provider ?? ''] ?? currentTextModel.provider ?? '已保存配置' }}
              </span>
              <span class="st-code">{{ currentTextModel.modelName }}</span>
            </div>
            <p class="st-note st-mt-2 st-wrap">{{ currentTextModel.baseUrl }}</p>
          </template>
          <p v-else class="st-note">
            {{ llmConfigLoading ? '正在读取当前文本模型…' : '当前文本模型信息未加载，请刷新。' }}
          </p>
        </div>
      </article>

      <form v-if="editingLlmConfig" class="st-card" @submit.prevent="saveLlmConfigForm">
        <div class="st-card-head">
          <div class="st-card-heading">
            <strong>{{ editingLlmConfig.configId ? '编辑配置' : '新增配置' }}</strong>
            <span>密钥留空表示不修改已保存的密钥。Embedding 留空时复用 LLM 的地址与密钥。</span>
          </div>
        </div>
        <div class="st-card-body">
          <div class="st-grid-2">
            <label class="st-field">
              <span class="st-label">供应商</span>
              <select
                v-if="!editingLlmConfig.configId"
                v-model="editingLlmConfig.provider"
                class="st-select"
              >
                <option value="DEEPSEEK">DeepSeek</option>
                <option value="OPENAI">OpenAI</option>
                <option value="SILICONFLOW">SiliconFlow</option>
                <option value="CUSTOM">自定义</option>
              </select>
              <input
                v-else
                class="st-input"
                :value="PROVIDER_LABELS[editingLlmConfig.provider] ?? editingLlmConfig.provider"
                disabled
              />
            </label>

            <label class="st-field">
              <span class="st-label">LLM 模型名称</span>
              <input
                v-model="editingLlmConfig.llmModelName"
                class="st-input"
                placeholder="如 deepseek-chat"
              />
            </label>

            <label class="st-field st-field--wide">
              <span class="st-label">LLM Base URL</span>
              <input
                v-model="editingLlmConfig.llmBaseUrl"
                class="st-input"
                placeholder="如 https://api.deepseek.com"
              />
            </label>

            <label class="st-field st-field--wide">
              <span class="st-label">LLM API Key</span>
              <span class="st-inline-field">
                <input
                  v-model="editingLlmConfig.llmApiKey"
                  :type="showLlmKey ? 'text' : 'password'"
                  class="st-input"
                  autocomplete="new-password"
                  placeholder="留空不修改已有 Key"
                />
                <button
                  type="button"
                  class="st-btn st-btn--sm"
                  :aria-label="showLlmKey ? '隐藏密钥' : '显示密钥'"
                  @click="showLlmKey = !showLlmKey"
                >
                  <EyeOff v-if="showLlmKey" :size="14" :stroke-width="1.8" aria-hidden="true" />
                  <Eye v-else :size="14" :stroke-width="1.8" aria-hidden="true" />
                </button>
              </span>
            </label>

            <label class="st-field">
              <span class="st-label">Embedding 模型名称</span>
              <input
                v-model="editingLlmConfig.embeddingModelName"
                class="st-input"
                placeholder="如 text-embedding-3-small"
              />
            </label>

            <label class="st-field">
              <span class="st-label">Embedding Base URL</span>
              <input
                v-model="editingLlmConfig.embeddingBaseUrl"
                class="st-input"
                placeholder="留空复用 LLM URL"
              />
            </label>

            <label class="st-field st-field--wide">
              <span class="st-label">Embedding API Key</span>
              <span class="st-inline-field">
                <input
                  v-model="editingLlmConfig.embeddingApiKey"
                  :type="showEmbeddingKey ? 'text' : 'password'"
                  class="st-input"
                  autocomplete="new-password"
                  placeholder="留空不修改已有 Key"
                />
                <button
                  type="button"
                  class="st-btn st-btn--sm"
                  :aria-label="showEmbeddingKey ? '隐藏密钥' : '显示密钥'"
                  @click="showEmbeddingKey = !showEmbeddingKey"
                >
                  <EyeOff v-if="showEmbeddingKey" :size="14" :stroke-width="1.8" aria-hidden="true" />
                  <Eye v-else :size="14" :stroke-width="1.8" aria-hidden="true" />
                </button>
              </span>
            </label>
          </div>

          <div class="st-form-foot">
            <p class="st-note">Embedding 仍使用部署配置时，这里填写的 Embedding 参数只作记录。</p>
            <div class="st-form-foot-actions">
              <button type="button" class="st-btn" :disabled="busy()" @click="cancelEditConfig">取消</button>
              <button type="submit" class="st-btn st-btn--primary" :disabled="busy()">
                {{ llmConfigSaving === editingLlmConfig.provider ? '保存中…' : '保存' }}
              </button>
            </div>
          </div>
        </div>
      </form>

      <div v-if="llmConfigs.length === 0 && !llmConfigLoading && !editingLlmConfig" class="st-card">
        <div class="st-card-body">
          <div class="st-empty">
            <span class="st-empty-icon">
              <KeyRound :size="18" :stroke-width="1.7" aria-hidden="true" />
            </span>
            <strong>暂无已保存的 API 配置</strong>
            <p>点击右上角“新增配置”添加供应商，或“刷新”重新读取。</p>
          </div>
        </div>
      </div>

      <article v-for="cfg in llmConfigs" :key="cfg.configId" class="st-card">
        <div class="st-card-head">
          <div class="st-card-heading">
            <strong>{{ PROVIDER_LABELS[cfg.provider] ?? cfg.provider }}</strong>
            <span>{{ cfg.activeForText ? '当前文本模型，后续文本调用使用这份配置。' : '已保存，未启用。' }}</span>
          </div>
          <div class="st-card-actions">
            <span v-if="cfg.activeForText" class="st-badge st-badge--on">
              <CircleCheck :size="12" :stroke-width="2" aria-hidden="true" />
              当前文本模型
            </span>
            <button
              v-else
              type="button"
              class="st-btn st-btn--sm"
              :disabled="busy() || !!editingLlmConfig || !cfg.llmApiKeyMasked"
              :title="!cfg.llmApiKeyMasked ? '请先保存 LLM API Key；仅有 Embedding 配置不能设为文本模型' : undefined"
              @click="activateConfig(cfg)"
            >
              {{ llmConfigActivating === cfg.configId ? '切换中…' : '设为当前文本模型' }}
            </button>
            <button
              type="button"
              class="st-btn st-btn--sm"
              :disabled="busy() || !!editingLlmConfig"
              @click="testConfigConnectivity(cfg.configId)"
            >
              {{ llmConfigTesting === cfg.configId ? '测试中…' : '测试连接' }}
            </button>
            <button
              type="button"
              class="st-btn st-btn--sm"
              :disabled="busy() || !!editingLlmConfig"
              @click="startEditConfig(cfg)"
            >
              编辑
            </button>
            <button
              type="button"
              class="st-btn st-btn--sm st-btn--danger"
              :disabled="busy() || !!editingLlmConfig"
              @click="removeLlmConfig(cfg)"
            >
              删除
            </button>
          </div>
        </div>

        <div v-if="llmTestResult && testedConfigId === cfg.configId && llmConfigTesting !== cfg.configId" class="st-card-body">
          <div class="st-alert" :class="llmTestResult.success ? 'st-alert--success' : 'st-alert--error'">
            <strong v-if="llmTestResult.success">
              <CircleCheck :size="13" :stroke-width="2" aria-hidden="true" /> 连接成功
            </strong>
            <strong v-else><CircleX :size="13" :stroke-width="2" aria-hidden="true" /> 连接失败</strong>
            <span>
              {{ llmTestResult.success ? `耗时 ${llmTestResult.elapsedMs}ms` : llmTestResult.error }}
            </span>
          </div>
        </div>

        <div class="st-list">
          <div v-if="cfg.llmApiKeyMasked" class="st-row">
            <div class="st-row-main">
              <span class="st-row-name">LLM Key <span class="st-row-key">脱敏</span></span>
            </div>
            <span class="st-code">{{ cfg.llmApiKeyMasked }}</span>
          </div>
          <div v-if="cfg.llmBaseUrl" class="st-row">
            <div class="st-row-main">
              <span class="st-row-name">LLM URL</span>
            </div>
            <span class="st-note st-wrap">{{ cfg.llmBaseUrl }}</span>
          </div>
          <div v-if="cfg.llmModelName" class="st-row">
            <div class="st-row-main">
              <span class="st-row-name">LLM 模型</span>
            </div>
            <span class="st-code">{{ cfg.llmModelName }}</span>
          </div>
          <div v-if="cfg.embeddingApiKeyMasked" class="st-row">
            <div class="st-row-main">
              <span class="st-row-name">Embedding Key <span class="st-row-key">脱敏</span></span>
            </div>
            <span class="st-code">{{ cfg.embeddingApiKeyMasked }}</span>
          </div>
          <div v-if="cfg.embeddingBaseUrl" class="st-row">
            <div class="st-row-main">
              <span class="st-row-name">Embedding URL</span>
            </div>
            <span class="st-note st-wrap">{{ cfg.embeddingBaseUrl }}</span>
          </div>
          <div v-if="cfg.embeddingModelName" class="st-row">
            <div class="st-row-main">
              <span class="st-row-name">Embedding 模型</span>
            </div>
            <span class="st-code">{{ cfg.embeddingModelName }}</span>
          </div>
        </div>
      </article>
    </div>
  </section>
</template>
