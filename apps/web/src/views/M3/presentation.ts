import type { ActionType, RunEventType, RunStatus, TaskEvent } from '@contracts/types'

/** 纯展示层的状态/事件元数据与格式化函数（不含任何网络请求）。 */

export type TagType = 'primary' | 'success' | 'info' | 'warning' | 'danger'

export interface StatusMeta {
  label: string
  type: TagType
  /** 是否属于非终态（仍会有事件/状态推进）。 */
  live: boolean
  hint: string
}

export const STATUS_META: Record<RunStatus, StatusMeta> = {
  CREATED: { label: '已创建', type: 'info', live: true, hint: '任务已创建，正在准备执行' },
  QUEUED: { label: '排队中', type: 'warning', live: true, hint: '正在排队等待执行，尚未打开浏览器' },
  RUNNING: { label: '运行中', type: 'primary', live: true, hint: 'Agent 正在自动执行' },
  WAITING_HUMAN: { label: '等待人工接管', type: 'warning', live: true, hint: '你正在控制浏览器，Agent 已暂停' },
  WAITING_CONFIRM: { label: '等待确认', type: 'warning', live: true, hint: 'Agent 需要你确认后才会继续' },
  WAITING_CONFIG: { label: '需重新配置', type: 'danger', live: false, hint: '登录态不满足要求，本次运行无法继续' },
  SUCCEEDED: { label: '已成功', type: 'success', live: false, hint: '任务已完成' },
  FAILED: { label: '已失败', type: 'danger', live: false, hint: '任务执行失败' },
  STOPPED: { label: '已停止', type: 'info', live: false, hint: '任务已被停止' },
}

/** 终态：轮询与帧流都应停止。WAITING_CONFIG 是准终态（不会自恢复，但用户仍可调 stop 收尾）。 */
export const TERMINAL_STATUSES: readonly RunStatus[] = ['SUCCEEDED', 'FAILED', 'STOPPED']

export function isTerminalStatus(status?: string | null): boolean {
  return status === 'SUCCEEDED' || status === 'FAILED' || status === 'STOPPED'
}

export function statusMeta(status?: string | null): StatusMeta {
  if (status && Object.prototype.hasOwnProperty.call(STATUS_META, status)) {
    return STATUS_META[status as RunStatus]
  }
  return { label: status || '未知状态', type: 'info', live: false, hint: '' }
}

export const RUN_STATUS_OPTIONS: { value: RunStatus; label: string }[] = (
  ['CREATED', 'QUEUED', 'RUNNING', 'WAITING_HUMAN', 'WAITING_CONFIRM', 'WAITING_CONFIG', 'SUCCEEDED', 'FAILED', 'STOPPED'] as RunStatus[]
).map((value) => ({ value, label: STATUS_META[value].label }))

export const ACTION_LABELS: Record<ActionType, string> = {
  click: '点击',
  type: '输入文本',
  select: '选择选项',
  scroll: '滚动页面',
  navigate: '打开网址',
  wait: '等待',
  extract: '提取内容',
  ask_human: '请求人工确认',
  finish: '完成任务',
}

export function actionLabel(action?: string | null): string {
  if (!action) return ''
  return ACTION_LABELS[action as ActionType] ?? action
}

export const EVENT_TYPE_LABELS: Record<RunEventType, string> = {
  'run.created': '任务开始',
  'run.step.start': '步骤开始',
  'agent.action': 'Agent 动作',
  'agent.observe': '页面观察',
  'human.takeover': '人工接管',
  'human.return': '归还控制权',
  'confirm.request': '请求人工确认',
  'confirm.resolved': '人工确认结果',
  'artifact.screenshot': '证据截图',
  'run.waiting_config': '登录态需处理',
  'run.finished': '任务结束',
}

export function eventTypeLabel(type: string): string {
  return EVENT_TYPE_LABELS[type as RunEventType] ?? type
}

export const TASK_SOURCE_LABELS: Record<string, string> = {
  MANUAL: '手动创建',
  WORKFLOW: '工作流',
  EVAL: '评测',
}

export function taskSourceLabel(source?: string | null): string {
  if (!source) return ''
  return TASK_SOURCE_LABELS[source] ?? source
}

// ---------------------------------------------------------------------------
// 格式化
// ---------------------------------------------------------------------------

function pad2(n: number): string {
  return String(n).padStart(2, '0')
}

/** 本地时间 `YYYY-MM-DD HH:mm:ss`；无效/缺失返回 '—'。 */
export function formatDateTime(ts?: number | null): string {
  if (ts == null || !Number.isFinite(ts)) return '—'
  const d = new Date(ts)
  if (Number.isNaN(d.getTime())) return '—'
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`
}

/** 本地时间 `HH:mm:ss`（事件时间轴用）；无效/缺失返回 '—'。 */
export function formatClock(ts?: number | null): string {
  if (ts == null || !Number.isFinite(ts)) return '—'
  const d = new Date(ts)
  if (Number.isNaN(d.getTime())) return '—'
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`
}

/** 耗时：<1s 显示毫秒，<60s 显示一位小数秒，否则 `M 分 SS 秒`。 */
export function formatDuration(ms?: number | null): string {
  if (ms == null || !Number.isFinite(ms) || ms < 0) return '—'
  if (ms < 1000) return `${Math.round(ms)} ms`
  const totalSec = ms / 1000
  if (totalSec < 60) return `${totalSec.toFixed(1)} s`
  const minutes = Math.floor(totalSec / 60)
  const seconds = Math.floor(totalSec % 60)
  return `${minutes} 分 ${pad2(seconds)} 秒`
}

export function formatTokens(n?: number | null): string {
  if (n == null || !Number.isFinite(n)) return '—'
  return Math.round(n).toLocaleString('zh-CN')
}

export function formatSteps(used?: number | null, max?: number | null): string {
  const hasUsed = used != null && Number.isFinite(used)
  const hasMax = max != null && Number.isFinite(max)
  if (!hasUsed && !hasMax) return '—'
  return `${hasUsed ? used : '—'} / ${hasMax ? max : '—'}`
}

export function formatMsCountdown(ms: number): string {
  const total = Math.max(0, Math.ceil(ms / 1000))
  return `${pad2(Math.floor(total / 60))}:${pad2(total % 60)}`
}

export function truncateText(text?: string | null, max = 80): string {
  if (!text) return ''
  const chars = Array.from(text)
  if (chars.length <= max) return text
  return `${chars.slice(0, max).join('')}…`
}

// ---------------------------------------------------------------------------
// 案例目标模板替换
// ---------------------------------------------------------------------------

/** 把 goalTemplate 中的 `{{key}}` 用表单值替换；缺失的 key 保留占位符原样，便于用户发现未填项。 */
export function renderGoalTemplate(template: string, values: Record<string, string>): string {
  return template.replace(/\{\{\s*([^{}\s]+)\s*\}\}/g, (match: string, key: string) => {
    const value = values[key]
    return value !== undefined ? value : match
  })
}

// ---------------------------------------------------------------------------
// 结果 / 事件载荷容错读取
// ---------------------------------------------------------------------------

function asRecord(value: unknown): Record<string, unknown> | null {
  return value !== null && typeof value === 'object' && !Array.isArray(value) ? (value as Record<string, unknown>) : null
}

function stringifyValue(value: unknown): string {
  if (value == null) return ''
  if (typeof value === 'string') return value
  if (typeof value === 'number' || typeof value === 'boolean') return String(value)
  try {
    return JSON.stringify(value, null, 2)
  } catch {
    return String(value)
  }
}

/** 从 run.result 里尽量挑出可读的结果摘要（字段形态由执行器决定，做容错）。 */
export function pickResultSummary(result?: Record<string, unknown> | null): string {
  const rec = asRecord(result)
  if (!rec) return ''
  for (const key of ['summary', 'resultSummary', 'result', 'answer', 'output', 'text', 'message']) {
    const v = rec[key]
    if (typeof v === 'string' && v.trim()) return v.trim()
  }
  for (const key of ['data', 'value', 'items', 'list', 'extracted']) {
    const v = rec[key]
    if (v != null && v !== '') return stringifyValue(v)
  }
  return stringifyValue(rec)
}

/** 结果详情完整 JSON 文本（为空返回空串）。 */
export function prettyJson(value: unknown): string {
  const rec = asRecord(value)
  if (!rec || Object.keys(rec).length === 0) return ''
  return stringifyValue(rec)
}

export function payloadRecord(event: TaskEvent): Record<string, unknown> | null {
  return asRecord(event.payload)
}

export function payloadString(event: TaskEvent, key: string): string {
  const rec = payloadRecord(event)
  const v = rec?.[key]
  return typeof v === 'string' ? v : ''
}

export function payloadNumber(event: TaskEvent, key: string): number | null {
  const rec = payloadRecord(event)
  const v = rec?.[key]
  return typeof v === 'number' && Number.isFinite(v) ? v : null
}

/** confirm.request 的选项列表（容错 string[] 或 {label,text,value}[]）。 */
export function payloadStringList(event: TaskEvent, key: string): string[] {
  const rec = payloadRecord(event)
  const v = rec?.[key]
  if (!Array.isArray(v)) return []
  const out: string[] = []
  for (const item of v) {
    if (typeof item === 'string' && item.trim()) {
      out.push(item.trim())
    } else {
      const obj = asRecord(item)
      const label = obj?.label ?? obj?.text ?? obj?.value ?? obj?.title
      if (typeof label === 'string' && label.trim()) out.push(label.trim())
    }
  }
  return out
}
