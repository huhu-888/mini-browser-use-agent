import type { RunDetail, TaskEvent } from '@contracts/types'
// 兼容旧版带 blockingDialog 的确认事件。
export function requiresTakeover(event: TaskEvent | null): boolean {
  if (event?.type !== 'confirm.request') return false
  const payload = event.payload as Record<string, unknown> | null
  if (payload == null) return false // 旧版没有载荷的请求按服务端的空对象处理
  if (typeof payload !== 'object' || Array.isArray(payload)) return true
  return 'truncated' in payload || 'serializeError' in payload || 'raw' in payload ||
    ('manualOnly' in payload && payload.manualOnly !== false) ||
    (payload.blockingDialog != null && payload.blockingDialog !== false)
}
export interface ApprovalIdentity { projectId: string; taskId: string; runId: string; seq: number; controlVersion: number }
export function approvalIdentity(projectId: string | null, taskId: string, run: RunDetail | null,
  event: TaskEvent | null, synchronized: boolean): ApprovalIdentity | null {
  // 只有事件和详情两边都能证明这条请求仍待处理时才允许提交。
  if (!synchronized || !projectId || !taskId || !run || run.taskId !== taskId || run.status !== 'WAITING_CONFIRM' || !run.runId || !Number.isInteger(run.controlVersion) ||
      !event || event.type !== 'confirm.request' || event.runId !== run.runId ||
      !Number.isSafeInteger(event.seq) || event.seq < 1 || run.pendingConfirmSeq !== event.seq) return null
  return { projectId, taskId, runId: run.runId, controlVersion: run.controlVersion, seq: event.seq }
}
export function matchesApproval(a: ApprovalIdentity | null, b: ApprovalIdentity | null): boolean {
  return !!a && !!b && a.projectId === b.projectId && a.taskId === b.taskId && a.runId === b.runId && a.seq === b.seq && a.controlVersion === b.controlVersion
}
export function siteHost(url: string): string {
  try {
    const parsed = new URL(url)
    if (['https:', 'http:'].includes(parsed.protocol)) return parsed.hostname
  } catch { /* 无有效起始网址 */ }
  return '未知站点'
}
