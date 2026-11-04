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
import type { CreatorTaskSummary } from '@/types/creator'

type StepKey = 'task' | 'prePublish' | 'production' | 'preflight' | 'feedback' | 'report'
type Step = { key: StepKey; label: string; description: string }
const props = defineProps<{
  activeStep: string
  selected: boolean
  tasks: CreatorTaskSummary[]
  selectedTaskId: string
  steps: Step[]
  canNavigate: (step: StepKey) => boolean
  isCompleted: (step: StepKey) => boolean
  statusLabel: (status: CreatorTaskSummary['status']) => string
}>()
const collapsed = ref(localStorage.getItem('linkagent.sidebar.collapsed') === '1')
function toggleCollapsed() {
  collapsed.value = !collapsed.value
  localStorage.setItem('linkagent.sidebar.collapsed', collapsed.value ? '1' : '0')
}
const emit = defineEmits<{
  navigate: [step: StepKey]
  select: [taskId: string]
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
const labels = {
  task: '内容与资料',
  prePublish: '发布方案',
  production: '视频制作',
  preflight: '成片试映',
  feedback: '观众反馈',
  report: '创作复盘',
}
function changeStep(event: Event) {
  emit('navigate', (event.target as HTMLSelectElement).value as StepKey)
}
/** 侧栏徽标用短文案，完整状态仍保留在 title 里。 */
function shortStatus(status: CreatorTaskSummary['status']) {
  return status === 'PRE_PUBLISH_ANALYZED' ? '发布前优化' : props.statusLabel(status)
}
function badgeClass(status: CreatorTaskSummary['status']) {
  return status === 'DRAFT' || status === 'ARCHIVED' ? 'is-muted' : 'is-accent'
}
</script>

<template>
  <aside
    class="studio-sidebar home-sidebar-v2"
    :class="{ 'is-project': selected, 'is-collapsed': collapsed }"
    aria-label="作品与工作区"
  >
    <!-- 首页态：作品列表 + 新建入口 -->
    <template v-if="!selected">
      <div class="home-side-head">
        <strong v-if="!collapsed">你的作品</strong>
        <div class="home-side-head-actions">
          <button
            v-if="!collapsed"
            type="button"
            class="home-side-icon-button"
            aria-label="新建作品"
            title="新建作品"
            @click="emit('create')"
          >
            <Plus :size="16" :stroke-width="1.9" />
          </button>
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
        <Plus :size="17" :stroke-width="2" aria-hidden="true" />新建作品
      </button>

      <div v-if="!collapsed" class="home-work-list">
        <button
          v-for="task in tasks"
          :key="task.taskId"
          type="button"
          class="home-work-item"
          :class="{ active: task.taskId === selectedTaskId }"
          :title="`${task.taskName} · ${statusLabel(task.status)}`"
          @click="emit('select', task.taskId)"
        >
          <FileText :size="15" :stroke-width="1.7" class="home-work-icon" aria-hidden="true" />
          <span class="home-work-copy">
            <strong>{{ task.taskName }}</strong>
            <small class="home-work-badge" :class="badgeClass(task.status)">{{
              shortStatus(task.status)
            }}</small>
          </span>
        </button>
        <p v-if="!tasks.length" class="home-work-empty">第一部作品，从一个想法开始。</p>
      </div>

      <button v-if="!collapsed" type="button" class="home-browse" @click="emit('browse')">
        <FolderOpen :size="15" :stroke-width="1.7" aria-hidden="true" />浏览全部作品
      </button>

      <nav v-else class="home-side-mini" aria-label="作品快捷入口">
        <button type="button" aria-label="新建作品" title="新建作品" @click="emit('create')">
          <Plus :size="17" />
        </button>
        <button
          v-for="task in tasks.slice(0, 6)"
          :key="task.taskId"
          type="button"
          :aria-label="task.taskName"
          :title="task.taskName"
          @click="emit('select', task.taskId)"
        >
          <FileText :size="15" />
        </button>
        <button type="button" aria-label="浏览全部作品" title="浏览全部作品" @click="emit('browse')">
          <FolderOpen :size="15" />
        </button>
      </nav>

      <div v-if="!collapsed" class="home-side-foot">每次创作，都有迹可循。</div>
    </template>

    <!-- 项目态：沿用既有阶段导航与作品切换，保持全部工作区功能 -->
    <template v-else>
      <div class="studio-sidebar-heading">
        <span v-if="!collapsed">本期工作</span>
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
            {{ labels[step.key] }}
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
          :title="step.description"
          @click="emit('navigate', step.key)"
        >
          <component :is="icons[step.key]" :size="18" :stroke-width="1.6" aria-hidden="true" />
          <span>{{ labels[step.key] }}</span>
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
        <button
          v-for="task in tasks"
          :key="task.taskId"
          type="button"
          class="studio-project-entry"
          :class="{ active: task.taskId === selectedTaskId }"
          :title="task.taskName"
          @click="emit('select', task.taskId)"
        >
          <span class="studio-project-dot" aria-hidden="true"></span>
          <span
            ><strong>{{ task.taskName }}</strong
            ><small>{{ statusLabel(task.status) }}</small></span
          >
        </button>
        <p v-if="!tasks.length" class="studio-library-empty">第一部作品，从一个想法开始。</p>
        <button type="button" class="studio-library-browse" @click="emit('browse')">
          <FolderOpen :size="15" aria-hidden="true" />浏览全部作品
        </button>
      </div>
      <div class="studio-sidebar-foot">
        <span class="studio-orbit" aria-hidden="true"></span><span>每次创作，都有迹可循。</span>
      </div>
    </template>
  </aside>
</template>

<style scoped>
.studio-sidebar.home-sidebar-v2 {
  padding: 18px 14px 14px;
  overflow: auto;
  border-right: 1px solid var(--border);
  background: #fafbfe;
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
  width: 26px;
  height: 26px;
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
  border: 0;
  border-radius: 8px;
  background: var(--accent);
  color: #fff;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
}
.home-new-work:hover {
  background: var(--accent-hover);
}
.home-work-list {
  display: grid;
  gap: 2px;
  margin-top: 16px;
}
.home-work-item {
  display: flex;
  width: 100%;
  min-width: 0;
  align-items: flex-start;
  gap: 7px;
  padding: 9px 6px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  text-align: left;
  cursor: pointer;
}
.home-work-item:hover,
.home-work-item.active {
  background: #eef1f8;
}
.home-work-icon {
  flex-shrink: 0;
  margin-top: 2px;
  color: #8b93a5;
}
.home-work-item.active .home-work-icon {
  color: var(--accent);
}
.home-work-copy {
  display: grid;
  min-width: 0;
  gap: 5px;
}
.home-work-copy strong {
  display: -webkit-box;
  overflow: hidden;
  color: var(--ink);
  font-size: 12px;
  font-weight: 500;
  letter-spacing: -0.4px;
  line-height: 1.45;
  -webkit-line-clamp: 1;
  -webkit-box-orient: vertical;
}
.home-work-badge {
  justify-self: start;
  padding: 1px 6px;
  border-radius: 4px;
  font-size: 10px;
  line-height: 1.6;
}
.home-work-badge.is-accent {
  background: var(--accent-tint);
  color: var(--accent);
}
.home-work-badge.is-muted {
  background: #eff1f4;
  color: var(--muted);
}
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
.home-side-foot {
  margin-top: auto;
  padding: 24px 4px 0;
  color: var(--faint);
  font-size: 10px;
}
.home-side-mini {
  display: grid;
  justify-items: center;
  gap: 6px;
  margin-top: 8px;
}
.home-side-mini button {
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
  color: #fff;
  background: var(--accent);
}
.home-side-mini button:hover {
  color: var(--accent);
  background: var(--accent-tint);
}
</style>
