import type {
  ReplayStatus,
  ReplaySummary,
  RunArtifact,
  RunArtifactPage,
  RecordingFramesPage,
  TaskDetail,
  TaskEvent,
  TaskEventPage,
} from '@contracts/types'
import { API_BASE, request, requestBlob } from '@/api/client'

const PAGE_SIZE = 200
const MAX_PAGES = 100

export function getTask(taskId: string): Promise<TaskDetail> {
  return request<TaskDetail>(`/tasks/${encodeURIComponent(taskId)}`)
}

export function getReplaySummary(runId: string): Promise<ReplaySummary> {
  return request<ReplaySummary>(`/runs/${encodeURIComponent(runId)}/replay`)
}

export function getEventsPage(
  runId: string,
  afterSeq: number,
  limit = PAGE_SIZE,
): Promise<TaskEventPage> {
  return request<TaskEventPage>(
    `/runs/${encodeURIComponent(runId)}/events?afterSeq=${afterSeq}&limit=${limit}`,
  )
}

export async function getAllEvents(runId: string): Promise<TaskEvent[]> {
  const items: TaskEvent[] = []
  let afterSeq = 0

  for (let pageNo = 0; pageNo < MAX_PAGES; pageNo++) {
    const page = await getEventsPage(runId, afterSeq)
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

export function getArtifactsPage(
  runId: string,
  afterSeq: number,
  limit = PAGE_SIZE,
): Promise<RunArtifactPage> {
  return request<RunArtifactPage>(
    `/runs/${encodeURIComponent(runId)}/artifacts?afterSeq=${afterSeq}&limit=${limit}`,
  )
}

export async function getAllArtifacts(runId: string): Promise<RunArtifact[]> {
  const items: RunArtifact[] = []
  let afterSeq = 0

  for (let pageNo = 0; pageNo < MAX_PAGES; pageNo++) {
    const page = await getArtifactsPage(runId, afterSeq)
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

export function getRecordingFramesPage(
  sessionId: string,
  afterOffsetMs: number,
  limit: number,
): Promise<RecordingFramesPage> {
  return request<RecordingFramesPage>(
    `/sessions/${encodeURIComponent(sessionId)}/recording/frames`
      + `?afterOffsetMs=${afterOffsetMs}&limit=${limit}`,
  )
}

export function getArtifactBlob(artifact: RunArtifact): Promise<Blob> {
  const contentPath = artifact.contentPath.startsWith(`${API_BASE}/`)
    ? artifact.contentPath.slice(API_BASE.length)
    : artifact.contentPath
  return requestBlob(contentPath)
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
    case 'artifact-not-found':
      return '该事件没有可用的证据截图。'
    default:
      return message
  }
}
