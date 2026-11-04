import { defineStore } from 'pinia'
import { ref } from 'vue'

/**
 * 全局应用级状态：横跨所有页面和浮窗的设置、开发者模式开关。
 * 替代原来散落在 App.vue 的 ref + localStorage 直写。
 */
export const useAppStore = defineStore(
  'app',
  () => {
    const settingsOpen = ref(false)
    const assistantOpen = ref(false)
    const developerMode = ref(false)
    // 创作片场自带顶栏，使用指南需要从新顶栏的下拉入口打开，故提升到全局状态。
    const guideOpen = ref(false)

    return { settingsOpen, assistantOpen, developerMode, guideOpen }
  },
  {
    persist: {
      key: 'link-agent-app',
      // 仅持久化 developerMode；settingsOpen 不需要跨会话保留
      pick: ['developerMode'],
    },
  },
)
