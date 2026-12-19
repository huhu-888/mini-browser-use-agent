/**
 * M3 专用 HTTP 适配层。
 *
 * 复用主干 @/api/session 的统一登录态与 @/api/client 的 API_BASE，
 * 只把 M3 页面需要的 problem+json 解析和错误类型补齐，不改公共客户端。
 */
import { API_BASE } from '@/api/client'
import { getProjectId, getToken } from '@/api/session'

export { API_BASE }

export interface ProblemDetails {
  type?: string
  title?: string
  status?: number
  detail?: string
  instance?: string
  code?: string
}

export class ApiError extends Error {
  readonly status: number
  readonly rawBody: string
  readonly problem: ProblemDetails | null
  readonly code: string

  constructor(status: number, rawBody: string, problem: ProblemDetails | null) {
    super(`HTTP ${status}: ${rawBody}`)
    this.name = 'ApiError'
    this.status = status
    this.rawBody = rawBody
    this.problem = problem
    this.code = problem?.code ?? ''
  }
}

export function parseProblem(rawBody: string, fallbackStatus: number): ProblemDetails | null {
  if (!rawBody) return null
  try {
    const parsed: unknown = JSON.parse(rawBody)
    if (!parsed || typeof parsed !== 'object') return null
    const obj = parsed as Record<string, unknown>
    const problem: ProblemDetails = {}
    if (typeof obj.type === 'string') problem.type = obj.type
    if (typeof obj.title === 'string') problem.title = obj.title
    if (typeof obj.status === 'number') problem.status = obj.status
    if (typeof obj.detail === 'string') problem.detail = obj.detail
    if (typeof obj.instance === 'string') problem.instance = obj.instance
    if (typeof obj.code === 'string') problem.code = obj.code
    if (problem.status === undefined) problem.status = fallbackStatus
    const useful = Boolean(problem.title || problem.detail || problem.code || problem.type)
    return useful ? problem : null
  } catch {
    return null
  }
}

export function asApiError(error: unknown): ApiError | null {
  return error instanceof ApiError ? error : null
}

export function isAbortError(error: unknown): boolean {
  if (error instanceof DOMException) return error.name === 'AbortError'
  return error instanceof Error && error.name === 'AbortError'
}

export function problemMessage(error: unknown): string {
  if (error instanceof ApiError && error.problem) {
    const detail = error.problem.detail?.trim()
    if (detail) return detail
    const title = error.problem.title?.trim()
    if (title && title !== error.problem.code) return title
    if (error.problem.code) return error.problem.code
  }
  const raw = error instanceof Error ? error.message : String(error ?? '')
  const brace = raw.indexOf('{')
  if (brace >= 0) {
    try {
      const body = JSON.parse(raw.slice(brace)) as Record<string, unknown>
      for (const key of ['detail', 'message', 'title', 'error'] as const) {
        const value = body[key]
        if (typeof value === 'string' && value.trim()) return value
      }
    } catch {
      /* 不是 problem JSON，保留原始错误 */
    }
  }
  return raw || '请求失败'
}

/**
 * M3 JSON 请求入口：自动注入主干会话的 JWT 和当前项目，
 * 失败时抛出携带 HTTP 状态与 problem 详情的 ApiError。
 */
export async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const headers = new Headers(init?.headers)
  const body = init?.body
  const hasBody = body !== undefined && body !== null
  if (
    hasBody &&
    !(typeof FormData !== 'undefined' && body instanceof FormData) &&
    !headers.has('Content-Type')
  ) {
    headers.set('Content-Type', 'application/json')
  }

  const token = getToken()
  if (token && !headers.has('Authorization')) {
    headers.set('Authorization', `Bearer ${token}`)
  }
  const projectId = getProjectId()
  if (projectId && !headers.has('X-Project-Id')) {
    headers.set('X-Project-Id', projectId)
  }

  const res = await fetch(`${API_BASE}${path}`, { ...init, headers })
  if (!res.ok) {
    const rawBody = await res.text()
    throw new ApiError(res.status, rawBody, parseProblem(rawBody, res.status))
  }
  if (res.status === 204) {
    return undefined as T
  }
  const text = await res.text()
  if (!text) {
    return undefined as T
  }
  return JSON.parse(text) as T
}
