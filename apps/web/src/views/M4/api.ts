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
import { API_BASE, ApiError, request, requestBlob } from '@/api/client'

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

export function saveBlob(blob: Blob, fileName: string): void {
  if (typeof document === 'undefined') {
    return
  }
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = fileName
  link.style.display = 'none'
  document.body.appendChild(link)
  link.click()
  link.remove()
  window.setTimeout(() => URL.revokeObjectURL(url), 1_000)
}

export async function downloadArtifact(artifact: RunArtifact): Promise<void> {
  const blob = await getArtifactBlob(artifact)
  const fallbackName = artifact.artifactKey.split('/').pop() || `artifact-${artifact.seq}.jpg`
  saveBlob(blob, artifact.fileName || fallbackName)
}

/**
 * 下载当前录像帧：预签名地址先取 Blob 再触发保存。
 *
 * <p>开发期前端在 :5173、媒体在 :8080，但 M2 的 /api/media/** 已放行跨源读取，
 * 所以不能只对同源地址 fetch——否则跨源时退回普通链接，download 属性不生效，
 * 容易变成新标签页打开而不是保存文件。CORS 不可用或网络失败时再退回普通链接。
 */
export async function downloadFrameUrl(url: string, fileName: string): Promise<void> {
  try {
    const parsed = new URL(url, window.location.origin)
    if (parsed.protocol === 'http:' || parsed.protocol === 'https:') {
      const response = await fetch(parsed.toString(), {
        cache: 'no-store',
        credentials: 'omit',
      })
      if (response.ok) {
        saveBlob(await response.blob(), fileName)
        return
      }
    }
  } catch {
    // 预签名地址 CORS 不可用或网络失败时，交给浏览器按链接下载/打开。
  }
  if (typeof document === 'undefined') {
    return
  }
  const link = document.createElement('a')
  link.href = url
  link.download = fileName
  link.target = '_blank'
  link.rel = 'noopener'
  link.style.display = 'none'
  document.body.appendChild(link)
  link.click()
  link.remove()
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
      return { label: '录制中', tag: 'primary', description: '任务仍在运行，正在生成关键帧' }
    case 'NO_SESSION':
      return { label: '无浏览器会话', tag: 'info', description: '本次任务尚未创建或未保留浏览器会话' }
    case 'DISABLED':
      return { label: '未启用录像', tag: 'info', description: '本次运行没有可用录像' }
    case 'FAILED':
      return { label: '录制失败', tag: 'danger', description: '录像生成失败' }
    case 'EXPIRED':
      return { label: '录像已过期', tag: 'warning', description: '录像已超过保留期限' }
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
  // client.ts 抛的是 ApiError(status, code, detail)，message 只是 detail 原文，
  // 不含 JSON body，所以先读 code；正则分支留给仍抛 `HTTP <status>: <body>` 的调用方。
  if (error instanceof ApiError) {
    return CODE_TEXT[error.code] ?? (error.message || '回放请求失败')
  }
  const message = error instanceof Error ? error.message : String(error)
  const code = message.match(/"code"\s*:\s*"([^"]+)"/)?.[1]
  if (code && CODE_TEXT[code]) {
    return CODE_TEXT[code]
  }
  return message
}

const CODE_TEXT: Record<string, string> = {
  'run-not-found': '该 Run 不存在，或已经超过保留期。',
  'project-mismatch': '该 Run 不属于当前项目，或缺少 X-Project-Id。',
  unauthenticated: '登录状态无效，请重新登录后再试。',
  internal: '回放服务内部错误，请记录 Run ID 后反馈。',
  'artifact-not-found': '该事件没有可用的证据截图。',
  'recording-not-found': '该录像不存在，或已超过 30 天保留期。',
  'task-not-found': '该任务不存在，或不属于当前项目。',
  'invalid-argument': '请求参数不符合契约要求。',
}
