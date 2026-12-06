<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ArrowRight, LoaderCircle, X } from '@lucide/vue'
import { useModalDialog } from '@/shared/composables/useModalDialog'

const MAX_IDEA_LENGTH = 3000
const MAX_TASK_NAME_LENGTH = 128
const props = defineProps<{
  open: boolean
  sourceProject: string
  seedName: string
  seed: string
  loading: boolean
  error: string
}>()
const emit = defineEmits<{ close: []; submit: [taskName: string, idea: string] }>()
const taskName = ref('')
const idea = ref('')
const seedWasTrimmed = computed(() => props.seed.length > MAX_IDEA_LENGTH)

watch(() => props.seed, (seed) => {
  taskName.value = limitText(props.seedName, MAX_TASK_NAME_LENGTH)
  idea.value = limitText(seed, MAX_IDEA_LENGTH)
}, { immediate: true })

function limitText(value: string, length: number) {
  return value.length <= length
    ? value
    : value.slice(0, length - 1).replace(/[\uD800-\uDBFF]$/, '').trimEnd() + '…'
}

function close() {
  if (!props.loading) emit('close')
}

const { dialogRef, handleDialogKeydown } = useModalDialog(computed(() => props.open), close)
</script>

<template>
  <Teleport to="body">
    <Transition name="creator-modal">
      <div v-if="open" class="creator-modal-backdrop" role="presentation" @click.self="close">
        <section
          ref="dialogRef"
          class="next-episode-dialog"
          role="dialog"
          aria-modal="true"
          aria-labelledby="next-episode-title"
          tabindex="-1"
          @keydown="handleDialogKeydown"
        >
          <header>
            <div>
              <h2 id="next-episode-title">构思下一期</h2>
              <p class="next-episode-source">来自「{{ sourceProject }}」的复盘</p>
            </div>
            <button type="button" class="next-episode-close" aria-label="关闭" :disabled="loading" @click="close">
              <X :size="18" aria-hidden="true" />
            </button>
          </header>

          <form @submit.prevent="emit('submit', taskName.trim(), idea.trim())">
            <label for="next-episode-name">项目名称</label>
            <input
              id="next-episode-name"
              v-model="taskName"
              :maxlength="MAX_TASK_NAME_LENGTH"
              :disabled="loading"
              required
            />
            <label for="next-episode-idea">视频想法</label>
            <textarea
              id="next-episode-idea"
              v-model="idea"
              data-dialog-initial-focus
              :maxlength="MAX_IDEA_LENGTH"
              :disabled="loading"
              :aria-describedby="seedWasTrimmed ? 'next-episode-trim' : undefined"
              rows="6"
              required
            />
            <p v-if="seedWasTrimmed" id="next-episode-trim">复盘建议较长，已截取前 3000 字。可回到复盘查看原文。</p>
            <p v-if="error" class="next-episode-error" role="alert">{{ error }}</p>
            <p v-else>创建后可在创作台添加素材、设置预算。</p>
            <footer>
              <button type="button" :disabled="loading" @click="close">取消</button>
              <button type="submit" class="next-episode-submit" :disabled="loading || !taskName.trim() || !idea.trim()">
                <LoaderCircle v-if="loading" :size="16" aria-hidden="true" />
                {{ loading ? '正在创建…' : '创建下一期项目' }}
                <ArrowRight v-if="!loading" :size="16" aria-hidden="true" />
              </button>
            </footer>
          </form>
        </section>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.next-episode-dialog {
  width: min(100%, 560px);
  max-height: calc(100dvh - 32px);
  box-sizing: border-box;
  overflow: auto;
  padding: clamp(16px, 5vw, 26px);
  border: 1px solid var(--border);
  border-radius: var(--r-lg);
  background: var(--surface);
  box-shadow: var(--sh-lg);
  color: var(--ink);
}

.next-episode-dialog header,
.next-episode-dialog footer { display: flex; gap: 10px; }
.next-episode-dialog header { align-items: start; justify-content: space-between; }
.next-episode-dialog footer { justify-content: end; flex-wrap: wrap; }
.next-episode-dialog h2 { margin: 0; font-size: 22px; line-height: 1.25; }
.next-episode-dialog p { margin: 0; color: var(--muted); font-size: 13px; line-height: 1.65; overflow-wrap: anywhere; }
.next-episode-dialog .next-episode-source { margin-top: 5px; }
.next-episode-dialog form { display: grid; gap: 9px; margin-top: 19px; }
.next-episode-dialog label { font-size: 13px; font-weight: var(--fw-medium); }
.next-episode-dialog :is(input, textarea) {
  width: 100%;
  box-sizing: border-box;
  padding: 10px 12px;
  border: 1px solid var(--border-strong);
  border-radius: var(--r-sm);
  background: var(--surface);
  color: var(--ink);
  font: inherit;
  line-height: 1.6;
}
.next-episode-dialog input { min-height: 40px; }
.next-episode-dialog textarea {
  min-height: 146px;
  max-height: 40dvh;
  resize: vertical;
}
.next-episode-dialog button {
  display: inline-flex;
  min-height: 40px;
  align-items: center;
  justify-content: center;
  gap: 7px;
  padding: 6px 12px;
  border: 1px solid var(--border-strong);
  border-radius: var(--r-sm);
  background: var(--surface);
  color: var(--ink);
  font-size: 13px;
  cursor: pointer;
}
.next-episode-dialog button:hover:enabled { background: var(--surface-sub); }
.next-episode-dialog button:disabled { opacity: 0.6; cursor: default; }
.next-episode-dialog .next-episode-close { width: 36px; min-height: 36px; flex: 0 0 auto; padding: 0; border-color: transparent; }
.next-episode-dialog .next-episode-submit { border-color: var(--accent); background: var(--accent); color: white; }
.next-episode-dialog .next-episode-submit:hover:enabled { background: var(--accent-hover); }
.next-episode-dialog :is(button, input, textarea):focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.next-episode-dialog .next-episode-error { color: var(--danger); }
</style>
