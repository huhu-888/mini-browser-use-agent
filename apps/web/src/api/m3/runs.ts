import { request } from './http'
import type {
  ConfirmRequest,
  ConfirmResponse,
  ReplaySummary,
  RunDetail,
  RunStatusResponse,
  RunTaskRequest,
  RunTaskResponse,
  StopRunRequest,
  TakeoverResponse,
  TaskEvent,
  TaskEventPage,
} from '@contracts/types'

/** 提交任务：POST /api/runs（202 → taskId + runId）。 */
export function createRun(body: RunTaskRequest): Promise<RunTaskResponse> {
  return request<RunTaskResponse>('/runs', { method: 'POST', body: JSON.stringify(body) })
}

/** run 当前状态快照：GET /api/runs/{runId}。 */
export function getRun(runId: string, signal?: AbortSignal): Promise<RunDetail> {
  return request<RunDetail>(`/runs/${encodeURIComponent(runId)}`, { signal })
}

export function getReplaySummary(runId: string, signal?: AbortSignal): Promise<ReplaySummary> {
  return request<ReplaySummary>(`/runs/${encodeURIComponent(runId)}/replay`, { signal })
}

export interface ListRunEventsQuery {
  afterSeq?: number
  limit?: number
}

/** 事件增量：GET /api/runs/{runId}/events?afterSeq=&limit=（limit 上限 500）。 */
export function listRunEvents(
  runId: string,
  query: ListRunEventsQuery = {},
  signal?: AbortSignal,
): Promise<TaskEventPage> {
  const qs = new URLSearchParams()
  qs.set('afterSeq', String(query.afterSeq ?? 0))
  qs.set('limit', String(query.limit ?? 200))
  return request<TaskEventPage>(`/runs/${encodeURIComponent(runId)}/events?${qs.toString()}`, { signal })
}

/**
 * 拉全一个 run 的全部事件（按 nextAfterSeq 翻页，直到 hasMore=false 或游标不再前进）。
 * 用于确认页这种「只需要一次性拿到最后一条 confirm.request」的场景。
 */
export async function fetchAllRunEvents(runId: string, signal?: AbortSignal, maxPages = 40): Promise<TaskEvent[]> {
  const all: TaskEvent[] = []
  let afterSeq = 0
  for (let i = 0; i < maxPages; i += 1) {
    const page = await listRunEvents(runId, { afterSeq, limit: 500 }, signal)
    const items = page.items ?? []
    all.push(...items)
    if (!page.hasMore || items.length === 0) break
    const lastItemSeq = items[items.length - 1]?.seq ?? afterSeq
    const next = Math.max(page.nextAfterSeq ?? 0, lastItemSeq)
    if (next <= afterSeq) break
    afterSeq = next
  }
  return all
}

/** 停止：POST /api/runs/{runId}/stop（只对非终态有效；当前步不强行中断）。 */
export function stopRun(runId: string, body: StopRunRequest = { reason: 'user' }): Promise<RunStatusResponse> {
  return request<RunStatusResponse>(`/runs/${encodeURIComponent(runId)}/stop`, {
    method: 'POST',
    body: JSON.stringify(body),
  })
}

/**
 * 人工接管：POST /api/runs/{runId}/takeover（无 body）。
 * RUNNING → WAITING_HUMAN 时返回新的 controlVersion；确认门 WAITING_CONFIRM → WAITING_HUMAN 时
 * 控制锁已在 HUMAN，返回沿用 ask_human 已镜像的 controlVersion（不递增）。
 */
export function takeoverRun(runId: string): Promise<TakeoverResponse> {
  return request<TakeoverResponse>(`/runs/${encodeURIComponent(runId)}/takeover`, { method: 'POST' })
}

/** 归还控制权：POST /api/runs/{runId}/return（无 body；WAITING_HUMAN → RUNNING）。 */
export function returnRun(runId: string): Promise<RunStatusResponse> {
  return request<RunStatusResponse>(`/runs/${encodeURIComponent(runId)}/return`, { method: 'POST' })
}

/** 确认门决定：POST /api/runs/{runId}/confirm（reject 时 note 必填；controlVersion 不符 409）。 */
export function confirmRun(runId: string, body: ConfirmRequest): Promise<ConfirmResponse> {
  return request<ConfirmResponse>(`/runs/${encodeURIComponent(runId)}/confirm`, {
    method: 'POST',
    body: JSON.stringify(body),
  })
}
