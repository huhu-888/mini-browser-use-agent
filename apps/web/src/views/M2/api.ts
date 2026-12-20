/**
 * M2 会话页的数据访问层。
 *
 * 只放「页面要调的那几个接口 + 错误码到中文的映射」。不放状态、不放组件逻辑：
 * 同一份错误码如果散在列表页和画面页里各写一遍，改文案就得改两处，
 * 而这类文案恰恰是验收时最常被挑的（"报错看不懂"）。
 */
import { ApiError, request } from '@/api/client'
import type {
  ControlRequest,
  ControlState,
  CreateSessionRequest,
  SessionList,
  SessionResponse,
  SessionStatus,
} from '@contracts/types'

export interface ListSessionsQuery {
  /** 空串表示不过滤。后端的 status 是可选参数，传空串会被当成"过滤一个不存在的状态"。 */
  status?: SessionStatus | ''
  page?: number
  size?: number
}

/**
 * 会话列表。契约里 `GET /sessions` 的 status 过滤 + page/size 分页都已实现，
 * 没有走前端本地筛选——本地筛选只能筛当前页，翻页后总数和页码都会对不上。
 */
export async function listSessions(query: ListSessionsQuery = {}): Promise<SessionList> {
  const search = new URLSearchParams()
  if (query.status) {
    search.set('status', query.status)
  }
  search.set('page', String(query.page ?? 0))
  search.set('size', String(query.size ?? 20))
  return request<SessionList>(`/sessions?${search.toString()}`)
}

/**
 * 新建会话。201 返回 `SessionResponse`。
 *
 * 注意返回的 status 不一定是 READY：冷启动 Chromium 要几秒，服务端可能先给 CREATING
 * 再异步转 READY。所以调用方不能假定"建完就能看"，要按 status 分支处理。
 */
export async function createSession(body: CreateSessionRequest): Promise<SessionResponse> {
  return request<SessionResponse>('/sessions', {
    method: 'POST',
    body: JSON.stringify(body),
  })
}

/**
 * 停止会话。契约上是幂等的：重复调用返 202，已经 STOPPED 也不报错，
 * 所以调用方不需要先查状态再决定要不要发。
 *
 * 返回值刻意声明成 void：实现现在返回空 body（见 client.ts 里那段注释），
 * 真拿到 SessionResponse 的那天，这个签名也不用改——页面只关心"停止这件事成没成"。
 */
export async function stopSession(sessionId: string): Promise<void> {
  await request<void>(`/sessions/${encodeURIComponent(sessionId)}/stop`, { method: 'POST' })
}

/**
 * 接管 / 交还控制权。接管（HUMAN）与交还（AGENT）是同一个接口的两个方向，契约 C2 合成了一条。
 *
 * `expectedVersion` 必须带调用方本地持有的版本：服务端做 CAS，不符直接 409 **且不排队**。
 * 所以这里也不能「聪明地补一次重试」——重试用的是同一个过期版本，还是 409，
 * 只把一次冲突变成两次请求。调用方拿到 409 该做的是重新读一次 `control.version` 再决定。
 */
export async function transferControl(sessionId: string, body: ControlRequest): Promise<ControlState> {
  return request<ControlState>(`/sessions/${encodeURIComponent(sessionId)}/control`, {
    method: 'POST',
    body: JSON.stringify(body),
  })
}

/**
 * 把接口错误翻成人能看的一句话。
 *
 * 只映射 M2 这条链路上真会出现的码。`internal` 之外一律回落到原始 message，
 * 因为凭空编一句"系统繁忙"会把 code 一起吃掉，反而让人查不下去。
 */
export function readableError(error: unknown): string {
  const message = error instanceof Error ? error.message : String(error)
  const code = message.match(/"code"\s*:\s*"([^"]+)"/)?.[1]
  switch (code) {
    case 'unauthenticated':
      return '登录状态已失效，请重新登录。'
    case 'project-mismatch':
      return '缺少项目上下文（X-Project-Id），或该会话不属于当前项目。'
    case 'session-not-found':
      return '会话不存在，或已经被回收。'
    case 'session-state-conflict':
      return '会话当前状态不允许这个操作。'
    case 'session-version-conflict':
      // WS 的 input 帧和 HTTP 的 control 接口共用这个码（契约 §7.3 刻意合并：
      // 对客户端来说动作一样——拿新的 control 再试）
      return '控制权或版本刚刚变了，请重试一次。'
    case 'worker-capacity-exhausted':
      return '浏览器容量已满，先停掉一些空闲会话再试。'
    case 'worker-unavailable':
      return '浏览器执行器不可用，稍后重试。'
    case 'queue-full':
      return '排队已满，稍后重试。'
    default:
      return message
  }
}

/** HTTP 401 单独判一次：路由守卫只能看"有没有 token"，过期只能靠接口兜底。 */
export function isUnauthenticated(error: unknown): boolean {
  // 先看 ApiError.status：client.ts 抛的 ApiError 已不带 "HTTP <code>" 前缀，
  // 只比对 message 会永远不成立，登录过期后就不跳登录页了。
  if (error instanceof ApiError) {
    return error.status === 401
  }
  // 兜底：M3 的 api/m3/http.ts 自己抛的 Error 仍是 `HTTP <status>: <body>` 格式。
  const message = error instanceof Error ? error.message : String(error)
  return message.startsWith('HTTP 401')
}
