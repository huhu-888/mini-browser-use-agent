/**
 * 统一 HTTP 客户端。
 *
 * 鉴权闭环（C1）：
 *  - 除公开白名单（登录、注册、健康检查、带 exp+sig 的媒体直链）外，自动注入
 *    `Authorization: Bearer <token>`；
 *  - 项目作用域接口自动注入当前所选项目的 `X-Project-Id`（调用方显式传入的头优先，
 *    用户级接口 /auth/**、/projects/** 不注入）；
 *  - 401：清理本地登录态并通知全局处理器（跳登录页）；403：只把 problem 抛给调用方展示，
 *    绝不清登录态。
 * 业务模块不要绕过这里直接 fetch，也不要把预签名媒体直链塞进 request()。
 */
import type { UserSummary } from '@contracts/types'

export const API_BASE = '/api'

/**
 * 登录态在 localStorage 中的存储键（JSON：{ token, expiresAt, user, projectId }）。
 *
 * XSS 取舍：后端把 JWT 放在登录响应体里（不是 HttpOnly Cookie），前端只能在
 * localStorage / sessionStorage 中二选一。这里选 localStorage：刷新、新标签页都能恢复登录，
 * 是当前无 refresh token 方案下体验最稳的做法。代价是任何同源 XSS 都能读到 token，
 * 而 sessionStorage 同样可被 XSS 读取、只是关闭标签页即失效。缓解措施：
 *  - token 短期有效（当前 expiresIn=7200s），本地按 expiresAt 判过期，过期不再携带；
 *  - 不把 token 拼进 URL、不渲染到 DOM，401/退出登录立即清除；
 *  - 生产部署应由服务端配置 CSP 限制脚本来源（前端无法单独消除该风险）。
 */
export const AUTH_STORAGE_KEY = 'minibrowser.auth.session'

export interface AuthSession {
  token: string
  /** 过期时间（epoch 毫秒）；由登录响应的 expiresIn（秒）换算 */
  expiresAt: number
  user: UserSummary | null
  /** 当前所选项目；为空表示尚未选择/尚未拉取项目列表 */
  projectId: string
}

/** 契约 ErrorBody 的宽松视图：兼容各模块 problem+json 以及网关返回的非标准错误体。 */
export interface ProblemDetails {
  type?: string
  title?: string
  status?: number
  detail?: string
  instance?: string
  code?: string
}

/** 请求失败时抛出的统一错误；message 保持 `HTTP <status>: <raw body>` 兼容旧调用方。 */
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

export interface RequestOptions {
  /** 强制匿名：不注入 Authorization / X-Project-Id。仅用于真正公开的接口。 */
  anonymous?: boolean
  /** 不注入 X-Project-Id（登录后的用户级接口，如 /auth/me、/projects）。 */
  skipProjectHeader?: boolean
  /** 指定项目 ID，覆盖当前选中项目（仅当调用方没有显式传 X-Project-Id 头时生效）。 */
  projectId?: string
  /** 401 时不触发全局登出/跳转，由调用方自行处理（登录、会话恢复校验使用）。 */
  skipUnauthorizedHandler?: boolean
}

// ---------------------------------------------------------------------------
// 本地登录态存储
// ---------------------------------------------------------------------------

function getStorage(): Storage | null {
  try {
    return typeof window !== 'undefined' ? window.localStorage : null
  } catch {
    /* 隐私模式/禁用存储时访问 localStorage 可能抛 SecurityError */
    return null
  }
}

function toRecord(value: unknown): Record<string, unknown> | null {
  return value !== null && typeof value === 'object' ? (value as Record<string, unknown>) : null
}

function parseUser(value: unknown): UserSummary | null {
  const obj = toRecord(value)
  if (!obj || typeof obj.id !== 'number' || typeof obj.email !== 'string') return null
  return {
    id: obj.id,
    email: obj.email,
    displayName: typeof obj.displayName === 'string' ? obj.displayName : null,
  }
}

export function readAuthSession(): AuthSession | null {
  try {
    const raw = getStorage()?.getItem(AUTH_STORAGE_KEY)
    if (!raw) return null
    const obj = toRecord(JSON.parse(raw))
    if (!obj || typeof obj.token !== 'string' || !obj.token) return null
    return {
      token: obj.token,
      expiresAt: typeof obj.expiresAt === 'number' && Number.isFinite(obj.expiresAt) ? obj.expiresAt : 0,
      user: parseUser(obj.user),
      projectId: typeof obj.projectId === 'string' ? obj.projectId : '',
    }
  } catch {
    return null
  }
}

export function writeAuthSession(session: AuthSession): void {
  try {
    getStorage()?.setItem(AUTH_STORAGE_KEY, JSON.stringify(session))
  } catch {
    /* 存储不可用时退化为仅内存态（刷新后需重新登录） */
  }
  // 换了新 token（重新登录）才重置 401 去重标记；同一 token 下更新项目/用户信息不重置
  if (notifiedToken !== null && notifiedToken !== session.token) {
    notifiedToken = null
  }
}

export function clearAuthSession(): void {
  try {
    getStorage()?.removeItem(AUTH_STORAGE_KEY)
  } catch {
    /* ignore */
  }
}

/** 是否已过期；expiresAt<=0 视为未知（交给服务端 401 判定）。 */
export function isAuthExpired(session: Pick<AuthSession, 'expiresAt'> | null, now = Date.now()): boolean {
  return session !== null && session.expiresAt > 0 && session.expiresAt <= now
}

// ---------------------------------------------------------------------------
// 401 全局处理
// ---------------------------------------------------------------------------

export type UnauthorizedHandler = () => void

let unauthorizedHandler: UnauthorizedHandler | null = null
/** 已经为哪个 token 触发过 401，避免并发请求重复跳转/重复提示。 */
let notifiedToken: string | null = null

export function setUnauthorizedHandler(handler: UnauthorizedHandler | null): void {
  unauthorizedHandler = handler
}

function handleUnauthorized(token: string): void {
  clearAuthSession()
  if (notifiedToken === token) return
  notifiedToken = token
  unauthorizedHandler?.()
}

// ---------------------------------------------------------------------------
// 路径分类
// ---------------------------------------------------------------------------

/** 无论调用方怎么传都强制匿名的接口：登录、注册、健康检查。 */
const ALWAYS_ANONYMOUS_PATHS: ReadonlySet<string> = new Set(['/auth/login', '/auth/register', '/health'])

function pathnameOf(path: string): string {
  const withoutQuery = path.split('?')[0] ?? path
  const withoutHash = withoutQuery.split('#')[0] ?? withoutQuery
  return withoutHash.startsWith('/') ? withoutHash : `/${withoutHash}`
}

/**
 * GET /media/** 是带 exp+sig 的预签名直链，匿名即可访问。
 * 注意：正常页面把 frame.url 直接交给 <img>/<el-image> 的 src，根本不经过 request()；
 * 这里只是兜底，防止有人用 request() 取媒体时被注入 Authorization 或项目头。
 */
function isAnonymousMediaGet(pathname: string, method: string): boolean {
  return method === 'GET' && pathname.startsWith('/media/')
}

/** 用户级接口：只需要 JWT，不需要也不应该带 X-Project-Id（/auth/me、/projects...）。 */
function isUserScopedPath(pathname: string): boolean {
  return pathname === '/auth' || pathname.startsWith('/auth/') || pathname === '/projects' || pathname.startsWith('/projects/')
}

// ---------------------------------------------------------------------------
// problem+json 解析与展示辅助
// ---------------------------------------------------------------------------

export function parseProblem(rawBody: string, fallbackStatus: number): ProblemDetails | null {
  if (!rawBody) return null
  try {
    const obj = toRecord(JSON.parse(rawBody))
    if (!obj) return null
    const problem: ProblemDetails = {}
    if (typeof obj.type === 'string') problem.type = obj.type
    if (typeof obj.title === 'string') problem.title = obj.title
    if (typeof obj.status === 'number') problem.status = obj.status
    if (typeof obj.detail === 'string') problem.detail = obj.detail
    if (typeof obj.instance === 'string') problem.instance = obj.instance
    if (typeof obj.code === 'string') problem.code = obj.code
    if (problem.status === undefined) problem.status = fallbackStatus
    const hasUsefulField = Boolean(problem.title || problem.detail || problem.code || problem.type)
    return hasUsefulField ? problem : null
  } catch {
    return null
  }
}

/** 从任意错误对象中取 ApiError（业务层需要区分 401/403/404 等时使用）。 */
export function asApiError(error: unknown): ApiError | null {
  return error instanceof ApiError ? error : null
}

/** 取错误码：优先 ApiError.problem.code，其次从 message 里的 JSON 片段解析。 */
export function errorCodeOf(error: unknown): string {
  if (error instanceof ApiError) {
    if (error.code) return error.code
  }
  const message = error instanceof Error ? error.message : String(error ?? '')
  const match = /"code"\s*:\s*"([^"]+)"/.exec(message)
  return match?.[1] ?? ''
}

/**
 * 把错误转成可直接展示给用户的一句话：优先 problem.detail，其次 problem.title，
 * 最后回退到原始 message。EvaluationPage 等旧调用方仍可按 error.message 自行解析。
 */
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
      const body = toRecord(JSON.parse(raw.slice(brace)))
      if (body) {
        for (const key of ['detail', 'message', 'title', 'error'] as const) {
          const value = body[key]
          if (typeof value === 'string' && value.trim()) return value
        }
      }
    } catch {
      /* 不是 problem JSON，保留原始错误 */
    }
  }
  return raw || '请求失败'
}

export function isAbortError(error: unknown): boolean {
  if (error instanceof DOMException) return error.name === 'AbortError'
  return error instanceof Error && error.name === 'AbortError'
}

// ---------------------------------------------------------------------------
// 请求入口
// ---------------------------------------------------------------------------

export async function request<T>(path: string, init?: RequestInit, options?: RequestOptions): Promise<T> {
  const method = (init?.method ?? 'GET').toUpperCase()
  const pathname = pathnameOf(path)
  const anonymous =
    options?.anonymous === true || ALWAYS_ANONYMOUS_PATHS.has(pathname) || isAnonymousMediaGet(pathname, method)

  const headers = new Headers(init?.headers)
  const body = init?.body
  const hasBody = body !== undefined && body !== null
  if (hasBody && !(typeof FormData !== 'undefined' && body instanceof FormData) && !headers.has('Content-Type')) {
    headers.set('Content-Type', 'application/json')
  }

  // 记录本次请求实际携带的 token：并发 401 靠它去重（存储此时可能已被第一个 401 清空）
  let sentToken = ''
  if (!anonymous) {
    const session = readAuthSession()
    sentToken = session?.token ?? ''
    // 过期 token 不再携带；请求会拿到 401 并走统一清理/跳转
    if (session && session.token && !isAuthExpired(session) && !headers.has('Authorization')) {
      headers.set('Authorization', `Bearer ${session.token}`)
    }
    const skipProject = options?.skipProjectHeader === true || isUserScopedPath(pathname)
    if (!skipProject && !headers.has('X-Project-Id')) {
      const projectId = (options?.projectId ?? session?.projectId ?? '').trim()
      if (projectId) headers.set('X-Project-Id', projectId)
    }
  }

  const res = await fetch(`${API_BASE}${path}`, {
    ...init,
    method,
    headers,
  })

  if (!res.ok) {
    const rawBody = await res.text()
    const problem = parseProblem(rawBody, res.status)
    if (res.status === 401 && !anonymous && options?.skipUnauthorizedHandler !== true) {
      handleUnauthorized(sentToken)
    }
    throw new ApiError(res.status, rawBody, problem)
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
