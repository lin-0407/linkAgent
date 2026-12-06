<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { readAssetUrl } from '@/features/creator/api/creationProduction'
import type { SceneTemplateView, SceneCost } from '@/features/creator/api/creationProduction'
import { errorText } from '@/shared/utils/error'
import type { Scene, CreationAsset, SignedRead } from '@/features/creator/types/creationProduction'

const scene = defineModel<Scene>({ required: true })
const props = defineProps<{
  taskId: string
  assets: CreationAsset[]
  disabled: boolean
  index: number
  total: number
  /** 已保存的故事板；为空表示场景还在草稿里，没有可绑定的版本。 */
  boardId?: string | null
  template?: SceneTemplateView | null
  templateBusy?: boolean
  /** 这一幕累计花掉的模型费用与版本数，由服务端按幕汇总。 */
  templateCost?: SceneCost | null
  /** 生成前必须先解决的问题（例如故事板未保存），由父组件给出原因。 */
  templateHint?: string
}>()
const emit = defineEmits<{ change: []; audio: []; move: [direction: number]; remove: []; subtitle: [file: File]; template: [action: 'generate' | 'rerender' | 'confirm' | 'disable' | 'enable']; repair: [request: string]; voice: [] }>()
const visual = computed(() => props.assets.find(a => a.assetId === scene.value.visualAssetId))
const media = ref<HTMLVideoElement | null>(null), read = ref<SignedRead | null>(null), previewError = ref('')
const body = computed({ get: () => scene.value.body.join('\n'), set: (value: string) => { scene.value.body = value.split('\n').map(s => s.trim()).filter(Boolean);emit('change') } })
let generation = 0
async function refreshPreview() {
  const token = ++generation, assetId = scene.value.visualAssetId, task = props.taskId
  read.value = null;previewError.value = ''
  if (!assetId) return
  try { const result = await readAssetUrl(task, assetId);if (token === generation && task === props.taskId) read.value = result }
  catch (error) { if (token === generation) previewError.value = errorText(error, '素材预览读取失败') }
}
function onPreviewError() {
  if (read.value && Date.parse(read.value.expiresAt) < Date.now() + 5000) void refreshPreview()
  else previewError.value = '素材暂时无法播放，请刷新读取地址后重试'
}
function chooseVisual(event: Event) {
  const id = (event.target as HTMLSelectElement).value || null
  const asset = props.assets.find(a => a.assetId === id)
  if (scene.value.audioMode === 'ORIGINAL' && id !== scene.value.visualAssetId) scene.value.cues = []
  scene.value.visualAssetId = id
  if (asset?.kind === 'VIDEO_CLIP') {
    scene.value.layout = 'VIDEO_CLIP';scene.value.body = [];scene.value.sourceInMs = 0
    scene.value.sourceOutMs = Math.round(Math.round(scene.value.durationMs * 30 / 1000) * 1000 / 30)
  } else if (asset?.kind === 'IMAGE') {
    scene.value.layout = 'IMAGE_CARD';scene.value.body = [];scene.value.sourceInMs = null;scene.value.sourceOutMs = null
  }
  emit('change')
}
function layoutChanged() {
  if (['TITLE_CARD','COMPARE_CARD'].includes(scene.value.layout)) scene.value.visualAssetId = null
  if (!['VIDEO_CLIP','AI_VIDEO'].includes(scene.value.layout)) { scene.value.sourceInMs = null;scene.value.sourceOutMs = null }
  if (['IMAGE_CARD','VIDEO_CLIP','AI_VIDEO'].includes(scene.value.layout)) scene.value.body = []
  if (scene.value.layout === 'AI_VIDEO') { scene.value.visualAssetId = null;scene.value.sourceInMs = 0;scene.value.sourceOutMs = Math.round(Math.round(scene.value.durationMs * 30 / 1000) * 1000 / 30) }
  emit('change')
}
function durationChanged(event: Event) {
  scene.value.durationMs = Math.round(Number((event.target as HTMLInputElement).value) * 1000)
  if (['VIDEO_CLIP','AI_VIDEO'].includes(scene.value.layout)) scene.value.sourceOutMs = (scene.value.sourceInMs ?? 0) + Math.round(Math.round(scene.value.durationMs * 30 / 1000) * 1000 / 30)
  emit('change')
}
function clipStart(event: Event) {
  scene.value.sourceInMs = Math.round(Number((event.target as HTMLInputElement).value) * 1000)
  scene.value.sourceOutMs = scene.value.sourceInMs + Math.round(Math.round(scene.value.durationMs * 30 / 1000) * 1000 / 30)
  if (scene.value.audioMode === 'ORIGINAL') scene.value.cues = []
  emit('change')
}
function mark(end: boolean) {
  if (!media.value) return
  const value = Math.round(media.value.currentTime * 1000)
  if (end) { scene.value.sourceOutMs = value;scene.value.durationMs = Math.max(1, value - (scene.value.sourceInMs ?? 0)) }
  else { scene.value.sourceInMs = value;scene.value.sourceOutMs = value + Math.round(Math.round(scene.value.durationMs * 30 / 1000) * 1000 / 30) }
  if (scene.value.audioMode === 'ORIGINAL') scene.value.cues = []
  emit('change')
}
function playRange() { if (media.value) { media.value.currentTime = (scene.value.sourceInMs ?? 0) / 1000;void media.value.play().catch(() => { previewError.value = '浏览器未能开始播放，请使用播放器控件重试' }) } }
function stopAtEnd() { if (media.value && scene.value.sourceOutMs != null && media.value.currentTime * 1000 >= scene.value.sourceOutMs) media.value.pause() }
function audioChanged() {
  scene.value.narrationAssetId = null;scene.value.cues = []
  emit('audio');emit('change')
}
function recordingChanged() { scene.value.cues = [];emit('change') }
function subtitleChanged(event: Event) { const input = event.target as HTMLInputElement;const file = input.files?.[0];input.value = '';if (file) emit('subtitle', file) }
watch(() => [props.taskId, scene.value.visualAssetId], () => { void refreshPreview() }, { immediate: true })

/** 模板状态只描述事实：能不能用、为什么不能用，判定在服务端。 */
const templateLabel = computed(() => {
  const row = props.template
  if (!row) return '未生成'
  // 内容没改的幕会继续用同任务旧故事板版本的动画：它确实在整片里生效，不能标成「未生成」。
  if (row.bound && row.assetReady && !row.currentRevision) return '已接入整片（沿用旧版本）'
  if (!row.currentRevision) return '故事板已改版，需重新生成'
  if (row.status === 'GENERATING') return '生成中'
  if (row.status === 'FAILED') return '生成失败'
  if (row.status === 'DISABLED') return '已停用'
  if (!row.assetReady) return '成片缺失'
  if (row.status === 'ACCEPTED') return '已接入整片'
  if (row.status === 'WARNING') return '待确认（有警告）'
  if (row.status === 'GENERATED') return '待确认（未检查）'
  return row.status
})
const templateTone = computed(() => {
  const row = props.template
  if (!row) return 'idle'
  if (row.bound && row.assetReady) return 'ok'
  if (!row.currentRevision) return 'idle'
  if (row.status === 'ACCEPTED') return 'ok'
  if (row.status === 'WARNING') return 'warn'
  if (row.status === 'GENERATED') return 'warn'
  if (row.status === 'FAILED') return 'error'
  if (row.status === 'DISABLED' || row.status === 'GENERATING') return 'idle'
  return 'idle'
})
const templateDetail = computed(() => {
  const row = props.template
  if (!row) return ''
  const issues = [...(row.visionIssues ?? []), ...(row.qualityIssues ?? [])]
  if (row.failureMessage) return row.failureMessage
  if (issues.length) return issues.slice(0, 2).join('；')
  if (row.status !== 'DISABLED' && row.durationMs) {
    const parts = [`${row.frameCount} 帧`, `${(row.elapsedMs / 1000).toFixed(0)} 秒`, `${row.attempts} 轮`]
    if (row.generationMode === 'AGENT') parts.push(`Agent ${row.agentRounds} 轮决策`)
    if (row.costCny > 0) parts.push(`本版 ¥${row.costCny.toFixed(2)}`)
    return parts.join(' · ')
  }
  return ''
})
/** 按幕累计：重试与多版本都算在这一幕上，避免「只看到一个版本就以为只花了一次」。 */
const templateSpend = computed(() => {
  const cost = props.templateCost
  if (!cost || cost.costCny <= 0) return ''
  return `本幕累计 ¥${cost.costCny.toFixed(2)} · ${cost.versions} 个版本 · ${Math.round(cost.elapsedMs / 1000)} 秒`
})
const templateBlocked = computed(() => props.disabled || props.templateBusy || Boolean(props.templateHint))
/** 定向修改：输入留在本组件，父组件只收已确认的那句话。 */
const repairText = ref('')
const repairReady = computed(() => repairText.value.trim().length >= 4 && !templateBlocked.value)
function submitRepair() {
  if (!repairReady.value) return
  emit('repair', repairText.value.trim())
  repairText.value = ''
}
onBeforeUnmount(() => { generation++ })
</script>

<template>
  <article class="creation-scene">
    <header><strong>场景 {{ index + 1 }}</strong><span>{{ (scene.durationMs / 1000).toFixed(2) }} 秒</span><div class="scene-order"><button type="button" :disabled="disabled || index === 0" aria-label="上移场景" @click="emit('move', -1)">上移</button><button type="button" :disabled="disabled || index === total - 1" aria-label="下移场景" @click="emit('move', 1)">下移</button><button type="button" :disabled="disabled || total <= 1" @click="emit('remove')">删除</button></div></header>
    <div class="scene-columns">
      <div class="scene-picture">
        <video v-if="read && visual?.kind === 'VIDEO_CLIP'" ref="media" :src="read.url" controls preload="metadata" @error="onPreviewError" @timeupdate="stopAtEnd"></video>
        <img v-else-if="read && visual?.kind === 'IMAGE'" :src="read.url" alt="当前场景素材" @error="onPreviewError" />
        <div v-else class="scene-text-preview"><strong>{{ scene.title }}</strong><p v-for="(line, n) in scene.body" :key="n">{{ line }}</p><small v-if="scene.layout === 'AI_VIDEO'">画面将按描述生成</small></div>
        <p v-if="previewError" role="alert">{{ previewError }} <button type="button" @click="refreshPreview">刷新预览</button></p>
        <div v-if="visual?.kind === 'VIDEO_CLIP'" class="scene-range"><button type="button" @click="playRange">播放选段</button><button type="button" :disabled="disabled" @click="mark(false)">设为起点</button><button type="button" :disabled="disabled" @click="mark(true)">设为终点</button></div>
      </div>
      <fieldset :disabled="disabled" class="scene-fields">
        <label>场景标题<input v-model="scene.title" maxlength="60" @input="emit('change')" /></label>
        <label>画面形式<select v-model="scene.layout" @change="layoutChanged"><option value="TITLE_CARD">文字卡</option><option value="IMAGE_CARD">图片</option><option value="SPLIT_CARD">图文并排</option><option value="COMPARE_CARD">双栏对比</option><option value="VIDEO_CLIP">自有视频</option><option value="AI_VIDEO">AI 视频</option></select></label>
        <label v-if="['IMAGE_CARD','SPLIT_CARD','VIDEO_CLIP'].includes(scene.layout)">画面素材<select :value="scene.visualAssetId ?? ''" @change="chooseVisual"><option value="">请选择已准备素材</option><option v-for="asset in assets.filter(a => ['IMAGE','VIDEO_CLIP'].includes(a.kind))" :key="asset.assetId" :value="asset.assetId">{{ asset.fileName }}</option></select></label>
        <label>时长（秒）<input type="number" :value="scene.durationMs / 1000" min="0.034" max="30" step="0.001" @change="durationChanged" /></label>
        <label v-if="scene.layout === 'VIDEO_CLIP'">截取起点（秒）<input type="number" :value="(scene.sourceInMs ?? 0) / 1000" min="0" step="0.001" @change="clipStart" /><small>终点 {{ ((scene.sourceOutMs ?? 0) / 1000).toFixed(3) }} 秒</small></label>
        <label>画面适配<select v-model="scene.fit" @change="emit('change')"><option value="CONTAIN">完整显示</option><option value="COVER">铺满并居中裁切</option></select></label>
        <label v-if="['TITLE_CARD','SPLIT_CARD','COMPARE_CARD'].includes(scene.layout)" class="wide">屏幕正文（每行一项）<textarea v-model="body" rows="3" placeholder="最多四项；双栏对比需要两项"></textarea></label>
        <label v-if="scene.layout === 'AI_VIDEO'" class="wide">画面描述<textarea v-model="scene.visualPrompt" maxlength="600" rows="3" @input="emit('change')"></textarea></label>
        <label>声音来源<select v-model="scene.audioMode" @change="audioChanged"><option value="TTS">AI 配音</option><option value="NARRATION">自己的录音</option><option value="ORIGINAL" :disabled="!['VIDEO_CLIP'].includes(scene.layout)">保留片段原声</option><option value="NO_DIALOGUE">无对白</option></select></label>
        <label v-if="scene.audioMode === 'NARRATION'">录音素材<select v-model="scene.narrationAssetId" @change="recordingChanged"><option :value="null">请选择录音</option><option v-for="asset in assets.filter(a => a.kind === 'NARRATION' && !(a.metadata?.generated))" :key="asset.assetId" :value="asset.assetId">{{ asset.fileName }}</option></select></label>
        <label v-if="scene.audioMode === 'TTS'" class="wide">旁白文稿<textarea v-model="scene.narration" maxlength="1000" rows="3" @input="emit('change')"></textarea></label>
        <div class="wide scene-subtitle"><span>{{ scene.cues.length }} 条字幕</span><label class="file-button">导入字幕<input type="file" accept=".srt" @change="subtitleChanged" /></label></div>
      </fieldset>
    </div>
    <div v-if="boardId" class="scene-template">
      <div class="scene-template-state">
        <strong>代码动画</strong>
        <span :class="['scene-template-tone', templateTone]">{{ templateLabel }}</span>
        <small v-if="templateDetail">{{ templateDetail }}</small>
        <small v-if="templateSpend">{{ templateSpend }}</small>
        <small v-if="templateHint">{{ templateHint }}</small>
      </div>
      <div class="scene-template-actions">
        <button type="button" :disabled="templateBlocked" @click="emit('template', 'generate')">
          {{ template && template.currentRevision && template.status !== 'DISABLED' ? '重新生成' : '生成动画' }}
        </button>
        <button
          v-if="template && !['FAILED', 'GENERATING', 'DISABLED'].includes(template.status)"
          type="button"
          :disabled="templateBlocked"
          @click="emit('template', 'rerender')"
        >
          只重渲这一幕
        </button>
        <button
          v-if="template && template.status === 'WARNING' || template && template.status === 'GENERATED'"
          type="button"
          :disabled="templateBlocked"
          @click="emit('template', 'confirm')"
        >
          确认使用
        </button>
        <button
          v-if="template && !['DISABLED', 'FAILED', 'GENERATING'].includes(template.status)"
          type="button"
          :disabled="templateBlocked"
          @click="emit('template', 'disable')"
        >
          停用
        </button>
        <button
          v-if="template && template.status === 'DISABLED'"
          type="button"
          :disabled="templateBlocked"
          @click="emit('template', 'enable')"
        >
          重新启用
        </button>
      </div>
      <div v-if="template && !['FAILED', 'GENERATING', 'DISABLED'].includes(template.status)" class="scene-repair">
        <input
          v-model="repairText"
          maxlength="2000"
          placeholder="说一句要改什么，例如：箭头速度放慢，标签改成「重传」"
          @keyup.enter="submitRepair"
        />
        <button type="button" :disabled="!repairReady" @click="submitRepair">按这句话改</button>
      </div>
      <div v-if="scene.audioMode === 'TTS'" class="scene-repair">
        <button type="button" :disabled="templateBlocked" @click="emit('voice')">只重配这一幕</button>
        <small>只重做这一幕的配音，不动画面；会生成故事板新版本</small>
      </div>
    </div>
  </article>
</template>

<style scoped>
.creation-scene{border-top:1px solid var(--border);padding:22px 0}.creation-scene header,.scene-order,.scene-range,.scene-subtitle{display:flex;align-items:center;gap:10px}.creation-scene header>span,small{color:var(--muted);font-size:var(--fs-xs)}.scene-order{margin-left:auto}.scene-columns{display:grid;grid-template-columns:minmax(180px,.8fr) minmax(260px,1.2fr);gap:22px;margin-top:14px}.scene-picture img,.scene-picture video,.scene-text-preview{width:100%;aspect-ratio:16/9;object-fit:contain;border-radius:var(--r-sm);background:var(--surface-soft,#f6f7f9)}.scene-text-preview{display:flex;box-sizing:border-box;flex-direction:column;justify-content:center;padding:24px;gap:6px}.scene-text-preview strong{font-size:var(--fs-lg)}.scene-text-preview p{margin:0}.scene-fields{display:grid;grid-template-columns:1fr 1fr;gap:12px;margin:0;padding:0;border:0;min-width:0}.scene-fields label{display:grid;gap:6px;min-width:0;font-size:var(--fs-sm)}.wide{grid-column:1/-1}input,select,textarea{box-sizing:border-box;width:100%;min-width:0;padding:9px 10px;border:1px solid var(--border);border-radius:var(--r-xs);background:var(--surface,#fff);color:var(--ink);font:inherit}textarea{resize:vertical}button,.file-button{padding:7px 10px;border:1px solid var(--border);border-radius:var(--r-xs);background:var(--surface,#fff);color:var(--ink);font:inherit;font-size:var(--fs-xs);cursor:pointer}button:disabled,fieldset:disabled{opacity:.6;cursor:default}.file-button{position:relative}.file-button input{position:absolute;inset:0;width:100%;height:100%;opacity:0;cursor:pointer}.scene-range{margin-top:8px;flex-wrap:wrap}.scene-subtitle{justify-content:space-between}.scene-template{display:flex;flex-wrap:wrap;gap:10px;align-items:center;justify-content:space-between;margin-top:12px;padding:10px 12px;border:1px solid var(--border);border-radius:var(--r-xs);background:var(--surface-soft,#f6f7f9)}.scene-repair{display:flex;flex-wrap:wrap;align-items:center;gap:8px;width:100%;margin-top:8px}.scene-repair input{flex:1 1 260px;min-width:0;padding:8px 10px;border:1px solid var(--border);border-radius:var(--r-xs);background:var(--surface,#fff);color:var(--ink);font:inherit;font-size:var(--fs-xs)}.scene-template-state{display:flex;flex-wrap:wrap;align-items:center;gap:8px;min-width:0}.scene-template-actions{display:flex;gap:8px;flex-wrap:wrap}.scene-template-tone{padding:2px 8px;border-radius:999px;font-size:var(--fs-xs);border:1px solid var(--border);color:var(--muted)}.scene-template-tone.ok{color:#0f7a4d;border-color:#0f7a4d55}.scene-template-tone.warn{color:#a4661a;border-color:#a4661a55}.scene-template-tone.error{color:#b3261e;border-color:#b3261e55}button:focus-visible,input:focus-visible,select:focus-visible,textarea:focus-visible,.file-button:focus-within{outline:3px solid var(--accent-ring);outline-offset:2px}@media(max-width:800px){.scene-columns{grid-template-columns:1fr}.scene-picture{max-width:500px}}@media(max-width:480px){.scene-fields{grid-template-columns:1fr}.creation-scene header{flex-wrap:wrap}.scene-order{margin-left:0}.wide{grid-column:auto}}
</style>
