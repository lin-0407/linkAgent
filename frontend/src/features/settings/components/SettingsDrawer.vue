<script setup lang="ts">
import { computed, nextTick, ref, watch, type Component } from 'vue'
import { errorText } from '@/shared/utils/error'
import {
  Activity,
  CircleDot,
  Cpu,
  Database,
  FileCode2,
  KeyRound,
  Settings2,
  SlidersHorizontal,
  Wallet,
  X,
} from '@lucide/vue'
import {
  checkSettingsConnectivity,
  getSettingsStatus,
  refreshBillingRate,
  updateRuntimeToggle,
  updateRuntimeValue,
} from '@/features/settings/api/settings'
import type { ConnectivityItem, SettingsStatus } from '@/features/settings/types/settings'
import SettingsPaneGeneral from '@/features/settings/components/SettingsPaneGeneral.vue'
import SettingsPaneProduction from '@/features/settings/components/SettingsPaneProduction.vue'
import SettingsPaneProviders from '@/features/settings/components/SettingsPaneProviders.vue'
import SettingsPaneRuntime from '@/features/settings/components/SettingsPaneRuntime.vue'
import SettingsPaneReadonly from '@/features/settings/components/SettingsPaneReadonly.vue'
import SettingsPaneConnectivity from '@/features/settings/components/SettingsPaneConnectivity.vue'
import SettingsPaneIndex from '@/features/settings/components/SettingsPaneIndex.vue'
import SettingsPaneLlm from '@/features/settings/components/SettingsPaneLlm.vue'
import SettingsPanePrompts from '@/features/settings/components/SettingsPanePrompts.vue'
import { useModalDialog } from '@/shared/composables/useModalDialog'
import { useAssistantBusinessRefresh } from '@/shared/composables/useAssistantBusinessRefresh'

const open = defineModel<boolean>('open', { default: false })
const developerMode = defineModel<boolean>('developerMode', { default: false })
useAssistantBusinessRefresh(['settings.', 'models.'], () => {
  if (open.value && !savingKey.value) return loadSettings()
})

const settings = ref<SettingsStatus | null>(null)
const loading = ref(false)
const loadError = ref('')
const savingKey = ref('')
const refreshingRate = ref(false)

const connectivityItems = ref<ConnectivityItem[]>([])
const connectivityLoading = ref(false)
const connectivityError = ref('')

const hasLoaded = ref(false)

type PaneKey =
  | 'general'
  | 'production'
  | 'providers'
  | 'runtime'
  | 'readonly'
  | 'connectivity'
  | 'index'
  | 'llm'
  | 'prompts'

interface PaneItem {
  key: PaneKey
  label: string
  icon: Component
  meta?: string
  /** 仅开发者模式可见；普通模式从这里隐藏。 */
  engineering?: boolean
}

const activePane = ref<PaneKey>('general')
const scrollRef = ref<HTMLElement | null>(null)

const dynamicToggles = computed(() => settings.value?.dynamicToggles ?? [])
const dynamicValues = computed(() => settings.value?.dynamicValues ?? [])
const dynamicNumbers = computed(() => settings.value?.dynamicNumbers ?? [])
const readonlySettings = computed(() => settings.value?.readonlySettings ?? [])
const productionToggles = computed(() => settings.value?.productionToggles ?? [])
const billing = computed(() => settings.value?.billing ?? null)

function enabledCount(toggles: { enabled: boolean }[]) {
  return `${toggles.filter((item) => item.enabled).length}/${toggles.length}`
}

const railGroups = computed<{ label: string; items: PaneItem[] }[]>(() => {
  const general: PaneItem[] = [
    { key: 'general', label: '通用', icon: Settings2 },
    {
      key: 'production',
      label: '制作与付费',
      icon: Wallet,
      meta: productionToggles.value.length ? enabledCount(productionToggles.value) : undefined,
    },
    { key: 'providers', label: '模型与密钥', icon: KeyRound },
  ]
  const engineering: PaneItem[] = [
    {
      key: 'runtime',
      label: '运行期开关',
      icon: SlidersHorizontal,
      meta: dynamicToggles.value.length ? enabledCount(dynamicToggles.value) : undefined,
      engineering: true,
    },
    {
      key: 'readonly',
      label: '只读状态',
      icon: CircleDot,
      meta: readonlySettings.value.length ? String(readonlySettings.value.length) : undefined,
      engineering: true,
    },
    { key: 'connectivity', label: '连通性检测', icon: Activity, engineering: true },
    { key: 'index', label: '知识库索引', icon: Database, engineering: true },
    { key: 'llm', label: 'API 配置', icon: Cpu, engineering: true },
    { key: 'prompts', label: '提示词模板', icon: FileCode2, engineering: true },
  ]
  return developerMode.value
    ? [
        { label: '常规', items: general },
        { label: '工程', items: engineering },
      ]
    : [{ label: '常规', items: general }]
})

// 关掉开发者模式时，如果正停在一个工程页，必须回到通用页，否则右侧会渲染出空面板。
watch(developerMode, () => {
  const current = railGroups.value
    .flatMap((group) => group.items)
    .find((item) => item.key === activePane.value)
  if (!current) activePane.value = 'general'
})

// 换页必须回到顶部：长页（索引 / 提示词）滚到底后切页，不重置会让新页直接停在半截。
watch(activePane, async () => {
  await nextTick()
  if (scrollRef.value) scrollRef.value.scrollTop = 0
})

// immediate：抽屉按需挂载（首次打开才加载组件），挂载瞬间 open 已经是 true，
// 不立即执行一次就会停在空面板。制作与付费能力对普通模式也可见，因此不再依赖开发者模式。
watch(
  open,
  (isOpen) => {
    if (isOpen && !hasLoaded.value) {
      void loadSettings()
    }
  },
  { immediate: true },
)

async function loadSettings() {
  loading.value = true
  loadError.value = ''
  try {
    settings.value = await getSettingsStatus()
    hasLoaded.value = true
  } catch (error) {
    loadError.value = errorText(error, '加载失败，请稍后重试')
  } finally {
    loading.value = false
  }
}

async function toggleSetting(key: string, enabled: boolean) {
  if (savingKey.value) {
    return
  }
  savingKey.value = key
  loadError.value = ''
  try {
    await updateRuntimeToggle(key, enabled)
    await loadSettings()
  } catch (error) {
    loadError.value = errorText(error, '加载失败，请稍后重试')
  } finally {
    savingKey.value = ''
  }
}

async function updateSettingValue(key: string, value: string) {
  if (savingKey.value) {
    return
  }
  savingKey.value = key
  loadError.value = ''
  try {
    await updateRuntimeValue(key, value)
    await loadSettings()
  } catch (error) {
    loadError.value = errorText(error, '加载失败，请稍后重试')
  } finally {
    savingKey.value = ''
  }
}

async function refreshRate() {
  if (refreshingRate.value) return
  refreshingRate.value = true
  loadError.value = ''
  try {
    const latest = await refreshBillingRate()
    if (settings.value) {
      settings.value = { ...settings.value, billing: latest }
    }
  } catch (error) {
    loadError.value = errorText(error, '汇率刷新失败，请稍后重试')
  } finally {
    refreshingRate.value = false
  }
}

async function runConnectivityCheck() {
  connectivityLoading.value = true
  connectivityError.value = ''
  try {
    const result = await checkSettingsConnectivity()
    connectivityItems.value = result.items
  } catch (error) {
    connectivityError.value = errorText(error, '操作失败，请稍后重试')
  } finally {
    connectivityLoading.value = false
  }
}

function closeDrawer() {
  open.value = false
}

const { dialogRef, handleDialogKeydown } = useModalDialog(open, closeDrawer)
</script>

<template>
  <Teleport to="body">
    <Transition name="st-fade">
      <div v-show="open" class="st-layer" role="presentation" @click.self="closeDrawer">
        <div
          ref="dialogRef"
          class="st-dialog"
          role="dialog"
          aria-modal="true"
          aria-labelledby="settings-title"
          tabindex="-1"
          data-dialog-initial-focus
          @keydown="handleDialogKeydown"
        >
          <header class="st-header">
            <div class="st-header-title">
              <h2 id="settings-title">设置</h2>
              <span>{{ developerMode ? '开发者视图' : '普通创作视图' }}</span>
            </div>
            <button type="button" class="st-close" aria-label="关闭设置面板" @click="closeDrawer">
              <X :size="17" :stroke-width="2" aria-hidden="true" />
            </button>
          </header>

          <div class="st-shell">
            <nav class="st-rail" aria-label="设置分类">
              <div v-for="group in railGroups" :key="group.label" class="st-rail-group">
                <span class="st-rail-label">{{ group.label }}</span>
                <button
                  v-for="item in group.items"
                  :key="item.key"
                  type="button"
                  class="st-nav-item"
                  :class="{ 'is-active': activePane === item.key }"
                  :aria-current="activePane === item.key ? 'page' : undefined"
                  @click="activePane = item.key"
                >
                  <span class="st-nav-icon">
                    <component :is="item.icon" :size="15" :stroke-width="1.8" aria-hidden="true" />
                  </span>
                  <span class="st-nav-text">{{ item.label }}</span>
                  <span v-if="item.meta" class="st-nav-meta">{{ item.meta }}</span>
                </button>
              </div>

              <div class="st-rail-foot">
                <div class="st-devcard">
                  <div class="st-devcard-row">
                    <strong>开发者模式</strong>
                    <button
                      type="button"
                      class="st-switch"
                      role="switch"
                      :aria-checked="developerMode"
                      :aria-label="developerMode ? '关闭开发者模式' : '开启开发者模式'"
                      @click="developerMode = !developerMode"
                    >
                      <i aria-hidden="true"></i>
                    </button>
                  </div>
                  <small>{{
                    developerMode ? '显示工程配置与调试信息' : '仅显示日常创作所需的设置'
                  }}</small>
                </div>
              </div>
            </nav>

            <main class="st-main">
              <div ref="scrollRef" class="st-scroll">
                <!-- 缓存已打开过的设置页：切页回来不该丢掉没保存的表单输入 -->
                <KeepAlive>
                  <SettingsPaneGeneral
                    v-if="activePane === 'general'"
                    key="general"
                    v-model:developer-mode="developerMode"
                  />

                  <SettingsPaneProduction
                    v-else-if="activePane === 'production'"
                    key="production"
                    :toggles="productionToggles"
                    :billing="billing"
                    :saving-key="savingKey"
                    :loading="loading"
                    :error="loadError"
                    :refreshing-rate="refreshingRate"
                    @toggle="toggleSetting"
                    @refresh-rate="refreshRate"
                    @load="loadSettings"
                  />

                  <SettingsPaneProviders
                    v-else-if="activePane === 'providers'"
                    key="providers"
                    @changed="loadSettings"
                  />

                  <SettingsPaneRuntime
                    v-else-if="activePane === 'runtime'"
                    key="runtime"
                    :toggles="dynamicToggles"
                    :values="dynamicValues"
                    :numbers="dynamicNumbers"
                    :saving-key="savingKey"
                    :loading="loading"
                    :error="loadError"
                    @toggle="toggleSetting"
                    @value-change="updateSettingValue"
                    @number-change="updateSettingValue"
                    @load="loadSettings"
                  />

                  <SettingsPaneReadonly
                    v-else-if="activePane === 'readonly'"
                    key="readonly"
                    :settings="readonlySettings"
                  />

                  <SettingsPaneConnectivity
                    v-else-if="activePane === 'connectivity'"
                    key="connectivity"
                    :items="connectivityItems"
                    :loading="connectivityLoading"
                    :error="connectivityError"
                    @check="runConnectivityCheck"
                  />

                  <SettingsPaneIndex v-else-if="activePane === 'index'" key="index" />

                  <SettingsPaneLlm v-else-if="activePane === 'llm'" key="llm" />

                  <SettingsPanePrompts v-else-if="activePane === 'prompts'" key="prompts" />
                </KeepAlive>
              </div>
            </main>
          </div>
        </div>
      </div>
    </Transition>
  </Teleport>
</template>
