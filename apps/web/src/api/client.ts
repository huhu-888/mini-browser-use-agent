/**
 * 统一 HTTP 客户端。
 * 边界：自动读取统一会话并携带 JWT + X-Project-Id；不要在此写模块业务逻辑。
 */
import { getProjectId, getToken } from './session'

export const API_BASE = '/api'

/**
 * 契约错误（application/problem+json）。
 *
 * 页面要靠 `code` 分支而不是 HTTP 状态猜：比如 profile-version-invalid（重新选 Profile）
 * 和 invalid-argument（改参数重提）状态都是 400，但该做的动作完全不同。
 *
 * 注意：`requestResponse` 抛的是它，message 只是服务端 detail 原文，**不带**
 * `HTTP <status>: <body>` 前缀。历史上靠 `message.startsWith('HTTP 401')` 判断登录
 * 过期的调用方已改为判 `status`，改动时不要再往 message 里拼状态码前缀。
 */
export class ApiError extends Error {
  constructor(
    public readonly status: number,
    public readonly code: string,
    message: string,
  ) {
    super(message)
    this.name = 'ApiError'
  }
}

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
    const text = await res.text()
    let code = 'unknown'
    let detail = text
    try {
      const body = JSON.parse(text) as { code?: string; detail?: string }
      code = body.code ?? code
      detail = body.detail ?? detail
    } catch {
      // 非 problem+json（网关 502 之类）就原样当消息
    }
    throw new ApiError(res.status, code, detail)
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
