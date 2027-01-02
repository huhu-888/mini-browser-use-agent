import type { TaskDetail } from '@contracts/types'
import type { NavigationGuard } from 'vue-router'
// 注意：Home 页曾把 query 截到 1500，服务端并没有 1500 的限制，属于任意截断，已移除。
export const GOAL_MAX_LENGTH = 2000
// 创建页标题输入框沿用的既有上限（100 字）。
export const TITLE_MAX_LENGTH = 100
export const GOAL_QUERY_MAX_ENCODED_LENGTH = 2048
const GOAL_HASH_PREFIX = '#goal=', BASE64URL_ALPHABET = /^[A-Za-z0-9_-]+$/
// 两次导航都不把目标发给服务器。
export const forwardTaskGoal: NavigationGuard = (to, from) => {
  const redirect = to.query.redirect
  if (to.path === '/login' && typeof redirect === 'string') {
    const hashAt = redirect.indexOf('#')
    if (hashAt < 0) return
    const target = redirect.slice(0, hashAt), hash = redirect.slice(hashAt)
    if (/^\/tasks\/new\/?(?:\?|$)/i.test(target) && hash.startsWith(GOAL_HASH_PREFIX)) {
      return { path: to.path, query: { ...to.query, redirect: target }, hash }
    }
  }
  if (from.path === '/login' && from.hash.startsWith(GOAL_HASH_PREFIX) && to.name === 'task-create' && !to.hash && from.query.redirect === to.fullPath) {
    return { path: to.path, query: to.query, hash: from.hash }
  }
}
function encodeGoalHashPayload(goal: string): string {
  const bytes = new TextEncoder().encode(goal)
  let binary = ''
  for (const byte of bytes) binary += String.fromCharCode(byte)
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
}
function decodeGoalHashPayload(payload: string): string | null {
  if (!BASE64URL_ALPHABET.test(payload)) return null
  try {
    const normalized = payload.replace(/-/g, '+').replace(/_/g, '/')
    const binary = atob(normalized + '='.repeat((4 - (normalized.length % 4)) % 4))
    const bytes = Uint8Array.from(binary, (char) => char.charCodeAt(0))
    return new TextDecoder('utf-8', { fatal: true }).decode(bytes)
  } catch { return null }
}
export interface TaskCreateLocation { name: 'task-create'; query: Record<string, string>; hash?: string }
// 首页「立即创建」跳转创建页的 query：只 trim 首尾空白，不截断目标正文。
export function buildGoalCreateQuery(goal: string): { goal: string } | null {
  const trimmed = goal.trim()
  if (!trimmed || trimmed.length > GOAL_MAX_LENGTH) return null
  return { goal: trimmed }
}
// 创建页路由：普通长度沿用 goal query（便于分享/深链）；编码后过长的目标放在 same-origin hash，避免请求行过大，同时保留其它 query 参数。
export function buildTaskCreateLocation(rawQuery: Record<string, string>): TaskCreateLocation {
  const query = { ...rawQuery }
  const goal = query.goal ?? '', encoded = goal ? encodeURIComponent(goal) : ''
  if (encoded.length > GOAL_QUERY_MAX_ENCODED_LENGTH) {
    delete query.goal
    return { name: 'task-create', query, hash: `${GOAL_HASH_PREFIX}${encodeGoalHashPayload(goal)}` }
  }
  return { name: 'task-create', query }
}
export function goalFromTaskCreateHash(hash: string | null | undefined): string {
  if (!hash) return ''
  const content = hash.startsWith('#') ? hash.slice(1) : hash
  return !content.startsWith('goal=') ? '' : decodeGoalHashPayload(content.slice('goal='.length)) ?? ''
}
export function buildRerunQuery(
  task: Pick<TaskDetail, 'goal' | 'startUrl' | 'title' | 'caseId' | 'profileId' | 'profileVersion'>): Record<string, string> {
  const query: Record<string, string> = { goal: task.goal, startUrl: task.startUrl}
  if (task.title) query.title = task.title.slice(0, TITLE_MAX_LENGTH)
  if (task.caseId) query.caseId = task.caseId
  const profileId = (task.profileId ?? '').trim()
  if (profileId) {
    query.profileId = profileId
    if (task.profileVersion !== null && task.profileVersion !== undefined) { query.profileVersion = String(task.profileVersion) }
  }
  return query
}
