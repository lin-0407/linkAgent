import { get, post, patch, del } from './http'
import type {
  Runtime,
  Brief,
  BriefDocument,
  Storyboard,
  Scene,
  CreationAsset,
  Preparation,
  ExecutionEstimate,
  Execution,
  SignedRead,
  Timing,
  RevisionProposal,
} from '@/types/creationProduction'
import type { VideoDraft, VideoDraftWorkspace, VideoDraftRequest } from '@/types/creationProduction'

const root = (task: string) => `/creator/tasks/${encodeURIComponent(task)}/creation`
const assets = (task: string) => `/creator/tasks/${encodeURIComponent(task)}/assets`
const id = encodeURIComponent
export const creationKey = () =>
  globalThis.crypto?.randomUUID?.() ??
  `${Date.now().toString(36)}-${Math.random().toString(36).slice(2)}`
const options = (key: string) => ({ headers: { 'Idempotency-Key': key } })
export const readRuntime = (task: string) => get<Runtime>(`${root(task)}/runtime`)
export const initializeBudget = (
  task: string,
  expectedWorkspaceRevision: number,
  budgetLimitCny: number,
  key: string,
) => post<Runtime>(root(task), { expectedWorkspaceRevision, budgetLimitCny }, options(key))
export const updateCreationBudget = (
  task: string,
  expectedWorkspaceRevision: number,
  budgetLimitCny: number,
) => patch<Runtime>(`${root(task)}/budget`, { expectedWorkspaceRevision, budgetLimitCny })
export const listBriefs = (task: string) => get<Brief[]>(`${root(task)}/briefs`)
export const saveBrief = (
  task: string,
  expectedWorkspaceRevision: number,
  document: BriefDocument,
  key: string,
) => post<Brief>(`${root(task)}/briefs`, { ...document, expectedWorkspaceRevision }, options(key))
export const listStoryboards = (task: string) => get<Storyboard[]>(`${root(task)}/storyboards`)
export const readStoryboard = (task: string, board: string) =>
  get<Storyboard>(`${root(task)}/storyboards/${id(board)}`)
export const saveStoryboard = (
  task: string,
  expectedWorkspaceRevision: number,
  briefId: string,
  parentStoryboardId: string | null,
  scenes: Scene[],
  key: string,
) =>
  post<Storyboard>(
    `${root(task)}/storyboards`,
    { expectedWorkspaceRevision, briefId, parentStoryboardId, candidate: { scenes } },
    options(key),
  )
export const estimatePreparation = (
  task: string,
  expectedWorkspaceRevision: number,
  briefId: string,
) =>
  post<{ estimatedMaxAdditionalCostCny: number; model: string }>(
    `${root(task)}/storyboards:estimate`,
    { expectedWorkspaceRevision, briefId },
  )
export const prepareStoryboard = (
  task: string,
  expectedWorkspaceRevision: number,
  briefId: string,
  maxAdditionalCostCny: number,
  key: string,
) =>
  post<Preparation>(
    `${root(task)}/storyboards:generate`,
    { expectedWorkspaceRevision, briefId, maxAdditionalCostCny },
    options(key),
  )
export const currentPreparation = (task: string) =>
  get<Preparation | null>(`${root(task)}/storyboard-preparations/current`)
export const resumeStoryboardPreparation = (
  task: string,
  run: string,
  expectedWorkspaceRevision: number,
) =>
  post<Preparation>(`${root(task)}/storyboard-preparations/${id(run)}:resume`, {
    expectedWorkspaceRevision,
  })
export const cancelCreationRun = (task: string, run: string) =>
  post(`${root(task)}/runs/${id(run)}:cancel`)
export const listAssets = (task: string, offset = 0) =>
  get<CreationAsset[]>(`${assets(task)}?offset=${offset}&limit=100`)
export const readCreationAsset = (task: string, asset: string) =>
  get<CreationAsset>(`${assets(task)}/${id(asset)}`)
export const createAsset = (
  task: string,
  kind: CreationAsset['kind'],
  file: File,
  sha256: string,
  key: string,
) =>
  post<CreationAsset>(
    assets(task),
    {
      kind,
      fileName: file.name,
      fileSize: file.size,
      contentType:
        file.type ||
        (kind === 'IMAGE' ? 'image/png' : kind === 'VIDEO_CLIP' ? 'video/mp4' : 'audio/wav'),
      sha256,
    },
    options(key),
  )
export const signAssetPart = (task: string, asset: string, partNumber: number) =>
  post<{ partNumber: number; url: string; expiresAt: string }[]>(
    `${assets(task)}/${id(asset)}/parts:sign`,
    { partNumbers: [partNumber] },
  )
export const completeAssetPart = (
  task: string,
  asset: string,
  partNumber: number,
  etag: string,
  partSize: number,
) =>
  post<CreationAsset>(`${assets(task)}/${id(asset)}/parts:complete`, {
    parts: [{ partNumber, etag, partSize }],
  })
export const completeAsset = (task: string, asset: string) =>
  post<CreationAsset>(`${assets(task)}/${id(asset)}:complete`)
export const retryAsset = (task: string, asset: string) =>
  post<CreationAsset>(`${assets(task)}/${id(asset)}:retry`)
export const cancelAsset = (task: string, asset: string) =>
  del<CreationAsset>(`${assets(task)}/${id(asset)}`)
export const assetDeletionImpact = (task: string, asset: string) =>
  get<{ allowed: boolean; references: number; message: string }>(
    `${assets(task)}/${id(asset)}/deletion-impact`,
  )
export const deleteReadyAsset = (task: string, asset: string) =>
  del<CreationAsset>(`${assets(task)}/${id(asset)}/media`)
export const readAssetUrl = (task: string, asset: string, role = 'NORMALIZED') =>
  post<SignedRead>(`${assets(task)}/${id(asset)}:read-url?role=${encodeURIComponent(role)}`)
export const estimateExecution = (
  task: string,
  expectedWorkspaceRevision: number,
  storyboardId: string,
  kind: Execution['kind'],
) =>
  post<ExecutionEstimate>(`${root(task)}/executions:estimate`, {
    expectedWorkspaceRevision,
    storyboardId,
    kind,
  })
export const startExecution = (
  task: string,
  estimate: ExecutionEstimate,
  maxAdditionalCostCny: number,
  key: string,
) =>
  post<Execution>(
    `${root(task)}/executions`,
    {
      expectedWorkspaceRevision: estimate.workspaceRevision,
      storyboardId: estimate.storyboardId,
      storyboardHash: estimate.storyboardHash,
      providerFingerprint: estimate.providerFingerprint,
      kind: estimate.kind,
      maxAdditionalCostCny,
    },
    options(key),
  )
export const listExecutions = (task: string) => get<Execution[]>(`${root(task)}/executions`)
export type StyleOption = { id: string; label: string; summary: string }
export const listStyles = (task: string) => get<StyleOption[]>(`${root(task)}/styles`)
export const updateStyle = (
  task: string,
  revision: number,
  styleId: string,
  stylePrompt: string | null,
  accent?: string | null,
  radius?: number | null,
  grid?: number | null,
) =>
  patch<Runtime>(`${root(task)}/style`, {
    expectedWorkspaceRevision: revision,
    styleId,
    stylePrompt,
    accent: accent ?? null,
    radius: radius ?? null,
    grid: grid ?? null,
  })
export const updateSubtitle = (task: string, revision: number, size: number) =>
  patch<Runtime>(`${root(task)}/subtitle`, {
    expectedWorkspaceRevision: revision,
    subtitleSize: size,
  })
export const cancelExecution = (task: string, execution: string) =>
  post<Execution>(`${root(task)}/executions/${id(execution)}:cancel`)
export const deleteExecution = (task: string, execution: string) =>
  del<void>(`${root(task)}/executions/${id(execution)}`)
export const executionDownload = (task: string, execution: string, name: string) =>
  get<SignedRead & { label: string; fileName: string; versionId: string | null }>(
    `${root(task)}/executions/${id(execution)}/downloads/${id(name)}`,
  )
export const readTiming = (task: string, board: string) =>
  get<Timing>(`${root(task)}/storyboards/${id(board)}/timing`)
export const applyTiming = (
  task: string,
  board: string,
  expectedWorkspaceRevision: number,
  adjustments: { sceneId: string; proposalCode: string; durationMs: number }[],
  key: string,
) =>
  post<{ board: Storyboard }>(
    `${root(task)}/storyboards/${id(board)}/timeline:apply`,
    { expectedWorkspaceRevision, adjustments },
    options(key),
  )
export const importSubtitles = (
  task: string,
  board: string,
  expectedWorkspaceRevision: number,
  sceneId: string,
  srt: string,
  key: string,
) =>
  post<Storyboard>(
    `${root(task)}/storyboards/${id(board)}/subtitles:import`,
    { expectedWorkspaceRevision, sceneId, srt },
    options(key),
  )
export const proposeRevision = (
  task: string,
  expectedWorkspaceRevision: number,
  storyboardId: string,
  instruction: string,
  key: string,
) =>
  post<RevisionProposal>(
    `${root(task)}/revisions:propose`,
    { expectedWorkspaceRevision, storyboardId, instruction },
    options(key),
  )
export const applyRevision = (task: string, proposal: RevisionProposal) =>
  post<Storyboard>(`${root(task)}/revisions/${id(proposal.proposalId!)}:apply`, {
    expectedWorkspaceRevision: proposal.workspaceRevision,
  })
export const readVideoDrafts = (task: string) => get<VideoDraftWorkspace>(`${root(task)}/drafts`)
export const startVideoDraft = (task: string, input: VideoDraftRequest, key: string) =>
  post<VideoDraft>(`${root(task)}/drafts`, input, options(key))
export const cancelVideoDraft = (task: string, draft: string) =>
  post<VideoDraft>(`${root(task)}/drafts/${id(draft)}:cancel`)

/** 一幕的代码动画状态；与执行视图、模板表使用同一份结论。 */
export type SceneTemplateView = {
  sceneId: string
  templateId: string
  status: string
  confirmed: boolean
  bound: boolean
  assetReady: boolean
  currentRevision: boolean
  durationMs: number
  frameCount: number
  styleId: string
  attempts: number
  elapsedMs: number
  qualityChecked: boolean
  qualityPassed: boolean
  visionChecked: boolean
  visionPassed: boolean
  qualityIssues: string[]
  visionIssues: string[]
  failureCode: string | null
  failureMessage: string | null
  createTime: string | null
  generationMode: string
  agentRounds: number
  costCny: number
}
export type SceneTemplateResult = {
  sceneId: string
  templateId: string
  status: string
  bound: boolean
  videoAssetId: string | null
  templateHash: string
  videoUrl: string | null
  expiresAt: string | null
  elapsedMs: number
  attempts: number
  notes: string[]
  visionChecked: boolean
  visionIssues: string[]
  qualityChecked: boolean
  qualityIssues: string[]
  reason: string | null
  reused: boolean
  generationMode: string
  agentRounds: number
  costCny: number
}
export const readSceneTemplates = (task: string, board: string) =>
  get<SceneTemplateView[]>(`${root(task)}/storyboards/${id(board)}/scene-templates`)
/** regenerate 为真时忽略已有产物重新生成；默认复用同一批输入的冻结版本，不重复花钱。 */
export const generateSceneTemplate = (
  task: string,
  board: string,
  sceneId: string,
  regenerate = false,
  effort?: string,
) =>
  post<SceneTemplateResult>(`${root(task)}/storyboards/${id(board)}/scene-templates`, {
    sceneId,
    regenerate,
    effort: effort || null,
  })
export const confirmSceneTemplate = (task: string, board: string, templateId: string) =>
  post<SceneTemplateView>(
    `${root(task)}/storyboards/${id(board)}/scene-templates/${id(templateId)}:confirm`,
  )
export const disableSceneTemplate = (task: string, board: string, templateId: string) =>
  post<SceneTemplateView>(
    `${root(task)}/storyboards/${id(board)}/scene-templates/${id(templateId)}:disable`,
  )
export const enableSceneTemplate = (task: string, board: string, templateId: string) =>
  post<SceneTemplateView>(
    `${root(task)}/storyboards/${id(board)}/scene-templates/${id(templateId)}:enable`,
  )

/** 只管一幕的重渲结果：mode 决定复用、按冻结 HTML 重渲还是重新生成。 */
export type SceneRerenderResult = {
  sceneId: string
  mode: string
  templateId: string
  status: string
  bound: boolean
  reused: boolean
  videoUrl: string | null
  expiresAt: string | null
  costCny: number
  attempts: number
  elapsedMs: number
  note: string | null
}
export type SceneCost = {
  sceneId: string
  versions: number
  promptTokens: number
  completionTokens: number
  costCny: number
  elapsedMs: number
}
export type SceneCoverage = {
  total: number
  ready: number
  /** 本身已有实拍或 AI 视频素材的幕，不参与代码动画覆盖。 */
  footage: number
  missing: string[]
  styleId: string | null
}
/** 本片会有几幕用「模型写 HTML/GSAP、侧车渲染」的代码动画；缺的幕由控制台一键补齐。 */
export const readSceneCoverage = (task: string, board: string) =>
  get<SceneCoverage>(`${root(task)}/storyboards/${id(board)}/scene-templates:coverage`)

export const rerenderScene = (
  task: string,
  board: string,
  sceneId: string,
  mode = 'AUTO',
  effort?: string,
) =>
  post<SceneRerenderResult>(
    `${root(task)}/storyboards/${id(board)}/scenes/${id(sceneId)}:rerender`,
    { mode, effort: effort || null },
  )
export const readSceneCosts = (task: string, board: string) =>
  get<SceneCost[]>(`${root(task)}/storyboards/${id(board)}/scenes:usage`)
