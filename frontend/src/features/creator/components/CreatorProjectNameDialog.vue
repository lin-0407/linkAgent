<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { LoaderCircle, X } from '@lucide/vue'
import { renameCreatorTask } from '@/features/creator/api/creator'
import type { CreatorProjectName } from '@/features/creator/types/creator'
import { useModalDialog } from '@/shared/composables/useModalDialog'
import { errorText } from '@/shared/utils/error'

const props = defineProps<{ project: CreatorProjectName | null }>()
const emit = defineEmits<{ close: []; renamed: [project: CreatorProjectName] }>()
const taskName = ref('')
const saving = ref(false)
const error = ref('')
const canSave = computed(() => !!taskName.value.trim() && taskName.value.trim() !== props.project?.taskName && !saving.value)

watch(() => props.project, (project) => {
  taskName.value = project?.taskName ?? ''
  error.value = ''
}, { immediate: true })

function close() {
  if (!saving.value) emit('close')
}

function selectName(event: FocusEvent) {
  (event.target as HTMLInputElement).select()
}

async function save() {
  const project = props.project
  if (!project || !canSave.value) return
  saving.value = true
  error.value = ''
  try {
    const renamed = await renameCreatorTask(project.taskId, taskName.value.trim())
    if (props.project?.taskId === project.taskId) {
      emit('renamed', renamed)
      emit('close')
    }
  } catch (reason) {
    if (props.project?.taskId === project.taskId) error.value = errorText(reason, '暂时无法保存项目名称，请重试。')
  } finally {
    saving.value = false
  }
}

const { dialogRef, handleDialogKeydown } = useModalDialog(computed(() => props.project !== null), close)
</script>

<template>
  <Teleport to="body">
    <Transition name="creator-modal">
      <div v-if="project" class="creator-modal-backdrop" @click.self="close">
        <section
          ref="dialogRef"
          role="dialog"
          class="project-name-dialog"
          aria-modal="true"
          aria-labelledby="project-name-heading"
          tabindex="-1"
          @keydown="handleDialogKeydown"
        >
          <header>
            <h2 id="project-name-heading">重命名项目</h2>
            <button type="button" class="project-name-close" aria-label="关闭" :disabled="saving" @click="close">
              <X :size="18" aria-hidden="true" />
            </button>
          </header>
          <form :aria-busy="saving" @submit.prevent="save">
            <label for="project-name-input">项目名称</label>
            <input id="project-name-input" v-model="taskName" maxlength="128" required data-dialog-initial-focus
              :disabled="saving" @focus.once="selectName" />
            <p v-if="error" role="alert">{{ error }}</p>
            <footer>
              <button type="button" :disabled="saving" @click="close">取消</button>
              <button type="submit" class="project-name-save" :disabled="!canSave">
                <LoaderCircle v-if="saving" :size="15" aria-hidden="true" />{{ saving ? '正在保存…' : '保存名称' }}
              </button>
            </footer>
          </form>
        </section>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.project-name-dialog {
  width: min(100%, 440px);
  box-sizing: border-box;
  padding: clamp(16px, 5vw, 24px);
  border: 1px solid var(--border);
  border-radius: var(--r-lg);
  background: var(--surface);
  color: var(--ink);
  box-shadow: var(--sh-lg);
}
.project-name-dialog header,
.project-name-dialog footer { display: flex; align-items: center; gap: 8px; }
.project-name-dialog header { justify-content: space-between; }
.project-name-dialog footer { justify-content: end; margin-top: 10px; }
.project-name-dialog h2 { margin: 0; font-size: 20px; line-height: 1.3; }
.project-name-dialog form { display: grid; gap: 8px; margin-top: 16px; }
.project-name-dialog label { font-size: 13px; font-weight: var(--fw-medium); }
.project-name-dialog button,
.project-name-dialog input {
  min-height: 40px;
  border: 1px solid var(--border-strong);
  border-radius: var(--r-sm);
  background: var(--surface);
  color: var(--ink);
  font: inherit;
}
.project-name-dialog input { width: 100%; box-sizing: border-box; padding: 0 10px; }
.project-name-dialog button { display: inline-flex; align-items: center; justify-content: center; gap: 6px; padding: 4px 12px; font-size: 13px; cursor: pointer; }
.project-name-dialog button:hover:enabled { background: var(--surface-sub); }
.project-name-dialog button:disabled { opacity: 0.6; cursor: default; }
.project-name-dialog .project-name-close { width: 36px; min-height: 36px; flex: 0 0 auto; padding: 0; border-color: transparent; }
.project-name-dialog .project-name-save { border-color: var(--accent); background: var(--accent); color: white; }
.project-name-dialog .project-name-save:hover:enabled { background: var(--accent-hover); }
.project-name-dialog .project-name-save svg { animation: project-name-spin 1s linear infinite; }
.project-name-dialog :is(input, button):focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.project-name-dialog p { margin: 0; color: var(--danger); font-size: 13px; overflow-wrap: anywhere; }
@keyframes project-name-spin { to { transform: rotate(360deg); } }
@media (prefers-reduced-motion: reduce) { .project-name-dialog .project-name-save svg { animation: none; } }
</style>
