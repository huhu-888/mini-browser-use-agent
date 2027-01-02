import { getCurrentScope, onScopeDispose, ref, shallowRef, watch, type Ref } from 'vue'
import { isAbortError } from '@/api/m3/http'
import { listRunEvents } from '@/api/m3/runs'
import type { TaskEvent, TaskEventPage } from '@contracts/types'
import { pageContainsRunFinished, shouldStopPolling } from './runEventsLifecycle'

const MAX_BUFFERED_EVENTS = 2000
const MAX_BUFFER_MS = 100
export interface UseRunEventsOptions {
  intervalMs?: number
  // 单次拉取条数（契约上限 500，默认 200）。
  limit?: number
  errorRetryMs?: number
  // 注意：这不再是停表的充分条件——终态后仍会再做一次收尾拉取，直到收到 run.finished或终态后已发起 maxTerminalPolls 次轮询（兜底）。
  isTerminal?: () => boolean
  // 终态确认后最多再拉多少次（兜底防止服务端异常时无限轮询），默认 6。
  maxTerminalPolls?: number
  onNewEvents?: (batch: TaskEvent[]) => void
  onError?: (error: unknown) => void
}
export function useRunEvents(runId: Ref<string | null>, options: UseRunEventsOptions = {}) {
  const intervalMs = options.intervalMs ?? 1000, limit = options.limit ?? 200
  const errorRetryMs = options.errorRetryMs ?? 2000
  const maxTerminalPolls = Math.max(1, options.maxTerminalPolls ?? 6)
  const events = shallowRef<TaskEvent[]>([])
  const lastSeq = ref(0), polling = ref(false), loading = ref(false), error = ref<unknown>(null)
  const deliveredOnce = ref(false), caughtUp = ref(false)
  let cursor = 0, timer: number | null = null, controller: AbortController | null = null
  let activeRunId: string | null = null, session = 0, finishedSeen = false, terminalPolls = 0
  const seen = new Set<number>()
  function clearTimer(): void {
    if (timer !== null) {
      window.clearTimeout(timer)
      timer = null
    }
  }
  function abortInFlight(): void { if (controller) { controller.abort(); controller = null } }
  // 先验证整页再提交游标。失败时沿用原位置，等下一次轮询重试。
  function acceptPage(run: string, page: TaskEventPage): TaskEvent[] {
    if (!Array.isArray(page?.items) || typeof page.hasMore !== 'boolean' || (page.runId != null && page.runId !== run))
      throw new Error('事件页结构或运行编号不匹配')
    const pending = new Map<number, TaskEvent>()
    let next = cursor
    for (const event of page.items) {
      if (!Number.isSafeInteger(event?.seq) || event.seq <= 0 || (event.runId && event.runId !== run))
        throw new Error('事件编号或所属运行无效')
      next = Math.max(next, event.seq)
      if (!seen.has(event.seq) && !pending.has(event.seq)) pending.set(event.seq, event)
    }
    if (page.hasMore && next <= cursor) throw new Error('事件分页游标未推进')
    if (page.nextAfterSeq != null && (!Number.isSafeInteger(page.nextAfterSeq) || page.nextAfterSeq > next))
      throw new Error('事件分页游标超出了已接收的序号')
    if (!pending.size) return []
    const batch = [...pending.values()].sort((a, b) => a.seq - b.seq)
    for (const seq of pending.keys()) seen.add(seq)
    cursor = next
    return batch
  }
  async function pollOnce(): Promise<void> {
    if (!polling.value || !activeRunId) return
    const run = activeRunId, mySession = session
    clearTimer()
    const startedWithTerminal = options.isTerminal?.() === true
    if (startedWithTerminal) terminalPolls += 1
    if (!controller) controller = new AbortController()
    const signal = controller.signal
    loading.value = true
    let failed = false
    // 翻历史时合并连续页，首屏和普通单页轮询立即发布。保持已交给组件的数组不可变。
    const batches: TaskEvent[][] = []
    let pendingCount = 0
    let needsSort = false
    let flushTimer: number | null = null
    function cancelFlush() {
      if (flushTimer !== null) window.clearTimeout(flushTimer)
      flushTimer = null
    }
    function publish() {
      cancelFlush()
      if (!pendingCount || mySession !== session) return
      const merged = events.value.concat(...batches)
      if (needsSort) merged.sort((a, b) => a.seq - b.seq)
      const accepted = batches.splice(0)
      pendingCount = 0
      needsSort = false
      events.value = merged
      lastSeq.value = cursor
      for (const batch of accepted) {
        if (mySession !== session) break
        options.onNewEvents?.(batch)
      }
    }
    try {
      // 单轮最多 500 页，防止服务端游标异常导致死循环
      for (let guard = 0; guard < 500; guard += 1) {
        const page = await listRunEvents(run, { afterSeq: cursor, limit }, signal)
        if (mySession !== session || run !== activeRunId || !polling.value) return
        const previous = cursor
        const batch = acceptPage(run, page)
        if (batch.length) {
          needsSort ||= batch[0].seq < previous
          batches.push(batch)
          pendingCount += batch.length
        }
        caughtUp.value = page.runId === run && page.hasMore === false
        deliveredOnce.value = true
        error.value = null
        if (!finishedSeen && pageContainsRunFinished(batch)) finishedSeen = true
        if (!page.hasMore || guard === 0 || pendingCount >= MAX_BUFFERED_EVENTS) {
          publish()
        } else if (pendingCount && flushTimer === null) {
          // 后续请求可能很慢，已收到的事件不能被它一直挡住。
          flushTimer = window.setTimeout(publish, MAX_BUFFER_MS)
        }
        if (!page.hasMore || mySession !== session) break
      }
      publish()
    } catch (err) {
      if (mySession !== session || run !== activeRunId) return
      // 某页失败也要交付前面已验收的页，重试从最后一条有效事件继续。
      publish()
      if (isAbortError(err) || mySession !== session) return
      caughtUp.value = false
      failed = true
      error.value = err
      options.onError?.(err)
    } finally {
      cancelFlush()
      if (mySession === session && run === activeRunId) {
        loading.value = false
        if (polling.value) {
          const stop = shouldStopPolling({
            finishedSeen, terminalConfirmed: options.isTerminal?.() === true, terminalPolls, maxTerminalPolls })
          if (stop) { polling.value = false } else {
            const delay = failed ? Math.max(errorRetryMs, intervalMs) : intervalMs
            timer = window.setTimeout(() => {
              timer = null
              void pollOnce()
            }, delay)
          }
        }
      }
    }
  }
  function stop(): void {
    polling.value = false
    session += 1
    clearTimer()
    abortInFlight()
    loading.value = false
  }
  function reset(): void {
    stop()
    activeRunId = null
    events.value = []
    seen.clear()
    cursor = 0
    lastSeq.value = 0
    error.value = null
    caughtUp.value = false
    deliveredOnce.value = false
    finishedSeen = false
    terminalPolls = 0
  }
  watch(runId, id => {
    reset()
    if (!id) return
    activeRunId = id
    polling.value = true
    void pollOnce()
  }, { immediate: true })
  // 立即触发一次增量拉取（若正有请求在途则忽略）。
  function refreshNow(): void {
    if (!polling.value || !activeRunId || loading.value) return
    clearTimer()
    void pollOnce()
  }
  if (getCurrentScope()) onScopeDispose(reset)
  return { events, lastSeq, polling, loading, error, deliveredOnce, caughtUp, refreshNow, stop, reset }
}
