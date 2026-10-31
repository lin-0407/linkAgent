import { createApp, h, nextTick, onMounted, ref } from 'vue'
import SettingsDrawer from '@/components/SettingsDrawer.vue'
import '@/styles/theme.css'
import '@/styles/settings.css'

/** 仅用于视觉验收：带 ?pane=xxx 打开后自动切到对应设置页。 */
const Preview = {
  setup() {
    const open = ref(true)
    const params = new URLSearchParams(location.search)
    const developerMode = ref(params.get('mode') !== 'normal')
    const paneLabel = params.get('pane') ?? ''

    onMounted(async () => {
      await nextTick()
      window.setTimeout(() => {
        const items = Array.from(document.querySelectorAll<HTMLButtonElement>('.st-nav-item'))
        items.find((item) => item.textContent?.includes(paneLabel))?.click()
      }, 200)
    })

    return () =>
      h(SettingsDrawer, {
        open: open.value,
        developerMode: developerMode.value,
        'onUpdate:open': (value: boolean) => (open.value = value),
        'onUpdate:developerMode': (value: boolean) => (developerMode.value = value),
      })
  },
}

createApp(Preview).mount('#app')
