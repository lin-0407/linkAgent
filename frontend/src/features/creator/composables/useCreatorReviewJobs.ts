import { computed, ref, watch, type Ref } from 'vue'
import { ApiError } from '@/shared/api/http'
import { creationKey } from '@/features/creator/api/creationProduction'
import {
  enqueueCreatorReview,
  getCreatorFeedbackReport,
  getCreatorReport,
  getCreatorReviewJobs,
} from '@/features/creator/api/creator'
import type {
  CreatorFeedbackAnalyzePayload,
  CreatorFeedbackReport,
  CreatorReport,
  CreatorReviewJob,
  CreatorReviewStage,
} from '@/features/creator/types/creator'

export function isCreatorReviewActive(job: CreatorReviewJob | undefined) {
  return job?.status === 'QUEUED' || job?.status === 'RUNNING'
}

export function useCreatorReviewJobs(
  selectedTaskId: Ref<string>,
  result: {
    feedback: (report: CreatorFeedbackReport) => void
    overall: (report: CreatorReport) => void
    superseded: (taskId: string) => void
  },
  showError: (error: unknown) => void,
) {
  const jobs = ref<CreatorReviewJob[]>([])
  const submitting = ref<CreatorReviewStage | null>(null)
  const feedback = computed(() => jobs.value.find((job) => job.stage === 'FEEDBACK'))
  const overall = computed(() => jobs.value.find((job) => job.stage === 'OVERALL'))
  const active = computed(() => jobs.value.find(isCreatorReviewActive))
  const isBusy = computed(() => Boolean(submitting.value || active.value))
  const isAnalyzingFeedback = computed(() => submitting.value === 'FEEDBACK' || isCreatorReviewActive(feedback.value))
  const isGeneratingOverall = computed(() => submitting.value === 'OVERALL' || isCreatorReviewActive(overall.value))
  const attempts = new Map<CreatorReviewStage, { signature: string; key: string }>()
  let generation = 0

  watch(selectedTaskId, () => {
    ++generation
    jobs.value = []
    attempts.clear()
    submitting.value = null
  }, { flush: 'sync' })

  function matches(taskId: string, version: number) {
    return selectedTaskId.value === taskId && generation === version
  }

  async function load(taskId: string) {
    const version = generation
    const before = jobs.value
    try {
      const latest = await getCreatorReviewJobs(taskId)
      if (matches(taskId, version) && jobs.value === before && !submitting.value) {
        await applyJobs(taskId, version, latest)
      }
    } catch {
      // 应用仍可读取已保存报告，任务状态请求可在再次打开时恢复。
    }
    return matches(taskId, version) ? jobs.value : []
  }

  async function readCompleted(taskId: string, job: CreatorReviewJob, signal?: AbortSignal) {
    try {
      if (job.stage === 'FEEDBACK') {
        const report = await getCreatorFeedbackReport(taskId, signal)
        return report.reportId === job.reportId ? () => result.feedback(report) : null
      }
      const report = await getCreatorReport(taskId, signal)
      return report.reportId === job.reportId ? () => result.overall(report) : null
    } catch (error) {
      if (error instanceof ApiError && error.status === 404) return null
      throw error
    }
  }

  async function applyJobs(taskId: string, version: number, latest: CreatorReviewJob[],
    completedJobId?: string, signal?: AbortSignal) {
    const before = jobs.value
    const stillCurrent = () => matches(taskId, version) && !signal?.aborted && jobs.value === before
    if (!stillCurrent()) return
    const finished = latest.find((job) => job.status === 'COMPLETED' && (
      job.jobId === completedJobId || before.some((prior) => prior.jobId === job.jobId && isCreatorReviewActive(prior))
    ))
    const publish = finished ? await readCompleted(taskId, finished, signal) : null
    if (!stillCurrent()) return
    jobs.value = latest
    publish?.()
    if (latest.some((job) => job.status === 'SUPERSEDED' &&
        before.some((prior) => prior.jobId === job.jobId && isCreatorReviewActive(prior)))) {
      result.superseded(taskId)
    }
  }

  async function submit(stage: CreatorReviewStage, payload: CreatorFeedbackAnalyzePayload = {}) {
    const taskId = selectedTaskId.value
    if (!taskId || isBusy.value) return false
    const version = generation
    const previous = jobs.value.find((job) => job.stage === stage)?.jobId
    const signature = JSON.stringify(payload)
    const priorAttempt = attempts.get(stage)
    const attempt = priorAttempt?.signature === signature ? priorAttempt : { signature, key: creationKey() }
    attempts.set(stage, attempt)
    submitting.value = stage
    try {
      let job: CreatorReviewJob
      try {
        job = await enqueueCreatorReview(taskId, stage, payload, attempt.key)
      } catch (error) {
        if (!matches(taskId, version)) return false
        const current = await getCreatorReviewJobs(taskId).catch(() => [])
        if (!matches(taskId, version)) return false
        const resumed = current.find((item) => item.stage === stage &&
          (item.jobId !== previous || isCreatorReviewActive(item)))
        if (!resumed) {
          if (current.some(isCreatorReviewActive)) await applyJobs(taskId, version, current)
          throw error
        }
        job = resumed
      }
      if (!matches(taskId, version)) return false
      await applyJobs(taskId, version, [...jobs.value.filter((item) => item.stage !== stage), job], job.jobId)
      if (!matches(taskId, version)) return false
      attempts.delete(stage)
      return true
    } catch (error) {
      if (matches(taskId, version)) showError(error)
      return false
    } finally {
      if (matches(taskId, version)) submitting.value = null
    }
  }

  watch(() => active.value?.jobId, (jobId, _, onCleanup) => {
    const taskId = selectedTaskId.value
    if (!jobId || !taskId) return
    const controller = new AbortController()
    const version = generation
    let timer: number
    async function poll() {
      try {
        const latest = await getCreatorReviewJobs(taskId, controller.signal)
        await applyJobs(taskId, version, latest, undefined, controller.signal)
      } catch {
        // 短时断线继续查询同一个作业，避免重复发起模型调用。
      }
      if (!controller.signal.aborted) timer = window.setTimeout(poll, 1500)
    }
    timer = window.setTimeout(poll, 800)
    onCleanup(() => {
      controller.abort()
      window.clearTimeout(timer)
    })
  })

  return { feedback, overall, isBusy, isAnalyzingFeedback, isGeneratingOverall, load, submit }
}
