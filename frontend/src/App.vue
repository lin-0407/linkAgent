<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, ref, watch } from 'vue'
import {
  Activity,
  BrainCircuit,
  Clapperboard,
  Ellipsis,
  FolderOpen,
  HelpCircle,
  Library,
  Menu,
  MessageCircle,
  MonitorPlay,
  SlidersHorizontal,
  X,
} from '@lucide/vue'
import { useRoute } from 'vue-router'
import { storeToRefs } from 'pinia'
import AgentFloatingWindow from '@/features/assistant/components/AgentFloatingWindow.vue'
import CreatorProfilePopover from '@/features/creator/components/CreatorProfilePopover.vue'
import SystemStatusBar from '@/app/components/SystemStatusBar.vue'
import { useModalDialog } from '@/shared/composables/useModalDialog'
import { useAppStore } from '@/app/stores/appStore'

// 设置抽屉及其 5 个配置分区体积不小，且只有用户主动点开才需要。
// 首次打开挂载后保持常驻，避免每次开关都重新拉一遍设置与前端的折叠状态。
const SettingsDrawer = defineAsyncComponent(() => import('@/features/settings/components/SettingsDrawer.vue'))

const appStore = useAppStore()
const { settingsOpen, assistantOpen, developerMode, guideOpen } = storeToRefs(appStore)
const route = useRoute()
// 桌面顶栏和手机菜单共用入口，避免两端的功能导航逐渐不一致。
const primaryNavigation = [
  { path: '/creator', label: '创作台', icon: Clapperboard },
  { path: '/projects', label: '项目列表', icon: FolderOpen },
  { path: '/knowledge', label: '参考案例', icon: Library },
  { path: '/video-analysis', label: '视频分析', icon: MonitorPlay },
]
const utilityNavigation = [
  { path: '/memory', label: '记忆管理', icon: BrainCircuit },
  { path: '/usage-logs', label: '使用日志', icon: Activity },
]
const navigationGroups = [
  { label: '创作空间', items: primaryNavigation },
  { label: '工作台管理', items: utilityNavigation },
]
const routeLabel = computed(
  () =>
    navigationGroups.flatMap((group) => group.items).find((item) => item.path === route.path)
      ?.label ?? '页面未找到',
)
const mobileNavigationOpen = ref(false)
const utilityMenu = ref<HTMLDetailsElement | null>(null)

function closeUtilities() {
  if (utilityMenu.value) utilityMenu.value.open = false
}

function handleUtilitiesFocus(event: FocusEvent) {
  if (!utilityMenu.value?.contains(event.relatedTarget as Node | null)) closeUtilities()
}

function dismissUtilities() {
  closeUtilities()
  utilityMenu.value?.querySelector('summary')?.focus()
}
/** 设置抽屉首次打开后常驻：既省首屏体积，又不让每次开关抽屉都重拉配置。 */
const settingsDrawerMounted = ref(false)
watch(settingsOpen, (open) => {
  if (open) settingsDrawerMounted.value = true
})

function closeGuide() {
  guideOpen.value = false
}
function openGuide() {
  dismissUtilities()
  guideOpen.value = true
}
function closeMobileNavigation() {
  mobileNavigationOpen.value = false
}
async function openGuideFromNavigation() {
  closeMobileNavigation()
  // 先释放导航弹层的焦点，再打开指南，避免回焦到即将移除的菜单按钮。
  await nextTick()
  guideOpen.value = true
}
const { dialogRef: guideDialogRef, handleDialogKeydown: handleGuideKeydown } = useModalDialog(
  guideOpen,
  closeGuide,
)
const { dialogRef: mobileNavigationDialogRef, handleDialogKeydown: handleMobileNavigationKeydown } =
  useModalDialog(mobileNavigationOpen, closeMobileNavigation)
watch(() => route.path, () => {
  closeMobileNavigation()
  closeUtilities()
})
</script>

<template>
  <div
    class="surface-root workbench-app"
    :class="{
      'surface-root-creator': route.path === '/creator',
      'workbench-with-assistant': assistantOpen,
    }"
  >
    <a class="workbench-skip-link" href="#workspace-content">跳到页面内容</a>
    <header class="workbench-topbar">
      <RouterLink to="/creator" class="workbench-brand" aria-label="LinkAgent 创作台">
        <span class="workbench-brand-mark" aria-hidden="true"
          ><svg viewBox="0 0 32 32" fill="none">
            <path d="M7 5h18v22H7z" stroke="currentColor" stroke-width="1.8" />
            <path
              d="M3 10v17a4 4 0 0 0 4 4h13M13 11l8 5-8 5V11Z"
              stroke="currentColor"
              stroke-width="1.8"
              stroke-linejoin="round"
            /></svg
        ></span>
        <strong>LinkAgent</strong>
      </RouterLink>
      <nav class="workbench-navigation" aria-label="创作空间">
        <RouterLink v-for="item in primaryNavigation" :key="item.path" :to="item.path">
          {{ item.label }}
        </RouterLink>
      </nav>
      <button
        type="button"
        class="workbench-mobile-toggle"
        aria-label="打开页面导航"
        :aria-expanded="mobileNavigationOpen"
        aria-controls="surface-mobile-navigation-menu"
        @click="mobileNavigationOpen = true"
      >
        <Menu :size="19" :stroke-width="1.8" aria-hidden="true" /><span>{{ routeLabel }}</span>
      </button>
      <div class="workbench-topbar-actions" aria-label="辅助入口">
        <button
          id="workbench-assistant-toggle"
          type="button"
          class="workbench-assistant-button"
          :class="{ active: assistantOpen }"
          :aria-label="assistantOpen ? '收起创作助手' : '打开创作助手'"
          :aria-expanded="assistantOpen"
          aria-controls="workbench-assistant-panel"
          @click="assistantOpen = !assistantOpen"
        >
          <MessageCircle :size="19" :stroke-width="1.8" aria-hidden="true" /><span>创作助手</span>
        </button>
        <details
          ref="utilityMenu"
          class="workbench-utilities"
          @focusout="handleUtilitiesFocus"
          @keydown.esc.stop.prevent="dismissUtilities"
        >
          <summary class="workbench-settings-button" aria-label="更多工作台工具" title="更多工作台工具">
            <Ellipsis :size="20" aria-hidden="true" />
          </summary>
          <div class="workbench-utility-list">
            <RouterLink
              v-for="item in utilityNavigation"
              :key="item.path"
              :to="item.path"
              @click="closeUtilities"
            >
              <component :is="item.icon" :size="16" aria-hidden="true" />{{ item.label }}
            </RouterLink>
            <button type="button" @click="openGuide">
              <HelpCircle :size="16" aria-hidden="true" />使用指南
            </button>
          </div>
        </details>
        <button
          type="button"
          class="workbench-settings-button"
          :class="{ active: settingsOpen }"
          aria-label="打开设置"
          @click="settingsOpen = true"
        >
          <SlidersHorizontal :size="19" :stroke-width="1.8" aria-hidden="true" />
        </button>
        <CreatorProfilePopover />
      </div>
    </header>

    <div id="workspace-content" class="workbench-content" tabindex="-1">
      <RouterView v-slot="{ Component }"
        ><component :is="Component" :developer-mode="developerMode"
      /></RouterView>
    </div>

    <Teleport to="body">
      <Transition name="surface-mobile-menu">
        <div
          v-if="mobileNavigationOpen"
          class="surface-mobile-navigation-backdrop"
          role="presentation"
          @click.self="closeMobileNavigation"
        >
          <nav
            id="surface-mobile-navigation-menu"
            ref="mobileNavigationDialogRef"
            class="surface-mobile-navigation-menu workbench-mobile-menu"
            role="dialog"
            aria-modal="true"
            aria-label="页面导航"
            tabindex="-1"
            @keydown="handleMobileNavigationKeydown"
          >
            <header>
              <strong>我的创作工作台</strong>
              <button
                type="button"
                aria-label="关闭页面导航"
                data-dialog-initial-focus
                @click="closeMobileNavigation"
              >
                <X :size="19" :stroke-width="1.8" aria-hidden="true" />
              </button>
            </header>
            <div
              v-for="group in navigationGroups"
              :key="group.label"
              class="workbench-mobile-group"
            >
              <RouterLink
                v-for="item in group.items"
                :key="item.path"
                :to="item.path"
                @click="closeMobileNavigation"
              >
                <component :is="item.icon" :size="18" :stroke-width="1.7" aria-hidden="true" />{{
                  item.label
                }}
              </RouterLink>
            </div>
            <button type="button" class="workbench-mobile-help" @click="openGuideFromNavigation">
              <HelpCircle :size="18" :stroke-width="1.7" aria-hidden="true" />
              使用指南
            </button>
          </nav>
        </div>
      </Transition>
    </Teleport>

    <Teleport to="body">
      <Transition name="surface-guide">
        <div
          v-if="guideOpen"
          class="surface-guide-backdrop"
          role="presentation"
          @click.self="closeGuide"
        >
          <section
            ref="guideDialogRef"
            class="surface-guide-panel"
            role="dialog"
            aria-modal="true"
            aria-labelledby="surface-guide-title"
            tabindex="-1"
            @keydown="handleGuideKeydown"
          >
            <header class="surface-guide-head">
              <div>
                <h2 id="surface-guide-title">从创意到复盘的工作流</h2>
              </div>
              <button
                type="button"
                class="surface-guide-close"
                aria-label="关闭使用指南"
                data-dialog-initial-focus
                @click="closeGuide"
              >
                <X :size="19" :stroke-width="1.8" aria-hidden="true" />
              </button>
            </header>
            <ol class="surface-guide-steps">
              <li>
                <b>1</b>
                <div>
                  <strong>从想法制作视频</strong>
                  <p>写下想法，按需附上素材，设置时长和累计预算后开始制作。</p>
                </div>
              </li>
              <li>
                <b>2</b>
                <div>
                  <strong>看片并提出修改</strong>
                  <p>在放映台切换和下载各版初稿。写下要改的地方，再制作一版。</p>
                </div>
              </li>
              <li>
                <b>3</b>
                <div>
                  <strong>按需打开策划工具</strong>
                  <p>可以补充资料、讨论选题、生成发布方案，再确认制作蓝图。</p>
                </div>
              </li>
              <li>
                <b>4</b>
                <div>
                  <strong>上传成片并完成试映</strong>
                  <p>
                    准备好要发布的文件后，上传成片并完成试映。已有成片可以直接从试映开始。
                  </p>
                </div>
              </li>
              <li>
                <b>5</b>
                <div>
                  <strong>实际发布并绑定 BV</strong>
                  <p>在 B 站实际发布视频后，进入观众反馈并绑定 BV。</p>
                </div>
              </li>
              <li>
                <b>6</b>
                <div>
                  <strong>收集反馈，完成复盘</strong>
                  <p>同步评论和弹幕，查看观众反馈并生成总体复盘，把有效偏好留给下一次创作。</p>
                </div>
              </li>
            </ol>
          </section>
        </div>
      </Transition>
    </Teleport>
    <AgentFloatingWindow
      :developer-mode="developerMode"
      :background-inert="settingsOpen || guideOpen || mobileNavigationOpen"
    />
    <SystemStatusBar v-if="route.path !== '/usage-logs'" />
    <SettingsDrawer
      v-if="settingsDrawerMounted"
      v-model:open="settingsOpen"
      v-model:developer-mode="developerMode"
    />
  </div>
</template>
