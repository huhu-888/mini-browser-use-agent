import { getCurrentScope, onScopeDispose, reactive, ref, watch, type Ref } from 'vue'
import { asApiError, isAbortError, request } from '@/api/m3/http'
import { apiErrorMessage } from '@/views/M3/errorMessages'
import type { WsTicket } from '@contracts/types'
export const FRAME_HEADER_BYTES = 13
// 0x02+ 为协议保留的整帧类型，当前直接丢弃。
export const FRAME_TYPE_JPEG = 0x01
const PROTOCOL_VERSION = '0.1', MAX_RECONNECT = 3, RETRY_4429_DELAYS = [2000, 4000, 8000]
const MAX_RETRY_1011 = 2, RETRY_BASE_DELAY = 2000
export type FrameStreamState = 'idle' | 'connecting' | 'live' | 'reconnecting' | 'suspended' | 'closed'
export interface FrameViewport { width: number; height: number }
function buildSocketUrl(sessionId: string, ticket: WsTicket): string {
  const fallback = `/ws/sessions/${encodeURIComponent(sessionId)}/frames`
  const path = ticket.wsUrl || fallback
  try {
    const u = new URL(path, window.location.href)
    const localWs = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
    // 开发环境 ws-ticket 的 wsUrl 可能是后端绝对地址，但 /ws/ 路径由 Vite 代理到后端，因此开发模式下统一改走当前前端源，避免跨域/端口不一致。
    const origin = import.meta.env.DEV && u.pathname.startsWith('/ws/')
        ? `${localWs}//${window.location.host}`
        : `${u.protocol === 'https:' ? 'wss:' : 'ws:'}//${u.host}`
    const sep = u.search ? '&' : '?'
    return `${origin}${u.pathname}${u.search}${sep}ticket=${encodeURIComponent(ticket.ticket)}`
  } catch { return fallback }
}
// 页面卸载/切换 run 时自动回收全部 objectURL，避免泄漏。
export function useFrameStream(sessionId: Ref<string | null>) {
  const state = ref<FrameStreamState>('idle'), frameUrl = ref<string | null>(null), notice = ref('')
  const protocolWarning = ref(''), lastFrameId = ref<number | null>(null), fps = ref<number | null>(null)
  const viewport = reactive<FrameViewport>({ width: 1280, height: 720 })
  let socket: WebSocket | null = null, generation = 0, desired: 'live' | 'suspended' = 'suspended'
  let oneshot = false, retryTimer: number | null = null, ticketAbort: AbortController | null = null
  let pendingAckId: number | null = null, reconnectCount = 0, retry1011Count = 0, retry4401Used = false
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
      if (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING) ws.close(1000, 'client_suspend')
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
    try { ws.send(JSON.stringify(payload)) } catch {
      // 发送瞬间连接断开，忽略即可（由 onclose 统一处理重连）
    }
  }
  function handleText(raw: string): void {
    let parsed: unknown
    try { parsed = JSON.parse(raw) } catch { return }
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
    const url = URL.createObjectURL(blob), previous = frameUrl.value
    if (pendingAckId !== null && previous) {
      // 上一帧还没渲染完成就被新帧替换：先回收旧 URL，避免泄漏
      URL.revokeObjectURL(previous)
      liveUrls.delete(previous)
    }
    liveUrls.add(url)
    frameUrl.value = url
    pendingAckId = frameId
    lastFrameId.value = frameId
    // 单帧模式也等图片加载结束，发出 ack 后再暂停。
  }
  function disconnect() {
    desired = 'suspended'
    oneshot = false
    generation += 1
    clearRetryTimer()
    ticketAbort?.abort()
    ticketAbort = null
    detachSocket()
    pendingAckId = null
  }
  function suspendInternal() {
    disconnect()
    resetRetryCounters()
    state.value = 'suspended'
    notice.value = ''
  }
  function fail(message: string) {
    disconnect()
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
      if (retry4401Used) { fail('画面票据校验失败，已停止重连'); return }
      retry4401Used = true
      scheduleReconnect(0, '画面票据已失效，正在重新取票…')
      return
    }
    if (code === 4403) { fail('无权观看该会话的实时画面'); return }
    if (code === 4404) { fail('会话不存在或已结束，无法连接实时画面'); return }
    if (code === 4429) {
      if (capacityAttempt < RETRY_4429_DELAYS.length) {
        const delay = RETRY_4429_DELAYS[capacityAttempt] ?? RETRY_BASE_DELAY
        capacityAttempt += 1
        scheduleReconnect(delay, `实时画面连接数已满，${Math.round(delay / 1000)} 秒后重试（第 ${capacityAttempt}/${RETRY_4429_DELAYS.length} 次）…`)
      } else { fail('实时画面连接数已满，请稍后手动重试') }
      return
    }
    if (code === 1011) {
      if (retry1011Count < MAX_RETRY_1011) {
        retry1011Count += 1
        scheduleReconnect(RETRY_BASE_DELAY, `画面服务异常，正在重试（第 ${retry1011Count}/${MAX_RETRY_1011} 次）…`)
      } else { fail('画面服务异常，已停止重连') }
      return
    }
    // 1006 等异常关闭：自动重连 MAX_RECONNECT 次
    if (reconnectCount < MAX_RECONNECT) {
      reconnectCount += 1
      scheduleReconnect(1000, `画面连接已断开，正在重连（第 ${reconnectCount}/${MAX_RECONNECT} 次）…`)
    } else { fail('画面已断，状态仍在更新') }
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
        method: 'POST', signal: abort.signal })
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
        if (typeof ev.data === 'string') { handleText(ev.data) } else if (ev.data instanceof ArrayBuffer) {
          handleBinary(ev.data)
        }
      }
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
      } else { fail('画面已断，状态仍在更新') }
    }
  }
  function subscribe(single: boolean) {
    if (!sessionId.value || desired === 'live') return
    desired = 'live'
    oneshot = single
    resetRetryCounters()
    notice.value = ''
    state.value = 'connecting'
    void openSocket()
  }
  const live = () => subscribe(false), refreshOnce = () => subscribe(true)
  function pause(): void {
    if (desired === 'live' || state.value === 'connecting' || state.value === 'reconnecting') { suspendInternal(); return }
    if (state.value === 'idle' || state.value === 'closed') { state.value = 'suspended'; notice.value = '' }
  }
  // 彻底重置（切换 session / 卸载时），释放全部 objectURL。
  function reset() {
    disconnect()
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
  // 解码失败仍要 ack，否则上游会持续等待。失败丢弃当前帧，成功只释放旧帧。
  function completeFrame(rendered: boolean) {
    if (pendingAckId !== null) {
      sendRaw({ type: 'ack', frameId: pendingAckId })
      pendingAckId = null
    }
    const current = frameUrl.value
    for (const url of liveUrls) {
      if (rendered ? url === current : url !== current) continue
      URL.revokeObjectURL(url)
      liveUrls.delete(url)
    }
    if (!rendered) frameUrl.value = null
    if (oneshot) suspendInternal()
  }
  const markRendered = () => completeFrame(true), markFailed = () => completeFrame(false)
  watch(sessionId, reset)
  if (getCurrentScope()) onScopeDispose(reset)
  return {
    state, frameUrl, notice, protocolWarning, lastFrameId, fps, viewport, live, pause, refreshOnce, reset, markRendered,
    markFailed }
}
