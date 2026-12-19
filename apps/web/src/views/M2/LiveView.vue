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
        <el-form-item v-if="isOpen">
          <!-- 没有这块就没法验证键鼠：新建会话的 control.holder 是 AGENT（SessionService:1141），
               而服务端 applyInput 硬校验 holder 必须是 HUMAN，不接管发什么都是 409。 -->
          <el-button
            v-if="control.holder === 'AGENT'"
            type="warning"
            :loading="controlBusy"
            @click="takeControl"
          >
            接管控制
          </el-button>
          <el-button v-else :loading="controlBusy" @click="releaseControl">交还控制</el-button>
        </el-form-item>
      </el-form>

      <el-alert v-if="errorText" :title="errorText" type="error" show-icon :closable="false" class="m2-alert" />
      <el-alert v-if="notice" :title="notice" type="warning" show-icon :closable="false" class="m2-alert" />
      <el-alert v-if="inputNotice" :title="inputNotice" type="info" show-icon :closable="false" class="m2-alert" />
    </el-card>

    <el-card shadow="never" class="m2-card">
      <div class="stage">
        <canvas
          ref="canvasRef"
          class="stage-canvas"
          :class="{ 'is-interactive': inputEnabled }"
          :width="viewport.width"
          :height="viewport.height"
        />
        <!-- 键盘与输入法的接收器。canvas 自己收不到中文输入法的组字结果，必须有一个
             可聚焦的表单元素；做成 1px 透明而不是 display:none——后者拿不到焦点，
             输入法的候选框也没有定位锚点。 -->
        <input
          ref="textSinkRef"
          class="text-sink"
          type="text"
          autocomplete="off"
          autocapitalize="off"
          spellcheck="false"
          @focus="keyboardFocused = true"
          @blur="keyboardFocused = false"
        />
        <div v-if="!hasFrame" class="stage-empty">{{ stageHint }}</div>
        <div v-else-if="stageFocusHint" class="stage-focus-hint">{{ stageFocusHint }}</div>
      </div>

      <div class="meta">
        <span>会话状态 <b>{{ sessionStatus || '—' }}</b></span>
        <span>控制方 <b>{{ control.holder }} v{{ control.version }}</b></span>
        <span>输入 <b>{{ inputLabel }}</b></span>
        <span>帧率 <b>{{ fps || '—' }}{{ fps ? ' fps' : '' }}</b></span>
        <span>frameId <b>{{ lastFrameId ?? '—' }}</b></span>
        <span>帧延迟 <b>{{ frameLatencyMs === null ? '—' : frameLatencyMs + ' ms' }}</b></span>
        <span>时钟偏移 <b>{{ clockOffsetMs }} ms</b></span>
        <span>已连接 <b>{{ connectedSeconds }}s</b></span>
        <span>最近一帧 <b>{{ sinceFrameSeconds === null ? '—' : sinceFrameSeconds + 's 前' }}</b></span>
        <span v-if="dialogInfo">页面弹窗 <b>{{ dialogInfo.kind || 'unknown' }}</b></span>
      </div>

      <p class="tip">
        画面是 <b>CDP 帧流</b>，渲染完才回 ack；键鼠走 <b>WS 上行 <code>input</code> 帧</b>
        （<code>POST /act</code> 是给 AI 的结构化动作，不是这条路）。点画面即聚焦，
        左/中/右键、滚轮、键盘、中文输入都会发到远端。控制方是 AGENT 时点击不生效，
        先点上面的「接管控制」。
      </p>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { request } from '@/api/client'
import { getProjectId } from '@/api/session'
import { readableError, transferControl } from './api'
import type {
  ControlHolder,
  DialogInfo,
  InputEventPayload,
  SessionResponse,
  SessionStatus,
  WsTicket,
} from '@contracts/types'

/**
 * M2 云浏览器画面页：观看 + 人工接管 + 键鼠输入。
 *
 * 能力边界（方案 §6.2）：输 sessionId → 换票 → 连 WS → canvas 出画面 → 回 ack →
 * 接管控制权 → 把六类键鼠事件翻成上行 `input` 帧。回放页、录像管理都不在这里。
 * 多做一个功能，就多一处要和契约对齐的地方。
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
/** wheel 的 deltaMode=1（按行）时一行折多少像素。Chrome 的格子约 100px，这里取折中值 */
const LINE_HEIGHT_PX = 16

type ConnState = 'idle' | 'connecting' | 'open' | 'closed'

const route = useRoute()

/**
 * 记住 projectId 纯属减少手输：这个页面演示时要反复刷新，每次重填一串 UUID 很容易填错，
 * 而填错的表现是 403 / 4403，看起来像「代码坏了」。只是本地便利，不是契约的一部分。
 *
 * 但取值顺序要摆对：统一会话（`mb.projectId`，登录后由 M1 写入）才是权威值。
 * 早先这里只认自己这个 key，结果是「列表页按新项目拉、画面页还在用上次手输的旧 ID」，
 * 换项目后必现 403 而看不出原因。URL 上的 `?projectId=` 排第一，是因为列表页点「观看」
 * 时明确指定了要在哪个项目下看这个会话，那一刻它比任何本地缓存都可信。
 */
const STORAGE_KEY = 'm2.live.projectId'

function readStoredProjectId(): string {
  const unified = getProjectId()
  if (unified) {
    return unified
  }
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

const projectId = ref(readQuery('projectId') || readStoredProjectId())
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
/** 接收键盘与输入法的隐藏 input。焦点在它上面时，keydown 才能被我们拿到 */
const textSinkRef = ref<HTMLInputElement | null>(null)
const keyboardFocused = ref(false)
/** 输入相关的提示走这条通道：红色 alert 留给连接级错误，别让「请先接管」把真错误挤下去 */
const inputNotice = ref('')
const controlBusy = ref(false)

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

// ---- 人工键鼠输入的非响应式状态 ----
/** 当前按下的鼠标键，用于兜底释放：拖出 canvas 再松手时，up 不会落在 canvas 上 */
const downButtons = new Set<number>()
/** 输入法正在组字。这期间的 keydown 属于输入法，不能当页面按键发出去 */
let composing = false
/** mousemove 用 rAF 合并：不合并的话鼠标划一下就是几百条帧，把画面帧的带宽挤掉 */
let moveRaf = 0
let movePending: { clientX: number; clientY: number } | null = null
/** 最后已知的视口坐标。窗口失焦时要补发 up，而 up 在契约里同样要求 x/y */
let lastPoint = { x: 0, y: 0 }
/** 提示 4s 后自动消失，避免「请先接管」一直挂在页面上 */
let inputNoticeTimer: number | null = null
/** 上一次「需要先接管」提示的时刻：holder=AGENT 时鼠标一动就是 60Hz，不节流会刷屏 */
let lastHolderNoticeAt = 0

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

/** 三个条件缺一不可：通道开着、有画面可对准、控制权在人手里。少判一个，发出去就是 409 */
const inputEnabled = computed(
  () => connState.value === 'open' && hasFrame.value && control.holder === 'HUMAN',
)

const inputLabel = computed(() => {
  if (connState.value !== 'open') return '—'
  if (!hasFrame.value) return '等待画面'
  if (control.holder !== 'HUMAN') return '需先接管'
  return keyboardFocused.value ? '已启用' : '点画面聚焦'
})

/** 画面上的浮层提示。空串表示不显示 */
const stageFocusHint = computed(() => {
  if (!hasFrame.value) return ''
  if (control.holder !== 'HUMAN') return '控制权在 AGENT 手里，先点「接管控制」才能操作'
  if (!keyboardFocused.value) return '点击画面以启用键鼠'
  return ''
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
  const ticket = await request<WsTicket>(`/sessions/${encodeURIComponent(sid)}/ws-ticket`, {
    method: 'POST',
    headers: { 'X-Project-Id': pid },
  }).catch((e: unknown) => {
    if (mySeq === seq) {
      connState.value = 'closed'
      errorText.value = `换票失败：${(e as Error).message}`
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
      if (msg.code === 'session-version-conflict') {
        // 服务端紧跟一条 control 帧把新版本推过来，版本从那里来，这里不猜。
        // 也**不重发**刚才那条输入：重放一次点击是有副作用的动作，页面此刻可能已经翻页，
        // 同一个坐标会落到别的按钮上，而日志里看起来完全正常——这正是服务端刻意不排队的理由。
        flashInputNotice('控制权刚刚变了，刚才那一下没有生效，请重新操作。')
      } else if (msg.code === 'invalid-argument') {
        // 坐标越界、kind 不认识属于前端 bug，契约明确「修代码，不要重试」
        flashInputNotice(`输入被拒：${msg.message ?? '坐标或字段不合法'}（这是前端的问题，重试没用）`)
      } else {
        errorText.value = `协议错误 ${msg.code}：${msg.message ?? ''}`
      }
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

// ---------------------------------------------------------------- 控制权

/**
 * 接管 / 交还。两端是同一个接口的两个方向（契约 C2 `POST /sessions/{id}/control`）。
 *
 * `expectedVersion` 用本地 `control.version`：服务端做 CAS，不符回 409 **不排队**。
 * 这里不做自动重试——重试用的是同一个过期版本，还是 409，只是把一次冲突变成两次请求。
 */
async function takeControl(): Promise<void> {
  await changeControl('HUMAN', 'user_takeover')
}

async function releaseControl(): Promise<void> {
  await changeControl('AGENT', 'user_release')
}

async function changeControl(
  holder: ControlHolder,
  reason: 'user_takeover' | 'user_release',
): Promise<void> {
  const sid = sessionId.value.trim()
  if (!sid) return
  controlBusy.value = true
  try {
    const state = await transferControl(sid, {
      holder,
      expectedVersion: control.version,
      reason,
    })
    control.holder = state.holder
    control.version = state.version
    flashInputNotice(
      holder === 'HUMAN'
        ? '已接管，画面上的点击和按键现在生效。'
        : '已交还控制权，点击不再生效。',
    )
  } catch (err) {
    // 409 只提示不重试：重试拿的是同一个过期版本，结果一样，只是多一次请求
    flashInputNotice(readableError(err))
  } finally {
    controlBusy.value = false
  }
}

// ---------------------------------------------------------------- 人工键鼠输入

/**
 * 六类输入监听，把 canvas 上的操作翻成契约 `InputEventPayload`，走 WS 上行 `input` 帧。
 *
 * 字段一个都不另造，权威在两处：
 *  - `packages/contracts/ws/v0.1.md` §7.2 给帧外壳 `{type, version, event}`、§7.3 给错误处理、§7.4 给坐标约定
 *  - OpenAPI 的 `InputEventPayload` 给 `event` 内部的枚举
 *
 * 四个最容易写错、而且**错了也不报错**的地方：
 *
 * 1) **坐标必须换算回视口 CSS 像素**（契约 §7.4）。canvas 的绘制缓冲区是 1280×720，
 *    但 CSS 上被 `max-width:100%` 缩过，屏幕上量到的 clientX 是缩放后的。
 *    直接发 clientX，在 1080p 屏上点右上角会点成页面中央偏左；而服务端只校验「有没有越界」，
 *    不校验「对不对」，所以错位不会报错，只会默默点错地方。
 *
 * 2) **down/up 也必须带 x/y**。`PageInput.mouse` 的 down/up 只传 button，看起来坐标没用，
 *    但服务端的 `requirePoint` 对 mouse 类的**每个** action 都要求 x/y，缺了回 invalid-argument。
 *
 * 3) **down 之前必须先 move**。worker 的 down 不带坐标，Playwright 在「当前鼠标位置」按下；
 *    少了这条 move，第一次点击会落在 (0,0)，也就是页面左上角。
 *
 * 4) **key-up 不发帧**。契约的 action 只有 press / type / insert，一次按键是原子动作
 *    （`PageInput` 用 `keyboard.press` 一步做完 down+up），所以 keyup 只做本地兜底。
 */

/**
 * 这些键默认会改变**本页**的状态（Tab 跳焦点、空格/方向键滚动、Backspace 后退）。
 * 实际实现里不按名单拦、而是一律 `preventDefault`：名单法漏一个键就是一次「本页被顺手操作了」，
 * 而漏掉的键恰恰是没人测过的那些。
 */
const MODIFIER_KEYS = new Set(['Shift', 'Control', 'Alt', 'Meta'])

function clamp(value: number, min: number, max: number): number {
  return value < min ? min : value > max ? max : value
}

/**
 * 屏幕坐标 → 视口 CSS 像素。
 *
 * 基准用 `viewport` 而不是 `canvas.width`：模板里 `:width="viewport.width"` 让绘制缓冲区
 * 恒等于视口像素，CSS 缩放只作用在 rect 上。哪天为了高清把画布改成 `viewport.width * dpr`，
 * 这两个基准就分家了，那时右式必须换成 `canvas.width / rect.width`。
 *
 * 它顺带把结果记进 `lastPoint`：窗口失焦时要补发 up，而 up 在契约里同样要求 x/y。
 */
function toViewportPoint(clientX: number, clientY: number): { x: number; y: number } | null {
  const canvas = canvasRef.value
  if (!canvas) return null
  const rect = canvas.getBoundingClientRect()
  if (rect.width === 0 || rect.height === 0) return null

  const x = ((clientX - rect.left) * viewport.width) / rect.width
  const y = ((clientY - rect.top) * viewport.height) / rect.height

  // 夹紧而不报错：拖拽时鼠标划出 canvas 是常态，边界是闭区间 [0, w]（见服务端 requirePoint）
  lastPoint = {
    x: clamp(Math.round(x), 0, viewport.width),
    y: clamp(Math.round(y), 0, viewport.height),
  }
  return lastPoint
}

function toViewportPointOf(e: MouseEvent): { x: number; y: number } | null {
  return toViewportPoint(e.clientX, e.clientY)
}

/** `MouseEvent.button`：0 左、1 中、2 右。契约的枚举顺序不同，别拿数字下标直接转 */
function mouseButtonOf(button: number): 'left' | 'right' | 'middle' {
  if (button === 2) return 'right'
  if (button === 1) return 'middle'
  return 'left'
}

function modifiersOf(e: MouseEvent | KeyboardEvent): ('Alt' | 'Control' | 'Meta' | 'Shift')[] | undefined {
  const mods: ('Alt' | 'Control' | 'Meta' | 'Shift')[] = []
  if (e.altKey) mods.push('Alt')
  if (e.ctrlKey) mods.push('Control')
  if (e.metaKey) mods.push('Meta')
  if (e.shiftKey) mods.push('Shift')
  // 没有修饰键时给 undefined 而不是空数组：契约里这个字段可选，空数组等于"传了一个值"
  return mods.length > 0 ? mods : undefined
}

/** Playwright 的键名是 `Space`，其余（Enter / Tab / ArrowUp / 单字符）两边叫法一致 */
function normalizeKey(key: string): string {
  return key === ' ' ? 'Space' : key
}

function sendInput(event: InputEventPayload): void {
  if (connState.value !== 'open' || !hasFrame.value) return
  if (control.holder !== 'HUMAN') {
    warnCannotInput()
    return
  }
  // version 取本地缓存的那个：服务端拿它做 CAS，不符会回 session-version-conflict
  // 并紧跟一条 control 帧把新版本推过来
  sendRaw({ type: 'input', version: control.version, event })
}

/**
 * 发不出去时告诉人**为什么**。
 *
 * 三种原因要分开说：只说「控制权在 AGENT」的话，没连上的时候点画面会得到一句
 * 完全不对的诊断，用户会去找一个不存在的接管按钮。
 * 3 秒节流是必须的：鼠标一动就是 60Hz，不节流会把提示刷成跑马灯。
 */
function warnCannotInput(): void {
  const now = Date.now()
  if (now - lastHolderNoticeAt < 3000) return
  lastHolderNoticeAt = now
  if (connState.value !== 'open') {
    flashInputNotice('还没连上会话，先点上面的「连接」。')
  } else if (!hasFrame.value) {
    flashInputNotice('还在等第一帧画面，稍等一下。')
  } else {
    flashInputNotice('控制权在 AGENT 手里，键鼠不会生效。先点上面的「接管控制」。')
  }
}

function flashInputNotice(text: string): void {
  inputNotice.value = text
  if (inputNoticeTimer !== null) window.clearTimeout(inputNoticeTimer)
  inputNoticeTimer = window.setTimeout(() => {
    inputNotice.value = ''
    inputNoticeTimer = null
  }, 4000)
}

function onMouseDown(e: MouseEvent): void {
  // 中键默认会启动浏览器自己的自动滚动，左键会开始选中本页文字——都要拦
  e.preventDefault()

  // 先判能不能发。发不出去就不记 downButtons：记了的话，用户接管后随手一松手
  // 就会给远端补一条孤立的 up（那边根本没 down 过）
  if (!inputEnabled.value) {
    warnCannotInput()
    return
  }

  const p = toViewportPointOf(e)
  if (!p) return

  // 焦点交给隐藏 input：键盘和输入法才有地方落，canvas 自身收不到中文组字
  textSinkRef.value?.focus({ preventScroll: true })

  downButtons.add(e.button)
  const button = mouseButtonOf(e.button)
  const modifiers = modifiersOf(e)

  // 先 move 再 down：worker 的 down 只传 button，Playwright 在当前鼠标位置按下
  sendInput({ kind: 'mouse', action: 'move', x: p.x, y: p.y, modifiers })
  sendInput({ kind: 'mouse', action: 'down', x: p.x, y: p.y, button, clickCount: 1, modifiers })
}

function onMouseUp(e: MouseEvent): void {
  releaseMouseButton(e.button, e.clientX, e.clientY, modifiersOf(e))
}

function onMouseMove(e: MouseEvent): void {
  // 发不出去时连 rAF 都不排：这个事件是 60Hz，让它空转等于让浏览器每帧白跑一次回调。
  // 提示由 mousedown 负责——移动鼠标不该触发任何弹窗，那会变成一路抖动。
  if (!inputEnabled.value) return
  movePending = { clientX: e.clientX, clientY: e.clientY }
  if (moveRaf !== 0) return
  moveRaf = window.requestAnimationFrame(flushMove)
}

function flushMove(): void {
  moveRaf = 0
  const pending = movePending
  movePending = null
  if (!pending) return
  const p = toViewportPoint(pending.clientX, pending.clientY)
  if (!p) return
  // 悬停也要发：下拉菜单、tooltip、hover 高亮全靠它，只在按下时发会让远端页面「卡住」
  sendInput({ kind: 'mouse', action: 'move', x: p.x, y: p.y })
}

function onWheel(e: WheelEvent): void {
  // 必须阻止默认：不拦的话整个页面跟着滚，而画面里的页面一动不动
  e.preventDefault()
  const p = toViewportPointOf(e)
  if (!p) return

  // deltaMode：0=像素 1=行 2=页。契约的 deltaX/deltaY 没有 deltaMode 字段，只能在前端归一成像素。
  // 不归的话 Firefox 一格约 3px、Chrome 约 100px，同一个手势在两边的滚动距离差三十倍。
  const scale = e.deltaMode === 1 ? LINE_HEIGHT_PX : e.deltaMode === 2 ? viewport.height : 1
  sendInput({
    kind: 'wheel',
    action: 'scroll',
    x: p.x,
    y: p.y,
    deltaX: Math.round(e.deltaX * scale),
    deltaY: Math.round(e.deltaY * scale),
  })
}

function onContextMenu(e: MouseEvent): void {
  // 右键要发给远端页面（网页自己的右键菜单），不是本页浏览器的菜单
  e.preventDefault()
}

function onKeyDown(e: KeyboardEvent): void {
  // 组字中的按键属于输入法：打「你好」会先产生 n/i/h/a/o 的 keydown，
  // 发出去的话远端会先被敲进一串拼音
  if (composing || e.isComposing) return
  // 229 是 Chrome 在「输入法正在处理这个键」时给的 keyCode。isComposing 在某些
  // 输入法（尤其日文假名直入）下要等到第二次按键才为 true，这一条是兜底
  if (e.keyCode === 229) return
  // 长按的重复事件不发：契约的 press 是「一次完整按键」，重复发 50 条就是按了 50 次
  if (e.repeat) return

  if (MODIFIER_KEYS.has(e.key)) {
    // 修饰键**不发 press**。worker 的 PageInput 会在每条动作前按下 modifiers、结束后反序松开。
    // 这里再发一条 press('Shift')，远端就是「按一下再松开」，紧接着点击又 down 一次——
    // 两次 down 一次 up，Shift 会卡在按下状态，而这条输入在日志上是「成功」的。
    if (e.key === 'Alt') e.preventDefault() // Alt 会激活浏览器菜单栏并抢走焦点，之后按键全丢
    return
  }

  // 一律拦掉默认行为：这些字符要发给远端，本地不该产生任何东西
  e.preventDefault()

  sendInput({ kind: 'key', action: 'press', key: normalizeKey(e.key), modifiers: modifiersOf(e) })
}

function onKeyUp(e: KeyboardEvent): void {
  // 不发帧：契约的 action 只有 press / type / insert，没有 key-up。
  // 一次按键在契约里是原子动作（PageInput 用 keyboard.press 一步做完 down+up）。
  // 这里只剩本地兜底：Alt 松开在 Windows 上会激活浏览器菜单栏。
  if (e.key === 'Alt') e.preventDefault()
}

function releaseMouseButton(
  button: number,
  clientX: number,
  clientY: number,
  modifiers: ('Alt' | 'Control' | 'Meta' | 'Shift')[] | undefined,
): void {
  // 不是从画面按下的键不补发：否则会在远端凭空多出一次 up
  if (!downButtons.has(button)) return

  // **先算坐标再删标记**。反过来的话，取不到坐标（canvas 已卸载 / 尺寸为 0）时标记已经删了、
  // up 却没发出去，远端会永远停在「按着鼠标」——之后每次移动都变成拖拽，而本地看不出来。
  // 取不到坐标时宁可保留标记，等下一次 up 或失焦兜底再发。
  const p = toViewportPoint(clientX, clientY)
  if (!p) return

  downButtons.delete(button)
  sendInput({
    kind: 'mouse',
    action: 'up',
    x: p.x,
    y: p.y,
    button: mouseButtonOf(button),
    clickCount: 1,
    modifiers,
  })
}

/** canvas 之外的松手：拖出画面再松开时 up 不会落到 canvas 上，不兜底的话远端会永远停在「按着」 */
function onWindowMouseUp(e: MouseEvent): void {
  releaseMouseButton(e.button, e.clientX, e.clientY, modifiersOf(e))
}

function onWindowBlur(): void {
  // 切窗口时用户不会给我们任何 up（Alt+Tab、点任务栏都会直接丢焦点），
  // 不补发的话远端卡在按住状态，之后每次移动都变成拖拽
  for (const button of [...downButtons]) {
    downButtons.delete(button)
    sendInput({
      kind: 'mouse',
      action: 'up',
      x: lastPoint.x,
      y: lastPoint.y,
      button: mouseButtonOf(button),
      clickCount: 1,
    })
  }
  if (moveRaf !== 0) {
    window.cancelAnimationFrame(moveRaf)
    moveRaf = 0
    movePending = null
  }
}

function onCompositionStart(): void {
  composing = true
}

function onCompositionEnd(e: CompositionEvent): void {
  composing = false
  const text = e.data
  if (textSinkRef.value) textSinkRef.value.value = ''
  if (!text) return
  // 中文这类打不出键码的文本走 kind=text + insert（worker 那边是 keyboard.insertText）。
  // 用 press 逐字母发的话，远端只会收到一串拼音，而不是「你」。
  sendInput({ kind: 'text', action: 'insert', text })
}

function onSinkInput(): void {
  // 组字期间不动它：清空会让输入法中断组字
  if (composing) return
  // 普通字符在 keydown 里已经 preventDefault 了，正常不会有内容；这里兜底清掉，
  // 否则个别浏览器仍会把它写进 value，越积越长，输入法候选框也跟着跑偏
  if (textSinkRef.value) textSinkRef.value.value = ''
}

onMounted(() => {
  const canvas = canvasRef.value
  if (canvas) {
    canvas.addEventListener('mousedown', onMouseDown)
    canvas.addEventListener('mouseup', onMouseUp)
    canvas.addEventListener('mousemove', onMouseMove)
    // wheel 必须显式 passive:false：Chrome 对部分元素上的 wheel 按 passive 处理，
    // 那样 preventDefault 会被忽略并在控制台报警，页面照样跟着滚
    canvas.addEventListener('wheel', onWheel, { passive: false })
    canvas.addEventListener('contextmenu', onContextMenu)
  }

  const sink = textSinkRef.value
  if (sink) {
    sink.addEventListener('keydown', onKeyDown)
    sink.addEventListener('keyup', onKeyUp)
    sink.addEventListener('compositionstart', onCompositionStart)
    sink.addEventListener('compositionend', onCompositionEnd)
    sink.addEventListener('input', onSinkInput)
  }

  window.addEventListener('mouseup', onWindowMouseUp)
  window.addEventListener('blur', onWindowBlur)
})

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
  } catch {
    // 拉不到就保持现状，不覆盖已经显示的错误
  }
}

onBeforeUnmount(() => {
  window.clearInterval(tickTimer)
  clearRetryTimer()

  // 输入监听全部摘掉：这个组件在 SessionsPage 里是 v-if 挂载的，
  // 不摘的话 window 上的 mouseup / blur 会把已销毁组件的闭包留在内存里，
  // 而它们还会往一个已经 close 的 socket 上发帧
  const canvas = canvasRef.value
  if (canvas) {
    canvas.removeEventListener('mousedown', onMouseDown)
    canvas.removeEventListener('mouseup', onMouseUp)
    canvas.removeEventListener('mousemove', onMouseMove)
    canvas.removeEventListener('wheel', onWheel)
    canvas.removeEventListener('contextmenu', onContextMenu)
  }

  const sink = textSinkRef.value
  if (sink) {
    sink.removeEventListener('keydown', onKeyDown)
    sink.removeEventListener('keyup', onKeyUp)
    sink.removeEventListener('compositionstart', onCompositionStart)
    sink.removeEventListener('compositionend', onCompositionEnd)
    sink.removeEventListener('input', onSinkInput)
  }

  window.removeEventListener('mouseup', onWindowMouseUp)
  window.removeEventListener('blur', onWindowBlur)

  if (moveRaf !== 0) window.cancelAnimationFrame(moveRaf)
  if (inputNoticeTimer !== null) window.clearTimeout(inputNoticeTimer)
  downButtons.clear()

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
  /* 拖拽时会顺带选中页面文字，选中高亮会盖在画面上，看着像画面出了问题 */
  user-select: none;
  -webkit-user-select: none;
  touch-action: none;
}

.stage-canvas.is-interactive {
  cursor: default;
}

/**
 * 键盘与输入法的接收器。
 *
 * 做成 1px 透明而不是 display:none / visibility:hidden：那两者拿不到焦点，
 * 中文输入法的候选框也没有定位锚点。pointer-events:none 保证它不挡住 canvas 的点击。
 */
.text-sink {
  position: absolute;
  left: 0;
  top: 0;
  width: 1px;
  height: 1px;
  padding: 0;
  border: 0;
  outline: none;
  opacity: 0;
  pointer-events: none;
}

.stage-focus-hint {
  position: absolute;
  left: 50%;
  bottom: 12px;
  transform: translateX(-50%);
  padding: 4px 12px;
  border-radius: 10px;
  background: rgba(0, 0, 0, 0.62);
  color: #fff;
  font-size: 12px;
  pointer-events: none;
  white-space: nowrap;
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
