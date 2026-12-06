import { computed, reactive, ref } from 'vue'
import type { Ref } from 'vue'
import {
  createCreatorTask,
  deleteCreatorTask,
  getCreatorTask,
  listCreatorTasks,
  updateCreatorTask,
} from '@/features/creator/api/creator'
import { statusLabel } from '@/features/creator/composables/creatorWorkspaceUtils'
import type {
  CreatorTask,
  CreatorTaskCreatePayload,
  CreatorTaskSummary,
  CreatorTaskUpdatePayload,
} from '@/features/creator/types/creator'
import { useCreatorStore } from '@/features/creator/stores/creatorStore'

type TaskManageMode = 'create' | 'edit'
type TaskForDelete = Pick<CreatorTaskSummary, 'taskId' | 'taskName'>
const TASK_LIST_LIMIT = 50

export function useCreatorTask(errorRef: Ref<string>) {
  const creatorStore = useCreatorStore()
  let taskLoadVersion = 0
  let listLoadVersion = 0

  // ── 状态 ──
  const tasks = ref<CreatorTaskSummary[]>([])
  const selectedTask = ref<CreatorTask | null>(null)
  const taskManageMode = ref<TaskManageMode>('create')
  const taskSearchQuery = ref('')
  const taskStatusFilter = ref<'ALL' | CreatorTaskSummary['status']>('ALL')
  const pendingDeleteTask = ref<TaskForDelete | null>(null)

  const taskForm = reactive({
    taskName: '',
    videoType: '未分类',
    titleDraft: '',
    descriptionDraft: '',
    manuscript: '',
    subtitle: '',
  })

  // loading
  const isLoadingTasks = ref(false)
  const isCreatingTask = ref(false)
  const isUpdatingTask = ref(false)
  const isDeletingTask = ref(false)

  // ── 计算属性 ──
  const selectedTaskId = computed(() => selectedTask.value?.taskId ?? '')
  const hasSelectedTask = computed(() => selectedTaskId.value.length > 0)
  const hasSelectedTaskMaterials = computed(() => (selectedTask.value?.materials.length ?? 0) > 0)

  const hasTaskMaterialInput = computed(
    () =>
      hasText(taskForm.titleDraft) ||
      hasText(taskForm.descriptionDraft) ||
      hasText(taskForm.manuscript) ||
      hasText(taskForm.subtitle),
  )

  const hasUnsavedTaskFormInput = computed(() => {
    if (taskManageMode.value === 'edit' && selectedTask.value) {
      return taskForm.taskName.trim() !== selectedTask.value.taskName.trim() ||
        hasTaskAnalysisInputChanged(selectedTask.value)
    }
    if (
      selectedTask.value &&
      taskForm.taskName.trim() === selectedTask.value.taskName.trim() &&
      !hasTaskAnalysisInputChanged(selectedTask.value)
    ) {
      return false
    }
    return Boolean(
      taskForm.taskName.trim() ||
        normalizeVideoType(taskForm.videoType) !== '未分类' ||
        hasTaskMaterialInput.value,
    )
  })

  const filteredTasks = computed(() => {
    const keyword = taskSearchQuery.value.trim().toLowerCase()
    return tasks.value.filter((task) => {
      const matchStatus = taskStatusFilter.value === 'ALL' || task.status === taskStatusFilter.value
      if (!matchStatus) return false
      if (!keyword) return true
      return [task.taskName, task.videoType, task.taskId, statusLabel(task.status)]
        .join(' ')
        .toLowerCase()
        .includes(keyword)
    })
  })

  const taskSummaryStats = computed(() => {
    const stats = { total: tasks.value.length, draft: 0, inProgress: 0, done: 0 }
    for (const task of tasks.value) {
      if (task.status === 'DRAFT') stats.draft++
      else if (task.status === 'ANALYZED') stats.done++
      else stats.inProgress++
    }
    return stats
  })

  const taskSubmitLabel = computed(() => {
    if (taskManageMode.value === 'edit') return isUpdatingTask.value ? '保存中...' : '保存视频资料'
    return isCreatingTask.value ? '保存中...' : '保存视频资料'
  })

  const taskFormTitle = computed(() =>
    taskManageMode.value === 'edit' ? '编辑视频资料' : '填写视频资料',
  )

  const taskFormHint = computed(() =>
    taskManageMode.value === 'edit'
      ? '编辑当前任务后，旧材料会被覆盖，后续分析请重新生成。'
      : '先放入这期视频已有的标题、简介和文稿，后续会基于这些资料生成发布方案。',
  )

  const pendingDeleteTaskName = computed(() => pendingDeleteTask.value?.taskName ?? '')

  const currentVideoType = computed(() => {
    if (selectedTask.value?.videoType) return selectedTask.value.videoType
    return taskForm.videoType || '未分类'
  })

  // ── 工具函数 ──
  function showError(error: unknown) {
    errorRef.value = error instanceof Error ? error.message : String(error)
  }

  // ── 方法 ──

  async function refreshTasks() {
    const version = ++listLoadVersion
    isLoadingTasks.value = true
    errorRef.value = ''
    try {
      const result = await listCreatorTasks(TASK_LIST_LIMIT)
      if (version !== listLoadVersion) return
      tasks.value = result
      // 只有列表未达到查询上限时，缺少某行才说明它已经被删除。
      if (selectedTask.value && result.length < TASK_LIST_LIMIT &&
          !result.some((task) => task.taskId === selectedTask.value?.taskId)) resetSelectedWorkspace()
    } catch (error) {
      if (version === listLoadVersion) showError(error)
    } finally {
      if (version === listLoadVersion) isLoadingTasks.value = false
    }
  }

  function resetSelectedWorkspace() {
    selectedTask.value = null
    creatorStore.selectedTaskId = null
  }

  function resetTaskForm() {
    taskForm.taskName = ''
    taskForm.videoType = '未分类'
    taskForm.titleDraft = ''
    taskForm.descriptionDraft = ''
    taskForm.manuscript = ''
    taskForm.subtitle = ''
  }

  function fillTaskForm(task: CreatorTask) {
    taskForm.taskName = task.taskName ?? ''
    taskForm.videoType = task.videoType ?? '未分类'
    taskForm.titleDraft = getMaterialContent(task, 'TITLE_DRAFT')
    taskForm.descriptionDraft = getMaterialContent(task, 'DESCRIPTION_DRAFT')
    taskForm.manuscript = getMaterialContent(task, 'MANUSCRIPT')
    taskForm.subtitle = getMaterialContent(task, 'SUBTITLE')
  }

  function getMaterialContent(task: CreatorTask, materialType: string) {
    const found = task.materials.find((item) => item.materialType === materialType)
    return (found as Record<string, unknown>)?.content as string || (found as Record<string, unknown>)?.fileName as string || ''
  }

  /**
   * 判断本次编辑是否改变了发布前分析的输入。
   *
   * 后端生成建议时会同时读取四类材料和视频类型语境，因此前端不能只比较材料。
   * 只要其中任一项变化，就必须清空旧建议并创建新工作流会话，避免旧类型的方案继续进入反馈阶段。
   */
  function hasTaskAnalysisInputChanged(task: CreatorTask) {
    return normalizeVideoType(task.videoType) !== normalizeVideoType(taskForm.videoType) ||
      getMaterialContent(task, 'TITLE_DRAFT') !== taskForm.titleDraft.trim() ||
      getMaterialContent(task, 'DESCRIPTION_DRAFT') !== taskForm.descriptionDraft.trim() ||
      getMaterialContent(task, 'MANUSCRIPT') !== taskForm.manuscript.trim() ||
      getMaterialContent(task, 'SUBTITLE') !== taskForm.subtitle.trim()
  }

  function resetGeneratedTaskResults() {
    // 外部 composable/component 需在调用此方法后清空 suggestion/feedback 等
    // 此方法仅清空任务相关的 UI 状态
  }

  /** 创建新任务，返回完整任务对象供编排层加载关联数据 */
  async function submitTask(): Promise<CreatorTask | null> {
    if (!hasText(taskForm.taskName)) return null
    isCreatingTask.value = true
    errorRef.value = ''
    try {
      const task = await createCreatorTask({
        taskName: taskForm.taskName.trim(),
        videoType: taskForm.videoType || undefined,
        titleDraft: taskForm.titleDraft.trim() || undefined,
        descriptionDraft: taskForm.descriptionDraft.trim() || undefined,
        manuscript: taskForm.manuscript.trim() || undefined,
        subtitle: taskForm.subtitle.trim() || undefined,
        status: 'DRAFT',
      } as CreatorTaskCreatePayload)
      selectedTask.value = task
      creatorStore.selectedTaskId = task.taskId
      return task
    } catch (error) {
      showError(error)
      return null
    } finally {
      isCreatingTask.value = false
    }
  }

  /** 更新已有任务，返回完整任务对象 */
  async function submitUpdateTask(): Promise<CreatorTask | null> {
    if (!selectedTask.value || !hasText(taskForm.taskName)) return null
    isUpdatingTask.value = true
    errorRef.value = ''
    try {
      const payload: CreatorTaskUpdatePayload = {
        taskName: taskForm.taskName,
        videoType: taskForm.videoType || undefined,
        titleDraft: taskForm.titleDraft.trim() || undefined,
        descriptionDraft: taskForm.descriptionDraft.trim() || undefined,
        manuscript: taskForm.manuscript.trim() || undefined,
        subtitle: taskForm.subtitle.trim() || undefined,
      }
      const task = await updateCreatorTask(selectedTask.value.taskId, payload)
      selectedTask.value = task
      creatorStore.selectedTaskId = task.taskId
      return task
    } catch (error) {
      showError(error)
      return null
    } finally {
      isUpdatingTask.value = false
    }
  }

  /** 选中已有任务并加载完整数据，返回任务对象供编排层加载关联数据 */
  async function loadTask(taskId: string): Promise<CreatorTask | null> {
    const version = ++taskLoadVersion
    try {
      const task = await getCreatorTask(taskId)
      if (version !== taskLoadVersion) return null
      selectedTask.value = task
      creatorStore.selectedTaskId = task.taskId
      return task
    } catch (error) {
      if (version === taskLoadVersion) showError(error)
      return null
    }
  }

  async function confirmDeleteTask() {
    const taskId = pendingDeleteTask.value?.taskId
    if (!taskId || isDeletingTask.value) return null
    isDeletingTask.value = true
    errorRef.value = ''
    try {
      await deleteCreatorTask(taskId)
      if (selectedTask.value?.taskId === taskId) selectedTask.value = null
      if (creatorStore.selectedTaskId === taskId) creatorStore.selectedTaskId = null
      if (creatorStore.activeInteractiveTaskId === taskId) creatorStore.setActiveInteractiveTaskId(null)
      creatorStore.clearInteractiveTaskDraft(taskId)
      creatorStore.clearWorkflowMessageDraft(taskId)
      creatorStore.clearVideoCreationDraft(taskId)
      listLoadVersion++
      isLoadingTasks.value = false
      tasks.value = tasks.value.filter((task) => task.taskId !== taskId)
      pendingDeleteTask.value = null
      return taskId
    } catch (error) {
      showError(error)
      return null
    } finally {
      isDeletingTask.value = false
    }
  }

  function askDeleteTask(task: TaskForDelete) {
    errorRef.value = ''
    pendingDeleteTask.value = task
  }

  function cancelDeleteTask() {
    if (isDeletingTask.value) return
    pendingDeleteTask.value = null
    errorRef.value = ''
  }

  function startCreateTask() {
    taskManageMode.value = 'create'
    resetTaskForm()
  }

  function startEditTask() {
    if (!selectedTask.value) return
    taskManageMode.value = 'edit'
    fillTaskForm(selectedTask.value)
  }

  function cancelEditTask() {
    if (!selectedTask.value) {
      taskManageMode.value = 'create'
      return
    }
    fillTaskForm(selectedTask.value)
    taskManageMode.value = 'create'
  }

  // ── 选项列表 ──

  const taskStatusOptions: Array<{
    value: 'ALL' | CreatorTaskSummary['status']
    label: string
  }> = [
    { value: 'ALL', label: '全部状态' },
    { value: 'DRAFT', label: '草稿' },
    { value: 'PRE_PUBLISH_ANALYZED', label: '发布方案已确认' },
    { value: 'FEEDBACK_COLLECTING', label: '反馈待分析' },
    { value: 'FEEDBACK_ANALYZED', label: '反馈分析完成' },
    { value: 'COMPETITOR_ANALYZED', label: '竞品分析完成' },
    { value: 'ANALYZED', label: '总体复盘完成' },
  ]

  const videoTypeOptions = [
    '未分类', 'GLOBAL', '知识科普', '游戏实况', '游戏攻略',
    '数码测评', '影视杂谈', '生活记录', '鬼畜娱乐',
  ]

  return {
    // 状态
    tasks, selectedTask, taskManageMode, taskSearchQuery, taskStatusFilter,
    taskForm, pendingDeleteTask,
    isLoadingTasks, isCreatingTask, isUpdatingTask, isDeletingTask,
    // 计算
    selectedTaskId, hasSelectedTask, hasSelectedTaskMaterials,
    hasTaskMaterialInput, hasUnsavedTaskFormInput, filteredTasks, taskSummaryStats,
    taskSubmitLabel, taskFormTitle, taskFormHint, pendingDeleteTaskName,
    currentVideoType,
    // 选项
    taskStatusOptions, videoTypeOptions,
    // 方法
    refreshTasks, resetTaskForm, fillTaskForm, getMaterialContent,
    hasTaskAnalysisInputChanged, resetGeneratedTaskResults,
    submitTask, submitUpdateTask, loadTask, confirmDeleteTask,
    askDeleteTask, cancelDeleteTask,
    startCreateTask, startEditTask, cancelEditTask,
  }
}

// ── 内部工具 ──
const hasText = (v: string) => v.trim().length > 0

/**
 * 与后端默认值保持一致，避免空值和“未分类”在前端被误判为两次不同编辑。
 */
function normalizeVideoType(value: string | null | undefined) {
  const normalizedValue = value?.trim()
  return normalizedValue || '未分类'
}
