import { computed, onBeforeUnmount, onMounted, ref, watch, type Ref } from 'vue'
import type { TaskDetail } from '@contracts/types'
import { asApiError, isAbortError } from '@/api/m3/http'
import { ElMessageBox } from 'element-plus'
import { useRouter } from 'vue-router'
import { buildRerunQuery, buildTaskCreateLocation } from './createFlow'
import { getTask } from '@/api/m3/tasks'
import { useRunEvents } from '@/composables/m3/useRunEvents'
import { apiErrorMessage } from './errorMessages'
import { isTerminalStatus } from './presentation'
export async function confirmStop() {
  try {
    await ElMessageBox.confirm('停止后本次运行无法恢复，已有记录会保留。', '停止任务？', {
      confirmButtonText: '确认停止', confirmButtonType: 'danger', autofocus: false, cancelButtonText: '取消', type: 'warning',
    })
    return true
  } catch { return false }
}
const refreshTypes = new Set(['confirm.request', 'confirm.resolved', 'run.finished', 'run.waiting_config',
  'human.takeover', 'human.return'])
interface TaskHooks { reset: () => void; canRead?: () => boolean; refreshArtifacts?: () => void; refreshEvents?: boolean }
export function useTaskMonitor(taskId: Ref<string>, hooks: TaskHooks) {
  const router = useRouter(), task = ref<TaskDetail | null>(null)
  const run = computed(() => task.value?.currentRun ?? null)
  const runId = computed(() => run.value?.runId ?? null)
  const runStatus = computed(() => run.value?.status ?? null)
  const loading = ref(true), refreshing = ref(false), notFound = ref(false)
  const loadError = ref(''), actionError = ref('')
  let current: AbortController | undefined, timer: number | undefined, disposed = false
  const readable = () => !disposed && !!taskId.value && (hooks.canRead?.() ?? true)
  function clearTaskTimer() {
    window.clearTimeout(timer)
    timer = undefined
  }
  function missing(message: string) {
    task.value = null
    notFound.value = true
    loadError.value = message
    clearTaskTimer()
    return false
  }
  async function fetchTask(silent: boolean): Promise<boolean> {
    if (!readable()) return false
    // 主动刷新或事件触发的读取接替上一轮，旧计时器不能再打断新请求。
    cancel()
    const id = taskId.value
    const request = new AbortController()
    current = request
    if (silent) refreshing.value = true
    else if (!task.value) loading.value = true
    try {
      const data = await getTask(id, null, request.signal)
      // 接口即便忽略 abort，旧请求也不能覆盖新任务或重新启动轮询。
      if (current !== request || id !== taskId.value || !readable()) return false
      if (!data?.taskId) return missing('服务端返回的任务数据为空')
      if (data.taskId !== id) {
        loadError.value = '任务编号不匹配，已忽略本次返回的数据'
        return false
      }
      task.value = data
      notFound.value = false
      loadError.value = ''
      return true
    } catch (err) {
      if (isAbortError(err) || current !== request || id !== taskId.value || !readable()) return false
      if (asApiError(err)?.status === 404) return missing(apiErrorMessage(err, '任务不存在或已被删除'))
      loadError.value = apiErrorMessage(err, '任务详情加载失败，请稍后重试')
      return false
    } finally {
      if (current === request) {
        current = undefined
        loading.value = refreshing.value = false
        if (readable() && !notFound.value && !isTerminalStatus(runStatus.value)) {
          timer = window.setTimeout(() => void fetchTask(true), 2000)
        }
      }
    }
  }
  const runEvents = useRunEvents(runId, {
    intervalMs: 1000, limit: 200, isTerminal: () => isTerminalStatus(runStatus.value),
    onNewEvents(batch) {
      if (batch.some(e => e?.type === 'artifact.screenshot' || e?.type === 'run.finished')) hooks.refreshArtifacts?.()
      if (batch.some(e => refreshTypes.has(e?.type))) void fetchTask(true)
    },
  })
  const eventsErrorText = computed(() => runEvents.error.value ? apiErrorMessage(runEvents.error.value, '事件流拉取失败，正在自动重试') : '')
  async function manualRefresh() {
    if (loading.value || refreshing.value) return
    if (hooks.refreshEvents) runEvents.refreshNow()
    await fetchTask(true)
  }
  function cancel() {
    clearTaskTimer()
    current?.abort()
    current = undefined
  }
  function start() {
    loading.value = !!taskId.value
    if (taskId.value) void fetchTask(false)
    else missing('缺少任务 ID')
  }
  watch(taskId, () => {
    cancel()
    task.value = null
    refreshing.value = notFound.value = false
    loadError.value = actionError.value = ''
    hooks.reset()
    start()
  })
  onMounted(start)
  onBeforeUnmount(() => { disposed = true; cancel() })
  const goList = () => void router.push({ name: 'tasks' })
  const goProfiles = () => void router.push({ name: 'profiles' })
  function onRerun() {
    if (task.value) void router.push(buildTaskCreateLocation(buildRerunQuery(task.value)))
  }
  return { goList, goProfiles, onRerun, task, run, runId, runStatus, loading, refreshing, loadError, notFound, actionError,
    clearTaskTimer, fetchTask, manualRefresh, runEvents, eventsErrorText }
}
