import { getCurrentScope, onScopeDispose, reactive, ref, watch, type Ref } from 'vue'
import { asApiError, isAbortError, request } from '@/api/m3/http'
import { apiErrorMessage } from '@/views/M3/errorMessages'
import type { WsTicket } from '@contracts/types'

/** 二进制帧头长度：type(1) + frameId(4) + ts(8)。 */
export const FRAME_HEADER_BYTES = 13
/** 帧类型：0x01 JPEG。0x02+ 为协议保留的整帧类型，当前直接丢弃。 */
export const FRAME_TYPE_JPEG = 0x01
const PROTOCOL_VERSION = '0.1'

/** 异常断开自动重连次数。 */
const MAX_RECONNECT = 3
/** 4429 连接数已满退避（毫秒），用完即停，等用户手动重试。 */
const RETRY_4429_DELAYS = [2000, 4000, 8000]
/** 1011 服务端异常最多重试次数。 */
const MAX_RETRY_1011 = 2
/** 1011 与票据失败重试的基础间隔（毫秒）。 */
const RETRY_BASE_DELAY = 2000

export type FrameStreamState = 'idle' | 'connecting' | 'live' | 'reconnecting' | 'suspended' | 'closed'

export interface FrameViewport {
  width: number
  height: number
}

function buildSocketUrl(sessionId: string, ticket: WsTicket): string {
  const fallback = `/ws/sessions/${encodeURIComponent(sessionId)}/frames`
  const path = ticket.wsUrl || fallback
  try {
    const u = new URL(path, window.location.href)
    const localWs = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
    // 开发环境 ws-ticket 的 wsUrl 可能是后端绝对地址，但 /ws/ 路径由 Vite 代理到后端，
    // 因此开发模式下统一改走当前前端源，避免跨域/端口不一致。
    const origin =
      import.meta.env.DEV && u.pathname.startsWith('/ws/')
        ? `${localWs}//${window.location.host}`
        : `${u.protocol === 'https:' ? 'wss:' : 'ws:'}//${u.host}`
    const sep = u.search ? '&' : '?'
    return `${origin}${u.pathname}${u.search}${sep}ticket=${encodeURIComponent(ticket.ticket)}`
  } catch {
    return fallback
  }
}

/**
 * 会话实时帧流（POST /api/sessions/{id}/ws-ticket → WebSocket /ws/sessions/{id}/frames?ticket=）。
 *
 * 能力：
 * - live()：持续订阅；异常断开自动重连（1000 正常关闭不重连；4401 重新取票仅重试一次；
 *   4403/4404 不重连；4429 按 2s/4s/8s 退避；1011 最多重试 2 次；其他异常最多重连 3 次）；
 * - pause()：主动断开并保留最后一帧（WAITING_HUMAN / WAITING_CONFIG / 终态时调用）；
 * - refreshOnce()：非持续订阅状态下取一帧即断开（用于确认页/失败后的复盘画面）；
 * - 二进制 13 字节头解析（JPEG 魔数不是必须的，以 type=0x01 判断）；
 * - 图片渲染完成后由页面调用 markRendered() → 发送 {type:'ack', frameId}；@error 调 markFailed()。
 *   页面卸载/切换 run 时自动回收全部 objectURL，避免泄漏。
 */
export function useFrameStream(sessionId: Ref<string | null>) {
  const state = ref<FrameStreamState>('idle')
  const frameUrl = ref<string | null>(null)
  const notice = ref('')
  const protocolWarning = ref('')
  const lastFrameId = ref<number | null>(null)
  const fps = ref<number | null>(null)
  const viewport = reactive<FrameViewport>({ width: 1280, height: 720 })

  // ---- 以下为内部非响应式状态 ----
  let socket: WebSocket | null = null
  let generation = 0
  let desired: 'live' | 'suspended' = 'suspended'
  let oneshot = false
  let retryTimer: number | null = null
  let ticketAbort: AbortController | null = null
  let pendingAckId: number | null = null
  let reconnectCount = 0
  let retry1011Count = 0
  let retry4401Used = false
  let capacityAttempt = 0
  const liveUrls = new Set<string>()

  function clearRetryTimer(): void {
    if (retryTimer !== null) {
      window.clearTimeout(retryTimer)
      retryTimer = null
    }
  }

  function resetRetryCounters(): void {
    reconnectCount = 0
    retry1011Count = 0
    retry4401Used = false
    capacityAttempt = 0
  }

  function detachSocket(): void {
    const ws = socket
    socket = null
    if (!ws) return
    ws.onopen = null
    ws.onmessage = null
    ws.onerror = null
    ws.onclose = null
    try {
      if (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING) {
        ws.close(1000, 'client_suspend')
      }
    } catch {
      // 关闭失败不影响状态：回调已解绑，旧 socket 不会再影响本实例
    }
  }

  function revokeAllUrls(): void {
    for (const u of liveUrls) URL.revokeObjectURL(u)
    liveUrls.clear()
  }

  function sendRaw(payload: Record<string, unknown>): void {
    const ws = socket
    if (!ws || ws.readyState !== WebSocket.OPEN) return
    try {
      ws.send(JSON.stringify(payload))
    } catch {
      // 发送瞬间连接断开，忽略即可（由 onclose 统一处理重连）
    }
  }

  function handleText(raw: string): void {
    let parsed: unknown
    try {
      parsed = JSON.parse(raw)
    } catch {
      return
    }
    if (parsed === null || typeof parsed !== 'object') return
    const msg = parsed as Record<string, unknown>
    switch (msg.type) {
      case 'hello': {
        resetRetryCounters()
        if (typeof msg.protocolVersion === 'string' && msg.protocolVersion !== PROTOCOL_VERSION) {
          protocolWarning.value = `服务端帧协议 ${msg.protocolVersion}，当前页面按 ${PROTOCOL_VERSION} 解析，字段可能不完全一致`
        }
        const vp = msg.viewport as Record<string, unknown> | undefined
        if (vp && typeof vp.width === 'number' && typeof vp.height === 'number' && vp.width > 0 && vp.height > 0) {
          viewport.width = vp.width
          viewport.height = vp.height
        } else {
          // 没有 viewport 时按默认 1280×720 推断宽高比
          viewport.width = 1280
          viewport.height = 720
        }
        if (typeof msg.fps === 'number') fps.value = msg.fps
        notice.value = ''
        state.value = 'live'
        break
      }
      case 'status': {
        if (typeof msg.fps === 'number') {
          fps.value = msg.fps
          notice.value = `网络较差，帧率已降到 ${msg.fps}fps（恢复需重连）`
        }
        break
      }
      case 'error': {
        const code = typeof msg.code === 'string' ? msg.code : 'unknown'
        const message = typeof msg.message === 'string' ? msg.message : ''
        notice.value = `画面通道提示：${code}${message ? `（${message}）` : ''}`
        break
      }
      case 'ping': {
        if (msg.ts !== undefined) sendRaw({ type: 'pong', ts: msg.ts })
        break
      }
      case 'ack':
      case 'pong':
      case 'control':
        break
      default:
        // 未知文本帧：忽略，保证前向兼容
        break
    }
  }

  function handleBinary(buf: ArrayBuffer): void {
    if (buf.byteLength < FRAME_HEADER_BYTES) return
    const view = new DataView(buf)
    // 非 JPEG 帧（0x02+ 预留类型）整帧丢弃
    if (view.getUint8(0) !== FRAME_TYPE_JPEG) return
    const frameId = view.getUint32(1, false)
    const blob = new Blob([buf]).slice(FRAME_HEADER_BYTES, buf.byteLength, 'image/jpeg')
    const url = URL.createObjectURL(blob)
    const previous = frameUrl.value
    if (pendingAckId !== null && previous) {
      // 上一帧还没渲染完成就被新帧替换：先回收旧 URL，避免泄漏
      URL.revokeObjectURL(previous)
      liveUrls.delete(previous)
    }
    liveUrls.add(url)
    frameUrl.value = url
    pendingAckId = frameId
    lastFrameId.value = frameId
    if (oneshot) {
      // 单帧模式：已拿到帧，不等页面 ack 之后才停，页面 markRendered 仍会尽量先发 ack
      // 这里不主动断开，等 <img> load 后由页面调用 markRendered 再关闭，保证 ack 有机会发出。
    }
  }

  function suspendInternal(): void {
    desired = 'suspended'
    oneshot = false
    generation += 1
    clearRetryTimer()
    ticketAbort?.abort()
    ticketAbort = null
    detachSocket()
    pendingAckId = null
    resetRetryCounters()
    state.value = 'suspended'
    notice.value = ''
  }

  function fail(message: string): void {
    desired = 'suspended'
    oneshot = false
    generation += 1
    clearRetryTimer()
    ticketAbort?.abort()
    ticketAbort = null
    detachSocket()
    pendingAckId = null
    state.value = 'closed'
    notice.value = message
  }

  function scheduleReconnect(delay: number, message: string): void {
    if (desired !== 'live') return
    clearRetryTimer()
    state.value = 'reconnecting'
    notice.value = message
    retryTimer = window.setTimeout(() => {
      retryTimer = null
      void openSocket()
    }, delay)
  }

  function handleClose(code: number): void {
    pendingAckId = null
    if (desired !== 'live') return
    if (code === 1000) {
      desired = 'suspended'
      state.value = 'closed'
      notice.value = '实时画面通道已关闭'
      return
    }
    if (code === 4401) {
      if (retry4401Used) {
        fail('画面票据校验失败，已停止重连')
        return
      }
      retry4401Used = true
      scheduleReconnect(0, '画面票据已失效，正在重新取票…')
      return
    }
    if (code === 4403) {
      fail('无权观看该会话的实时画面')
      return
    }
    if (code === 4404) {
      fail('会话不存在或已结束，无法连接实时画面')
      return
    }
    if (code === 4429) {
      if (capacityAttempt < RETRY_4429_DELAYS.length) {
        const delay = RETRY_4429_DELAYS[capacityAttempt] ?? RETRY_BASE_DELAY
        capacityAttempt += 1
        scheduleReconnect(delay, `实时画面连接数已满，${Math.round(delay / 1000)} 秒后重试（第 ${capacityAttempt}/${RETRY_4429_DELAYS.length} 次）…`)
      } else {
        fail('实时画面连接数已满，请稍后手动重试')
      }
      return
    }
    if (code === 1011) {
      if (retry1011Count < MAX_RETRY_1011) {
        retry1011Count += 1
        scheduleReconnect(RETRY_BASE_DELAY, `画面服务异常，正在重试（第 ${retry1011Count}/${MAX_RETRY_1011} 次）…`)
      } else {
        fail('画面服务异常，已停止重连')
      }
      return
    }
    // 1006 等异常关闭：自动重连 MAX_RECONNECT 次
    if (reconnectCount < MAX_RECONNECT) {
      reconnectCount += 1
      scheduleReconnect(1000, `画面连接已断开，正在重连（第 ${reconnectCount}/${MAX_RECONNECT} 次）…`)
    } else {
      fail('画面已断，状态仍在更新')
    }
  }

  async function openSocket(): Promise<void> {
    const sid = sessionId.value
    if (!sid || desired !== 'live') return
    const gen = ++generation
    clearRetryTimer()
    detachSocket()
    ticketAbort?.abort()
    const abort = new AbortController()
    ticketAbort = abort
    if (state.value !== 'reconnecting') state.value = 'connecting'
    try {
      const ticket = await request<WsTicket>(`/sessions/${encodeURIComponent(sid)}/ws-ticket`, {
        method: 'POST',
        signal: abort.signal,
      })
      if (gen !== generation || desired !== 'live' || sessionId.value !== sid) return
      const ws = new WebSocket(buildSocketUrl(sid, ticket))
      ws.binaryType = 'arraybuffer'
      socket = ws
      ws.onopen = () => {
        if (socket !== ws || gen !== generation) return
        state.value = 'live'
        notice.value = ''
      }
      ws.onmessage = (ev: MessageEvent) => {
        if (socket !== ws || gen !== generation) return
        if (typeof ev.data === 'string') {
          handleText(ev.data)
        } else if (ev.data instanceof ArrayBuffer) {
          handleBinary(ev.data)
        }
      }
      // 浏览器出于安全不暴露错误细节，统一交给 onclose 的 close code 处理
      ws.onerror = () => {}
      ws.onclose = (ev: CloseEvent) => {
        if (socket !== ws || gen !== generation) return
        socket = null
        handleClose(ev.code)
      }
    } catch (err) {
      ticketAbort = null
      if (abort.signal.aborted || isAbortError(err) || gen !== generation || desired !== 'live') return
      const apiErr = asApiError(err)
      if (apiErr && (apiErr.status === 401 || apiErr.status === 403 || apiErr.status === 404)) {
        fail(`获取画面票据失败：${apiErrorMessage(err)}`)
        return
      }
      if (reconnectCount < MAX_RECONNECT) {
        reconnectCount += 1
        scheduleReconnect(RETRY_BASE_DELAY, `获取画面票据失败：${apiErrorMessage(err)}，正在重试（第 ${reconnectCount}/${MAX_RECONNECT} 次）…`)
      } else {
        fail('画面已断，状态仍在更新')
      }
    }
  }

  /** 开始/恢复持续订阅。重复调用安全。 */
  function live(): void {
    if (desired === 'live') return
    if (!sessionId.value) return
    desired = 'live'
    oneshot = false
    resetRetryCounters()
    notice.value = ''
    state.value = 'connecting'
    void openSocket()
  }

  /** 仅取一帧：拿到并展示首帧后自动断开（不进入持续订阅）。若已在持续订阅则忽略。 */
  function refreshOnce(): void {
    if (!sessionId.value) return
    if (desired === 'live') return
    desired = 'live'
    oneshot = true
    resetRetryCounters()
    notice.value = ''
    state.value = 'connecting'
    void openSocket()
  }

  /** 暂停自动刷新：断开连接但保留最后一帧（由页面叠层给出原因文案）。 */
  function pause(): void {
    if (desired === 'live' || state.value === 'connecting' || state.value === 'reconnecting') {
      suspendInternal()
      return
    }
    if (state.value === 'idle' || state.value === 'closed') {
      state.value = 'suspended'
      notice.value = ''
    }
  }

  /** 彻底重置（切换 session / 卸载时），释放全部 objectURL。 */
  function reset(): void {
    generation += 1
    desired = 'suspended'
    oneshot = false
    clearRetryTimer()
    ticketAbort?.abort()
    ticketAbort = null
    detachSocket()
    pendingAckId = null
    resetRetryCounters()
    revokeAllUrls()
    frameUrl.value = null
    lastFrameId.value = null
    fps.value = null
    notice.value = ''
    protocolWarning.value = ''
    viewport.width = 1280
    viewport.height = 720
    state.value = 'idle'
  }

  /** ：<img> 渲染完成回调。发送 ack 并回收已被替换的旧帧 URL。 */
  function markRendered(): void {
    if (pendingAckId !== null) {
      sendRaw({ type: 'ack', frameId: pendingAckId })
      pendingAckId = null
    }
    const current = frameUrl.value
    for (const u of Array.from(liveUrls)) {
      if (u !== current) {
        URL.revokeObjectURL(u)
        liveUrls.delete(u)
      }
    }
    if (oneshot) {
      oneshot = false
      suspendInternal()
    }
  }

  /** <img> 解码失败回调：仍然 ack 让服务端继续发下一帧，丢弃当前坏帧。 */
  function markFailed(): void {
    if (pendingAckId !== null) {
      sendRaw({ type: 'ack', frameId: pendingAckId })
      pendingAckId = null
    }
    const current = frameUrl.value
    if (current) {
      URL.revokeObjectURL(current)
      liveUrls.delete(current)
      frameUrl.value = null
    }
    if (oneshot) {
      oneshot = false
      suspendInternal()
    }
  }

  watch(sessionId, () => {
    reset()
  })

  if (getCurrentScope()) {
    onScopeDispose(() => {
      reset()
    })
  }

  return {
    state,
    frameUrl,
    notice,
    protocolWarning,
    lastFrameId,
    fps,
    viewport,
    live,
    pause,
    refreshOnce,
    reset,
    markRendered,
    markFailed,
  }
}
