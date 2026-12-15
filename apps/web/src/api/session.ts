/**
 * 浏览器会话信息的唯一存取点。
 *
 * <p>M4 负责读侧和统一注入；M1 登录页落地后负责调用 setToken/setProjectId 写入。
 * 其他模块不要直接操作 localStorage，也不要再造第三套 key。
 */
const TOKEN_KEY = 'mb.token'
const PROJECT_ID_KEY = 'mb.projectId'

function storage(): Storage | null {
  return typeof window === 'undefined' ? null : window.localStorage
}

function read(key: string): string | null {
  try {
    const value = storage()?.getItem(key)?.trim()
    return value ? value : null
  } catch {
    return null
  }
}

function write(key: string, value: string | null): void {
  try {
    const normalized = value?.trim()
    if (normalized) {
      storage()?.setItem(key, normalized)
    } else {
      storage()?.removeItem(key)
    }
  } catch {
    // 浏览器禁用存储时保持“未登录/未选项目”状态，不阻断页面渲染。
  }
}

export function getToken(): string | null {
  return read(TOKEN_KEY)
}

export function setToken(token: string | null): void {
  write(TOKEN_KEY, token)
}

export function getProjectId(): string | null {
  return read(PROJECT_ID_KEY)
}

export function setProjectId(projectId: string | null): void {
  write(PROJECT_ID_KEY, projectId)
}
