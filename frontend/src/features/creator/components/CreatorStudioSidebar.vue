<script setup lang="ts">
import {
  Check,
  ChevronLeft,
  ChevronRight,
  Clapperboard,
  FileText,
  FolderOpen,
  ListChecks,
  MessageSquareText,
  MonitorPlay,
  Plus,
  ScanLine,
} from '@lucide/vue'
import { ref } from 'vue'
import { projectLink, projectProgressLabel, projectState } from '@/features/creator/composables/creatorProjects'
import type { CreatorProject } from '@/features/creator/types/creator'

type StepKey = 'task' | 'prePublish' | 'production' | 'preflight' | 'feedback' | 'report'
type Step = { key: StepKey; label: string; description: string }
const props = defineProps<{
  activeStep: string
  selected: boolean
  loading: boolean
  failed: boolean
  projects: CreatorProject[]
  selectedTaskId: string
  steps: Step[]
  canNavigate: (step: StepKey) => boolean
  isCompleted: (step: StepKey) => boolean
  blockedReason: (step: StepKey) => string
}>()
const collapsed = ref(localStorage.getItem('linkagent.sidebar.collapsed') === '1')
function toggleCollapsed() {
  collapsed.value = !collapsed.value
  localStorage.setItem('linkagent.sidebar.collapsed', collapsed.value ? '1' : '0')
}
const emit = defineEmits<{
  navigate: [step: StepKey]
  create: []
  browse: []
}>()
const icons = {
  task: FileText,
  prePublish: ListChecks,
  production: Clapperboard,
  preflight: MonitorPlay,
  feedback: MessageSquareText,
  report: ScanLine,
}
function changeStep(event: Event) {
  emit('navigate', (event.target as HTMLSelectElement).value as StepKey)
}

function stepHint(step: Step) {
  return props.canNavigate(step.key) ? step.description : props.blockedReason(step.key)
}
</script>

<template>
  <aside
    class="studio-sidebar home-sidebar-v2"
    :class="{ 'is-project': selected, 'is-collapsed': collapsed }"
    aria-label="作品与工作区"
  >
    <template v-if="!selected">
      <div class="home-side-head">
        <strong v-if="!collapsed">最近项目</strong>
        <div class="home-side-head-actions">
          <button
            type="button"
            class="home-side-icon-button"
            :aria-label="collapsed ? '展开侧栏' : '收起侧栏'"
            :title="collapsed ? '展开侧栏' : '收起侧栏'"
            @click="toggleCollapsed"
          >
            <component :is="collapsed ? ChevronRight : ChevronLeft" :size="16" />
          </button>
        </div>
      </div>

      <button v-if="!collapsed" type="button" class="home-new-work" @click="emit('create')">
        <Plus :size="17" :stroke-width="1.8" aria-hidden="true" />新建视频
      </button>

      <div v-if="!collapsed" class="home-work-list">
        <RouterLink
          v-for="project in projects"
          :key="project.taskId"
          :to="projectLink(project)"
          class="home-work-item"
          :class="{ active: project.taskId === selectedTaskId }"
          :aria-current="project.taskId === selectedTaskId ? 'true' : undefined"
          :title="`${project.taskName} · ${projectProgressLabel(project)}`"
        >
          <FileText :size="15" :stroke-width="1.7" class="home-work-icon" aria-hidden="true" />
          <span class="home-work-copy">
            <strong>{{ project.taskName }}</strong>
            <small :data-tone="project.running ? 'active' : projectState(project)[2]">{{ projectProgressLabel(project) }}</small>
          </span>
        </RouterLink>
        <p v-if="!projects.length" class="home-work-empty" role="status">
          {{ loading ? '正在读取项目…' : failed ? '暂时无法读取最近项目' : '暂无最近项目' }}
        </p>
      </div>

      <button v-if="!collapsed" type="button" class="home-browse" @click="emit('browse')">
        <FolderOpen :size="16" :stroke-width="1.7" aria-hidden="true" />管理项目
      </button>

      <nav v-else class="home-side-mini" aria-label="作品快捷入口">
        <button type="button" aria-label="新建视频" title="新建视频" @click="emit('create')">
          <Plus :size="17" />
        </button>
        <RouterLink
          v-for="project in projects.slice(0, 6)"
          :key="project.taskId"
          :to="projectLink(project)"
          :aria-label="`${project.taskName} · ${projectProgressLabel(project)}`"
          :aria-current="project.taskId === selectedTaskId ? 'true' : undefined"
          :title="`${project.taskName} · ${projectProgressLabel(project)}`"
        >
          <FileText :size="15" aria-hidden="true" />
        </RouterLink>
        <button type="button" aria-label="管理项目" title="管理项目" @click="emit('browse')">
          <FolderOpen :size="15" />
        </button>
      </nav>

    </template>

    <template v-else>
      <div class="studio-sidebar-heading">
        <span class="studio-flow-caption">创作流程</span>
        <button
          v-if="!collapsed"
          type="button"
          class="studio-icon-button"
          aria-label="新建创作"
          title="新建创作"
          @click="emit('create')"
        >
          <Plus :size="17" />
        </button>
        <button
          type="button"
          class="studio-icon-button"
          :aria-label="collapsed ? '展开侧栏' : '收起侧栏'"
          :title="collapsed ? '展开侧栏' : '收起侧栏'"
          @click="toggleCollapsed"
        >
          <component :is="collapsed ? ChevronRight : ChevronLeft" :size="16" />
        </button>
      </div>
      <label v-if="selected" class="studio-mobile-stage">
        <span class="sr-only">切换创作区域</span>
        <select :value="activeStep" @change="changeStep">
          <option
            v-for="step in steps"
            :key="step.key"
            :value="step.key"
            :disabled="!canNavigate(step.key)"
          >
            {{ step.label }}{{ !canNavigate(step.key) ? '（' + blockedReason(step.key) + '）' : '' }}
          </option>
        </select>
      </label>
      <nav v-if="selected" class="studio-stage-navigation" aria-label="创作工作区">
        <button
          v-for="step in steps"
          :key="step.key"
          type="button"
          :class="{ active: activeStep === step.key, completed: isCompleted(step.key) }"
          :disabled="!canNavigate(step.key)"
          :aria-current="activeStep === step.key ? 'step' : undefined"
          :aria-label="collapsed ? step.label : undefined"
          :title="stepHint(step)"
          @click="emit('navigate', step.key)"
        >
          <component :is="icons[step.key]" :size="18" :stroke-width="1.6" aria-hidden="true" />
          <span class="studio-stage-label">
            <strong>{{ step.label }}</strong>
            <small v-if="!canNavigate(step.key)">{{ blockedReason(step.key) }}</small>
          </span>
          <Check
            v-if="isCompleted(step.key)"
            :size="13"
            class="studio-stage-check"
            aria-label="已完成"
          />
          <span
            v-else-if="activeStep === step.key"
            class="studio-current-dot"
            aria-hidden="true"
          ></span>
        </button>
      </nav>
      <div class="studio-library studio-library-secondary">
        <div class="studio-library-label">切换作品</div>
        <RouterLink
          v-for="project in projects"
          :key="project.taskId"
          :to="projectLink(project)"
          class="studio-project-entry"
          :class="{ active: project.taskId === selectedTaskId }"
          :aria-current="project.taskId === selectedTaskId ? 'true' : undefined"
          :title="`${project.taskName} · ${projectProgressLabel(project)}`"
        >
          <span class="studio-project-dot" aria-hidden="true"></span>
          <span>
            <strong>{{ project.taskName }}</strong>
            <small :data-tone="project.running ? 'active' : projectState(project)[2]">{{ projectProgressLabel(project) }}</small>
          </span>
        </RouterLink>
        <p v-if="!projects.length" class="studio-library-empty" role="status">
          {{ loading ? '正在读取项目…' : failed ? '暂时无法读取最近项目' : '暂无最近项目' }}
        </p>
        <button type="button" class="studio-library-browse" @click="emit('browse')">
          <FolderOpen :size="15" aria-hidden="true" />浏览全部作品
        </button>
      </div>
    </template>
  </aside>
</template>

<style scoped>
.studio-sidebar.home-sidebar-v2 {
  padding: 21px 15px 16px;
  overflow: auto;
  border-right: 1px solid var(--border);
  background: var(--surface);
}
.home-sidebar-v2.is-collapsed {
  padding: 16px 8px;
  align-items: center;
}
.home-side-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 0 4px 16px;
}
.home-side-head strong {
  color: var(--ink);
  font-size: 13px;
  font-weight: 600;
  white-space: nowrap;
}
.home-side-head-actions {
  display: flex;
  align-items: center;
  gap: 2px;
  margin-left: auto;
}
.home-side-icon-button {
  display: inline-grid;
  width: 30px;
  height: 30px;
  place-items: center;
  padding: 0;
  border: 1px solid transparent;
  border-radius: 6px;
  background: transparent;
  color: var(--muted);
  cursor: pointer;
}
.home-side-icon-button:hover {
  color: var(--accent);
  background: var(--accent-tint);
}
.home-new-work {
  display: flex;
  width: 100%;
  height: 40px;
  align-items: center;
  justify-content: center;
  gap: 8px;
  border: 1px solid var(--border-strong);
  border-radius: 8px;
  background: var(--surface-sub);
  color: var(--ink);
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
}
.home-new-work:hover {
  border-color: var(--accent-ring);
  background: var(--accent-tint);
  color: var(--accent);
}
.home-work-list {
  display: grid;
  gap: 3px;
  margin-top: 16px;
}
.home-work-item {
  display: flex;
  width: 100%;
  min-width: 0;
  align-items: flex-start;
  gap: 9px;
  padding: 10px 8px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  text-align: left;
  text-decoration: none;
  cursor: pointer;
}
.home-work-item:hover {
  background: var(--surface-sub);
}
.home-work-item.active {
  background: var(--accent-tint);
}
.home-work-icon {
  flex-shrink: 0;
  margin-top: 2px;
  color: var(--muted);
}
.home-work-item.active .home-work-icon {
  color: var(--accent);
}
.home-work-copy {
  display: grid;
  min-width: 0;
  gap: 3px;
}
.home-work-copy strong {
  display: -webkit-box;
  overflow: hidden;
  color: var(--ink);
  font-size: 13px;
  font-weight: var(--fw-medium);
  line-height: 1.45;
  -webkit-line-clamp: 1;
  -webkit-box-orient: vertical;
}
.home-work-copy small {
  color: var(--muted);
  font-size: 11px;
  line-height: 1.4;
}
.studio-project-entry { text-decoration: none; }
.studio-sidebar small[data-tone='active'] { color: var(--accent-strong); }
.studio-sidebar small[data-tone='attention'] { color: var(--warn); }
.studio-sidebar small[data-tone='ready'] { color: var(--ok); }
.home-work-empty {
  padding: 12px 8px;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.8;
}
.home-browse {
  display: flex;
  width: 100%;
  align-items: center;
  gap: 9px;
  margin-top: 18px;
  padding: 10px 8px;
  border: 0;
  border-top: 1px solid var(--border);
  background: transparent;
  color: var(--muted);
  font-size: 12px;
  text-align: left;
  cursor: pointer;
}
.home-browse:hover {
  color: var(--accent);
}
.home-side-mini {
  display: grid;
  justify-items: center;
  gap: 6px;
  margin-top: 8px;
}
.home-side-mini :is(button, a) {
  display: grid;
  width: 34px;
  height: 34px;
  place-items: center;
  padding: 0;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--muted);
  cursor: pointer;
}
.home-side-mini button:first-child {
  color: var(--ink);
  background: var(--surface-sub);
}
.home-side-mini :is(button, a):hover,
.home-side-mini a[aria-current='true'] {
  color: var(--accent);
  background: var(--accent-tint);
}

.studio-flow-caption {
  color: var(--ink);
  font-size: 13px;
  font-weight: var(--fw-semibold);
}

.studio-stage-label {
  display: grid;
  gap: 2px;
  min-width: 0;
  line-height: 1.45;
}

.studio-stage-label strong {
  font-weight: inherit;
}

.studio-stage-label small {
  font-size: 11px;
}

.studio-stage-navigation button {
  padding-block: 6px;
  color: var(--text);
}

.home-sidebar-v2 .studio-stage-navigation button:disabled {
  color: var(--muted);
  opacity: 1;
}

.is-collapsed :is(.studio-flow-caption, .studio-stage-label) {
  display: none;
}

@container workspace (max-width: 650px) {
  .studio-sidebar.home-sidebar-v2.is-project {
    align-items: center;
    padding: 0 16px;
    overflow: visible;
  }
  .is-collapsed .studio-flow-caption {
    display: inline;
  }
}
</style>
