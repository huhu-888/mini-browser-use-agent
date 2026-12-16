import type {
  ReplayStatus,
  ReplaySummary,
  RunArtifact,
  RunArtifactPage,
  RecordingFrame,
  RecordingFramesPage,
  TaskDetail,
  TaskEvent,
  TaskEventPage,
} from '@contracts/types'
import { asApiError, isAbortError, problemMessage, request } from '@/api/client'

const PAGE_SIZE = 200
const MAX_PAGES = 100

/**
 * 回放数据归属校验：接口以 runId 作为路径参数，响应里（分页外层/条目）也必须带同一个 runId。
 * 不一致时说明响应被串页/串数据，必须作为数据错误中止，不能静默混入当前回放。
 */
function assertRunId(context: string, expected: string, actual: unknown): void {
  if (actual !== expected) {
    throw new Error(
      `${context}归属校验失败：请求 Run ${expected}，响应为 ${String(actual ?? '（缺失）')}`,
    )
  }
}

export function getTask(taskId: string, signal?: AbortSignal): Promise<TaskDetail> {
  return request<TaskDetail>(`/tasks/${encodeURIComponent(taskId)}`, { signal })
}

export function getReplaySummary(runId: string, signal?: AbortSignal): Promise<ReplaySummary> {
  return request<ReplaySummary>(`/runs/${encodeURIComponent(runId)}/replay`, { signal })
}

export async function getAllEvents(runId: string, signal?: AbortSignal): Promise<TaskEvent[]> {
  const items: TaskEvent[] = []
  let afterSeq = 0

  for (let pageNo = 0; pageNo < MAX_PAGES; pageNo++) {
    const page = await request<TaskEventPage>(
      `/runs/${encodeURIComponent(runId)}/events?afterSeq=${afterSeq}&limit=${PAGE_SIZE}`,
      { signal },
    )
    assertRunId('事件分页', runId, page.runId)
    for (const item of page.items) {
      // TaskEvent.runId 是契约必填字段（逐事件冗余，防跨 run 拼接）
      assertRunId('事件条目', runId, item.runId)
    }
    items.push(...page.items)
    if (!page.hasMore) {
      return items
    }
    if (page.nextAfterSeq <= afterSeq) {
      throw new Error(`事件分页游标没有前进：${page.nextAfterSeq}`)
    }
    afterSeq = page.nextAfterSeq
  }
  throw new Error(`事件超过 ${MAX_PAGES} 页，疑似分页异常`)
}

export async function getAllArtifacts(runId: string, signal?: AbortSignal): Promise<RunArtifact[]> {
  const items: RunArtifact[] = []
  let afterSeq = 0

  for (let pageNo = 0; pageNo < MAX_PAGES; pageNo++) {
    const page = await request<RunArtifactPage>(
      `/runs/${encodeURIComponent(runId)}/artifacts?afterSeq=${afterSeq}&limit=${PAGE_SIZE}`,
      { signal },
    )
    assertRunId('Artifact 分页', runId, page.runId)
    for (const item of page.items) {
      // 契约里 RunArtifact 本身不带 runId（只有分页外层带）；若服务端额外下发了 runId，同样必须与请求一致
      const itemRunId = (item as RunArtifact & { runId?: unknown }).runId
      if (itemRunId !== undefined) {
        assertRunId('Artifact 条目', runId, itemRunId)
      }
    }
    items.push(...page.items)
    if (!page.hasMore) {
      return items
    }
    if (page.nextAfterSeq <= afterSeq) {
      throw new Error(`Artifact 分页游标没有前进：${page.nextAfterSeq}`)
    }
    afterSeq = page.nextAfterSeq
  }
  throw new Error(`Artifact 超过 ${MAX_PAGES} 页，疑似分页异常`)
}

export async function getAllRecordingFrames(
  sessionId: string,
  signal?: AbortSignal,
): Promise<RecordingFrame[]> {
  const items: RecordingFrame[] = []
  let afterOffsetMs = -1

  for (let pageNo = 0; pageNo < MAX_PAGES; pageNo++) {
    const page = await request<RecordingFramesPage>(
      `/sessions/${encodeURIComponent(sessionId)}/recording/frames`
        + `?afterOffsetMs=${afterOffsetMs}&limit=${PAGE_SIZE}`,
      { signal },
    )
    items.push(...page.items)
    if (!page.hasMore) {
      return items.sort((left, right) => left.offsetMs - right.offsetMs)
    }
    const next = page.nextAfterOffsetMs
    if (next == null || next <= afterOffsetMs) {
      throw new Error(`关键帧分页游标没有前进：${String(next)}`)
    }
    afterOffsetMs = next
  }
  throw new Error(`关键帧超过 ${MAX_PAGES} 页，疑似分页异常`)
}

export interface ReplayStatusMeta {
  label: string
  tag: 'success' | 'info' | 'warning' | 'danger' | 'primary'
  description: string
}

export function replayStatusMeta(status: ReplayStatus): ReplayStatusMeta {
  switch (status) {
    case 'READY':
      return { label: '可回放', tag: 'success', description: '关键帧和事件时间轴已经就绪' }
    case 'RECORDING':
      return { label: '录制中', tag: 'primary', description: 'Run 尚未结束，关键帧仍在生成' }
    case 'NO_SESSION':
      return { label: '无浏览器会话', tag: 'info', description: 'Run 尚未创建或未保留浏览器会话' }
    case 'DISABLED':
      return { label: '未启用录像', tag: 'info', description: '该 Run 没有可用的 Recording' }
    case 'FAILED':
      return { label: '录制失败', tag: 'danger', description: 'Recording 生成失败，不能进入回放' }
    case 'EXPIRED':
      return { label: '录像已过期', tag: 'warning', description: 'Recording 已超过 retentionUntil' }
    default:
      // 运行时兜底：服务端若返回契约外的新状态，按不可回放展示而不是让页面崩掉；不新增枚举值
      return {
        label: `未知状态（${String(status)}）`,
        tag: 'info',
        description: '服务端返回了未识别的回放状态，回放区暂不可用。',
      }
  }
}

/**
 * 事件定位到录制时间轴。agent.action.ts 是契约指定的动作定位时刻；
 * 其他事件仍展示在时间轴上，但选择时同样按其服务器时间寻找前置帧。
 */
export function toRecordingOffset(event: TaskEvent, startedAt?: number): number | null {
  if (startedAt == null || !Number.isFinite(event.ts)) {
    return null
  }
  return Math.max(0, event.ts - startedAt)
}

/** 返回 offsetMs 不大于目标偏移的最后一帧；没有前置帧时返回 -1。 */
export function nearestPrecedingFrame(frames: RecordingFrame[], offsetMs: number): number {
  let low = 0
  let high = frames.length - 1
  let found = -1
  while (low <= high) {
    const mid = Math.floor((low + high) / 2)
    if (frames[mid].offsetMs <= offsetMs) {
      found = mid
      low = mid + 1
    } else {
      high = mid - 1
    }
  }
  return found
}

export function formatOffset(offsetMs: number): string {
  const totalSeconds = Math.max(0, offsetMs) / 1000
  const minutes = Math.floor(totalSeconds / 60)
  const seconds = Math.floor(totalSeconds % 60)
  const tenths = Math.floor((totalSeconds * 10) % 10)
  return `${String(minutes).padStart(2, '0')}:${String(seconds).padStart(2, '0')}.${tenths}`
}

export function readableError(error: unknown): string {
  if (isAbortError(error)) {
    return '请求已取消'
  }
  const apiError = asApiError(error)
  if (apiError) {
    // 401：全局已清理登录态并跳登录页；这里保留可读说明（页面卸载前可能短暂展示）
    if (apiError.status === 401 || apiError.code === 'unauthenticated') {
      return '登录状态无效或已过期，请重新登录后再试。'
    }
    switch (apiError.code) {
      case 'run-not-found':
        return '该 Run 不存在，或已经超过保留期。'
      case 'project-mismatch':
        return '该 Run 不属于当前项目，或缺少 X-Project-Id。'
      case 'internal':
        return '回放服务内部错误，请记录 Run ID 后反馈。'
      default:
        // 403（非项目成员/无权限）等：不吞 problem.detail/title，带状态码展示
        return `${problemMessage(apiError)}（HTTP ${apiError.status}）`
    }
  }
  // 非 HTTP 错误（如上面的归属校验失败、分页游标异常）：原样展示 message
  const message = error instanceof Error ? error.message : String(error)
  const legacyCode = message.match(/"code"\s*:\s*"([^"]+)"/)?.[1]
  switch (legacyCode) {
    case 'run-not-found':
      return '该 Run 不存在，或已经超过保留期。'
    case 'project-mismatch':
      return '该 Run 不属于当前项目，或缺少 X-Project-Id。'
    case 'unauthenticated':
      return '登录状态无效，请重新登录后再试。'
    case 'internal':
      return '回放服务内部错误，请记录 Run ID 后反馈。'
    default:
      return message
  }
}
