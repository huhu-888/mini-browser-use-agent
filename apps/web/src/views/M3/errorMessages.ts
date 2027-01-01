import { asApiError, problemMessage } from '@/api/m3/http'
import type { RunEventType, RunFailReason, StepErrorCode } from '@contracts/types'
// 依据契约注释：三套值域互不相交，禁止跨套做全局字符串匹配，只能按事件/来源分派。
export type ProfileConflictCode = 'profile-version-conflict' | 'profile-not-verified' | 'profile-login-required'
export const API_ERROR_MESSAGES: Record<string, string> = {
  'invalid-argument': '请求参数不合法', 'unauthenticated': '登录状态已失效，请重新登录',
  'project-mismatch': '当前项目与请求不匹配（无权访问）', 'session-not-found': '会话不存在或已过期',
  'session-state-conflict': '会话当前状态不允许此操作', 'session-version-conflict': '状态已变化，请刷新后重试',
  'observation-stale': '页面观察结果已过期', 'worker-capacity-exhausted': '云浏览器资源已满，请稍后重试',
  'worker-unavailable': '云浏览器暂不可用，请稍后重试', 'queue-full': '当前排队任务过多，请稍后再试',
  'media-url-invalid': '媒体地址无效', 'media-not-found': '媒体文件不存在', 'internal': '服务内部错误，请稍后重试',
  'auth-email-taken': '该邮箱已被注册', 'auth-invalid-credentials': '邮箱或密码错误', 'auth-too-many-attempts': '尝试次数过多，请稍后再试',
  'profile-version-invalid': '所选 Profile 版本不存在或已失效，请重新选择 Profile',
  'profile-not-found': 'Profile 不存在', 'profile-deleted': 'Profile 已被删除', 'run-not-found': '任务运行记录不存在',
  'task-not-found': '任务不存在', 'artifact-not-found': '证据截图不存在', 'profile-version-conflict': 'Profile 登录态版本已更新，当前运行使用的旧版本不再可用',
  'profile-login-required': 'Profile 登录态已失效，需要重新登录验证',
  'profile-not-verified': 'Profile 登录态尚未验证通过', 'recording-not-found': '回放记录不存在',
  'profile-ref-invalid': 'Profile 引用不合法', 'profile-storage-invalid': 'Profile 登录态存储数据无效',
  'storage-ref-expired': '登录态引用已过期', 'storage-ref-consumed': '登录态引用已被使用',
  'storage-ref-invalid': '登录态引用无效', 'workflow-not-found': '工作流不存在',
  'eval-run-not-finished': '评测运行尚未结束', 'eval-run-state-conflict': '评测运行状态冲突' }
export const RUN_FAIL_REASON_MESSAGES: Record<RunFailReason, string> = {
  LIMIT_STEPS: '已达到步骤上限，任务自动结束', LIMIT_TIME: '已超过总时长上限', LIMIT_BUDGET: '已超出 Token 预算',
  MODEL_ERROR: '模型调用失败', MODEL_OUTPUT_INVALID: '模型输出格式不合法', MODEL_THROTTLED: '模型调用被限流',
  SESSION_LOST: '云浏览器会话丢失', SESSION_EXPIRED: '云浏览器会话已过期', REJECTED_TWICE: '连续两次驳回，任务已终止',
  USER_STOP: '用户已停止任务', LOGIN_REQUIRED: '目标站点需要登录，请更新 Profile 登录态后重新发起 run',
  PROFILE_DELETED: '所选 Profile 已被删除', INTERNAL: '服务内部错误' }
export const STEP_ERROR_MESSAGES: Record<StepErrorCode, string> = {
  OBSERVATION_STALE: '页面观察结果已过期', SESSION_STATE_CONFLICT: '会话状态冲突', STALE_REF: '页面元素引用已失效',
  ACTION_FAILED: '动作执行失败', OBSERVE_FAILED: '页面观察失败' }
export const PROFILE_CONFLICT_MESSAGES: Record<ProfileConflictCode, string> = {
  'profile-version-conflict': 'Profile 登录态版本已更新，当前运行使用的旧版本不再可用',
  'profile-not-verified': 'Profile 登录态尚未验证通过', 'profile-login-required': 'Profile 登录态已失效，需要重新登录验证' }
// 其余错误码仍先查静态码表，避免 internal / 上游英文技术细节直接展示给用户。
const SERVER_DETAIL_FIRST_CODES = new Set(['invalid-argument', 'session-state-conflict', 'session-version-conflict'])
function lookup(map: Record<string, string>, code?: string | null): string {
  if (!code) return ''
  return Object.prototype.hasOwnProperty.call(map, code) ? map[code] ?? '' : ''
}
// 任一套已知错误码的统一查表（仅用于展示兜底，不做业务判断）。
export function errorCodeMessage(code?: string | null): string {
  if (!code) return ''
  return lookup(API_ERROR_MESSAGES, code) || lookup(RUN_FAIL_REASON_MESSAGES, code) || lookup(PROFILE_CONFLICT_MESSAGES, code) || ''
}
// 顺序：受控错误码优先展示服务端 detail（更有针对性）→ 错误码表 → problem.detail/title→ HTTP 状态兜底 → 原始 message → fallback。
export function apiErrorMessage(error: unknown, fallback = '操作失败，请稍后重试'): string {
  const apiError = asApiError(error), code = apiError?.code ?? ''
  const detail = apiError?.problem?.detail?.trim() || ''
  if (SERVER_DETAIL_FIRST_CODES.has(code)) return detail || lookup(API_ERROR_MESSAGES, code) || fallback
  const byCode = lookup(API_ERROR_MESSAGES, code) || lookup(RUN_FAIL_REASON_MESSAGES, code) || lookup(PROFILE_CONFLICT_MESSAGES, code)
  if (byCode) return byCode
  if (apiError) {
    if (detail) return detail
    const title = apiError.problem?.title?.trim() ?? ''
    if (title && title !== code) return title
    if (apiError.status === 401) return '登录状态已失效，请重新登录'
    if (apiError.status === 403) return '无权执行此操作'
    if (apiError.status === 404) return '请求的资源不存在'
    if (apiError.status === 409) return '状态已变化，请刷新后重试'
    if (apiError.status === 429) return '请求过于频繁或队列已满，请稍后再试'
    return apiError.status >= 500 ? '服务暂时不可用，请稍后重试' : fallback
  }
  const msg = problemMessage(error).trim()
  return msg && !/^HTTP \d+/.test(msg) ? msg : fallback
}
export interface ActionErrorFeedbackOptions {
  // 404 时 apiErrorMessage 的兜底文案。
  notFoundFallback: string
  refreshHint: string
}
export interface ActionErrorFeedback { message: string; refresh: boolean }
function appendHint(message: string, hint: string): string {
  const sentence = hint.trim()
  if (!sentence) return message
  const separator = /[。！？.!?]$/.test(message) ? '' : '。'
  return `${message}${separator}${sentence}`
}
// 404、409 都要刷新最新状态；409 不再写死笼统文案，而是走 apiErrorMessage，让受控冲突码展示服务端给的具体原因（例如安全点未到、controlVersion 过期）。
export function actionErrorFeedback(error: unknown, fallback: string, options: ActionErrorFeedbackOptions): ActionErrorFeedback {
  const apiError = asApiError(error), status = apiError?.status ?? 0
  if (status === 404) {
    return {
      message: `${fallback}：${apiErrorMessage(error, options.notFoundFallback)}`, refresh: true }
  }
  if (status === 409) {
    const code = apiError?.code ?? ''
    const knownCode = SERVER_DETAIL_FIRST_CODES.has(code) || Boolean(lookup(API_ERROR_MESSAGES, code)) ||
      Boolean(lookup(RUN_FAIL_REASON_MESSAGES, code)) || Boolean(lookup(PROFILE_CONFLICT_MESSAGES, code))
    // 409 分支只信任受控码与静态码表；未知码/无码时 apiErrorMessage 会兜底透传 detail，这里主动拦掉，避免把网关或上游技术的英文 detail 直接展示给用户。
    const reason = knownCode ? apiErrorMessage(error, '状态已变化，请刷新后重试') : '状态已变化，请刷新后重试'
    const message = `${fallback}：${reason}`
    return { message: appendHint(message, options.refreshHint), refresh: true }
  }
  return { message: `${fallback}：${apiErrorMessage(error, '请稍后重试')}`, refresh: false }
}
export function runFailMessage(code?: string | null): string {
  return !code ? '' : lookup(RUN_FAIL_REASON_MESSAGES, code) || lookup(API_ERROR_MESSAGES, code) || code
}
export function eventErrorText(type: RunEventType, code?: string | null): string {
  if (!code) return ''
  if (type === 'run.finished') return lookup(RUN_FAIL_REASON_MESSAGES, code) || lookup(API_ERROR_MESSAGES, code) || code
  if (type === 'run.waiting_config') return lookup(PROFILE_CONFLICT_MESSAGES, code) || lookup(API_ERROR_MESSAGES, code) || code
  return lookup(STEP_ERROR_MESSAGES, code) || lookup(API_ERROR_MESSAGES, code) || code
}
