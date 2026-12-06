<script setup lang="ts">
import { computed } from 'vue'
import { useModalDialog } from '@/shared/composables/useModalDialog'
import type { CreatorTaskSummary } from '@/features/creator/types/creator'

const props = defineProps<{
  pendingTask: Pick<CreatorTaskSummary, 'taskId' | 'taskName'> | null
  deleting: boolean
  error?: string
}>()

const emit = defineEmits<{
  cancel: []
  confirm: []
}>()

function close() {
  if (!props.deleting) emit('cancel')
}

const { dialogRef, handleDialogKeydown } = useModalDialog(
  computed(() => Boolean(props.pendingTask)),
  close,
)
</script>

<template>
  <Teleport to="body">
    <Transition name="creator-modal">
      <div
        v-if="pendingTask"
        class="creator-modal-backdrop creator-delete-modal-backdrop"
        @click.self="close"
      >
        <section
          ref="dialogRef"
          class="creator-delete-confirm-modal"
          role="alertdialog"
          aria-modal="true"
          aria-labelledby="creator-delete-confirm-title"
          aria-describedby="creator-delete-confirm-desc"
          tabindex="-1"
          @keydown.stop="handleDialogKeydown"
        >
          <header>
            <h3 id="creator-delete-confirm-title">删除「{{ pendingTask.taskName }}」？</h3>
          </header>
          <p id="creator-delete-confirm-desc">
            项目会从列表移除，标题草稿、简介、文稿和字幕会被删除。历史分析记录会保留。
          </p>
          <p v-if="error" class="creator-delete-error" role="alert">{{ error }}</p>
          <div class="creator-delete-actions">
            <button
              type="button"
              class="creator-ghost-button"
              :disabled="deleting"
              data-dialog-initial-focus
              @click="close"
            >
              取消
            </button>
            <button
              type="button"
              class="creator-danger-action"
              :disabled="deleting"
              @click="emit('confirm')"
            >
              {{ deleting ? '删除中...' : '确认删除' }}
            </button>
          </div>
        </section>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.creator-delete-confirm-modal .creator-delete-error {
  padding: 9px 11px;
  border-radius: var(--r-xs);
  background: #fae9e9;
  color: var(--danger);
  overflow-wrap: anywhere;
}
</style>
