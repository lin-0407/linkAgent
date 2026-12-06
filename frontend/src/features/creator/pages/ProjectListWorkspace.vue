<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ArrowDown, ArrowRight, ArrowUp, ChevronLeft, ChevronRight, Clapperboard, Pencil, Plus, RotateCw, Search, Trash2, X } from '@lucide/vue'
import { useRoute, useRouter, type LocationQueryRaw } from 'vue-router'
import { listCreatorProjects } from '@/features/creator/api/creator'
import CreatorDeleteConfirmModal from '@/features/creator/components/CreatorDeleteConfirmModal.vue'
import CreatorProjectNameDialog from '@/features/creator/components/CreatorProjectNameDialog.vue'
import { projectLink, projectPhaseLabels as phaseLabels, projectState } from '@/features/creator/composables/creatorProjects'
import { formatDate, statusLabel } from '@/features/creator/composables/creatorWorkspaceUtils'
import { useCreatorTask } from '@/features/creator/composables/useCreatorTask'
import { useCreatorStore } from '@/features/creator/stores/creatorStore'
import type { CreatorProjectName, CreatorProjectPage, CreatorProjectPhase } from '@/features/creator/types/creator'
import NotificationToast from '@/shared/components/NotificationToast.vue'
import { useAssistantBusinessRefresh } from '@/shared/composables/useAssistantBusinessRefresh'
import { errorText } from '@/shared/utils/error'

const PAGE_SIZE = 16
const phaseFilters = (Object.keys(phaseLabels) as CreatorProjectPhase[])

const route = useRoute()
const router = useRouter()
const store = useCreatorStore()
const listError = ref('')
const deleteError = ref('')
const notice = ref('')
const renamingProject = ref<CreatorProjectName | null>(null)
const heading = ref<HTMLElement | null>(null)
const pageData = ref<CreatorProjectPage>({ items: [], total: 0, page: 1, size: PAGE_SIZE })
const loading = ref(true)
let listVersion = 0
let reading = false
let pollTimer: number
const {
  isDeletingTask,
  pendingDeleteTask,
  askDeleteTask,
  cancelDeleteTask,
  confirmDeleteTask,
  taskStatusOptions,
} = useCreatorTask(deleteError)

const urlSearch = computed(() => typeof route.query.q === 'string' ? route.query.q.slice(0, 128).trim() : '')
const searchText = ref(urlSearch.value)
const selectedPhase = computed(() => phaseFilters.find((phase) => route.query.phase === phase))
const legacyStatus = computed(() => {
  const status = route.query.status
  return typeof status === 'string' && status !== 'ALL' &&
    (status === 'ARCHIVED' || taskStatusOptions.some((option) => option.value === status)) ? status : undefined
})
const ascending = computed(() => route.query.sort === 'oldest')
const requestedPage = computed(() => {
  const page = typeof route.query.page === 'string' ? Number(route.query.page) : 1
  return Number.isInteger(page) && page > 0 ? Math.min(page, 2147483647) : 1
})
const hasFilters = computed(() => Boolean(urlSearch.value || selectedPhase.value || legacyStatus.value))
const pageCount = computed(() => Math.max(1, Math.ceil(pageData.value.total / pageData.value.size)))
const hasRunningWork = computed(() => pageData.value.items.some((project) => project.running))

async function refreshProjects(quiet = false) {
  if (route.name !== 'projects' || (quiet && (reading || pendingDeleteTask.value || renamingProject.value))) return
  const version = ++listVersion
  reading = true
  if (!quiet) {
    loading.value = true
    listError.value = ''
  }
  try {
    const page = await listCreatorProjects({
      query: urlSearch.value || undefined,
      phase: selectedPhase.value,
      status: legacyStatus.value,
      ascending: ascending.value,
      page: requestedPage.value,
      size: PAGE_SIZE,
    })
    if (version !== listVersion || route.name !== 'projects') return
    pageData.value = page
    listError.value = ''
    if (page.page !== requestedPage.value) {
      void router.replace({ query: { ...route.query, page: page.page === 1 ? undefined : String(page.page) } })
    }
  } catch (error) {
    if (version === listVersion && !quiet) listError.value = errorText(error, '暂时无法读取项目')
  } finally {
    if (version === listVersion) {
      reading = false
      loading.value = false
    }
  }
}

function updateFilters(patch: LocationQueryRaw = {}) {
  const query = searchText.value.trim()
  return router.replace({ query: { ...route.query, q: query || undefined, page: undefined, ...patch } })
}

function selectPhase(phase?: CreatorProjectPhase) {
  void updateFilters({ phase, status: undefined })
}

function clearFilters() {
  searchText.value = ''
  selectPhase()
}

async function changePage(page: number) {
  await updateFilters({ page: page === 1 ? undefined : String(page) })
  heading.value?.focus()
}

watch(urlSearch, (query) => { searchText.value = query })
watch(searchText, (query, _, onCleanup) => {
  if (query.trim() === urlSearch.value) return
  const timer = window.setTimeout(() => void updateFilters(), 240)
  onCleanup(() => window.clearTimeout(timer))
})
watch([urlSearch, selectedPhase, legacyStatus, ascending, requestedPage], () => void refreshProjects(), { immediate: true })

function refreshVisiblePage() {
  if (!document.hidden) void refreshProjects(true)
}

onMounted(() => {
  window.addEventListener('focus', refreshVisiblePage)
  document.addEventListener('visibilitychange', refreshVisiblePage)
  pollTimer = window.setInterval(() => {
    if (hasRunningWork.value) refreshVisiblePage()
  }, 12000)
})
onBeforeUnmount(() => {
  ++listVersion
  window.removeEventListener('focus', refreshVisiblePage)
  document.removeEventListener('visibilitychange', refreshVisiblePage)
  window.clearInterval(pollTimer)
})
useAssistantBusinessRefresh(
  ['tasks.', 'creative.', 'workflow.', 'blueprint.', 'media.', 'processing.', 'screening.', 'review.', 'feedback.', 'competitor.', 'bilibili.'],
  () => refreshProjects(true),
)

function createNewTask() {
  store.setSelectedTaskId(null)
  store.setActiveInteractiveTaskId(null)
  store.clearNewInteractiveTaskDraft()
  void router.push({ name: 'creator' })
}

async function removeProject() {
  if (!(await confirmDeleteTask())) return
  notice.value = '项目已删除。'
  await refreshProjects()
  await nextTick()
  if (document.activeElement === document.body) heading.value?.focus()
}

async function applyProjectName(renamed: CreatorProjectName) {
  pageData.value = {
    ...pageData.value,
    items: pageData.value.items.map((project) => project.taskId === renamed.taskId
      ? { ...project, taskName: renamed.taskName }
      : project),
  }
  notice.value = '项目名称已更新。'
  await refreshProjects()
  await nextTick()
  if (document.activeElement === document.body) heading.value?.focus()
}
</script>

<template>
  <section class="project-index" aria-labelledby="project-index-title">
    <NotificationToast type="success" :message="notice" @close="notice = ''" />

    <header class="project-index-header">
      <h1 id="project-index-title" ref="heading" tabindex="-1">项目列表</h1>
      <button type="button" class="project-index-create" @click="createNewTask">
        <Plus :size="18" aria-hidden="true" />新建视频
      </button>
    </header>

    <section class="project-index-content" :aria-busy="loading">
      <nav class="project-index-phases" aria-label="项目阶段">
        <button type="button" :aria-pressed="!selectedPhase && !legacyStatus" @click="selectPhase()">全部</button>
        <button
          v-for="phase in phaseFilters"
          :key="phase"
          type="button"
          :aria-pressed="selectedPhase === phase"
          @click="selectPhase(phase)"
        >{{ phaseLabels[phase] }}</button>
      </nav>

      <div class="project-index-toolbar">
        <div class="project-index-query">
          <form class="project-index-search" role="search" @submit.prevent="updateFilters()">
            <Search :size="17" aria-hidden="true" />
            <label class="sr-only" for="project-index-search">搜索项目</label>
            <input id="project-index-search" v-model="searchText" type="search" maxlength="128" placeholder="搜索项目或类型" />
          </form>
          <button v-if="legacyStatus" type="button" class="project-index-secondary" @click="selectPhase(selectedPhase)">
            {{ statusLabel(legacyStatus) }}<X :size="14" aria-hidden="true" />
          </button>
        </div>
        <div class="project-index-tools">
          <span v-if="!loading || pageData.items.length" class="project-index-total" role="status">{{ pageData.total }} 个项目</span>
          <button
            type="button"
            class="project-index-sort"
            :aria-label="ascending ? '按最早更新排序' : '按最近更新排序'"
            :title="ascending ? '按最早更新排序' : '按最近更新排序'"
            @click="updateFilters({ sort: ascending ? undefined : 'oldest' })"
          >
            <span>更新时间</span>
            <component :is="ascending ? ArrowUp : ArrowDown" :size="15" aria-hidden="true" />
          </button>
          <button
            type="button"
            class="project-index-icon"
            aria-label="刷新项目"
            title="刷新项目"
            :disabled="loading"
            @click="refreshProjects()"
          ><RotateCw :size="16" aria-hidden="true" /></button>
        </div>
      </div>

      <div v-if="listError" class="project-index-error" role="alert">
        <p>{{ listError }}</p>
        <button type="button" class="project-index-secondary" @click="refreshProjects()">重新读取</button>
      </div>

      <table v-if="pageData.items.length" class="project-index-table">
        <caption class="sr-only">视频创作项目</caption>
        <thead>
          <tr>
            <th scope="col">项目名称</th>
            <th scope="col">当前进度</th>
            <th scope="col" class="project-index-date" :aria-sort="ascending ? 'ascending' : 'descending'">最近更新</th>
            <th scope="col" class="project-index-actions"><span class="sr-only">操作</span></th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="project in pageData.items" :key="project.taskId">
            <td>
              <RouterLink class="project-index-link" :to="projectLink(project)">
                <span class="project-index-symbol" aria-hidden="true"><Clapperboard :size="17" :stroke-width="1.65" /></span>
                <span class="project-index-name">
                  <strong :title="project.taskName">{{ project.taskName }}</strong>
                  <small>
                    <span>{{ project.videoType || '未分类' }}</span>
                    <time class="project-index-small-date" :datetime="project.updatedAt">{{ formatDate(project.updatedAt).slice(5, 10) }}</time>
                  </small>
                </span>
              </RouterLink>
            </td>
            <td>
              <div class="project-index-progress">
                <span class="project-index-phase">{{ phaseLabels[project.phase] }}</span>
                <span class="project-index-activity" :data-tone="project.running ? 'active' : projectState(project)[2]">
                  <span v-if="project.draftVersion">V{{ project.draftVersion }} · </span>{{ projectState(project)[0] }}
                  <span v-if="project.progressPercent != null" class="project-index-percent">{{ project.progressPercent }}%</span>
                </span>
              </div>
            </td>
            <td class="project-index-date">
              <time :datetime="project.updatedAt">{{ formatDate(project.updatedAt) }}</time>
            </td>
            <td class="project-index-actions">
              <div>
                <RouterLink
                  :to="projectLink(project)"
                  :aria-label="`${projectState(project)[1]} ${project.taskName}`"
                  class="project-index-resume"
                >
                  <span>{{ projectState(project)[1] }}</span><ArrowRight :size="16" aria-hidden="true" />
                </RouterLink>
                <button
                  type="button"
                  class="project-index-icon project-index-rename"
                  :aria-label="`重命名项目 ${project.taskName}`"
                  title="重命名项目"
                  @click="renamingProject = project"
                ><Pencil :size="15" :stroke-width="1.7" aria-hidden="true" /></button>
                <button
                  type="button"
                  class="project-index-icon project-index-delete"
                  :aria-label="`删除项目 ${project.taskName}`"
                  title="删除项目"
                  @click="askDeleteTask(project)"
                ><Trash2 :size="16" :stroke-width="1.7" aria-hidden="true" /></button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>

      <div v-else-if="loading" class="project-index-empty" role="status">正在读取项目…</div>
      <div v-else-if="!listError" class="project-index-empty">
        <Search v-if="hasFilters" :size="26" :stroke-width="1.5" aria-hidden="true" />
        <Clapperboard v-else :size="26" :stroke-width="1.5" aria-hidden="true" />
        <h2>{{ hasFilters ? '没有匹配的项目' : '还没有视频项目' }}</h2>
        <p>{{ hasFilters ? '换一个关键词，或清除筛选条件。' : '新建视频后，可以在这里继续创作。' }}</p>
        <button v-if="hasFilters" type="button" class="project-index-secondary" @click="clearFilters">清除筛选</button>
      </div>

      <nav v-if="pageCount > 1" class="project-index-pagination" aria-label="项目分页">
        <span>第 {{ pageData.page }} / {{ pageCount }} 页</span>
        <div>
          <button
            type="button"
            class="project-index-secondary"
            :disabled="loading || pageData.page === 1"
            @click="changePage(pageData.page - 1)"
          ><ChevronLeft :size="15" aria-hidden="true" />上一页</button>
          <button
            type="button"
            class="project-index-secondary"
            :disabled="loading || pageData.page === pageCount"
            @click="changePage(pageData.page + 1)"
          >下一页<ChevronRight :size="15" aria-hidden="true" /></button>
        </div>
      </nav>
    </section>

    <CreatorDeleteConfirmModal
      :pending-task="pendingDeleteTask"
      :deleting="isDeletingTask"
      :error="deleteError"
      @cancel="cancelDeleteTask"
      @confirm="removeProject"
    />
    <CreatorProjectNameDialog
      :project="renamingProject"
      @close="renamingProject = null"
      @renamed="applyProjectName"
    />
  </section>
</template>

<style scoped>
.project-index {
  width: min(100%, 1350px);
  min-height: calc(100dvh - var(--surface-topbar-height) - 24px);
  margin-inline: auto;
  padding: clamp(22px, 4vw, 56px);
}

.project-index-header,
.project-index-toolbar,
.project-index-query,
.project-index-tools,
.project-index-pagination,
.project-index-pagination > div,
.project-index-actions > div {
  display: flex;
  align-items: center;
  gap: 10px;
}

.project-index-header,
.project-index-toolbar,
.project-index-pagination { justify-content: space-between; }
.project-index-header { margin-bottom: 23px; }
.project-index-header h1 {
  margin: 0;
  color: var(--ink);
  font-family: var(--font-display);
  font-size: clamp(26px, 3vw, 37px);
  font-weight: 670;
  letter-spacing: -0.025em;
}

.project-index-content {
  border: 1px solid var(--border);
  border-radius: var(--r-lg);
  background: var(--surface);
}

.project-index-phases {
  display: flex;
  flex-wrap: wrap;
  gap: 3px 7px;
  padding: 9px 15px 0;
  border-bottom: 1px solid var(--border);
}

.project-index-phases button {
  min-height: 40px;
  margin-bottom: -1px;
  padding: 5px 11px;
  border: 0;
  border-bottom: 2px solid transparent;
  background: transparent;
  color: var(--muted);
  font: inherit;
  font-size: 13px;
  white-space: nowrap;
  cursor: pointer;
}

.project-index-phases button[aria-pressed='true'] {
  border-color: var(--accent);
  color: var(--ink);
  font-weight: var(--fw-semibold);
}

.project-index-phases button:hover { color: var(--accent); }
.project-index-toolbar { padding: 13px 17px; }
.project-index-query { min-width: 0; }
.project-index-search {
  display: flex;
  width: clamp(135px, 30vw, 305px);
  min-width: 0;
  min-height: 39px;
  align-items: center;
  gap: 8px;
  padding: 0 10px;
  border: 1px solid var(--border-strong);
  border-radius: var(--r-xs);
  color: var(--muted);
}
.project-index-search svg { flex-shrink: 0; }
.project-index-search:focus-within { border-color: var(--accent); box-shadow: 0 0 0 2px var(--accent-ring); }
.project-index-search input {
  width: 100%;
  min-width: 0;
  min-height: 36px;
  padding: 0;
  border: 0;
  outline: 0;
  background: transparent;
  color: var(--ink);
  font-size: 13px;
}
.project-index-tools { flex-shrink: 0; color: var(--muted); font-size: 12px; }
.project-index-create,
.project-index-secondary,
.project-index-icon,
.project-index-sort,
.project-index-resume {
  display: inline-flex;
  min-height: 36px;
  align-items: center;
  justify-content: center;
  gap: 7px;
  padding: 5px 10px;
  border: 1px solid var(--border-strong);
  border-radius: var(--r-xs);
  background: var(--surface);
  color: var(--ink);
  text-decoration: none;
  font: inherit;
  font-size: 13px;
  white-space: nowrap;
  cursor: pointer;
}
.project-index-create {
  min-height: 42px;
  padding-inline: 14px;
  border-color: transparent;
  background: var(--accent);
  color: white;
  font-weight: var(--fw-semibold);
}
.project-index-create:hover { background: var(--accent-hover); }
.project-index-icon { width: 36px; padding: 0; color: var(--muted); }
.project-index-sort { min-height: 36px; color: var(--muted); }
.project-index-secondary:disabled,
.project-index-icon:disabled { opacity: 0.52; cursor: default; }
.project-index-secondary:hover:enabled,
.project-index-icon:hover:enabled,
.project-index-sort:hover,
.project-index-resume:hover { background: var(--surface-sub); color: var(--accent); }

.project-index-table { width: 100%; border-collapse: collapse; color: var(--text); font-size: 13px; text-align: left; }
.project-index-table th {
  height: 38px;
  border-block: 1px solid var(--border);
  background: var(--surface-sub);
  color: var(--muted);
  font-size: 12px;
  font-weight: var(--fw-medium);
}
.project-index-table :is(th, td) { padding: 0 13px; }
.project-index-table :is(th, td):first-child { width: 42%; padding-left: 17px; }
.project-index-table td { height: 67px; border-bottom: 1px solid var(--border); }
.project-index-table tr:last-child td { border-bottom: 0; }
.project-index-table tbody tr:focus-within,
.project-index-table tbody tr:hover { background: #f9fafc; }
.project-index-table time { color: var(--muted); white-space: nowrap; font-variant-numeric: tabular-nums; }

.project-index-link {
  display: inline-flex;
  min-width: 0;
  max-width: 100%;
  align-items: center;
  gap: 10px;
  color: var(--ink);
  text-decoration: none;
}
.project-index-link:hover { color: var(--accent); }
.project-index-link strong {
  display: -webkit-box;
  overflow: hidden;
  font-size: 14px;
  font-weight: var(--fw-semibold);
  line-height: 1.45;
  overflow-wrap: anywhere;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
}
.project-index-name small {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 2px 8px;
  margin-top: 3px;
  color: var(--muted);
  font-size: 11px;
  overflow-wrap: anywhere;
}
.project-index-symbol {
  display: grid;
  width: 34px;
  height: 34px;
  flex-shrink: 0;
  place-items: center;
  border: 1px solid var(--border);
  border-radius: var(--r-sm);
  background: var(--surface-sub);
  color: var(--muted);
}
.project-index-small-date { display: none; }
.project-index-progress { display: grid; gap: 3px; }
.project-index-phase { font-size: 13px; font-weight: var(--fw-medium); }
.project-index-activity { color: var(--muted); font-size: 12px; line-height: 1.55; overflow-wrap: anywhere; }
.project-index-activity[data-tone='active'] { color: var(--accent-strong); }
.project-index-activity[data-tone='attention'] { color: var(--warn); }
.project-index-activity[data-tone='ready'] { color: var(--ok); }
.project-index-percent { margin-left: 4px; font-variant-numeric: tabular-nums; }

.project-index-actions { width: 1%; }
.project-index-actions > div { justify-content: flex-end; gap: 4px; }
.project-index-resume {
  min-height: 34px;
  padding-inline: 7px;
  border-color: transparent;
  background: transparent;
  color: var(--accent-strong);
}
.project-index-delete { border: 0; background: transparent; }
.project-index-delete:hover:enabled { color: var(--danger); background: #faeaea; }

.project-index-pagination { padding: 12px 16px; border-top: 1px solid var(--border); color: var(--muted); font-size: 13px; }
.project-index-empty {
  display: grid;
  min-height: 220px;
  place-items: center;
  align-content: center;
  gap: 8px;
  padding: 22px 16px;
  border-top: 1px solid var(--border);
  color: var(--muted);
  text-align: center;
}
.project-index-empty h2 { margin: 0; color: var(--ink); font-size: 17px; }
.project-index-error {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  margin: 2px 14px 12px;
  padding: 10px 12px;
  border-radius: var(--r-xs);
  background: #faebeb;
  color: var(--danger);
  overflow-wrap: anywhere;
}
:is(.project-index-error, .project-index-empty) p { margin: 0; font-size: 13px; }

@container workspace (max-width: 740px) {
  .project-index-date { display: none; }
  .project-index-small-date { display: inline; }
  .project-index-table :is(th, td):first-child { width: 44%; }
}

@container workspace (max-width: 525px) {
  .project-index { padding-inline: 14px; }
  .project-index-phases { padding-inline: 7px; gap: 2px; }
  .project-index-phases button { padding-inline: 7px; }
  .project-index-toolbar { gap: 7px; padding: 10px; }
  .project-index-query { flex: 1; flex-wrap: wrap; }
  .project-index-search { flex: 1; width: 0; padding-inline: 7px; }
  .project-index-tools { gap: 5px; }
  .project-index-tools .project-index-total,
  .project-index-sort span,
  .project-index-resume span,
  .project-index-symbol { display: none; }
  .project-index-table :is(th, td) { padding-inline: 6px; }
  .project-index-table :is(th, td):first-child { padding-left: 11px; }
  .project-index-link { padding-block: 7px; }
  .project-index-actions > div { gap: 0; }
  .project-index-resume,
  .project-index-rename,
  .project-index-delete { width: 31px; padding-inline: 0; }
  .project-index-pagination { padding-inline: 10px; }
}
</style>
