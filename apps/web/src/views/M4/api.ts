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
import { request } from '@/api/client'

const PAGE_SIZE = 200
const MAX_PAGES = 100

export function getTask(taskId: string): Promise<TaskDetail> {
  return request<TaskDetail>(`/tasks/${encodeURIComponent(taskId)}`)
}

export function getReplaySummary(runId: string): Promise<ReplaySummary> {
  return request<ReplaySummary>(`/runs/${encodeURIComponent(runId)}/replay`)
}

export async function getAllEvents(runId: string): Promise<TaskEvent[]> {
  const items: TaskEvent[] = []
  let afterSeq = 0

  for (let pageNo = 0; pageNo < MAX_PAGES; pageNo++) {
    const page = await request<TaskEventPage>(
      `/runs/${encodeURIComponent(runId)}/events?afterSeq=${afterSeq}&limit=${PAGE_SIZE}`,
    )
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

export async function getAllArtifacts(runId: string): Promise<RunArtifact[]> {
  const items: RunArtifact[] = []
  let afterSeq = 0

  for (let pageNo = 0; pageNo < MAX_PAGES; pageNo++) {
    const page = await request<RunArtifactPage>(
      `/runs/${encodeURIComponent(runId)}/artifacts?afterSeq=${afterSeq}&limit=${PAGE_SIZE}`,
    )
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

export async function getAllRecordingFrames(sessionId: string): Promise<RecordingFrame[]> {
  const items: RecordingFrame[] = []
  let afterOffsetMs = -1

  for (let pageNo = 0; pageNo < MAX_PAGES; pageNo++) {
    const page = await request<RecordingFramesPage>(
      `/sessions/${encodeURIComponent(sessionId)}/recording/frames`
        + `?afterOffsetMs=${afterOffsetMs}&limit=${PAGE_SIZE}`,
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
  const message = error instanceof Error ? error.message : String(error)
  const code = message.match(/"code"\s*:\s*"([^"]+)"/)?.[1]
  switch (code) {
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
