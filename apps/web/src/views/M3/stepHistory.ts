import type { TaskEvent, RunArtifact, RunStatus } from '@contracts/types'

export interface StepEntry {
  step: number
  start: TaskEvent
  observation?: TaskEvent
  shot?: RunArtifact
}

// 完整动作优先。确认请求可能不含动作，保留问题文本供用户核对。
function preferEvent(next: TaskEvent, previous: TaskEvent) {
  if (next.type === 'agent.action') return previous.type !== 'agent.action' || next.seq > previous.seq
  if (previous.type === 'agent.action') return false
  if (next.type === 'confirm.request') return previous.type !== 'confirm.request' || next.seq > previous.seq
  return previous.type !== 'confirm.request' && next.seq < previous.seq
}

/** 输入来自同一次运行。重试动作时排除旧动作的观测和截图。 */
export function stepHistory(events: TaskEvent[], shots: RunArtifact[] = [], status?: RunStatus | null): StepEntry[] {
  const runId = events[0]?.runId
  const entries = new Map<number, StepEntry>()
  for (const event of events) {
    if (event.step == null || event.runId !== runId) continue
    const step = event.step
    const entry: StepEntry = entries.get(step) ?? { step, start: event }
    if (preferEvent(event, entry.start)) entry.start = event
    if (event.type === 'agent.observe' && (!entry.observation || event.seq > entry.observation.seq))
      entry.observation = event
    entries.set(step, entry)
  }
  for (const entry of entries.values()) {
    if (entry.observation && entry.observation.seq < entry.start.seq) entry.observation = undefined
  }
  for (const shot of shots) {
    if (shot.kind !== 'SCREENSHOT' || shot.step == null) continue
    const entry = entries.get(shot.step)
    if (!entry || (entry.start.type === 'agent.action' && shot.seq < entry.start.seq)) continue
    if (!entry.shot || shot.seq > entry.shot.seq) entry.shot = shot
  }
  const steps = [...entries.values()].sort((a, b) => a.start.seq - b.start.seq)
  // finish 前会先记录一轮决策开始，但没有执行新动作。原始事件仍保留在诊断页。
  const last = steps.at(-1)
  const succeeded = status === 'SUCCEEDED' || events.some(e =>
    e.runId === runId && e.type === 'run.finished' && e.status === 'SUCCEEDED')
  if (succeeded && last?.start.type === 'run.step.start' && !last.observation && !last.shot) {
    steps.pop()
  }
  return steps
}
