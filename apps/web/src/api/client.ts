/**
 * 统一 HTTP 客户端。
 * 边界：自动读取统一会话并携带 JWT + X-Project-Id；不要在此写模块业务逻辑。
 */
import { getProjectId, getToken } from './session'

export const API_BASE = '/api'

function authHeaders(init: RequestInit | undefined, json: boolean): Headers {
  const headers = new Headers(init?.headers)
  if (json && !headers.has('Content-Type')) {
    headers.set('Content-Type', 'application/json')
  }

  // 只在值非空时注入：X-Project-Id: '' 仍会被后端判为 project-mismatch，
  // 且和完全不发头难以区分，排查成本更高。
  const token = getToken()
  if (token && !headers.has('Authorization')) {
    headers.set('Authorization', `Bearer ${token}`)
  }
  const projectId = getProjectId()
  if (projectId && !headers.has('X-Project-Id')) {
    headers.set('X-Project-Id', projectId)
  }
  return headers
}

async function requestResponse(
  path: string,
  init: RequestInit | undefined,
  json: boolean,
): Promise<Response> {
  const headers = authHeaders(init, json)

  const res = await fetch(`${API_BASE}${path}`, {
    credentials: 'same-origin',
    ...init,
    headers,
  })

  if (!res.ok) {
    throw new Error(`HTTP ${res.status}: ${await res.text()}`)
  }
  return res
}

export async function request<T>(
  path: string,
  init?: RequestInit,
): Promise<T> {
  const res = await requestResponse(path, init, true)
  if (res.status === 204) {
    return undefined as T
  }

  // 先读文本再决定要不要解析：`POST /sessions/{id}/stop` 返回 202 但响应体是空的
  // （契约写了带 SessionResponse，实现返回的是 `ResponseEntity.status(ACCEPTED).build()`）。
  // 直接 `res.json()` 会在空串上抛 SyntaxError，页面表现成"取消失败"，而服务端其实已经受理。
  // 有 body 的响应走 JSON.parse，与原实现完全等价。
  const text = await res.text()
  if (!text) {
    return undefined as T
  }
  return JSON.parse(text) as T
}

/**
 * 读取受保护二进制内容。上游 302 到对象存储时由浏览器跟随；
 * 调用方负责 createObjectURL/revokeObjectURL 的生命周期。
 */
export async function requestBlob(
  path: string,
  init?: RequestInit,
): Promise<Blob> {
  const res = await requestResponse(path, init, false)
  return res.blob()
}
