import { request } from '@/api/client'
import type { RunStatus, TaskDetail, TaskList } from '@contracts/types'

/** 任务列表查询参数（page 从 0 开始；statuses 会以逗号拼成契约的 status 多值参数）。 */
export interface TaskListQuery {
  page?: number
  size?: number
  statuses?: RunStatus[]
  keyword?: string
}

/** 任务列表：GET /api/tasks?page&size&status&keyword。 */
export function listTasks(query: TaskListQuery = {}, signal?: AbortSignal): Promise<TaskList> {
  const qs = new URLSearchParams()
  qs.set('page', String(query.page ?? 0))
  qs.set('size', String(query.size ?? 20))
  if (query.statuses && query.statuses.length > 0) {
    qs.set('status', query.statuses.join(','))
  }
  const keyword = query.keyword?.trim()
  if (keyword) qs.set('keyword', keyword)
  return request<TaskList>(`/tasks?${qs.toString()}`, { signal })
}

/**
 * 任务详情：GET /api/tasks/{taskId}。
 * runId 可选：指定后返回对应历史 run 的详情（缺失该 run 时由服务端决定回退/报错）。
 */
export function getTask(taskId: string, runId?: string | null, signal?: AbortSignal): Promise<TaskDetail> {
  const qs = runId ? `?runId=${encodeURIComponent(runId)}` : ''
  return request<TaskDetail>(`/tasks/${encodeURIComponent(taskId)}${qs}`, { signal })
}
