/**
 * 登录态与项目上下文（单例 store，不引入 pinia 等新依赖）。
 *
 * - 持久化格式/键名由 api/client.ts 统一负责（AUTH_STORAGE_KEY）。
 * - client.ts 只读存储里的 token/projectId；401 时通过 setUnauthorizedHandler 回调到这里，
 *   由 main.ts 完成「清理 → 跳登录页」，避免 client 反向依赖 store/router 造成循环引用。
 * - 切换项目：更新 state + 持久化 + 同步旧页面使用的项目键；App.vue 以 projectId 作为
 *   router-view 的 key，使当前页面整页重新挂载并重新拉取数据，避免把旧项目数据带进新项目。
 */
import { computed, reactive } from 'vue'
import type {
  LoginRequest,
  LoginResponse,
  ProjectList,
  ProjectSummary,
  RegisterRequest,
  UserSummary,
} from '@contracts/types'
import {
  asApiError,
  clearAuthSession,
  isAuthExpired,
  problemMessage,
  readAuthSession,
  request,
  writeAuthSession,
} from '@/api/client'

export interface AuthState {
  token: string
  /** epoch 毫秒；0 表示未知（交给服务端判定） */
  expiresAt: number
  user: UserSummary | null
  projectId: string
  projects: ProjectSummary[]
  /** 本次会话是否已完成 /auth/me 校验 + 项目列表拉取 */
  ready: boolean
  restoring: boolean
  /** 登录页顶部的一次性提示（登录过期、退出成功等） */
  notice: string
}

/** 旧页面（含不在本修复范围内的 EvaluationPage）各自持久化的项目键；切项目时一并同步，保证不串项目。 */
const LEGACY_PROJECT_KEYS = ['m2.live.projectId', 'm6.profiles.projectId', 'm6.eval.projectId'] as const

const initial = readAuthSession()

export const authState = reactive<AuthState>({
  token: initial?.token ?? '',
  expiresAt: initial?.expiresAt ?? 0,
  user: initial?.user ?? null,
  projectId: initial?.projectId ?? '',
  projects: [],
  ready: false,
  restoring: false,
  notice: '',
})

export const currentProject = computed<ProjectSummary | null>(
  () => authState.projects.find((item) => item.id === authState.projectId) ?? null,
)

export const currentProjectName = computed<string>(
  () => currentProject.value?.name ?? (authState.projectId || '未选择项目'),
)

export const currentUserLabel = computed<string>(() => {
  const user = authState.user
  if (!user) return ''
  return user.displayName?.trim() || user.email
})

let restorePromise: Promise<boolean> | null = null
let restoreSeq = 0

function setLegacyProjectKeys(projectId: string): void {
  try {
    if (typeof window === 'undefined') return
    for (const key of LEGACY_PROJECT_KEYS) {
      if (projectId) {
        window.localStorage.setItem(key, projectId)
      } else {
        window.localStorage.removeItem(key)
      }
    }
  } catch {
    /* 隐私模式下 localStorage 不可用，忽略即可 */
  }
}

/** 把当前内存态写回持久化存储（token 为空时改为清除）。 */
function persist(): void {
  if (!authState.token) {
    clearAuthSession()
    return
  }
  writeAuthSession({
    token: authState.token,
    expiresAt: authState.expiresAt,
    user: authState.user,
    projectId: authState.projectId,
  })
}

/** 重置全部登录相关状态；notice 会显示在登录页。 */
function resetAuthState(notice = ''): void {
  authState.token = ''
  authState.expiresAt = 0
  authState.user = null
  authState.projectId = ''
  authState.projects = []
  authState.ready = false
  authState.restoring = false
  authState.notice = notice
  restoreSeq += 1
  restorePromise = null
  clearAuthSession()
  setLegacyProjectKeys('')
}

/** 当前内存态里是否有未过期的 token。 */
export function hasValidAuthToken(now = Date.now()): boolean {
  if (!authState.token) return false
  return !isAuthExpired({ expiresAt: authState.expiresAt }, now)
}

/** 清空提示（用户开始新的登录操作时调用）。 */
export function clearAuthNotice(): void {
  authState.notice = ''
}

/** 主动退出登录；不调用后端（JWT 无状态，一期无 logout 接口）。 */
export function logout(notice = ''): void {
  resetAuthState(notice)
}

/**
 * 401 全局回调（由 main.ts 注入 router 跳转后调用）：
 * 清理登录态并留下明确提示；页面级请求的 401 统一走这里，不会误伤 403。
 */
export function handleUnauthorized(): void {
  if (authState.token || authState.user || authState.projects.length > 0) {
    resetAuthState('登录已过期或登录态无效，请重新登录')
  } else {
    authState.notice = '登录已过期或登录态无效，请重新登录'
  }
}

/** 把 redirect 查询参数收敛为站内路径，避免开放重定向与跳回登录页死循环。 */
export function resolvePostLoginPath(raw: unknown): string {
  const value = Array.isArray(raw) ? raw[0] : raw
  if (
    typeof value === 'string' &&
    value.startsWith('/') &&
    !value.startsWith('//') &&
    !value.startsWith('/\\') &&
    !value.startsWith('/login')
  ) {
    return value
  }
  return '/'
}

/**
 * 拉取当前用户可见的项目列表，并校正当前项目：
 *  - 已持久化的 projectId 仍在列表里 → 保留；
 *  - 否则回退到第一个项目；列表为空则清空当前项目。
 */
export async function loadProjects(): Promise<ProjectSummary[]> {
  const res = await request<ProjectList>('/projects')
  const items = Array.isArray(res.items) ? res.items : []
  authState.projects = items
  const keep = items.some((item) => item.id === authState.projectId)
  const nextId = keep ? authState.projectId : (items[0]?.id ?? '')
  authState.projectId = nextId
  persist()
  setLegacyProjectKeys(nextId)
  return items
}

/** 登录：POST /auth/login（匿名）→ 保存 token/user → GET /projects。 */
export async function login(payload: LoginRequest): Promise<void> {
  const res = await request<LoginResponse>(
    '/auth/login',
    {
      method: 'POST',
      body: JSON.stringify({ email: payload.email, password: payload.password } satisfies LoginRequest),
    },
    { anonymous: true, skipUnauthorizedHandler: true },
  )
  const expiresIn = typeof res.expiresIn === 'number' && res.expiresIn > 0 ? res.expiresIn : 0
  authState.token = res.token
  authState.expiresAt = expiresIn > 0 ? Date.now() + expiresIn * 1000 : 0
  authState.user = res.user
  authState.projectId = ''
  authState.projects = []
  authState.ready = false
  authState.notice = ''
  restorePromise = null
  persist()
  try {
    await loadProjects()
  } catch (error) {
    throw new Error(`登录成功，但加载项目列表失败：${problemMessage(error)}`)
  }
  authState.ready = true
}

/** 注册：POST /auth/register（匿名）→ 返回创建的用户摘要；随后由登录页再调用 login()。 */
export async function register(payload: RegisterRequest): Promise<UserSummary> {
  const body: RegisterRequest = { email: payload.email, password: payload.password }
  if (payload.displayName && payload.displayName.trim()) {
    body.displayName = payload.displayName.trim()
  }
  return request<UserSummary>(
    '/auth/register',
    { method: 'POST', body: JSON.stringify(body) },
    { anonymous: true, skipUnauthorizedHandler: true },
  )
}

/**
 * 刷新/首次进入时校验持久化 token：GET /auth/me（带 Authorization，不带项目头）。
 * - 401 或其它失败：清空登录态并返回 false（调用方负责送去登录页）；
 * - 成功：同步用户信息 → 拉取项目列表 → ready=true。
 * 并发调用共享同一个 Promise，避免多次请求 /auth/me。
 */
export async function restoreSession(): Promise<boolean> {
  if (restorePromise) return restorePromise

  const stored = readAuthSession()
  if (!stored || !stored.token || isAuthExpired(stored)) {
    if (authState.token || stored) {
      resetAuthState('登录已过期，请重新登录')
    }
    return false
  }

  // 以持久化存储为准同步内存态（例如另一标签页更新过用户信息）
  authState.token = stored.token
  authState.expiresAt = stored.expiresAt
  authState.user = stored.user
  authState.projectId = stored.projectId

  const checkingToken = stored.token
  const seq = ++restoreSeq
  const run = (async (): Promise<boolean> => {
    authState.restoring = true
    try {
      const me = await request<UserSummary>('/auth/me', undefined, { skipUnauthorizedHandler: true })
      if (authState.token !== checkingToken) return false
      authState.user = me
      persist()
      try {
        await loadProjects()
      } catch (error) {
        if (authState.token !== checkingToken) return false
        const status = asApiError(error)?.status
        resetAuthState(
          status === 401 ? '登录已过期，请重新登录' : `无法加载项目列表：${problemMessage(error)}`,
        )
        return false
      }
      if (authState.token !== checkingToken) return false
      authState.ready = true
      return true
    } catch (error) {
      if (authState.token === checkingToken) {
        const status = asApiError(error)?.status
        resetAuthState(
          status === 401
            ? '登录已过期，请重新登录'
            : `无法校验登录状态：${problemMessage(error)}，请重新登录`,
        )
      }
      return false
    } finally {
      // 只清理本次恢复留下的标记；若期间已登出/重新登录，新的恢复流程拥有自己的 Promise
      if (restoreSeq === seq) {
        authState.restoring = false
        restorePromise = null
      }
    }
  })()
  restorePromise = run
  return run
}

/** 切换当前项目（必须是用户可见的项目）；持久化并同步旧页面项目键。 */
export function selectProject(projectId: string): void {
  const pid = projectId.trim()
  if (!pid || pid === authState.projectId) return
  if (!authState.projects.some((item) => item.id === pid)) return
  authState.projectId = pid
  persist()
  setLegacyProjectKeys(pid)
}

/** 创建项目：POST /projects（用户级接口，只带 JWT），成功后自动切换到新项目。 */
export async function createProject(name: string): Promise<ProjectSummary> {
  const trimmed = name.trim()
  if (!trimmed) {
    throw new Error('项目名称不能为空')
  }
  const created = await request<ProjectSummary>('/projects', {
    method: 'POST',
    body: JSON.stringify({ name: trimmed }),
  })
  authState.projects = [...authState.projects, created]
  authState.projectId = created.id
  persist()
  setLegacyProjectKeys(created.id)
  return created
}
