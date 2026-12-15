/**
 * 统一 HTTP 客户端。
 * 边界：自动读取统一会话并携带 JWT + X-Project-Id；不要在此写模块业务逻辑。
 */
import { getProjectId, getToken } from './session'

export const API_BASE = '/api'

export async function request<T>(
  path: string,
  init?: RequestInit,
): Promise<T> {
  const headers = new Headers(init?.headers)
  if (!headers.has('Content-Type')) {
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

  // TODO(C1): M1 登录页落地后调用 setToken()/setProjectId() 写入同一套会话。
  const res = await fetch(`${API_BASE}${path}`, {
    ...init,
    headers,
  })

  if (!res.ok) {
    throw new Error(`HTTP ${res.status}: ${await res.text()}`)
  }
  if (res.status === 204) {
    return undefined as T
  }
  return res.json() as Promise<T>
}
