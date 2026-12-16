<template>
  <div class="m2-live">
    <el-card shadow="never" class="m2-card">
      <template #header>
        <div class="card-head">
          <span class="card-title">云浏览器 · 实时画面</span>
          <el-tag size="small" :type="connTagType">{{ connLabel }}</el-tag>
          <span class="spacer" />
          <span class="card-sub">M2 · C2 实时画面通道</span>
        </div>
      </template>

      <el-form :inline="true" class="conn-form" @submit.prevent>
        <el-form-item label="项目">
          <el-input
            v-model="projectId"
            placeholder="X-Project-Id"
            clearable
            class="w-220"
            :disabled="isOpen || isConnecting"
          />
        </el-form-item>
        <el-form-item label="会话">
          <el-input
            v-model="sessionId"
            placeholder="sessionId"
            clearable
            class="w-260"
            :disabled="isOpen || isConnecting"
          />
        </el-form-item>
        <el-form-item>
          <el-button v-if="!isOpen" type="primary" :loading="isConnecting" @click="connect()">
            连接
          </el-button>
          <el-button v-else @click="disconnect">断开</el-button>
        </el-form-item>
      </el-form>

      <el-alert v-if="errorText" :title="errorText" type="error" show-icon :closable="false" class="m2-alert" />
      <el-alert v-if="notice" :title="notice" type="warning" show-icon :closable="false" class="m2-alert" />
    </el-card>

    <el-card shadow="never" class="m2-card">
      <div class="stage">
        <canvas ref="canvasRef" class="stage-canvas" :width="viewport.width" :height="viewport.height" />
        <div v-if="!hasFrame" class="stage-empty">{{ stageHint }}</div>
      </div>

      <div class="meta">
        <span>会话状态 <b>{{ sessionStatus || '—' }}</b></span>
        <span>控制方 <b>{{ control.holder }} v{{ control.version }}</b></span>
        <span>帧率 <b>{{ fps || '—' }}{{ fps ? ' fps' : '' }}</b></span>
        <span>frameId <b>{{ lastFrameId ?? '—' }}</b></span>
        <span>帧延迟 <b>{{ frameLatencyMs === null ? '—' : frameLatencyMs + ' ms' }}</b></span>
        <span>时钟偏移 <b>{{ clockOffsetMs }} ms</b></span>
        <span>已连接 <b>{{ connectedSeconds }}s</b></span>
        <span>最近一帧 <b>{{ sinceFrameSeconds === null ? '—' : sinceFrameSeconds + 's 前' }}</b></span>
        <span v-if="dialogInfo">页面弹窗 <b>{{ dialogInfo.kind || 'unknown' }}</b></span>
      </div>

      <p class="tip">
        这一页只做观看：连上即渲染，<b>渲染完才回 ack</b>。键鼠输入不在本版（走 <code>POST /act</code>，或后续接管流程）。
      </p>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { asApiError, isAbortError, problemMessage, request } from '@/api/client'
import { authState } from '@/stores/auth'
import type { ControlHolder, DialogInfo, SessionResponse, SessionStatus, WsTicket } from '@contracts/types'

/**
 * M2 最小观看页。
 *
 * 边界（方案 §6.2「会话可观看」的出门条件）：只做「输 sessionId → 换票 → 连 WS → canvas 出画面 → 回 ack」。
 * 列表页 / 详情页 / 回放页 / 输入转发都不在这里。多做一个功能，就多一处要和契约对齐的地方。
 *
 * 所有帧格式、close code、背压规则都照 `packages/contracts/ws/v0.1.md`，不在这里另立说法。
 */

/** 契约 §3.1：13 字节头 = uint8 类型 + uint32BE frameId + int64BE ts */
const FRAME_HEADER_BYTES = 13
/** 契约 §3.1：一期只有 0x01 = JPEG 完整帧；0x02 及以后整帧丢弃、不断开 */
const FRAME_TYPE_JPEG = 0x01
/** 与服务端 `WsProtocol.VERSION` 对齐，不一致只提示不阻断（前向兼容） */
const PROTOCOL_VERSION = '0.1'
/** 契约 §2.4：4429 退避 2s / 4s / 8s 后重连；1011 连着两次就当会话不可用 */
const RETRY_4429_DELAYS = [2000, 4000, 8000]
const MAX_RETRY_1011 = 2

type ConnState = 'idle' | 'connecting' | 'open' | 'closed'

const route = useRoute()

/**
 * 记住 projectId 纯属减少手输：这个页面演示时要反复刷新，每次重填一串 UUID 很容易填错，
 * 而填错的表现是 403 / 4403，看起来像「代码坏了」。只是本地便利，不是契约的一部分。
 */
const STORAGE_KEY = 'm2.live.projectId'

function readStoredProjectId(): string {
  try {
    return window.localStorage.getItem(STORAGE_KEY) ?? ''
  } catch {
    return ''
  }
}

function storeProjectId(value: string): void {
  try {
    window.localStorage.setItem(STORAGE_KEY, value)
  } catch {
    /* 隐私模式下 localStorage 会抛，忽略即可 */
  }
}

const connState = ref<ConnState>('idle')
const errorText = ref('')
const notice = ref('')

// 项目上下文以顶部“当前项目”（登录态持久化的 authState.projectId）为准：
// 切换项目后 App.vue 会按新 projectId 重新挂载本页，这里初始值直接取新项目，
// 避免旧链接的 ?projectId= 或历史本地值把页面留在旧项目上。仍保留输入框，允许本页临时手输其它项目 ID。
// 仅当全局尚未选定项目（正常流程不会出现）时才回退到旧链接/本地值。
const projectId = ref(
  authState.projectId || readQuery('projectId') || readStoredProjectId(),
)
const sessionId = ref(readQuery('sessionId'))

const viewport = reactive({ width: 1280, height: 720 })
const sessionStatus = ref<SessionStatus | ''>('')
const control = reactive<{ holder: ControlHolder; version: number }>({ holder: 'AGENT', version: 0 })
const fps = ref(0)
const dialogInfo = ref<DialogInfo>(null)

const hasFrame = ref(false)
const lastFrameId = ref<number | null>(null)
const frameLatencyMs = ref<number | null>(null)
const clockOffsetMs = ref(0)
const lastFrameAt = ref<number | null>(null)

const canvasRef = ref<HTMLCanvasElement | null>(null)

// ---- 非响应式状态：放在 ref 里没意义，还会让每次赋值都触发一次渲染 ----
let socket: WebSocket | null = null
/** 连接序号：换票是异步的，用户可能在 await 期间点了断开或又点了一次连接 */
let seq = 0
/** 用户主动断开：onclose 里据此跳过重连判定 */
let manualClose = false
/** 4401 只自动换票重试一次，防止死循环（契约 §2.4「这是唯一该自动重试的码」） */
let retryTicketUsed = false
let retry4429 = 0
let retry1011 = 0
let retryTimer: number | null = null
/** 上一帧还在解码时不排队——慢客户端不该把 Blob 堆在内存里（契约 §4） */
let drawing = false
/** 1s 一跳，只为了让「已连接 Ns」「最近一帧 Ns 前」这两个数字会动 */
const nowTick = ref(Date.now())
const tickTimer = window.setInterval(() => {
  nowTick.value = Date.now()
}, 1000)

/** 连接建立时刻，用于算「已连接 Ns」。用 ref 而不是普通 let：它在 ws.onopen 里赋值， 
 *  普通 let 赋值不会通知视图，只能等下一次 nowTick 才被动刷新。 */
const openedAt = ref(0)

const isOpen = computed(() => connState.value === 'open')
const isConnecting = computed(() => connState.value === 'connecting')

const connLabel = computed(() => {
  switch (connState.value) {
    case 'connecting':
      return '连接中'
    case 'open':
      return '已连接'
    case 'closed':
      return '已断开'
    default:
      return '未连接'
  }
})

const connTagType = computed(() => {
  if (connState.value === 'open') return 'success'
  if (connState.value === 'connecting') return 'warning'
  return 'info'
})

const stageHint = computed(() => {
  switch (connState.value) {
    case 'connecting':
      return '正在换票 / 握手…'
    case 'open':
      return '已连上，等第一帧…'
    case 'closed':
      return '连接已断开，画面保留最后一帧'
    default:
      return '填好项目与会话 ID，点「连接」'
  }
})

/**
 * 这两个 computed 都必须**先无条件读一次 nowTick.value**，再判断要不要返回 0/null。
 *
 * 原因：computed 的依赖是在求值过程中现收集的。如果写成
 *   if (!openedAt) return 0
 *   return Math.floor((nowTick.value - openedAt) / 1000)
 * 首次求值时 openedAt 还是 0，走的是提前 return，`nowTick` 一次都没被读到，
 * 于是它压根不在依赖表里。之后 openedAt 被赋成真实时间（它是普通 let，不响应式），
 * 没有任何响应式依赖发生变化 → 这个 computed 永远不重算，一直返回缓存的 0。
 * 表现就是「已连接」永久停在 0s。这不是节流，是依赖没被收集。
 */
const connectedSeconds = computed(() => {
  const now = nowTick.value
  const since = openedAt.value
  if (!since) return 0
  return Math.max(0, Math.floor((now - since) / 1000))
})

const sinceFrameSeconds = computed(() => {
  const now = nowTick.value
  const at = lastFrameAt.value
  if (at === null) return null
  return Math.max(0, Math.floor((now - at) / 1000))
})

function readQuery(key: string): string {
  const v = route.query[key]
  return typeof v === 'string' ? v : ''
}

// ---------------------------------------------------------------- 连接与换票

/**
 * @param auto 是否是自动重连（4401 / 4429 / 1011）。自动重连**不能清零重试额度**，
 *   否则每次失败后额度又被重置，退避不前进、也永远到不了「放弃」那一档——表现是无限重连。
 *   额度的权威清零点是收到 `hello`：那才等于「这次握手真的成了」。
 */
async function connect(auto = false): Promise<void> {
  const pid = projectId.value.trim()
  const sid = sessionId.value.trim()
  if (!pid || !sid) {
    errorText.value = '项目 ID 与会话 ID 都要填'
    return
  }

  const mySeq = ++seq
  errorText.value = ''
  notice.value = ''
  manualClose = false
  if (!auto) {
    retryTicketUsed = false
    retry4429 = 0
    retry1011 = 0
  }
  hasFrame.value = false
  lastFrameId.value = null
  frameLatencyMs.value = null
  lastFrameAt.value = null
  dialogInfo.value = null
  connState.value = 'connecting'
  storeProjectId(pid)

  // 契约 §2.1：浏览器加不了 Authorization 头，所以 HTTP 换一次性票，WS 查询串带票。
  // 票是一次性的（握手即废），所以每一次重连都必须重新走这里，不能复用上一张。
  // C1：换票请求走统一的 request 封装 —— 自动附带 Authorization: Bearer 与（显式或当前项目的）X-Project-Id；
  // WebSocket 本身仍只带 ?ticket=，不携带 token。
  const ticket = await request<WsTicket>(`/sessions/${encodeURIComponent(sid)}/ws-ticket`, {
    method: 'POST',
    headers: { 'X-Project-Id': pid },
  }).catch((e: unknown) => {
    if (mySeq === seq) {
      connState.value = 'closed'
      // 401：全局回调已清理登录态并跳登录页；403（非项目成员/项目头不匹配）等直接展示 problem.detail/title
      const apiError = asApiError(e)
      const statusSuffix = apiError ? `（HTTP ${apiError.status}）` : ''
      errorText.value = `换票失败：${problemMessage(e)}${statusSuffix}`
    }
    return null
  })

  // await 期间用户可能断开或又点了一次连接，这条结果就过期了
  if (ticket === null || mySeq !== seq) return
  openSocket(sid, ticket)
}

function openSocket(sid: string, ticket: WsTicket): void {
  const url = buildSocketUrl(sid, ticket)
  const ws = new WebSocket(url)
  // 不设成 arraybuffer 的话 onmessage 拿到的是 Blob，每帧都要再异步读一次
  ws.binaryType = 'arraybuffer'
  socket = ws

  ws.onopen = () => {
    if (socket !== ws) return
    openedAt.value = Date.now()
    connState.value = 'open'
  }

  ws.onmessage = (ev: MessageEvent) => {
    if (socket !== ws) return
    if (typeof ev.data === 'string') {
      handleText(ev.data)
    } else {
      handleBinary(ev.data as ArrayBuffer)
    }
  }

  // onerror 的 event 里拿不到任何有用信息（浏览器故意不给），文案统一在 onclose 里按 close code 给
  ws.onerror = () => {}

  ws.onclose = (ev: CloseEvent) => {
    if (socket !== ws) return
    socket = null
    connState.value = 'closed'
    if (manualClose) return
    handleClose(ev.code)
  }
}

/**
 * 地址和票是两样东西（`WsTicket.wsUrl` 明确不含 ticket），这里拼一次。
 *
 * dev 下后端返回的是 `ws://localhost:8080/...`：如果页面是被另一台机器打开的，
 * 这个 localhost 指向的是**访问者的本机**，连不上。所以 dev 里把 `/ws/*` 改成同源，
 * 交给 vite 的 `/ws` 代理转发（`vite.config.ts` 已配 `ws: true`）。
 * 生产构建时 `import.meta.env.DEV` 为 false，这一步恒等，不会把跨域部署的地址改坏。
 */
function buildSocketUrl(sid: string, ticket: WsTicket): string {
  const fallback = `/ws/sessions/${encodeURIComponent(sid)}/frames`
  let u: URL
  try {
    u = new URL(ticket.wsUrl || fallback, window.location.href)
  } catch {
    u = new URL(fallback, window.location.href)
  }

  const localWs = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
  const origin =
    import.meta.env.DEV && u.pathname.startsWith('/ws/')
      ? `${localWs}//${window.location.host}`
      : `${u.protocol === 'https:' ? 'wss:' : 'ws:'}//${u.host}`

  const sep = u.search ? '&' : '?'
  return `${origin}${u.pathname}${u.search}${sep}ticket=${encodeURIComponent(ticket.ticket)}`
}

function disconnect(): void {
  manualClose = true
  // 让还在 await 换票的那次连接作废
  seq += 1
  clearRetryTimer()
  connState.value = 'closed'
  const ws = socket
  socket = null
  if (ws) {
    ws.onclose = null
    ws.close(1000, 'client_disconnect')
  }
  notice.value = '已断开。注意：断开不等于会话结束，浏览器还在跑（契约 §5.1）'
}

// ---------------------------------------------------------------- 下行处理

function handleText(raw: string): void {
  let msg: Record<string, any>
  try {
    msg = JSON.parse(raw)
  } catch {
    // 坏 JSON 忽略即可，不要因为一条解不出来的帧就断开（契约 §7 与 §3.2 同一原则）
    return
  }

  switch (msg.type) {
    case 'hello': {
      // 连接建立后第一帧必定是它（契约 §7.1）
      if (msg.protocolVersion !== PROTOCOL_VERSION) {
        notice.value = `服务端帧协议 ${msg.protocolVersion}，本页按 ${PROTOCOL_VERSION} 写的，字段可能对不上`
      }
      if (typeof msg.viewport?.width === 'number' && typeof msg.viewport?.height === 'number') {
        viewport.width = msg.viewport.width
        viewport.height = msg.viewport.height
      }
      if (typeof msg.fps === 'number') fps.value = msg.fps
      if (typeof msg.status === 'string') sessionStatus.value = msg.status as SessionStatus
      if (msg.control) {
        control.holder = msg.control.holder as ControlHolder
        control.version = msg.control.version
      }
      // serverTime 是给前端校本地钟的：本地钟不准时，自己算出来的延迟会有几百毫秒常数误差
      clockOffsetMs.value = typeof msg.serverTime === 'number' ? msg.serverTime - Date.now() : 0
      // 连上就是一次成功握手，重试额度归零
      retryTicketUsed = false
      retry4429 = 0
      retry1011 = 0
      notice.value = ''
      break
    }

    case 'status': {
      // 带 fps 的 status 是降帧提示，**不改变会话状态**，别当状态机事件处理（契约 §4 第 4 条）
      if (typeof msg.fps === 'number') {
        fps.value = msg.fps
        notice.value = `网络较差，帧率已降到 ${msg.fps}fps。恢复满帧只能重连，没有「请提速」这条信令`
      } else {
        if (typeof msg.status === 'string') sessionStatus.value = msg.status as SessionStatus
        if (msg.failReason) errorText.value = `会话失败：${msg.failReason}`
      }
      break
    }

    case 'control':
      control.holder = msg.holder as ControlHolder
      control.version = msg.version
      break

    case 'dialog':
      dialogInfo.value = msg.kind ? { kind: msg.kind, message: msg.message } : null
      break

    case 'error':
      // 协议级错误不关连接（契约 §7.3），所以只提示、不主动断
      errorText.value = `协议错误 ${msg.code}：${msg.message ?? ''}`
      break

    case 'ping':
      // 原样带回 ts，服务端据此算 RTT。注意 ping/pong **不续期**空闲计时（契约 §5.3）
      sendRaw({ type: 'pong', ts: msg.ts })
      break

    default:
      // 未知 type 一律忽略，不断开
      break
  }
}

function handleBinary(buf: ArrayBuffer): void {
  if (buf.byteLength < FRAME_HEADER_BYTES) return

  const view = new DataView(buf)
  const frameType = view.getUint8(0)
  if (frameType !== FRAME_TYPE_JPEG) {
    // 0x02 及以后：整帧丢弃。这是前向兼容的唯一保障——服务端加新帧类型时老前端不该崩
    return
  }

  // 第二个参数必须显式写 false（大端），别靠默认值
  const frameId = view.getUint32(1, false)
  const ts = Number(view.getBigInt64(5, false))
  void drawFrame(buf, frameId, ts)
}

async function drawFrame(buf: ArrayBuffer, frameId: number, ts: number): Promise<void> {
  // 上一帧还没画完就丢掉这一帧：画面要的是"现在"，不是"补播"（契约 §4 第 2 条）
  if (drawing) return
  drawing = true
  try {
    // 先整块包成 Blob，再用 Blob.slice 剁掉 13 字节头：slice 不拷贝底层数据，
    // 而 `new Blob([buf.subarray(13)])` 在 TS 里会因为 Uint8Array 的泛型参数退化成
    // ArrayBufferLike 而报 BlobPart 不兼容。这样写既零拷贝也不用加类型断言。
    const blob = new Blob([buf]).slice(FRAME_HEADER_BYTES, buf.byteLength, 'image/jpeg')
    const bitmap = await createImageBitmap(blob)
    const canvas = canvasRef.value
    if (canvas) {
      canvas.getContext('2d')?.drawImage(bitmap, 0, 0, canvas.width, canvas.height)
      hasFrame.value = true
    }
    bitmap.close()

    lastFrameId.value = frameId
    lastFrameAt.value = Date.now()
    // 用服务端时间戳算延迟：ts 是帧产出时刻，加上时钟偏移才是"这一帧已经过了多久"
    frameLatencyMs.value = Math.max(0, Math.round(Date.now() + clockOffsetMs.value - ts))

    // **渲染完才 ack**。收到就 ack 等于告诉服务端"我很闲"，背压机制直接失效（契约 §4）
    sendRaw({ type: 'ack', frameId })
  } catch {
    // 解不出来就不 ack：让服务端 500ms 后丢帧发新的一帧，比回一个假 ack 安全
  } finally {
    drawing = false
  }
}

function sendRaw(payload: Record<string, unknown>): void {
  const ws = socket
  if (!ws || ws.readyState !== WebSocket.OPEN) return
  ws.send(JSON.stringify(payload))
}

// ---------------------------------------------------------------- close code 分发

function handleClose(code: number): void {
  switch (code) {
    case 1000:
      // 正常关闭：会话已 STOPPED / FAILED。不重连，去拉终态看 failReason（契约 §2.4）
      notice.value = '连接正常关闭：会话已结束，不再重连'
      void refreshSession()
      return

    case 4401:
      // ticket 缺失 / 过期 / 已被用过。**唯一该自动重试的码**，但只给一次机会
      if (retryTicketUsed) {
        errorText.value = '换过新票仍被拒（4401），请确认 ticket 接口可用、票没被别处消费'
        return
      }
      retryTicketUsed = true
      notice.value = 'ticket 已失效，正在换新票重连…'
      void connect(true)
      return

    case 4403:
      // 越权，重试只会一直 4403
      errorText.value = '该会话不属于当前项目（4403），不重连'
      return

    case 4404:
      // 会话不存在或已被空闲回收。重连没有意义，得重新建会话
      errorText.value = '会话不存在或已被空闲回收（4404），不重连'
      return

    case 4429:
      scheduleRetry('4429')
      return

    case 1011:
      scheduleRetry('1011')
      return

    default:
      errorText.value = `连接关闭（code ${code}）`
  }
}

function scheduleRetry(kind: '4429' | '1011'): void {
  let delay: number

  if (kind === '4429') {
    if (retry4429 >= RETRY_4429_DELAYS.length) {
      errorText.value = '该会话连接数已满（4429），多次重连仍失败，请关掉多余的页面'
      return
    }
    delay = RETRY_4429_DELAYS[retry4429]
    retry4429 += 1
    notice.value = `连接数超限（4429），${delay / 1000}s 后第 ${retry4429} 次重连`
  } else {
    if (retry1011 >= MAX_RETRY_1011) {
      errorText.value = '服务端连续内部错误（1011），按会话不可用处理'
      return
    }
    retry1011 += 1
    delay = 2000 * retry1011
    notice.value = `服务端内部错误（1011），${delay / 1000}s 后第 ${retry1011} 次重连`
  }

  clearRetryTimer()
  retryTimer = window.setTimeout(() => {
    retryTimer = null
    void connect(true)
  }, delay)
}

function clearRetryTimer(): void {
  if (retryTimer !== null) {
    window.clearTimeout(retryTimer)
    retryTimer = null
  }
}

/** close(1000) 之后拉一次终态：状态和 failReason 都在 HTTP 侧，WS 已经不给了 */
async function refreshSession(): Promise<void> {
  const pid = projectId.value.trim()
  const sid = sessionId.value.trim()
  if (!pid || !sid) return
  try {
    const s = await request<SessionResponse>(`/sessions/${encodeURIComponent(sid)}`, {
      headers: { 'X-Project-Id': pid },
    })
    sessionStatus.value = s.status
    control.holder = s.control.holder
    control.version = s.control.version
    if (s.failReason) errorText.value = `会话失败：${s.failReason.code ?? ''} ${s.failReason.message ?? ''}`.trim()
  } catch (e) {
    // 拉不到就保持状态与主错误不变，但把失败原因作为提示展示出来，不静默吞掉（403 等回到这里）
    if (!isAbortError(e)) {
      notice.value = `刷新会话终态失败：${problemMessage(e)}`
    }
  }
}

onBeforeUnmount(() => {
  window.clearInterval(tickTimer)
  clearRetryTimer()
  seq += 1
  manualClose = true
  const ws = socket
  socket = null
  if (ws) {
    ws.onclose = null
    ws.close(1000, 'unmount')
  }
})
</script>

<style scoped>
.m2-live {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.m2-card {
  border-radius: 8px;
}

.card-head {
  display: flex;
  align-items: center;
  gap: 10px;
}

.card-title {
  font-weight: 600;
}

.card-sub {
  color: #909399;
  font-size: 12px;
}

.spacer {
  flex: 1;
}

.conn-form {
  margin-bottom: 4px;
}

.w-220 {
  width: 220px;
}

.w-260 {
  width: 260px;
}

.m2-alert {
  margin-top: 8px;
}

.stage {
  position: relative;
  background: #1f1f1f;
  border-radius: 6px;
  overflow: hidden;
  min-height: 200px;
  display: flex;
  align-items: center;
  justify-content: center;
}

.stage-canvas {
  display: block;
  /* 宽高都不写死，只给上限，让 canvas 按 1280x720 的原比例自己缩。
     只限宽度是不够的：16:9 的图按容器宽度撑开后，在宽屏上高度会超过一屏，
     把下面的状态栏（帧率 / 帧延迟 / frameId）整个挤到视口外——而那几个数字
     正是挂着看的时候唯一要盯的东西。留 360px 给顶部两张卡片和状态栏。 */
  max-width: 100%;
  max-height: calc(100vh - 360px);
  width: auto;
  height: auto;
}

.stage-empty {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  color: #a8abb2;
  font-size: 13px;
  pointer-events: none;
}

.meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 20px;
  margin-top: 12px;
  color: #606266;
  font-size: 12px;
}

.meta b {
  color: #303133;
  font-variant-numeric: tabular-nums;
}

.tip {
  margin: 10px 0 0;
  color: #909399;
  font-size: 12px;
  line-height: 1.7;
}

.tip code {
  background: #f4f4f5;
  padding: 1px 4px;
  border-radius: 3px;
}
</style>
