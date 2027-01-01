import type { TaskEvent } from '@contracts/types'
// 后端 RunFinisher 的终态收尾分两个事务：先 CAS 提交 run.status 终态，再在另一个事务里写run.finished 并更新 run。
export interface TerminalPollingDecision {
  finishedSeen: boolean
  terminalConfirmed: boolean
  terminalPolls: number
  maxTerminalPolls: number
}
export function shouldStopPolling(input: TerminalPollingDecision): boolean {
  if (input.finishedSeen) return true
  return !input.terminalConfirmed ? false : input.terminalPolls >= input.maxTerminalPolls
}
export function pageContainsRunFinished(batch: TaskEvent[] | null | undefined): boolean {
  if (!Array.isArray(batch)) return false
  for (const ev of batch) { if (ev && ev.type === 'run.finished') return true }
  return false
}
