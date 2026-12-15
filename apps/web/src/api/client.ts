/**
 * 统一 HTTP 客户端骨架。
 * 边界：真实实现需要携带 JWT + X-Project-Id（契约 C1），
 * 当前骨架只做 URL 拼接和错误透传，不要在此写模块业务逻辑。
 */
export const API_BASE = '/api'

export async function request<T>(
  path: string,
  init?: RequestInit,
): Promise<T> {
  const res = await fetch(`${API_BASE}${path}`, {
    ...init,
    headers: {
      'Content-Type': 'application/json',
      // TODO(C1): 登录后注入 JWT 与 X-Project-Id，由 M1 提供 token 存储
      ...init?.headers,
    },
  })

  if (!res.ok) {
    throw new Error(`HTTP ${res.status}: ${await res.text()}`)
  }
  if (res.status === 204) {
    return undefined as T
  }
  return res.json() as Promise<T>
}
