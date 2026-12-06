<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useCreatorWorkspaceShell } from '@/features/creator/composables/useCreatorWorkspaceContext'
import { useAutomaticProduction } from '@/features/creator/composables/useAutomaticProduction'
import CreationSceneEditor from './CreationSceneEditor.vue'
import CreationVersionCompare from './CreationVersionCompare.vue'
import CreatorStageState from './CreatorStageState.vue'
import type { CreationAsset, Scene, AudioBed, Execution } from '@/features/creator/types/creationProduction'
import type { SceneTemplateView, SceneCost, SceneCoverage } from '@/features/creator/api/creationProduction'
import {
  creationKey,
  assetDeletionImpact,
  deleteReadyAsset,
  readSceneTemplates,
  readSceneCosts,
  readSceneCoverage,
  quoteAnimationRun,
  startAnimationRun,
  readAnimationRun,
  readActiveAnimationRun,
  resumeAnimationRun,
  cancelAnimationRun,
  confirmAnimationCost,
  readLatestAnimationRevision,
  estimateVoice,
  startVoice,
  readVoicePreparation,
  rerenderScene,
  confirmSceneTemplate,
  disableSceneTemplate,
  enableSceneTemplate,
} from '@/features/creator/api/creationProduction'
import type { AnimationRunView } from '@/features/creator/api/creationProduction'
import { errorText } from '@/shared/utils/error'

const emit = defineEmits<{ changed: [] }>()
const { selectedTaskId, selectedTask, suggestion, currentDraftVideo, refreshCurrentDraftVideo } =
  useCreatorWorkspaceShell()
const p = useAutomaticProduction(
  selectedTaskId,
  () => {
    emit('changed')
    void refreshCurrentDraftVideo(selectedTaskId.value)
  },
  () => ({
    topic: selectedTask.value?.taskName?.slice(0, 200) ?? '',
    coreMessage: suggestion.value?.contentSummary?.slice(0, 500) ?? '',
    audience: suggestion.value?.audienceProfile?.slice(0, 200) ?? '',
  }),
)
const {
  form,
  available,
  loading,
  busy,
  error,
  notice,
  runtime,
  brief,
  board,
  boards,
  scenes,
  dirty,
  budget,
  locked,
  briefDirty,
  readyAssets,
  preparation,
  preparationQuote,
  preparationLimit,
  quote,
  executionLimit,
  executions,
  preview,
  timing,
  instruction,
  proposal,
  subtitleSize,
  styleId,
  stylePrompt,
  styleAccent,
  styleRadius,
  styleGrid,
  styleOptions,
} = p
const library = p.library
// 风格三项覆盖：输入先落在本地草稿，点「应用」才写库，避免拖滑块时每一下都发请求。
const accentDraft = ref(styleAccent.value ?? '')
const radiusDraft = ref(styleRadius.value ?? 10)
const gridDraft = ref(styleGrid.value ?? 0.06)
watch([styleAccent, styleRadius, styleGrid], ([accent, radius, grid]) => {
  accentDraft.value = accent ?? ''
  radiusDraft.value = radius ?? 10
  gridDraft.value = grid ?? 0.06
})
const stylePreviewVars = computed(() => ({
  '--preview-accent': accentDraft.value || '#f0c56d',
  '--preview-radius': `${radiusDraft.value}px`,
  '--preview-grid-alpha': String(gridDraft.value),
}))
const applyStyleOverrides = () =>
  p.saveStyle(
    styleId.value,
    stylePrompt.value,
    accentDraft.value || null,
    radiusDraft.value,
    gridDraft.value,
  )
const resetStyleOverrides = () => p.saveStyle(styleId.value, stylePrompt.value, null, null, null)
const uploadKind = ref<CreationAsset['kind']>('IMAGE'),
  fileInput = ref<HTMLInputElement | null>(null)
const showBrief = ref(false)
const showTiming = ref(true)
watch(timing, (value) => {
  if (value) showTiming.value = true
})
const sceneDrawerOpen = ref(false)
// 逐幕的代码动画：状态从服务端读，操作只发一次请求，不做本地推测。
const sceneTemplates = ref<SceneTemplateView[]>([])
const sceneCosts = ref<SceneCost[]>([])
const templateBusyScene = ref<string | null>(null)
const templateError = ref('')
// 整片画面来源：0 幕就意味着这一片全是文字卡，必须在开始制作前说清楚。
const screenCoverage = ref<SceneCoverage | null>(null)
/**
 * 思考档位：AUTO 起步 low、必要时 high；low/high/max 是固定档，作者选了什么就照做。
 * 页面不再默认写死 high——那等于替作者多花钱。
 */
const effort = ref<'AUTO' | 'LOW' | 'HIGH' | 'MAX'>('AUTO')
const screenBusy = ref(false)
const screenNote = ref('')
/**
 * 一次运行的状态快照。进度只来自服务端持久状态：刷新、换标签页、网络抖动都不会重新提交，
 * 也不会因为同步接口超时变成第二次付费调用。
 */
const screenRun = ref<AnimationRunView | null>(null)
/** 配音进度单独一条：它发生在故事板抽屉里，不能写到外面那块进度提示上。 */
const voiceNote = ref('')
const screenBeat = ref(0)
let screenTimer: ReturnType<typeof setInterval> | null = null
let screenBeatTimer: ReturnType<typeof setInterval> | null = null
/**
 * PAUSED 不是结束：它还能继续。把它当终态，页面就丢掉 runId，
 * 用户既没有「继续」也没有「取消」，重新提交还会撞上同一份输入。
 */
const runTerminal = (status: string) =>
  ['COMPLETED', 'FAILED', 'CANCELLED', 'BUDGET_EXCEEDED'].includes(status)
const runPaused = (status: string) => status === 'PAUSED'
const runSettled = (status: string) => runTerminal(status) || runPaused(status)
const sceneTerminal = (status: string) =>
  ['SUCCEEDED', 'NEEDS_CONFIRMATION', 'FAILED', 'CANCELLED'].includes(status)
const phaseLabels: Record<string, string> = {
  PREPARE: '准备本幕上下文',
  RESOURCE: '读取技能与组件',
  AUTHOR: '模型正在写画面代码',
  VERIFY: '确定性检查与抽帧',
  DIAGNOSE: '定位问题',
  REPAIR: '按问题局部修复',
  FINALIZE: '渲染并登记这一版',
  DONE: '本幕结束',
}
const screenQueue = computed(() => {
  const run = screenRun.value
  if (!run || !run.scenes.length) return null
  const done = run.scenes.filter((scene) => sceneTerminal(scene.status)).length
  return {
    index: Math.min(done, run.scenes.length),
    total: run.scenes.length,
    sceneId: run.currentSceneId || run.scenes[Math.min(done, run.scenes.length - 1)]?.sceneId || '',
  }
})
const screenRatio = computed(() => {
  const queue = screenQueue.value
  if (!queue || !queue.total) return 0
  return Math.min(100, Math.max(0, (queue.index / queue.total) * 100))
})
/** 秒数用本地时间补足两次轮询之间的空档，读数才不会一秒一跳。 */
const screenSeconds = computed(() => {
  screenBeat.value
  const run = screenRun.value
  if (!run?.updateTime) return 0
  const updated = new Date(run.updateTime).getTime()
  if (Number.isNaN(updated)) return 0
  return Math.max(0, Math.round((Date.now() - updated) / 1000))
})
const screenProgressText = computed(() => {
  const run = screenRun.value
  const queue = screenQueue.value
  if (!run || !queue) return ''
  const current = run.scenes.find((scene) => scene.sceneId === run.currentSceneId)
  const parts = [`第 ${Math.min(queue.index + 1, queue.total)}/${queue.total} 幕`, phaseLabels[run.phase] || run.phase]
  if (current && current.authorCalls + current.repairCalls > 0)
    parts.push(`已写 ${current.authorCalls + current.repairCalls} 次`)
  parts.push(`${screenSeconds.value}s`)
  return parts.join(' · ')
})
const screenStageDetail = computed(() => {
  const run = screenRun.value
  if (!run) return ''
  const current = run.scenes.find((scene) => scene.sceneId === run.currentSceneId)
  if (current?.reason) return current.reason
  const counts = run.scenes.reduce(
    (acc, scene) => {
      if (scene.status === 'SUCCEEDED') acc.ok += 1
      else if (scene.status === 'NEEDS_CONFIRMATION') acc.review += 1
      else if (scene.status === 'FAILED') acc.failed += 1
      return acc
    },
    { ok: 0, review: 0, failed: 0 },
  )
  return `已通过 ${counts.ok} · 待确认 ${counts.review} · 失败 ${counts.failed}`
})
/** 待核实金额：大于 0 就必须提供确认入口，否则会话会被永久阻断。 */
const unknownCost = computed(() => Number(screenRun.value?.budget?.unknownCny ?? 0))
/** 费用分三类展示：已结算、已预留、待核实；未知不为零，也不能被当成 0。 */
const screenBudgetText = computed(() => {
  const budget = screenRun.value?.budget
  if (!budget) return ''
  const parts = [`已结算 ¥${money(budget.settledCny)}`]
  if (Number(budget.reservedCny) > 0) parts.push(`预留 ¥${money(budget.reservedCny)}`)
  if (Number(budget.unknownCny) > 0) parts.push(`待核实 ¥${money(budget.unknownCny)}`)
  parts.push(`授权 ¥${money(budget.authorizedCny)}`)
  return parts.join(' · ')
})
function stopRunPoll() {
  if (screenTimer) clearInterval(screenTimer)
  if (screenBeatTimer) clearInterval(screenBeatTimer)
  screenTimer = null
  screenBeatTimer = null
}
onBeforeUnmount(stopRunPoll)
/** 轮询一个运行直到终态；切任务或切故事板立刻停，旧结果不覆盖新页面。 */
async function followRun(task: string, boardId: string, runId: string) {
  stopRunPoll()
  screenRun.value = await readAnimationRun(task, runId)
  screenBeatTimer = setInterval(() => {
    screenBeat.value += 1
  }, 500)
  await new Promise<void>((resolve) => {
    const read = () => {
      void readAnimationRun(task, runId)
        .then((view) => {
          if (task !== selectedTaskId.value || board.value?.storyboardId !== boardId) {
            stopRunPoll()
            resolve()
            return
          }
          screenRun.value = view
          screenBeat.value += 1
          // 暂停不会再自己变：停止轮询，但保留 run 供页面显示「继续 / 取消」。
          if (runSettled(view.status)) {
            stopRunPoll()
            resolve()
          }
        })
        .catch(() => {
          // 读不到状态不算失败：下一次轮询继续，不重新提交生成。
        })
    }
    read()
    screenTimer = setInterval(read, 1500)
  })
}
/** 确认待核实费用：阻断必须有人工出口，否则这个视频的动画会永久停在「待核实」。 */
async function confirmScreenCost(charged: boolean) {
  const run = screenRun.value
  if (!run) return
  try {
    const result = await confirmAnimationCost(selectedTaskId.value, run.runId, charged)
    screenRun.value = result.run
    screenNote.value = result.count
      ? `已确认 ${result.count} 笔待核实费用${charged ? `，按上限计入 ¥${money(result.amount)}` : '，确认未计费'}。可点「继续」接着跑。`
      : '没有待核实的费用，可以直接继续'
  } catch (error) {
    screenNote.value = errorText(error, '确认费用失败')
  }
}

/** 续跑：沿用同一个运行、同一份授权与已产出的幕，不新建、不重复计费。 */
async function resumeScreenRun() {
  const current = board.value
  const run = screenRun.value
  if (!current || !run || screenBusy.value) return
  screenBusy.value = true
  screenNote.value = ''
  try {
    const view = await resumeAnimationRun(selectedTaskId.value, run.runId)
    screenRun.value = view
    await followRun(selectedTaskId.value, current.storyboardId, view.runId)
    if (screenRun.value && runPaused(screenRun.value.status))
      screenNote.value = `仍然暂停：${screenRun.value.stopReason || '需要处理后才能继续'}`
    else screenNote.value = '继续完成。画面变了，请重新查看制作范围。'
    await refreshCoverage()
    await refreshSceneTemplates()
  } catch (error) {
    screenNote.value = errorText(error, '继续生成失败')
  } finally {
    stopRunPoll()
    screenBusy.value = false
  }
}

/**
 * 定向修改：基于当前版本改一句，而不是整幕重写。
 * 基准版本由服务端给出，页面不猜：拿旧板的代码当基准会把旧文案补丁回来。
 */
async function repairScene(sceneId: string, request: string) {
  const current = board.value
  if (!current) return
  templateError.value = ''
  const text = request.trim()
  if (text.length < 4) {
    templateError.value = '先写清楚要改什么，例如「箭头速度放慢，标签改成重传」'
    return
  }
  templateBusyScene.value = sceneId
  try {
    const base = await readLatestAnimationRevision(
      selectedTaskId.value,
      current.storyboardId,
      sceneId,
    )
    if (!base?.revisionId) {
      templateError.value = '这一幕还没有可修改的版本，先生成一次动画再来改'
      return
    }
    const sceneQuote = await quoteAnimationRun(selectedTaskId.value, current.storyboardId, 1)
    if (!(sceneQuote.maxAdditionalCostCny > 0)) throw new Error('任务预算已用尽或无法确认可用余额')
    const accepted = await startAnimationRun(
      selectedTaskId.value,
      current.storyboardId,
      {
        expectedStoryboardRevision: current.revision,
        mode: 'REPAIR',
        sceneIds: [sceneId],
        effortPolicy: effort.value,
        maxAdditionalCostCny: sceneQuote.maxAdditionalCostCny,
        changeRequest: text,
        baseRevisionId: base.revisionId,
      },
      creationKey(),
    )
    screenBusy.value = true
    await followRun(selectedTaskId.value, current.storyboardId, accepted.runId)
    const run = screenRun.value
    const failedScene = run?.scenes.find((scene) => scene.status === 'FAILED')
    const review = run?.scenes.some((scene) => scene.status === 'NEEDS_CONFIRMATION') ?? false
    screenNote.value =
      run && runPaused(run.status)
        ? `修改已暂停：${run.stopReason || '需要确认后继续'}`
        : failedScene
          ? `修改没有通过：${failedScene.reason || '检查未通过'}`
          : review
            ? '改好了，需要你确认后才会接入整片'
            : '改好了。画面变了，请重新查看制作范围。'
    await refreshCoverage()
    await refreshSceneTemplates()
  } catch (error) {
    templateError.value = errorText(error, '定向修改失败')
  } finally {
    stopRunPoll()
    templateBusyScene.value = null
    screenBusy.value = false
  }
}

/** 配音任务的状态取值与动画不同，单独判一次，避免把「完成」当成「还在跑」。 */
const voiceTerminal = (status: string) =>
  ['COMPLETED', 'FAILED', 'CANCELLED', 'BUDGET_EXCEEDED'].includes(status)

/**
 * 只重配这一幕：先按单幕估算拿授权金额，再提交配音运行。
 * 配音会生成本故事板的新版本，完成后统一刷新，别让作者以为改的是旧版。
 */
async function rerenderSceneVoice(sceneId: string) {
  const current = board.value
  if (!current) return
  templateError.value = ''
  voiceNote.value = ''
  templateBusyScene.value = sceneId
  try {
    const estimate = await estimateVoice(selectedTaskId.value, current.storyboardId, [sceneId])
    if (estimate.blockers?.length) throw new Error(estimate.blockers[0])
    if (!estimate.configured) throw new Error('配音供应商尚未配置，不能发起付费调用')
    const amount = Number(estimate.estimatedMaxAdditionalCostCny)
    if (!(amount > 0)) throw new Error('配音估算金额异常，已停止提交')
    const started = await startVoice(
      selectedTaskId.value,
      current.storyboardId,
      {
        expectedWorkspaceRevision: Number(runtime.value?.workspaceRevision ?? 0),
        maxAdditionalCostCny: amount,
        sceneIds: [sceneId],
      },
      creationKey(),
    )
    voiceNote.value = `正在重配这一幕（估算上限 ¥${amount.toFixed(2)}）…`
    // 配音是异步任务，但页面不能无限等：15 分钟还没有结论就交回作者，别让按钮一直锁着。
    const deadline = Date.now() + 15 * 60_000
    for (;;) {
      if (Date.now() > deadline) throw new Error('配音超过 15 分钟仍未完成，已停止等待；可稍后刷新查看结果')
      const view = await readVoicePreparation(selectedTaskId.value, started.runId)
      const ready = view.scenes.filter((scene) => scene.status === 'READY').length
      voiceNote.value = `重配配音：${view.runStage || '处理中'} · ${ready}/${view.scenes.length} 幕`
      if (voiceTerminal(view.runStatus)) {
        if (view.runStatus !== 'COMPLETED')
          throw new Error(`配音${view.runStatus === 'CANCELLED' ? '已取消' : '失败'}，未改动故事板`)
        if (view.requiresUserDecision)
          throw new Error('配音时长与画面不一致，需要先处理时长建议；故事板已生成新版本')
        break
      }
      await new Promise((resolve) => setTimeout(resolve, 2000))
    }
    // 配音会生成故事板新版本：强制重载，页面才会切到新板上，而不是继续显示旧板。
    await p.refresh(false, true)
    voiceNote.value = '这一幕已重新配音，故事板生成了新版本，画面与字幕按新时长重算。'
  } catch (error) {
    templateError.value = errorText(error, '重配这一幕失败')
  } finally {
    templateBusyScene.value = null
  }
}

async function refreshCoverage() {
  const current = board.value
  if (!current) {
    screenCoverage.value = null
    return
  }
  try {
    screenCoverage.value = await readSceneCoverage(selectedTaskId.value, current.storyboardId)
  } catch {
    screenCoverage.value = null
  }
}
/** 页面刷新后恢复：有活动运行就直接接着看它的状态，不再发一次生成请求。 */
async function restoreScreenRun() {
  const current = board.value
  if (!current) return
  try {
    const active = await readActiveAnimationRun(selectedTaskId.value, current.storyboardId)
    if (!active || !active.runId || runTerminal(active.status)) return
    screenBusy.value = true
    screenNote.value = '恢复上次未完成的动画生成，沿用同一个会话'
    await followRun(selectedTaskId.value, current.storyboardId, active.runId)
    if (screenRun.value && runPaused(screenRun.value.status))
      screenNote.value = `上次运行已暂停：${screenRun.value.stopReason || '需要确认后继续'}。可点「继续」接着跑，或取消这次。`
    await refreshCoverage()
    await refreshSceneTemplates()
  } catch {
    // 没有活动运行是正常状态。
  } finally {
    screenBusy.value = false
  }
}
/**
 * 一次性补齐缺失幕。整批只提交一次：服务端按分镜顺序逐幕推进，
 * 浏览器不再用 for 循环维持任务，关掉页面也不会中断。
 */
async function generateMissingScreens() {
  const current = board.value
  const missing = [...(screenCoverage.value?.missing ?? [])]
  if (!current || !missing.length || screenBusy.value) return
  screenBusy.value = true
  screenNote.value = ''
  try {
    const batchQuote = await quoteAnimationRun(selectedTaskId.value, current.storyboardId, missing.length)
    if (!(batchQuote.maxAdditionalCostCny > 0)) {
      screenNote.value = '任务预算已用尽或无法确认可用余额，先调整预算再来补齐画面'
      return
    }
    const accepted = await startAnimationRun(
      selectedTaskId.value,
      current.storyboardId,
      {
        expectedStoryboardRevision: current.revision,
        mode: 'FILL_MISSING',
        sceneIds: missing,
        effortPolicy: effort.value,
        maxAdditionalCostCny: batchQuote.maxAdditionalCostCny,
      },
      creationKey(),
    )
    await followRun(selectedTaskId.value, current.storyboardId, accepted.runId)
    const run = screenRun.value
    const failed = run?.scenes.filter((scene) => scene.status === 'FAILED').length ?? 0
    const review = run?.scenes.filter((scene) => scene.status === 'NEEDS_CONFIRMATION').length ?? 0
    if (run && runPaused(run.status)) {
      screenNote.value = `已暂停：${run.stopReason || '需要确认后继续'}。已完成 ${run.scenes.filter((scene) => sceneTerminal(scene.status)).length}/${run.scenes.length} 幕，可点「继续」接着跑。`
      await refreshCoverage()
      return
    }
    screenNote.value = failed
      ? `完成，${failed} 幕未通过检查${review ? `，${review} 幕待确认` : ''}`
      : review
        ? `已产出，${review} 幕需要你确认后才会接入整片`
        : '全部补齐。画面变了，请重新查看制作范围再开始。'
    await refreshCoverage()
    if (quote.value) await p.estimate(quote.value.kind)
  } catch (error) {
    screenNote.value = errorText(error, '补齐画面失败')
  } finally {
    stopRunPoll()
    screenBusy.value = false
    await refreshSceneTemplates()
  }
}

const templateHint = computed(() => {
  if (!board.value) return '先准备出故事板版本才能生成动画'
  if (dirty.value) return '先保存故事板修改，避免按旧时长生成'
  if (locked.value) return '当前有制作在进行，结束后才能改动画面'
  return ''
})
/** 每一幕只显示一条：优先当前接入的那个，其次最新一个「不是失败」的版本。 */
const templateOf = (sceneId: string) => {
  const rows = sceneTemplates.value.filter((row) => row.sceneId === sceneId)
  if (!rows.length) return null
  return (
    rows.find((row) => row.bound && row.assetReady) ??
    rows.find((row) => ['ACCEPTED', 'WARNING', 'GENERATED', 'DISABLED'].includes(row.status)) ??
    rows[0]
  )
}
const sceneCostOf = (sceneId: string) =>
  sceneCosts.value.find((row) => row.sceneId === sceneId) ?? null
async function refreshSceneTemplates() {
  const task = selectedTaskId.value
  const current = board.value
  if (!sceneDrawerOpen.value || !current) {
    sceneTemplates.value = []
    sceneCosts.value = []
    return
  }
  try {
    const [rows, costs] = await Promise.all([
      readSceneTemplates(task, current.storyboardId),
      readSceneCosts(task, current.storyboardId).catch(() => [] as SceneCost[]),
    ])
    if (task === selectedTaskId.value && current.storyboardId === board.value?.storyboardId) {
      sceneTemplates.value = rows
      sceneCosts.value = costs
    }
  } catch {
    // 读不到状态不该挡住场景编辑：模板区块显示「未生成」即可。
    sceneTemplates.value = []
    sceneCosts.value = []
  }
}
watch(
  () => [sceneDrawerOpen.value, board.value?.storyboardId, dirty.value],
  () => {
    void refreshSceneTemplates()
  },
)
watch(
  () => board.value?.storyboardId,
  () => {
    void refreshCoverage()
    void restoreScreenRun()
  },
  { immediate: true },
)
async function runSceneTemplate(
  sceneId: string,
  action: 'generate' | 'rerender' | 'confirm' | 'disable' | 'enable',
) {
  const current = board.value
  if (!current || templateHint.value) return
  const row = templateOf(sceneId)
  templateError.value = ''
  templateBusyScene.value = sceneId
  try {
    if (action === 'generate') {
      // 单幕生成与批量补齐走同一个引擎：一次提交、服务端推进、页面只轮询状态。
      const sceneQuote = await quoteAnimationRun(selectedTaskId.value, current.storyboardId, 1)
      if (!(sceneQuote.maxAdditionalCostCny > 0)) throw new Error('任务预算已用尽或无法确认可用余额')
      const accepted = await startAnimationRun(
        selectedTaskId.value,
        current.storyboardId,
        {
          expectedStoryboardRevision: current.revision,
          mode: row ? 'REGENERATE' : 'FILL_MISSING',
          sceneIds: [sceneId],
          effortPolicy: effort.value,
          maxAdditionalCostCny: sceneQuote.maxAdditionalCostCny,
        },
        creationKey(),
      )
      await followRun(selectedTaskId.value, current.storyboardId, accepted.runId)
    } else if (action === 'rerender') {
      // 重渲默认 REUSE/AUTO：有冻结代码就不重新生成，也就不会产生模型费用。
      const result = (await rerenderScene(
        selectedTaskId.value,
        current.storyboardId,
        sceneId,
        'AUTO',
        effort.value === 'AUTO' ? undefined : effort.value.toLowerCase(),
      )) as unknown as { code?: string; runId?: string }
      // 兼容入口 25 秒内没跑完会返回 202：这里接着看同一个运行，不重新提交。
      if (result?.code === 'RUN_IN_PROGRESS' && result.runId)
        await followRun(selectedTaskId.value, current.storyboardId, result.runId)
    } else if (row) {
      if (action === 'confirm')
        await confirmSceneTemplate(selectedTaskId.value, current.storyboardId, row.templateId)
      if (action === 'disable')
        await disableSceneTemplate(selectedTaskId.value, current.storyboardId, row.templateId)
      if (action === 'enable')
        await enableSceneTemplate(selectedTaskId.value, current.storyboardId, row.templateId)
    }
    await refreshSceneTemplates()
  } catch (error) {
    templateError.value = errorText(error, '代码动画操作失败')
  } finally {
    templateBusyScene.value = null
  }
}
const productionView = ref<'canvas' | 'monitor'>('canvas')
// 删除只回收产物并从列表移除，费用流水保留；不可撤销，因此在行内做二次确认。
// 不用 window.confirm：浏览器勾选“阻止此页面创建更多对话框”后它会直接返回 false，
// 表现为点击删除毫无反应，也没有任何错误提示。
const confirmingDelete = ref<string | null>(null)
async function removeExecution(execution: Execution) {
  if (confirmingDelete.value !== execution.executionId) {
    confirmingDelete.value = execution.executionId
    return
  }
  confirmingDelete.value = null
  await p.remove(execution)
}
const shortTime = (value: string) => {
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return ''
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`
}
function openBriefEditor() {
  showBrief.value = true
  productionView.value = 'canvas'
}
const briefComplete = computed(() =>
  Boolean(form.topic.trim() && form.coreMessage.trim() && form.audience.trim()),
)
const latestExecution = computed(() => executions.value[0] ?? null)
/** 质量门结果：成片渲染时算好，这里只负责说清楚「哪里需要修」。 */
const latestQuality = computed(() => {
  const execution = latestExecution.value
  if (!execution || execution.status !== 'COMPLETED') return null
  const issues = execution.quality ?? []
  // 旧执行没有这一段：既没有通过标记也没有问题，视为「未检查」而不显示。
  if (!execution.qualityPassed && !issues.length) return null
  return {
    passed: execution.qualityPassed === true,
    issues,
    errors: issues.filter((issue) => issue.severity === 'error'),
  }
})
// 停在“需要处理”的那次制作会锁住整页；采纳时长建议前必须先把它收尾。
const waitingExecution = computed(
  () => executions.value.find((e) => e.status === 'WAITING_USER') ?? null,
)
const preparationRunning = computed(
  () =>
    !!preparation.value &&
    !['COMPLETED', 'CANCELLED', 'FAILED'].includes(preparation.value.run.status),
)
// 右栏只讲两件事：故事板准备到哪一步，视频制作到哪一步。
const preparationStep = computed(() => {
  const run = preparation.value?.run
  if (run && run.status === 'FAILED')
    return { tone: 'danger', state: '失败', note: failureHint(run.errorCode) }
  if (run && preparationRunning.value)
    return { tone: 'running', state: '进行中', note: label(run.stage ?? run.status) }
  if (board.value)
    return { tone: 'done', state: '已完成', note: `${scenes.value.length} 个场景已确认` }
  return { tone: 'idle', state: '待开始', note: '确认简报后开始准备脚本与场景' }
})
const makingStep = computed(() => {
  const execution = latestExecution.value
  if (!execution)
    return { tone: 'idle', state: '待开始', title: '视频制作', note: '故事板准备完成后可以开始' }
  const tone =
    execution.status === 'COMPLETED'
      ? 'done'
      : execution.status === 'FAILED'
        ? 'danger'
        : execution.status === 'WAITING_USER'
          ? 'attention'
          : execution.status === 'CANCELLED'
            ? 'idle'
            : 'running'
  const note =
    execution.status === 'COMPLETED'
      ? `已用 ¥${displayMoney(execution.costs.knownCny)}，限额 ¥${displayMoney(execution.maxAdditionalCostCny)}`
      : execution.status === 'WAITING_USER'
        ? waitingReason(execution)
        : runStage(execution) || '正在执行'
  return {
    tone,
    state: label(execution.status),
    title: `视频制作 · ${kindLabel(execution.kind)}`,
    note,
  }
})
const totalDuration = computed(() =>
  Math.round(
    (scenes.value.reduce((sum, s) => sum + Math.round((s.durationMs * 30) / 1000), 0) * 1000) / 30,
  ),
)
// 后端按场景逐条上报体检问题与时长建议，同一句提示会随场景重复出现。
// 展示前按 code + 文案 + 建议时长聚合，并把涉及的场景序号带上，避免刷成十几行。
const groupByScene = (
  items: {
    sceneId?: string | null
    code: string
    message: string
    proposedDurationMs?: number | null
  }[],
) => {
  const groups = new Map<
    string,
    { key: string; message: string; scenes: number[]; durationMs: number | null }
  >()
  for (const item of items) {
    const durationMs = item.proposedDurationMs ?? null
    const key = [item.code, item.message, durationMs ?? ''].join('\u0000')
    const group = groups.get(key) ?? { key, message: item.message, scenes: [], durationMs }
    const ordinal = item.sceneId
      ? scenes.value.findIndex((scene) => scene.id === item.sceneId) + 1
      : 0
    if (ordinal > 0 && !group.scenes.includes(ordinal)) group.scenes.push(ordinal)
    groups.set(key, group)
  }
  return [...groups.values()].map((group) => {
    const ordered = group.scenes.sort((a, b) => a - b)
    const notes: string[] = []
    if (ordered.length) notes.push(`场景 ${ordered.join('、')}`)
    if (group.durationMs != null) notes.push(`建议 ${(group.durationMs / 1000).toFixed(2)} 秒`)
    return {
      key: group.key,
      text: notes.length ? `${group.message}（${notes.join('，')}）` : group.message,
    }
  })
}
const groupedProblems = computed(() => groupByScene(board.value?.check.problems ?? []))
const groupedTiming = computed(() => groupByScene(timing.value?.proposals ?? []))
const money = (amount: unknown) =>
  Number(amount ?? 0)
    .toFixed(6)
    .replace(/0+$/, '')
    .replace(/\.$/, '') || '0'
const labels: Record<string, string> = {
  ACTIVE: '制作中',
  WAITING_USER: '需要处理',
  CANCEL_REQUESTED: '正在停止',
  CANCELLED: '已结束',
  COMPLETED: '已完成',
  QUEUED: '等待执行',
  VOICE: '准备配音与字幕',
  VIDEO: '准备 AI 镜头',
  SAMPLE: '渲染样片',
  FULL: '整片制作与试映',
  RUNNING: '执行中',
  WAITING_DEPENDENCY: '等待媒体处理与试映',
  CREATING: '准备上传会话',
  CREATED: '等待上传',
  UPLOADING: '正在上传',
  UPLOADED: '正在校验',
  VERIFYING: '正在校验',
  PREPARING: '正在准备',
  READY: '可使用',
  FAILED: '失败',
  CANCELLING: '正在取消',
}
const label = (value: string) => labels[value] ?? '处理中'
const kindLabel = (kind: string) =>
  kind === 'SAMPLE' ? '样片' : kind === 'REVISION' ? '修改版' : '整片'
// 阶段与状态经常同义（例如 COMPLETED），同义时不再重复显示一遍。
// 「需要处理」必须说清是哪一类、下一步点哪里，否则只剩一个红点无从下手。
const waitingReasons: Record<string, string> = {
  TIMING_NEEDS_DECISION: '本次制作有细节需要确认，请看下方提示',
  MATERIALS_NEED_ATTENTION: '有素材需要先处理，处理后才能继续',
  COST_UNKNOWN: '有费用待核实，确认后才能继续',
}
function waitingReason(execution: Execution) {
  const code = execution.errorCode ?? execution.run?.errorCode ?? ''
  return waitingReasons[code] ?? execution.message ?? '制作已暂停，需要你确认后继续'
}
const timingPanel = ref<HTMLElement | null>(null)
async function openTiming() {
  await p.checkTiming()
  await nextTick()
  timingPanel.value?.scrollIntoView({ behavior: 'smooth', block: 'center' })
}
function runStage(execution: Execution) {
  const stage = execution.run?.stage ?? execution.stage ?? ''
  if (!stage || stage === execution.status) return ''
  const text = label(stage)
  return text === label(execution.status) ? '' : text
}
const layoutLabels: Record<string, string> = {
  VIDEO_CLIP: '实拍片段',
  AI_VIDEO: 'AI 视频',
  IMAGE_CARD: '图片卡',
  TITLE_CARD: '标题卡',
  COMPARE_CARD: '对比卡',
}
const layoutLabel = (layout: string) => layoutLabels[layout] ?? '文字卡'
// 顶部只保留一个状态，避免「准备中 / 执行中 / 需要处理」同时出现在标题和右栏。
const runningExecution = computed(() =>
  executions.value.find((execution) => !['COMPLETED', 'CANCELLED'].includes(execution.status)),
)
const headingStage = computed(() => {
  if (
    preparation.value &&
    !['COMPLETED', 'CANCELLED', 'FAILED'].includes(preparation.value.run.status)
  ) {
    return { text: '正在准备故事板', tone: 'running' }
  }
  const running = runningExecution.value
  if (running) {
    return {
      text: `${running.kind === 'SAMPLE' ? '样片' : running.kind === 'REVISION' ? '修改版' : '整片'} ${label(running.run?.stage ?? running.stage ?? '')}`,
      tone: running.status === 'WAITING_USER' ? 'attention' : 'running',
    }
  }
  const latest = executions.value[0]
  if (latest) {
    const tone =
      latest.status === 'FAILED' ? 'danger' : latest.status === 'CANCELLED' ? 'idle' : 'done'
    return { text: `${kindLabel(latest.kind)} ${label(latest.status)}`, tone }
  }
  if (board.value) return { text: '故事板待制作', tone: 'ready' }
  return { text: '待确认简报', tone: 'idle' }
})
// 展示金额按可读性收敛到 2 位，只有不足 1 分钱时才保留 4 位。
const displayMoney = (amount: unknown) => {
  const value = Number(amount ?? 0)
  const digits = value > 0 && value < 0.01 ? 4 : 2
  return value.toLocaleString('zh-CN', {
    minimumFractionDigits: digits,
    maximumFractionDigits: digits,
  })
}
const budgetUsedRatio = computed(() => {
  const summary = runtime.value?.budget
  if (!summary || !summary.limitCny) return 0
  const used = summary.knownCny + summary.reservedCny
  return Math.min(100, Math.max(0, Math.round((used / summary.limitCny) * 100)))
})
// 0.2% 在 2px 轨道上只剩一个点，小额支出也要读得出来。
const budgetBarWidth = computed(() =>
  budgetUsedRatio.value > 0 ? Math.max(3, budgetUsedRatio.value) : 0,
)
// 失败码此前只有 STORYBOARD_PREPARATION_FAILED，用户无法判断该改材料还是重试；
// 后端细分后在这里给出可执行提示，未知码仍回落到通用文案。
const failureHints: Record<string, string> = {
  STORYBOARD_OUTPUT_INVALID: '模型返回的故事板不符合工程约束，可直接重新估算后再试一次。',
  STORYBOARD_DURATION_NOT_ALIGNED: '场景总时长无法与目标时长对齐，请调整时长后重试。',
  STORYBOARD_MODEL_TIMEOUT: '模型调用超时，可直接重试。',
  STORYBOARD_INVALID_MODEL_OUTPUT: '模型返回内容为空或过长，可直接重试。',
  STORYBOARD_PRICE_INVALID: '费用估算配置已变化，请重新查看准备费用。',
  STORYBOARD_MODEL_CHANGED: '文本模型已切换，请重新查看准备费用。',
  STORYBOARD_PREVIOUS_CALL_UNCERTAIN: '上一次调用的结果未确认，请先核对费用记录。',
  STORYBOARD_PREVIOUS_ATTEMPT_NOT_SENT: '上一次请求未发出，可直接重新估算。',
}
const failureHint = (code?: string | null) =>
  (code && failureHints[code]) || '核对材料或配置后可重新估算。'
const fieldLabels: Record<string, string> = {
  narration: '旁白文稿',
  visualAssetId: '画面素材',
  layout: '画面形式',
  sourceInMs: '截取起点',
  sourceOutMs: '截取终点',
  durationMs: '场景时长',
  audioMode: '声音来源',
  narrationAssetId: '录音素材',
  fit: '画面适配',
  position: '场景顺序',
  subtitleFontSize: '字幕字号',
  targetDurationMs: '目标时长',
  backgroundMusic: '背景音乐',
}
function differenceText(value: unknown, field: string) {
  if (value == null) return '未设置'
  if (field === 'position') return `第 ${Number(value) + 1} 个`
  if (field.endsWith('Ms')) return `${(Number(value) / 1000).toFixed(3)} 秒`
  if (field.endsWith('AssetId'))
    return readyAssets.value.find((a) => a.assetId === value)?.fileName ?? '已保存素材'
  if (typeof value === 'object') return '音轨设置'
  const names: Record<string, string> = {
    TTS: 'AI 配音',
    NARRATION: '自己的录音',
    ORIGINAL: '片段原声',
    NO_DIALOGUE: '无对白',
    CONTAIN: '完整显示',
    COVER: '居中裁切',
    TITLE_CARD: '文字卡',
    IMAGE_CARD: '图片',
    SPLIT_CARD: '图文并排',
    COMPARE_CARD: '双栏对比',
    VIDEO_CLIP: '视频片段',
    AI_VIDEO: 'AI 视频',
  }
  return names[String(value)] ?? String(value)
}
async function deleteAsset(asset: CreationAsset) {
  const task = selectedTaskId.value
  try {
    const impact = await assetDeletionImpact(task, asset.assetId)
    if (task !== selectedTaskId.value) return
    if (!impact.allowed) {
      notice.value = `${impact.message} 当前有 ${impact.references} 处引用。`
      return
    }
    if (!window.confirm(`${impact.message} 确定删除“${asset.fileName}”吗？`)) return
    await deleteReadyAsset(task, asset.assetId)
    if (task !== selectedTaskId.value) return
    form.assetIds = form.assetIds.filter((id) => id !== asset.assetId)
    if (form.backgroundMusic?.assetId === asset.assetId) form.backgroundMusic = null
    if (form.ambience?.assetId === asset.assetId) form.ambience = null
    await p.refresh(false, true)
  } catch (reason) {
    if (task === selectedTaskId.value) error.value = errorText(reason, '素材删除失败')
  }
}
const assetKind: Record<string, string> = {
  IMAGE: '图片',
  NARRATION: '录音',
  MUSIC: '音乐 / 环境声',
  VIDEO_CLIP: '视频片段',
}
function toggleAsset(asset: CreationAsset) {
  if (form.assetIds.includes(asset.assetId))
    form.assetIds = form.assetIds.filter((id) => id !== asset.assetId)
  else form.assetIds = [...form.assetIds, asset.assetId]
}
async function upload(event: Event) {
  const input = event.target as HTMLInputElement,
    file = input.files?.[0]
  input.value = ''
  if (!file) return
  await library.upload(file, uploadKind.value)
  await p.refresh()
}
async function assetAction(action: () => Promise<void>) {
  try {
    await action()
    await p.refresh()
  } catch (reason) {
    error.value = errorText(reason, '素材操作失败')
  }
}
function duration(asset: CreationAsset) {
  const normalized = asset.metadata?.normalized as
    | { format?: { duration?: number | string } }
    | undefined
  return Math.round(Number(normalized?.format?.duration ?? 0) * 1000)
}
function chooseBed(event: Event, ambient: boolean) {
  const id = (event.target as HTMLSelectElement).value,
    asset = readyAssets.value.find((a) => a.assetId === id)
  const bed: AudioBed | null = asset
    ? {
        assetId: id,
        sourceInMs: 0,
        sourceOutMs: Math.min(duration(asset) || form.targetDurationMs, form.targetDurationMs),
        gainDb: ambient ? -24 : -18,
        fadeInMs: 200,
        fadeOutMs: 200,
        ...(!ambient ? { ducking: true } : {}),
      }
    : null
  if (ambient) form.ambience = bed
  else form.backgroundMusic = bed
}
function move(index: number, direction: number) {
  const target = index + direction
  if (target < 0 || target >= scenes.value.length) return
  const next = [...scenes.value]
  ;[next[index], next[target]] = [next[target]!, next[index]!]
  scenes.value = next
  p.changed()
}
function addScene() {
  sceneDrawerOpen.value = true
  const scene: Scene = {
    id: `scene-${creationKey()}`,
    layout: 'TITLE_CARD',
    title: '新场景',
    body: ['请填写屏幕内容'],
    narration: '',
    durationMs: 5000,
    visualAssetId: null,
    sourceInMs: null,
    sourceOutMs: null,
    fit: 'CONTAIN',
    audioMode: form.dialogueMode === 'TTS' ? 'TTS' : 'NO_DIALOGUE',
    narrationAssetId: null,
    cues: [],
    sourceRefs: form.contentKind === 'USER_PROVIDED' ? ['brief:user'] : [],
  }
  scenes.value = [...scenes.value, scene]
  p.changed()
}
function remove(index: number) {
  scenes.value = scenes.value.filter((_, n) => n !== index)
  p.changed()
}
function synchronizeDuration() {
  form.targetDurationMs = totalDuration.value
  showBrief.value = true
}
function switchBoard(event: Event) {
  const selected = boards.value.find(
    (b) => b.storyboardId === (event.target as HTMLSelectElement).value,
  )
  if (selected) p.selectBoard(selected)
}
function refresh() {
  void p.refresh(false, true)
}
</script>

<template>
  <section class="automatic-production" aria-label="自动制作工作台">
    <header class="auto-heading">
      <div class="auto-heading-main">
        <h2>制作</h2>
        <span class="auto-state" :data-tone="headingStage.tone">{{ headingStage.text }}</span>
      </div>
      <div class="auto-heading-side">
        <button class="auto-text-button" type="button" :disabled="busy || loading" @click="refresh">
          刷新
        </button>
      </div>
    </header>
    <p v-if="error" class="auto-error" role="alert">{{ error }}</p>
    <p v-if="notice" class="auto-notice" role="status">{{ notice }}</p>
    <p v-if="loading">正在恢复本条视频的制作状态…</p>
    <p v-else-if="!available" class="auto-empty">
      媒体功能尚未启用。启用媒体存储与制作执行器后，可在这里导入素材和制作视频。
    </p>
    <template v-else>
      <nav class="studio-workspace-switch" aria-label="制作工作面">
        <button
          type="button"
          :aria-pressed="productionView === 'canvas'"
          @click="productionView = 'canvas'"
        >
          简报与故事板</button
        ><button
          type="button"
          :aria-pressed="productionView === 'monitor'"
          @click="productionView = 'monitor'"
        >
          监看与素材
        </button>
      </nav>
      <div
        class="studio-production-workspace"
        :class="{ 'show-monitor': productionView === 'monitor' }"
      >
        <div class="studio-production-canvas">
          <section class="auto-brief">
            <div class="auto-card-head">
              <div class="auto-card-title">
                <h3>制作简报</h3>
                <span v-if="brief" class="auto-version">第 {{ brief.revision }} 版</span>
              </div>
              <button
                type="button"
                class="auto-card-link"
                :aria-expanded="showBrief"
                @click="showBrief = !showBrief"
              >
                {{ showBrief ? '收起编辑' : '查看与调整' }}
              </button>
            </div>
            <dl v-if="!showBrief" class="auto-brief-summary">
              <div class="brief-field brief-topic">
                <dt>主题</dt>
                <dd>{{ form.topic || '待补充' }}</dd>
              </div>
              <div class="brief-field">
                <dt>受众</dt>
                <dd>{{ form.audience || '待补充' }}</dd>
              </div>
              <div class="brief-field">
                <dt>时长</dt>
                <dd>{{ form.targetDurationMs / 1000 }} 秒</dd>
              </div>
              <div class="brief-field">
                <dt>预算</dt>
                <dd>¥{{ displayMoney(budget) }}</dd>
              </div>
              <div class="brief-field brief-message">
                <dt>核心内容</dt>
                <dd :title="form.coreMessage">{{ form.coreMessage || '待补充' }}</dd>
              </div>
            </dl>
            <form v-if="showBrief" @submit.prevent="p.save">
              <fieldset class="brief-grid" :disabled="locked">
                <label
                  >想讲什么<input
                    v-model="form.topic"
                    required
                    maxlength="200"
                    placeholder="本条视频的主题"
                /></label>
                <label
                  >给谁看<input
                    v-model="form.audience"
                    required
                    maxlength="200"
                    placeholder="例如：第一次接触这个话题的观众"
                /></label>
                <label class="wide"
                  >希望观众记住什么<textarea
                    v-model="form.coreMessage"
                    required
                    maxlength="500"
                    rows="2"
                    placeholder="说明核心信息；已有稿件会作为真实材料继承"
                  ></textarea>
                </label>
                <details class="auto-brief-options wide">
                  <summary>
                    <span class="auto-brief-options-label">时长、配音与素材设置</span
                    ><span class="auto-brief-options-value"
                      >{{ form.targetDurationMs / 1000 }} 秒</span
                    ><span class="auto-brief-options-value">¥{{ displayMoney(budget) }}</span>
                  </summary>
                  <div class="brief-grid">
                    <label
                      >目标时长（秒）<input
                        :value="form.targetDurationMs / 1000"
                        type="number"
                        min="1"
                        max="7200"
                        step="0.001"
                        required
                        @input="
                          form.targetDurationMs = Math.round(
                            Number(($event.target as HTMLInputElement).value) * 1000,
                          )
                        "
                    /></label>
                    <label
                      >声音来源<select v-model="form.dialogueMode">
                        <option value="TTS">AI 配音</option>
                        <option value="USER_NARRATION">自己的录音</option>
                        <option value="SOURCE">视频片段原声</option>
                        <option value="NO_DIALOGUE">无对白</option>
                        <option value="MIXED">按场景分别选择</option>
                      </select></label
                    >
                    <label
                      >内容依据<select v-model="form.contentKind">
                        <option value="USER_PROVIDED">使用我提供的内容</option>
                        <option value="FICTION">虚构内容</option>
                      </select></label
                    >
                    <label
                      >本条视频制作预算（元）<input
                        v-model.number="budget"
                        type="number"
                        inputmode="decimal"
                        min="0.000001"
                        max="999999999999"
                        step="any"
                        required
                    /></label>
                    <label class="wide"
                      >其他要求<textarea
                        v-model="form.constraints"
                        maxlength="2000"
                        rows="2"
                        placeholder="例如：画面用图文卡片，或需要哪些 AI 视频镜头；不要添加哪些内容"
                      ></textarea>
                    </label>
                    <div class="wide">
                      <strong>本期可用素材</strong>
                      <div class="asset-choices">
                        <label v-for="asset in readyAssets" :key="asset.assetId"
                          ><input
                            type="checkbox"
                            :checked="form.assetIds.includes(asset.assetId)"
                            @change="toggleAsset(asset)"
                          />{{ asset.fileName }} <small>{{ assetKind[asset.kind] }}</small></label
                        >
                        <p v-if="!readyAssets.length">
                          还没有素材，可在下方导入；纯文字图文不需要上传图片。
                        </p>
                      </div>
                    </div>
                    <label
                      >背景音乐<select
                        :value="form.backgroundMusic?.assetId ?? ''"
                        @change="chooseBed($event, false)"
                      >
                        <option value="">不添加</option>
                        <option
                          v-for="asset in readyAssets.filter(
                            (a) => a.kind === 'MUSIC' && form.assetIds.includes(a.assetId),
                          )"
                          :key="asset.assetId"
                          :value="asset.assetId"
                        >
                          {{ asset.fileName }}
                        </option>
                      </select></label
                    >
                    <label
                      >环境声<select
                        :value="form.ambience?.assetId ?? ''"
                        @change="chooseBed($event, true)"
                      >
                        <option value="">不添加</option>
                        <option
                          v-for="asset in readyAssets.filter(
                            (a) => a.kind === 'MUSIC' && form.assetIds.includes(a.assetId),
                          )"
                          :key="asset.assetId"
                          :value="asset.assetId"
                        >
                          {{ asset.fileName }}
                        </option>
                      </select></label
                    >
                    <template v-for="(bed, n) in [form.backgroundMusic, form.ambience]" :key="n"
                      ><div v-if="bed" class="wide audio-settings">
                        <strong>{{ n === 0 ? '音乐' : '环境声' }}</strong
                        ><label
                          >起点（秒）<input
                            :value="bed.sourceInMs / 1000"
                            type="number"
                            min="0"
                            step="0.001"
                            @input="
                              bed.sourceInMs = Math.round(
                                Number(($event.target as HTMLInputElement).value) * 1000,
                              )
                            " /></label
                        ><label
                          >终点（秒）<input
                            :value="bed.sourceOutMs / 1000"
                            type="number"
                            min="0.001"
                            step="0.001"
                            @input="
                              bed.sourceOutMs = Math.round(
                                Number(($event.target as HTMLInputElement).value) * 1000,
                              )
                            " /></label
                        ><label
                          >音量（dB）<input
                            v-model.number="bed.gainDb"
                            type="number"
                            min="-36"
                            max="0"
                            step="0.1" /></label
                        ><label
                          >淡入（毫秒）<input
                            v-model.number="bed.fadeInMs"
                            type="number"
                            min="0"
                            max="10000" /></label
                        ><label
                          >淡出（毫秒）<input
                            v-model.number="bed.fadeOutMs"
                            type="number"
                            min="0"
                            max="10000" /></label
                        ><label v-if="n === 0"
                          ><input v-model="bed.ducking" type="checkbox" />对白时压低音乐</label
                        >
                      </div></template
                    >
                  </div>
                </details>
              </fieldset>
              <div class="auto-actions">
                <span class="brief-save-note">保存后会按新简报重新估算准备费用</span>
                <button class="creator-secondary-action" type="submit" :disabled="locked">
                  保存简报与预算</button
                ><button
                  type="button"
                  class="creator-primary-button"
                  :disabled="
                    locked ||
                    !form.topic.trim() ||
                    !form.coreMessage.trim() ||
                    !form.audience.trim()
                  "
                  @click="p.estimatePrepare"
                >
                  保存并查看故事板准备费用</button
                ><span v-if="briefDirty" class="muted">有未保存的简报修改</span>
              </div>
            </form>
          </section>
          <section v-if="preparationQuote" class="confirmation" aria-label="故事板准备确认">
            <h3>准备故事板</h3>
            <p>
              本次仅准备脚本与场景，不制作视频。模型：{{ preparationQuote.model }}；配置价格估算 ¥{{
                money(preparationQuote.estimatedMaxAdditionalCostCny)
              }}。
            </p>
            <label
              >本次准备上限（元）<input
                v-model.number="preparationLimit"
                type="number"
                :min="Number(preparationQuote.estimatedMaxAdditionalCostCny)"
                step="0.000001" /></label
            ><button
              class="creator-primary-button"
              type="button"
              :disabled="
                busy ||
                briefDirty ||
                preparationLimit < Number(preparationQuote.estimatedMaxAdditionalCostCny)
              "
              @click="p.confirmPrepare"
            >
              确认准备故事板
            </button>
          </section>
          <section v-if="board" class="auto-storyboard">
            <div class="auto-section-head">
              <div class="auto-section-title">
                <h3>故事板</h3>
                <span>{{ scenes.length }} 个场景</span>
                <span>{{ (totalDuration / 1000).toFixed(1) }} 秒</span>
              </div>
              <div class="auto-section-actions">
                <select
                  :value="board.storyboardId"
                  :disabled="locked || dirty"
                  aria-label="故事板版本"
                  @change="switchBoard"
                >
                  <option
                    v-for="item in boards"
                    :key="item.storyboardId"
                    :value="item.storyboardId"
                  >
                    第 {{ item.revision }} 版{{
                      item.storyboardId === board.storyboardId ? '（当前）' : ''
                    }}
                  </option>
                </select>
                <button type="button" class="auto-text-button" @click="sceneDrawerOpen = true">
                  编辑故事板
                </button>
              </div>
            </div>
            <div v-if="waitingExecution" class="auto-problems">
              <strong>本次制作已暂停：{{ waitingReason(waitingExecution) }}</strong>
              <ul>
                <li>
                  继续修改或重新确认之前，需要先结束这次制作。重新确认会新建一次制作并重新生成配音，
                  会产生新的配音费用；已花的费用不会退回。
                </li>
                <li>
                  上方「制作前仍需准备」是故事板工程体检（配音与字幕是否已写入故事板版本），
                  与下方「时长建议」是两项独立检查，两者条数不对应是正常的。
                </li>
              </ul>
              <button
                type="button"
                class="auto-card-link"
                :disabled="busy"
                @click="p.cancel(waitingExecution)"
              >
                结束这次制作
              </button>
            </div>
            <div class="scene-table" aria-label="故事板场景列表">
              <div class="scene-table-head" aria-hidden="true">
                <span>#</span><span>场景</span><span>旁白</span><span>画面</span><span>时长</span>
              </div>
              <button
                v-for="(scene, index) in scenes"
                :key="scene.id"
                type="button"
                class="scene-row"
                @click="sceneDrawerOpen = true"
              >
                <span class="scene-index">{{ String(index + 1).padStart(2, '0') }}</span>
                <span class="scene-title">{{ scene.title || '未命名场景' }}</span>
                <span class="scene-narration">{{ scene.narration || '—' }}</span>
                <span class="scene-layout">{{ layoutLabel(scene.layout) }}</span>
                <span class="scene-duration">{{ (scene.durationMs / 1000).toFixed(1) }}s</span>
              </button>
            </div>
            <div class="auto-actions">
              <button
                class="creator-secondary-action"
                type="button"
                :disabled="locked || scenes.length >= 48"
                @click="addScene"
              >
                添加场景</button
              ><button
                class="creator-secondary-action"
                type="button"
                :disabled="locked || !dirty || briefDirty"
                @click="p.saveScenes"
              >
                保存场景新版本</button
              ><button
                class="creator-secondary-action"
                v-if="totalDuration !== form.targetDurationMs"
                type="button"
                :disabled="locked"
                @click="synchronizeDuration"
              >
                将目标时长改为 {{ (totalDuration / 1000).toFixed(2) }} 秒</button
              ><button
                class="creator-secondary-action"
                type="button"
                :disabled="busy || dirty"
                @click="p.checkTiming"
              >
                查看时长建议
              </button>
            </div>
            <div v-if="groupedProblems.length" class="auto-problems">
              <strong>制作前仍需准备</strong>
              <ul>
                <li v-for="group in groupedProblems" :key="group.key">{{ group.text }}</li>
              </ul>
              <p>
                这里基于已保存的故事板版本做工程体检；本次制作中生成的配音要等制作完成才会写入新版本。
                它与下方「时长建议」是两项独立检查。AI 配音和 AI 视频片段会在确认的范围内自动准备。
              </p>
            </div>
            <section v-if="timing && showTiming" ref="timingPanel" class="auto-timing">
              <div class="auto-timing-head">
                <strong>时长建议</strong>
                <span>{{ groupedTiming.length }} 条</span>
                <button type="button" class="auto-card-link" @click="showTiming = false">
                  收起
                </button>
              </div>
              <p v-if="!groupedTiming.length">
                没有需要调整的时长建议。若上方仍显示「制作前仍需准备」，那是配音与字幕尚未写入故事板版本，
                不是时长问题；结束本次制作并重新确认后由系统补齐。
              </p>
              <ul v-else>
                <li v-for="group in groupedTiming" :key="group.key">{{ group.text }}</li>
              </ul>
              <button
                class="creator-secondary-action"
                v-if="
                  timing.proposals.some((t) => ['EXTEND_SCENE', 'SHORTEN_SCENE'].includes(t.code))
                "
                type="button"
                :disabled="busy"
                @click="p.acceptTiming"
              >
                采纳并保存新版本
              </button>
              <p
                v-if="
                  waitingExecution &&
                  timing.proposals.some((t) => ['EXTEND_SCENE', 'SHORTEN_SCENE'].includes(t.code))
                "
                class="muted"
              >
                采纳会先结束这次暂停的制作，再保存新版本；重新确认制作时会重新生成配音。
              </p>
            </section>
            <div
              class="auto-screen-source"
              :class="{ 'is-warn': !screenCoverage || screenCoverage.ready < screenCoverage.total }"
            >
              <div class="auto-screen-source__body">
                <strong>本片动画</strong>
                <p v-if="!screenCoverage">正在读取这一版的画面来源…</p>
                <p v-else>
                  代码动画 {{ screenCoverage.ready }} 幕 · 文字卡
                  {{ screenCoverage.missing.length }} 幕<template v-if="screenCoverage.footage"
                    >· 实拍／AI 视频素材 {{ screenCoverage.footage }} 幕</template
                  >
                </p>
                <div v-if="screenQueue" class="auto-screen-live" role="status" aria-live="polite">
                  <p class="auto-screen-live__head">
                    <span class="auto-screen-live__spinner" aria-hidden="true"></span>
                    <strong>{{ screenProgressText }}</strong>
                  </p>
                  <div
                    class="auto-screen-live__track"
                    role="progressbar"
                    :aria-valuenow="Math.round(screenRatio)"
                    aria-valuemin="0"
                    aria-valuemax="100"
                  >
                    <span :style="{ width: `${screenRatio}%` }"></span>
                  </div>
                  <p class="auto-screen-live__detail">
                    {{ screenStageDetail || `正在处理 ${screenQueue.sceneId}` }}
                  </p>
                  <p v-if="screenBudgetText" class="muted auto-screen-live__cost">
                    {{ screenBudgetText }}
                  </p>
                  <div v-if="unknownCost > 0" class="auto-screen-unknown">
                    <span>有 ¥{{ money(unknownCost) }} 待核实；不确认就无法继续付费生成</span>
                    <button type="button" @click="confirmScreenCost(true)">按上限计入</button>
                    <button type="button" @click="confirmScreenCost(false)">确认未计费</button>
                  </div>
                </div>
                <p v-else class="muted">
                  {{
                    screenNote ||
                    '代码动画＝模型为这一幕写 HTML/GSAP，由本地渲染器逐帧出片，不是 AI 视频模型。画面属于工程内容，补齐后要重新查看制作范围。'
                  }}
                </p>
              </div>
              <div class="auto-screen-actions">
                <label class="auto-effort">
                  画面编写
                  <select v-model="effort" :disabled="screenBusy">
                    <option value="AUTO">自动</option>
                    <option value="LOW">low</option>
                    <option value="HIGH">high</option>
                    <option value="MAX">max</option>
                  </select>
                </label>
                <button
                  v-if="screenRun && screenBusy"
                  class="creator-secondary-action"
                  type="button"
                  @click="cancelAnimationRun(selectedTaskId, screenRun.runId).catch(() => undefined)"
                >
                  停止生成
                </button>
                <button
                  v-if="screenRun && runPaused(screenRun.status) && !screenBusy"
                  class="creator-secondary-action auto-screen-run"
                  type="button"
                  :disabled="locked || dirty"
                  @click="resumeScreenRun"
                >
                  继续
                </button>
                <button
                  v-if="screenRun && runPaused(screenRun.status) && !screenBusy"
                  class="creator-secondary-action"
                  type="button"
                  @click="cancelAnimationRun(selectedTaskId, screenRun.runId).catch(() => undefined)"
                >
                  取消这次
                </button>
                <button
                  v-if="screenCoverage && screenCoverage.missing.length"
                  class="creator-secondary-action auto-screen-run"
                  :class="{ 'is-busy': screenBusy }"
                  type="button"
                  :disabled="screenBusy || locked || dirty"
                  @click="generateMissingScreens"
                >
                  {{ screenBusy ? '生成中…' : `补齐 ${screenCoverage.missing.length} 幕` }}
                </button>
              </div>
            </div>
            <div class="make-actions">
              <div>
                <strong>先看一段，或直接制作整片</strong>
                <p>样片只准备覆盖场景。整片会继续预处理、完整试映和打包；实际投稿由你完成。</p>
              </div>
              <button
                class="creator-secondary-action"
                type="button"
                :disabled="locked || dirty || briefDirty || screenBusy"
                @click="p.estimate('SAMPLE')"
              >
                查看样片范围</button
              ><button
                type="button"
                class="creator-primary-button"
                :disabled="locked || dirty || briefDirty || screenBusy"
                @click="p.estimate('FULL')"
              >
                查看整片范围
              </button>
            </div>
          </section>
          <section v-if="quote" class="confirmation" aria-label="制作范围确认">
            <h3>{{ `制作${kindLabel(quote.kind)}` }}</h3>
            <p>
              {{ quote.sceneIds.length }} 个场景，实际范围约
              {{ (quote.durationMs / 1000).toFixed(2) }} 秒；需准备配音
              {{ quote.voiceSceneIds.length }} 个场景、AI 视频片段
              {{ quote.videoSceneIds.length }} 个场景。
            </p>
            <p>
              素材准备估算 ¥{{ money(quote.preparationEstimateCny) }}，整片试映估算 ¥{{
                money(quote.reviewEstimateCny)
              }}。估算依据配置价格，实际费用按流水记录。
            </p>
            <ul v-if="quote.blockers.length" class="auto-error">
              <li v-for="reason in quote.blockers" :key="reason">{{ reason }}</li>
            </ul>
            <label
              >本次合计新增费用上限（元）<input
                v-model.number="executionLimit"
                type="number"
                :min="Number(quote.estimatedMaxAdditionalCostCny)"
                step="0.000001"
            /></label>
            <p class="muted">
              只允许本次所选范围内的配音、AI 镜头和制作步骤。需要增加费用或处理材料冲突时会停止。
            </p>
            <button
              type="button"
              class="creator-primary-button"
              :disabled="
                locked ||
                quote.blockers.length > 0 ||
                executionLimit < Number(quote.estimatedMaxAdditionalCostCny)
              "
              @click="p.confirm"
            >
              确认{{ `制作${kindLabel(quote.kind)}` }}
            </button>
          </section>
          <section v-if="board" class="revision-panel">
            <div class="auto-card-head">
              <div class="auto-card-title"><h3>修改当前故事板</h3></div>
              <span class="auto-card-note">先看影响，再保存新版本</span>
            </div>
            <label
              >想改哪里<textarea
                v-model="instruction"
                maxlength="2000"
                rows="3"
                :disabled="locked"
                placeholder="例如：第三幕旁白改为“更清楚的解释”，字幕大一点。换图时请填写素材完整文件名。"
              ></textarea>
            </label>
            <p class="revision-hint">
              只执行固定写法：第三幕旁白改为“新文稿”、第三幕画面换成 文件名.png、第三幕声音改为
              AI配音/原声/静音、第三幕截取 3秒到8秒、字幕大一点。自由改写请在场景卡里编辑。
            </p>
            <div class="auto-actions">
              <button
                class="creator-secondary-action"
                type="button"
                :disabled="locked || dirty || briefDirty || !instruction.trim()"
                @click="p.propose"
              >
                预览修改提案</button
              ><button
                class="creator-secondary-action"
                v-if="currentDraftVideo && board.parentStoryboardId"
                type="button"
                :disabled="locked || dirty || briefDirty"
                @click="p.estimate('REVISION')"
              >
                查看修改版制作范围
              </button>
            </div>
            <template v-if="proposal"
              ><ul v-if="proposal.clarifications.length" class="auto-error">
                <li v-for="question in proposal.clarifications" :key="question">{{ question }}</li>
              </ul>
              <template v-else
                ><div class="revision-differences">
                  <p v-for="(diff, index) in proposal.differences" :key="index">
                    <strong
                      >{{
                        diff.sceneId
                          ? `场景 ${scenes.findIndex((s) => s.id === diff.sceneId) + 1}`
                          : '整片'
                      }}
                      · {{ fieldLabels[diff.field] ?? '音轨区间' }}</strong
                    ><span>{{ differenceText(diff.before, diff.field) }}</span
                    ><b aria-label="变更为">→</b
                    ><span>{{ differenceText(diff.after, diff.field) }}</span>
                  </p>
                </div>
                <p v-if="proposal.plan">
                  需要准备配音 {{ proposal.plan.voiceSceneIds.length }} 个场景、AI 视频片段
                  {{ proposal.plan.videoSceneIds.length }} 个场景；可复用
                  {{ proposal.plan.reusedAssetIds.length }} 份素材。{{
                    proposal.plan.rebuildTimeline ? '将按新场景顺序与时长重建时间线。' : ''
                  }}素材准备估算：{{
                    proposal.plan.estimatedPreparationCny == null
                      ? '待配置完整后估算'
                      : `¥${money(proposal.plan.estimatedPreparationCny)}`
                  }}。
                </p>
                <ul v-if="proposal.plan" class="muted">
                  <li v-for="note in proposal.plan.notes" :key="note">{{ note }}</li>
                </ul>
                <button
                  type="button"
                  class="creator-primary-button"
                  :disabled="locked || !proposal.proposalId"
                  @click="p.acceptRevision"
                >
                  确认这些修改并保存新版本
                </button></template
              ></template
            >
          </section>
          <CreationVersionCompare :task-id="selectedTaskId" :executions="executions" />
        </div>
        <aside class="studio-production-monitor" aria-label="制作监看与素材">
          <details class="monitor-fold" open>
            <summary class="studio-monitor-heading">
              <strong>渲染设置</strong>
              <span class="monitor-fold__chevron" aria-hidden="true"></span>
            </summary>
            <div class="monitor-fold__body">
              <label class="auto-render-setting"
                >字幕字号<input
                  :value="subtitleSize"
                  type="number"
                  min="24"
                  max="60"
                  :disabled="busy"
                  @change="p.saveSubtitle(Number(($event.target as HTMLInputElement).value))"
                />
                <span>24–60，建议 30 以上。改动下次制作生效，故事板无需重新准备。</span>
              </label>
              <label class="auto-render-setting"
                >画面风格<select
                  :value="styleId"
                  :disabled="busy"
                  @change="
                    p.saveStyle(
                      ($event.target as HTMLSelectElement).value,
                      stylePrompt,
                      accentDraft || null,
                      radiusDraft,
                      gridDraft,
                    )
                  "
                >
                  <option v-for="option in styleOptions" :key="option.id" :value="option.id">
                    {{ option.label }}
                  </option>
                </select>
                <span>{{ styleOptions.find((item) => item.id === styleId)?.summary ?? '' }}</span>
              </label>
              <label class="auto-render-setting"
                >风格补充<input
                  :value="stylePrompt"
                  type="text"
                  maxlength="500"
                  placeholder="可选，例如：网格更明显一些，少用圆角"
                  :disabled="busy"
                  @change="
                    p.saveStyle(
                      styleId,
                      ($event.target as HTMLInputElement).value,
                      accentDraft || null,
                      radiusDraft,
                      gridDraft,
                    )
                  "
                />
                <span>文字描述与下面的三项覆盖会一起生效；只影响新生成或重渲的画面。</span>
              </label>
              <div class="auto-style-editor" aria-label="画面风格细节">
                <div class="auto-style-preview" :style="stylePreviewVars">
                  <span class="auto-style-preview__tag">实时预览</span>
                  <div class="auto-style-preview__panel">
                    <span class="auto-style-preview__chip">当前</span>
                    <strong>这期视频要讲的机制</strong>
                    <small>强调色、圆角与网格只改皮肤，不改结构</small>
                  </div>
                </div>
                <div class="auto-style-controls">
                  <label class="auto-style-color"
                    >强调色
                    <input
                      v-model="accentDraft"
                      type="color"
                      :disabled="busy"
                      aria-label="强调色"
                    />
                    <button
                      type="button"
                      :disabled="busy || !accentDraft"
                      @click="accentDraft = ''"
                    >
                      跟随预设
                    </button>
                  </label>
                  <label
                    >圆角 <output>{{ radiusDraft }}px</output>
                    <input
                      v-model.number="radiusDraft"
                      type="range"
                      min="0"
                      max="24"
                      step="1"
                      :disabled="busy"
                    />
                  </label>
                  <label
                    >网格 <output>{{ Math.round(gridDraft * 100) }}%</output>
                    <input
                      v-model.number="gridDraft"
                      type="range"
                      min="0"
                      max="0.4"
                      step="0.02"
                      :disabled="busy"
                    />
                  </label>
                  <div class="auto-style-actions">
                    <button type="button" :disabled="busy" @click="applyStyleOverrides">
                      应用风格
                    </button>
                    <button type="button" :disabled="busy" @click="resetStyleOverrides">
                      恢复预设
                    </button>
                    <small>改动会让已生成的动画需要重渲才会套用新皮肤。</small>
                  </div>
                </div>
              </div>
            </div>
          </details>
          <details class="monitor-fold" open>
            <summary class="studio-monitor-heading">
              <strong>制作进度</strong>
              <span class="monitor-fold__chevron" aria-hidden="true"></span>
            </summary>
            <div class="monitor-fold__body">
              <section
                v-if="board || executions.length || preparation"
                class="auto-progress"
                aria-label="制作进度"
              >
                <ol class="auto-steps">
                  <li class="auto-step" :data-tone="preparationStep.tone">
                    <span class="auto-step-dot" aria-hidden="true"></span>
                    <div class="auto-step-body">
                      <div class="auto-step-head">
                        <strong>故事板准备</strong><span>{{ preparationStep.state }}</span>
                      </div>
                      <p class="auto-step-note">{{ preparationStep.note }}</p>
                      <div
                        v-if="preparationStep.tone === 'running'"
                        class="auto-step-bar"
                        aria-hidden="true"
                      >
                        <span></span>
                      </div>
                      <div v-if="preparationRunning" class="auto-step-actions">
                        <button
                          class="auto-text-button"
                          type="button"
                          :disabled="busy"
                          @click="p.cancelPreparation"
                        >
                          停止准备
                        </button>
                      </div>
                      <div v-else-if="preparationStep.tone === 'danger'" class="auto-step-actions">
                        <button
                          class="auto-text-button"
                          type="button"
                          :disabled="busy"
                          @click="p.resumePreparation"
                        >
                          继续上次准备
                        </button>
                      </div>
                    </div>
                  </li>
                  <li class="auto-step" :data-tone="makingStep.tone">
                    <span class="auto-step-dot" aria-hidden="true"></span>
                    <div class="auto-step-body">
                      <div class="auto-step-head">
                        <strong>{{ makingStep.title }}</strong
                        ><span>{{ makingStep.state }}</span>
                      </div>
                      <p class="auto-step-note">{{ makingStep.note }}</p>
                      <div
                        v-if="makingStep.tone === 'running'"
                        class="auto-step-bar"
                        aria-hidden="true"
                      >
                        <span></span>
                      </div>
                      <div v-if="latestExecution" class="auto-step-actions">
                        <template
                          v-if="!['COMPLETED', 'CANCELLED'].includes(latestExecution.status)"
                        >
                          <button
                            v-if="
                              latestExecution.status === 'WAITING_USER' &&
                              (latestExecution.errorCode ?? latestExecution.run?.errorCode) ===
                                'TIMING_NEEDS_DECISION'
                            "
                            class="auto-primary-button"
                            type="button"
                            :disabled="busy"
                            @click="openTiming"
                          >
                            查看时长建议
                          </button>
                          <button
                            class="auto-text-button"
                            type="button"
                            :disabled="busy"
                            @click="p.cancel(latestExecution)"
                          >
                            {{
                              latestExecution.status === 'WAITING_USER'
                                ? '结束本次制作'
                                : '停止制作'
                            }}
                          </button>
                        </template>
                        <template v-else>
                          <button
                            v-if="latestExecution.previewAvailable"
                            class="auto-primary-button"
                            type="button"
                            :disabled="busy"
                            @click="p.showPreview(latestExecution)"
                          >
                            播放{{ latestExecution.kind === 'SAMPLE' ? '样片' : '成片' }}
                          </button>
                          <details v-if="latestExecution.previewAvailable" class="auto-download">
                            <summary>下载</summary>
                            <div class="auto-download-menu">
                              <button
                                type="button"
                                :disabled="busy"
                                @click="p.download(latestExecution, 'video.mp4')"
                              >
                                视频 MP4
                              </button>
                              <button
                                type="button"
                                :disabled="busy"
                                @click="p.download(latestExecution, 'subtitles.srt')"
                              >
                                字幕 SRT
                              </button>
                              <button
                                type="button"
                                :disabled="busy"
                                @click="p.download(latestExecution, 'cover.png')"
                              >
                                封面 PNG
                              </button>
                            </div>
                          </details>
                          <button
                            class="auto-text-button auto-step-delete"
                            :class="{
                              'auto-text-button--danger':
                                confirmingDelete === latestExecution.executionId,
                            }"
                            type="button"
                            :disabled="busy"
                            @click="removeExecution(latestExecution)"
                          >
                            {{
                              confirmingDelete === latestExecution.executionId ? '确认删除' : '删除'
                            }}
                          </button>
                        </template>
                      </div>
                    </div>
                  </li>
                </ol>
                <div
                  v-if="latestQuality"
                  class="auto-quality"
                  :class="{ 'auto-quality--warn': !latestQuality.passed }"
                >
                  <strong v-if="latestQuality.passed">成片检查通过</strong>
                  <strong v-else
                    >{{ latestQuality.errors.length || latestQuality.issues.length }} 处待修</strong
                  >
                  <ul>
                    <li v-for="(issue, index) in latestQuality.issues" :key="index">
                      {{ issue.message }}
                    </li>
                  </ul>
                  <p v-if="latestQuality.passed" class="muted">
                    字幕可读、画面没有长时间静止。发布前仍需自己看一遍内容。
                  </p>
                </div>
                <div v-if="preview" class="auto-player">
                  <video
                    :key="preview.url"
                    :src="preview.url"
                    controls
                    preload="metadata"
                    @play="p.refreshPreview"
                    @error="p.refreshPreview"
                  ></video>
                  <button
                    class="auto-text-button"
                    type="button"
                    :disabled="busy"
                    @click="
                      p.showPreview(executions.find((e) => e.executionId === preview!.executionId)!)
                    "
                  >
                    刷新播放地址
                  </button>
                </div>
                <details v-if="executions.length > 1" class="auto-history">
                  <summary>全部 {{ executions.length }} 次制作</summary>
                  <ul>
                    <li v-for="execution in executions" :key="execution.executionId">
                      <span>{{ kindLabel(execution.kind) }}</span>
                      <span>{{ label(execution.status) }}</span>
                      <b>{{ shortTime(execution.createTime) }}</b>
                      <i>¥{{ displayMoney(execution.costs.knownCny) }}</i>
                    </li>
                  </ul>
                </details>
              </section>
              <CreatorStageState
                v-if="!board && !executions.length && !preparation"
                state="waiting"
                :title="briefComplete ? '制作方向已带入，确认后开始准备' : '先确认这条视频要讲什么'"
                :description="
                  briefComplete
                    ? '主题、受众与核心信息已准备好。先核对简报，再查看故事板准备费用。'
                    : '简报会沿用发布方案；缺少的内容可以在“制作简报”中补充，其他参数按需调整。'
                "
              >
                <template #actions>
                  <button
                    type="button"
                    :class="briefComplete ? 'creator-secondary-action' : 'creator-primary-button'"
                    @click="openBriefEditor"
                  >
                    核对简报
                  </button>
                  <button
                    v-if="briefComplete && !showBrief"
                    type="button"
                    class="creator-primary-button"
                    :disabled="locked"
                    @click="p.estimatePrepare"
                  >
                    查看故事板准备费用
                  </button>
                </template>
              </CreatorStageState>
              <div v-if="runtime?.budget" class="auto-budget">
                <div class="auto-budget-head">
                  <span>可用预算</span>
                  <strong>¥{{ displayMoney(runtime.budget.remainingCny) }}</strong>
                </div>
                <div class="auto-budget-track" :aria-label="`已用 ${budgetUsedRatio}%`">
                  <span :style="{ width: `${budgetBarWidth}%` }"></span>
                </div>
                <dl class="auto-budget-facts">
                  <div>
                    <dt>已用</dt>
                    <dd>¥{{ displayMoney(runtime.budget.knownCny) }}</dd>
                  </div>
                  <div>
                    <dt>预留</dt>
                    <dd>¥{{ displayMoney(runtime.budget.reservedCny) }}</dd>
                  </div>
                  <div>
                    <dt>待核实</dt>
                    <dd>¥{{ displayMoney(runtime.budget.unknownCny) }}</dd>
                  </div>
                  <div>
                    <dt>上限</dt>
                    <dd>¥{{ displayMoney(runtime.budget.limitCny) }}</dd>
                  </div>
                </dl>
              </div>
            </div>
          </details>
          <details class="auto-library monitor-fold">
            <summary class="studio-monitor-heading">
              <strong>素材库</strong>
              <span class="monitor-fold__meta">{{ library.assets.value.length }} 份素材</span>
              <span class="monitor-fold__chevron" aria-hidden="true"></span>
            </summary>
            <div class="monitor-fold__body">
              <div class="auto-actions">
                <select
                  v-model="uploadKind"
                  aria-label="导入素材类型"
                  :disabled="library.busy.value || locked"
                >
                  <option value="IMAGE">图片</option>
                  <option value="NARRATION">自己的录音</option>
                  <option value="MUSIC">音乐 / 环境声</option>
                  <option value="VIDEO_CLIP">视频片段</option></select
                ><button
                  class="creator-secondary-action"
                  type="button"
                  :disabled="library.busy.value || locked"
                  @click="fileInput?.click()"
                >
                  导入素材</button
                ><input
                  ref="fileInput"
                  class="hidden-file"
                  hidden
                  type="file"
                  :accept="
                    uploadKind === 'IMAGE'
                      ? 'image/png,image/jpeg'
                      : uploadKind === 'VIDEO_CLIP'
                        ? '.mp4,.mov'
                        : '.wav,.mp3,.m4a'
                  "
                  @change="upload"
                /><button
                  class="creator-secondary-action"
                  v-if="library.busy.value"
                  type="button"
                  @click="library.pause"
                >
                  暂停上传
                </button>
              </div>
              <p v-if="library.progress.value" role="status">{{ library.progress.value }}</p>
              <p v-if="library.error.value" role="alert" class="auto-error">
                {{ library.error.value }}
              </p>
              <p class="muted">
                刷新后重新选择同一个文件可继续未完成的上传。完整成片请使用原有的成片上传入口。
              </p>
              <ul class="asset-list">
                <li v-for="asset in library.assets.value" :key="asset.assetId">
                  <div>
                    <strong>{{ asset.fileName }}</strong
                    ><small
                      >{{ assetKind[asset.kind] }}，{{
                        (asset.fileSize / 1024 / 1024).toFixed(2)
                      }}
                      MiB</small
                    >
                    <p v-if="asset.failureMessage" class="auto-error">{{ asset.failureMessage }}</p>
                  </div>
                  <span
                    >{{ label(asset.status) }}{{ asset.cleanupPending ? '，等待清理' : '' }}</span
                  ><button
                    class="creator-secondary-action"
                    v-if="asset.status === 'READY'"
                    type="button"
                    :disabled="locked"
                    @click="deleteAsset(asset)"
                  >
                    查看删除影响</button
                  ><button
                    class="creator-secondary-action"
                    v-if="asset.status === 'FAILED'"
                    type="button"
                    :disabled="locked"
                    @click="assetAction(() => library.retry(asset))"
                  >
                    重试准备</button
                  ><button
                    class="creator-secondary-action"
                    v-if="!['READY', 'CANCELLED'].includes(asset.status)"
                    type="button"
                    :disabled="locked"
                    @click="assetAction(() => library.cancel(asset))"
                  >
                    取消并清理
                  </button>
                </li>
              </ul>
            </div>
          </details>
        </aside>
      </div>
    </template>

    <Teleport to="body">
      <div v-if="sceneDrawerOpen" class="scene-drawer-layer">
        <div class="scene-drawer-scrim" @click="sceneDrawerOpen = false"></div>
        <aside class="scene-drawer" role="dialog" aria-modal="true" aria-label="编辑故事板">
          <header class="scene-drawer-head">
            <div>
              <strong>编辑故事板</strong>
              <span
                >{{ scenes.length }} 个场景 · {{ (totalDuration / 1000).toFixed(1) }} 秒 ·
                保存后新建版本</span
              >
            </div>
            <button type="button" class="auto-text-button" @click="sceneDrawerOpen = false">
              关闭
            </button>
          </header>
          <div class="scene-drawer-body">
            <p v-if="templateError" role="alert" class="scene-drawer-error">{{ templateError }}</p>
            <p v-if="voiceNote" class="muted scene-drawer-note">{{ voiceNote }}</p>
            <CreationSceneEditor
              v-for="(scene, index) in scenes"
              :key="scene.id"
              v-model="scenes[index]!"
              :task-id="selectedTaskId"
              :assets="readyAssets"
              :disabled="locked"
              :index="index"
              :total="scenes.length"
              :board-id="board?.storyboardId ?? null"
              :template="templateOf(scene.id)"
              :template-busy="templateBusyScene === scene.id"
              :template-hint="templateHint"
              @change="p.changed"
              @audio="form.dialogueMode = 'MIXED'"
              @move="move(index, $event)"
              @remove="remove(index)"
              @subtitle="p.importSrt(scene.id, $event)"
              :template-cost="sceneCostOf(scene.id)"
              @template="runSceneTemplate(scene.id, $event)"
              @repair="repairScene(scene.id, $event)"
              @voice="rerenderSceneVoice(scene.id)"
            />
          </div>
          <footer class="scene-drawer-foot">
            <button
              type="button"
              class="creator-secondary-action"
              :disabled="locked || scenes.length >= 48"
              @click="addScene"
            >
              添加场景
            </button>
            <span class="scene-drawer-hint">{{ dirty ? '有未保存的修改' : '已同步' }}</span>
            <button
              type="button"
              class="auto-primary-button"
              :disabled="locked || !dirty || briefDirty"
              @click="p.saveScenes"
            >
              保存新版本
            </button>
          </footer>
        </aside>
      </div>
    </Teleport>
  </section>
</template>
