<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ArrowRight, Film, LoaderCircle, X } from '@lucide/vue'
import { useModalDialog } from '@/shared/composables/useModalDialog'

const props = defineProps<{
  open: boolean
  existingProject: boolean
  projectCreated: boolean
  draftVersion?: number
  pendingFiles: boolean
  loading: boolean
  error: string
}>()
const emit = defineEmits<{ close: []; submit: [title: string] }>()
const title = ref('')

watch(() => props.open, (open) => {
  if (open) title.value = ''
})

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
          class="preflight-entry"
          role="dialog"
          aria-modal="true"
          aria-labelledby="preflight-entry-title"
          tabindex="-1"
          @keydown="handleDialogKeydown"
        >
          <header>
            <span class="preflight-entry-icon" aria-hidden="true"><Film :size="21" /></span>
            <button
              type="button"
              class="preflight-entry-close"
              aria-label="关闭成片试映入口"
              :disabled="loading"
              :data-dialog-initial-focus="existingProject ? '' : undefined"
              @click="close"
            ><X :size="19" aria-hidden="true" /></button>
          </header>
          <h2 id="preflight-entry-title">
            {{ draftVersion ? `用初稿 V${draftVersion} 试映` : existingProject ? '进入成片试映' : '从已有成片开始' }}
          </h2>
          <p v-if="draftVersion">把这一版视频复制到试映区，再检测媒体和运行试映。发布方案和制作蓝图会标记为已跳过。</p>
          <p v-else-if="existingProject">请先准备好要试映的 MP4 文件。进入后可以直接上传，发布方案和制作蓝图会标记为已跳过。</p>
          <p v-else>给视频起个项目名称。创建后可以上传 MP4 文件，进行媒体处理和成片试映。</p>
          <form @submit.prevent="emit('submit', title.trim())">
            <label v-if="!existingProject">
              <span>项目名称</span>
              <input
                v-model="title"
                data-dialog-initial-focus
                type="text"
                required
                maxlength="128"
                :disabled="loading || projectCreated"
                placeholder="例如，雨后的城市声音"
              />
            </label>
            <p v-if="pendingFiles" class="preflight-entry-warning">进入试映时，创作稿中未上传的附件会清空。</p>
            <p v-if="projectCreated && !existingProject" role="status">项目已创建，可以重试进入试映。</p>
            <p v-if="error" class="preflight-entry-error" role="alert">{{ error }}</p>
            <footer>
              <button type="button" class="preflight-entry-secondary" :disabled="loading" @click="close">取消</button>
              <button
                type="submit"
                class="preflight-entry-primary"
                :disabled="loading || (!existingProject && !title.trim())"
              >
                <LoaderCircle v-if="loading" :size="16" aria-hidden="true" />
                {{ loading ? draftVersion ? '正在准备试映视频…' : '正在打开试映…' : existingProject || projectCreated ? '进入试映' : '创建项目并进入试映' }}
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
.preflight-entry {
  width: min(100%, 470px);
  max-height: calc(100dvh - 32px);
  padding: 23px;
  overflow: auto;
  border: 1px solid var(--border);
  border-radius: var(--r-lg);
  background: var(--surface);
  box-shadow: var(--sh-lg);
  color: var(--text);
}
.preflight-entry header,
.preflight-entry footer {
  display: flex;
  align-items: center;
  gap: 8px;
}
.preflight-entry header { justify-content: space-between; }
.preflight-entry footer { justify-content: flex-end; }
.preflight-entry-icon,
.preflight-entry-close {
  display: grid;
  width: 39px;
  height: 39px;
  place-items: center;
  border: 0;
  border-radius: var(--r-sm);
  background: var(--surface-sub);
  color: var(--ink);
}
.preflight-entry-close {
  width: 34px;
  height: 34px;
  background: transparent;
  cursor: pointer;
}
.preflight-entry-close:hover { background: var(--surface-sub); }
.preflight-entry h2 {
  margin: 13px 0 7px;
  color: var(--ink);
  font-size: 22px;
  line-height: 1.25;
}
.preflight-entry p {
  margin: 0;
  color: var(--muted);
  font-size: 14px;
  line-height: 1.65;
  overflow-wrap: anywhere;
}
.preflight-entry form {
  display: grid;
  gap: 14px;
  margin-top: 17px;
}
.preflight-entry label {
  display: grid;
  gap: 5px;
  font-size: 13px;
}
.preflight-entry input {
  width: 100%;
  min-height: 42px;
  padding: 8px 10px;
  border: 1px solid var(--border-strong);
  border-radius: var(--r-xs);
  background: var(--surface);
  color: var(--ink);
}
.preflight-entry :is(button, input):focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
}
.preflight-entry .preflight-entry-error,
.preflight-entry .preflight-entry-warning {
  padding: 8px 10px;
  border-radius: var(--r-xs);
}
.preflight-entry .preflight-entry-error {
  background: #fae9e9;
  color: var(--danger);
}
.preflight-entry .preflight-entry-warning {
  background: #fcf3e5;
  color: var(--warn);
}
.preflight-entry :is(.preflight-entry-primary, .preflight-entry-secondary) {
  display: inline-flex;
  min-height: 40px;
  align-items: center;
  justify-content: center;
  gap: 7px;
  padding: 6px 12px;
  border: 1px solid var(--border-strong);
  border-radius: var(--r-xs);
  background: var(--surface);
  color: var(--ink);
  font-size: 13px;
  cursor: pointer;
}
.preflight-entry .preflight-entry-primary {
  border-color: transparent;
  background: var(--accent);
  color: white;
  font-weight: var(--fw-semibold);
}
.preflight-entry-primary:hover:enabled { background: var(--accent-hover); }
.preflight-entry-secondary:hover:enabled { background: var(--surface-sub); }
.preflight-entry button:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}
</style>
