import { onBeforeUnmount, onMounted, ref } from 'vue'
import { listCreatorProjects } from '@/features/creator/api/creator'
import type { CreatorProject, CreatorProjectName } from '@/features/creator/types/creator'

export function useRecentProjects(enabled: boolean) {
  const projects = ref<CreatorProject[]>([])
  const loading = ref(enabled)
  const failed = ref(false)
  let requestVersion = 0
  let reading = false
  let disposed = false
  let timer: number | undefined

  function refreshWhenVisible() {
    window.clearTimeout(timer)
    if (!document.hidden) void refresh()
  }

  function scheduleRefresh() {
    window.clearTimeout(timer)
    if (document.hidden || disposed) return
    const delay = projects.value.some((project) => project.running) ? 5000 : 15000
    timer = window.setTimeout(() => void refresh(), delay)
  }

  async function refresh(force = false) {
    if (!enabled || disposed || (reading && !force)) return
    const version = ++requestVersion
    reading = true
    try {
      const page = await listCreatorProjects({ size: 8 })
      if (version !== requestVersion) return
      projects.value = page.items
      failed.value = false
    } catch {
      if (version === requestVersion) failed.value = true
    } finally {
      if (version === requestVersion) {
        reading = false
        loading.value = false
        scheduleRefresh()
      }
    }
  }

  function applyName(renamed: CreatorProjectName) {
    projects.value = projects.value.map((project) => project.taskId === renamed.taskId
      ? { ...project, taskName: renamed.taskName }
      : project)
  }

  onMounted(() => {
    if (!enabled) return
    window.addEventListener('focus', refreshWhenVisible)
    document.addEventListener('visibilitychange', refreshWhenVisible)
    void refresh()
  })
  onBeforeUnmount(() => {
    disposed = true
    ++requestVersion
    window.clearTimeout(timer)
    window.removeEventListener('focus', refreshWhenVisible)
    document.removeEventListener('visibilitychange', refreshWhenVisible)
  })

  return { projects, loading, failed, refresh, applyName }
}
