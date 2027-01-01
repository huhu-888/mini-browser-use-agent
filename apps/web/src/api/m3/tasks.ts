import { request } from './http'
import type { RunStatus, TaskDetail, TaskList } from '@contracts/types'
export interface TaskListQuery { page?: number; size?: number; statuses?: RunStatus[]; keyword?: string }
export function listTasks(query: TaskListQuery = {}, signal?: AbortSignal): Promise<TaskList> {
  const qs = new URLSearchParams()
  qs.set('page', String(query.page ?? 0))
  qs.set('size', String(query.size ?? 20))
  if (query.statuses && query.statuses.length > 0) qs.set('status', query.statuses.join(','))
  const keyword = query.keyword?.trim()
  if (keyword) qs.set('keyword', keyword)
  return request<TaskList>(`/tasks?${qs.toString()}`, { signal })
}
// runId 可选：指定后返回对应历史 run 的详情（缺失该 run 时由服务端决定回退/报错）。
export function getTask(taskId: string, runId?: string | null, signal?: AbortSignal): Promise<TaskDetail> {
  const qs = runId ? `?runId=${encodeURIComponent(runId)}` : ''
  return request<TaskDetail>(`/tasks/${encodeURIComponent(taskId)}${qs}`, { signal })
}
