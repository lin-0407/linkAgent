<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { Play, RotateCw } from '@lucide/vue'
import { formatVideoTimecode } from '@/features/creator/composables/creatorWorkspaceUtils'

const props = defineProps<{
  issueId: string
  previewUrl: string
  readUrl: () => Promise<string>
  startMs: number
  endMs: number
}>()

const player = ref<HTMLVideoElement | null>(null)
const source = ref(props.previewUrl)
const duration = ref(0)
const loading = ref(false)
const failed = ref(false)
let stopAt: number | null = null

const rangeLabel = computed(() => `${formatVideoTimecode(props.startMs)}–${formatVideoTimecode(props.endMs)}`)
const start = computed(() => Math.min(duration.value, props.startMs / 1000))
const end = computed(() => Math.min(duration.value, props.endMs / 1000))
const rangeStyle = computed(() => ({
  insetInlineStart: `${(start.value / duration.value) * 100}%`,
  width: `${((end.value - start.value) / duration.value) * 100}%`,
}))

watch(() => props.previewUrl, (url) => {
  if (url && url !== source.value) setSource(url)
})
watch(() => [props.issueId, props.startMs, props.endMs], seekClipStart)
onBeforeUnmount(() => player.value?.pause())

function setSource(url: string) {
  duration.value = 0
  stopAt = null
  source.value = url
  failed.value = false
}

function seekClipStart() {
  const video = player.value
  stopAt = null
  if (!video || video.readyState === 0 || !Number.isFinite(video.duration)) return
  duration.value = video.duration
  video.pause()
  video.currentTime = start.value
}

function playClip() {
  const video = player.value
  if (!video || video.readyState === 0) return
  stopAt = end.value > start.value ? end.value : null
  video.currentTime = start.value
  void video.play().catch(() => undefined)
}

function stopAtClipEnd() {
  const video = player.value
  // 只有「播放片段」会在终点暂停，原生进度条仍可用来通看成片。
  if (!video || stopAt === null || video.currentTime < stopAt) return
  stopAt = null
  video.pause()
}

async function reloadClip() {
  loading.value = true
  try {
    const url = await props.readUrl()
    if (url) setSource(url)
    else failed.value = true
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <section class="screening-clip" aria-label="问题片段">
    <header>
      <span>问题片段</span>
      <time>{{ rangeLabel }}</time>
    </header>
    <template v-if="source && !failed">
      <video
        ref="player"
        :src="source"
        aria-label="试映问题片段"
        tabindex="0"
        controls
        playsinline
        preload="metadata"
        @loadedmetadata="seekClipStart"
        @timeupdate="stopAtClipEnd"
        @error="failed = true"
      />
      <div v-if="duration > 0" class="screening-clip-controls">
        <div class="screening-clip-range">
          <div class="screening-clip-track" aria-hidden="true"><span :style="rangeStyle" /></div>
          <span>0:00</span>
          <span>{{ formatVideoTimecode(Math.round(duration * 1000)) }}</span>
        </div>
        <button type="button" class="screening-clip-button" @click="playClip">
          <Play :size="15" aria-hidden="true" />播放片段
        </button>
      </div>
    </template>
    <div v-else class="screening-clip-unavailable">
      <p role="status">{{ loading ? '正在加载片段…' : '片段暂时无法播放' }}</p>
      <button type="button" class="screening-clip-button" :disabled="loading" @click="reloadClip">
        <RotateCw :size="14" aria-hidden="true" />重新加载片段
      </button>
    </div>
  </section>
</template>

<style scoped>
.screening-clip {
  display: grid;
  align-content: start;
  min-width: 0;
  gap: 9px;
}

.screening-clip header,
.screening-clip-controls {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.screening-clip header span {
  color: var(--ink);
  font-size: 13px;
  font-weight: 600;
}

.screening-clip time,
.screening-clip-range {
  color: var(--muted);
  font-family: var(--font-code);
  font-size: 11px;
  font-variant-numeric: tabular-nums;
}

.screening-clip video {
  display: block;
  width: 100%;
  max-height: min(45dvh, 460px);
  aspect-ratio: 16 / 9;
  border-radius: var(--r-sm);
  background: #1c202a;
  object-fit: contain;
}

.screening-clip-range {
  display: grid;
  flex: 1;
  grid-template-columns: 1fr auto;
  gap: 5px;
  min-width: 0;
}

.screening-clip-track {
  position: relative;
  grid-column: 1 / -1;
  height: 4px;
  overflow: hidden;
  border-radius: var(--r-pill);
  background: var(--border-strong);
}

.screening-clip-track span {
  position: absolute;
  height: 100%;
  min-width: 3px;
  background: var(--accent);
}

.screening-clip-button {
  display: inline-flex;
  flex: none;
  align-items: center;
  justify-content: center;
  gap: 6px;
  min-height: 36px;
  padding: 0 9px;
  border: 1px solid var(--border-strong);
  border-radius: var(--r-sm);
  background: var(--surface);
  color: var(--accent-strong);
  font: inherit;
  font-size: 12px;
  cursor: pointer;
}

.screening-clip-button:hover:not(:disabled) {
  background: var(--accent-tint);
}

.screening-clip-button:disabled {
  opacity: .5;
  cursor: wait;
}

.screening-clip-unavailable {
  display: grid;
  place-items: center;
  align-content: center;
  gap: 9px;
  min-height: 110px;
  padding: 12px;
  border: 1px solid var(--border);
  border-radius: var(--r-sm);
  background: var(--surface-sub);
  color: var(--muted);
}

.screening-clip-unavailable p {
  margin: 0;
  font-size: 13px;
}
</style>
