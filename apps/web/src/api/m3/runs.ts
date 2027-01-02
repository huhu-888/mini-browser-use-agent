import { request } from './http'
import type { ConfirmRequest, ConfirmResponse, ReplaySummary, RunDetail, RunStatusResponse, RunTaskRequest,
  RunTaskResponse, StopRunRequest, TakeoverResponse, TaskEvent, TaskEventPage } from '@contracts/types'
export function createRun(body: RunTaskRequest): Promise<RunTaskResponse> {
  return request<RunTaskResponse>('/runs', { method: 'POST', body: JSON.stringify(body) })
}
export function getRun(runId: string, signal?: AbortSignal): Promise<RunDetail> {
  return request<RunDetail>(`/runs/${encodeURIComponent(runId)}`, { signal })
}
export function getReplaySummary(runId: string, signal?: AbortSignal): Promise<ReplaySummary> {
  return request<ReplaySummary>(`/runs/${encodeURIComponent(runId)}/replay`, { signal })
}
export interface ListRunEventsQuery { afterSeq?: number; limit?: number }
// 事件增量：GET /api/runs/{runId}/events?afterSeq=&limit=（limit 上限 500）。
export function listRunEvents(runId: string, query: ListRunEventsQuery = {}, signal?: AbortSignal): Promise<TaskEventPage> {
  const qs = new URLSearchParams()
  qs.set('afterSeq', String(query.afterSeq ?? 0))
  qs.set('limit', String(query.limit ?? 200))
  return request<TaskEventPage>(`/runs/${encodeURIComponent(runId)}/events?${qs.toString()}`, { signal })
}
// 拉全一个 run 的全部事件（按 nextAfterSeq 翻页，直到 hasMore=false 或游标不再前进）。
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
// 停止：POST /api/runs/{runId}/stop（只对非终态有效；当前步不强行中断）。
export function stopRun(runId: string, body: StopRunRequest = { reason: 'user' }): Promise<RunStatusResponse> {
  return request<RunStatusResponse>(`/runs/${encodeURIComponent(runId)}/stop`, { method: 'POST', body: JSON.stringify(body) })
}
export function takeoverRun(runId: string): Promise<TakeoverResponse> {
  return request<TakeoverResponse>(`/runs/${encodeURIComponent(runId)}/takeover`, { method: 'POST' })
}
export function returnRun(runId: string): Promise<RunStatusResponse> {
  return request<RunStatusResponse>(`/runs/${encodeURIComponent(runId)}/return`, { method: 'POST' })
}
export function confirmRun(runId: string, body: ConfirmRequest): Promise<ConfirmResponse> {
  return request<ConfirmResponse>(`/runs/${encodeURIComponent(runId)}/confirm`, { method: 'POST', body: JSON.stringify(body) })
}
