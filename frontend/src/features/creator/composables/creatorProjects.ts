import type { CreatorProject, CreatorProjectPhase } from '@/features/creator/types/creator'

export const projectPhaseLabels: Record<CreatorProjectPhase, string> = {
  CREATION: '创作',
  SCREENING: '成片试映',
  FEEDBACK: '观众反馈',
  REPORT: '总体复盘',
}

const states: Record<string, [label: string, next: string, tone?: 'attention' | 'ready']> = {
  IDEA: ['想法已保存', '继续创作'],
  MATERIALS: ['发布方案待确认', '打开发布方案'],
  PLANNING: ['正在生成发布方案', '查看方案进度'],
  PLANNED: ['发布方案已确认', '打开制作蓝图'],
  DRAFT_PREPARING: ['正在准备分镜', '查看制作进度'],
  DRAFT_RENDERING: ['正在制作', '查看制作进度'],
  DRAFT_STOPPING: ['正在结束制作', '查看制作进度'],
  DRAFT_WAITING: ['制作待处理', '查看原因', 'attention'],
  DRAFT_READY: ['初稿可看', '打开初稿', 'ready'],
  DRAFT_UNAVAILABLE: ['初稿文件不可用', '打开创作台', 'attention'],
  DRAFT_STOPPED: ['制作已结束', '继续创作'],
  MEDIA_PENDING: ['等待成片', '上传成片'],
  UPLOAD_PENDING: ['上传待完成', '继续上传'],
  UPLOAD_VERIFYING: ['正在校验成片', '查看上传进度'],
  MEDIA_PREPARING: ['正在准备试映', '查看媒体进度'],
  PROBING: ['正在检测媒体', '查看检测进度'],
  PROBE_PENDING: ['等待媒体检测', '检测成片'],
  MEDIA_FAILED: ['成片待处理', '查看原因', 'attention'],
  PROCESSING_PENDING: ['等待生成预览', '打开成片试映'],
  PROCESSING: ['正在生成预览', '查看处理进度'],
  PROCESSING_STOPPED: ['预览待处理', '查看原因', 'attention'],
  TRIAL_PENDING: ['等待发布前试映', '打开成片试映'],
  TRIAL_RUNNING: ['正在试映', '查看试映进度'],
  TRIAL_STOPPED: ['试映待处理', '查看原因', 'attention'],
  TRIAL_DONE: ['试映已完成', '查看试映报告', 'ready'],
  BINDING_PENDING: ['BV 待核验', '继续核对 BV', 'attention'],
  BOUND: ['已绑定 BV', '收集观众反馈', 'ready'],
  FEEDBACK_READ_QUEUED: ['等待反馈读取', '查看读取进度'],
  FEEDBACK_READING: ['正在读取反馈', '查看读取进度'],
  FEEDBACK_SAVING: ['正在保存反馈', '查看读取进度'],
  FEEDBACK_READ_FAILED: ['反馈读取未完成', '查看读取结果', 'attention'],
  FEEDBACK_PENDING: ['观众反馈待分析', '打开观众反馈'],
  FEEDBACK_ANALYSIS_QUEUED: ['等待分析反馈', '查看分析进度'],
  FEEDBACK_ANALYZING: ['正在分析反馈', '查看分析进度'],
  REPORT_PENDING: ['观众反馈已分析', '进入总体复盘'],
  OVERALL_QUEUED: ['等待生成复盘', '查看复盘进度'],
  OVERALL_GENERATING: ['正在生成复盘', '查看复盘进度'],
  REVIEWED: ['复盘已完成', '查看复盘', 'ready'],
  ARCHIVED: ['已归档', '查看复盘'],
}

export function projectLink(project: CreatorProject) {
  const step = project.activity === 'BINDING_PENDING' ? 'feedback' : project.entryStep
  return {
    name: 'creator',
    query: { taskId: project.taskId, step: step ?? undefined, draftId: project.draftId ?? undefined },
  }
}

export function projectState(project: CreatorProject) {
  return states[project.activity] ?? [projectPhaseLabels[project.phase], '打开项目']
}

export function projectProgressLabel(project: CreatorProject) {
  const version = project.draftVersion ? `V${project.draftVersion} · ` : ''
  const percent = project.progressPercent == null ? '' : ` ${project.progressPercent}%`
  return `${version}${projectState(project)[0]}${percent}`
}
