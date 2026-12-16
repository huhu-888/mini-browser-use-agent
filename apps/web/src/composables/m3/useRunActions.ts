import { reactive } from 'vue'
import { confirmRun, returnRun, stopRun, takeoverRun } from '@/api/m3/runs'
import type {
  ConfirmRequest,
  ConfirmResponse,
  RunStatusResponse,
  TakeoverResponse,
} from '@contracts/types'

export type RunActionName = 'stop' | 'takeover' | 'return' | 'confirm'

/**
 * 运行控制动作的薄封装：统一维护每个动作的在途标记（按钮 loading/disabled 用）。
 * 不做错误吞并：409/404 等由调用页按 ApiError 判断后决定刷新或提示。
 */
export function useRunActions() {
  const pending = reactive<Record<RunActionName, boolean>>({
    stop: false,
    takeover: false,
    return: false,
    confirm: false,
  })

  async function withPending<T>(name: RunActionName, task: () => Promise<T>): Promise<T> {
    if (pending[name]) {
      throw new Error('操作正在进行中')
    }
    pending[name] = true
    try {
      return await task()
    } finally {
      pending[name] = false
    }
  }

  function stop(runId: string): Promise<RunStatusResponse> {
    return withPending('stop', () => stopRun(runId))
  }

  function takeover(runId: string): Promise<TakeoverResponse> {
    return withPending('takeover', () => takeoverRun(runId))
  }

  function returnControl(runId: string): Promise<RunStatusResponse> {
    return withPending('return', () => returnRun(runId))
  }

  function confirm(runId: string, body: ConfirmRequest): Promise<ConfirmResponse> {
    return withPending('confirm', () => confirmRun(runId, body))
  }

  return { pending, stop, takeover, returnControl, confirm }
}
