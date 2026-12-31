// 自动生成，请勿手改。真源：packages/contracts/openapi/v0.1.json
// 重新生成：npm run gen:types

/** RFC 9457 ProblemDetail。全组统一错误体，所有 4xx/5xx 一律用 application/problem+json 返回本 schema，禁止 inline 字符串。 */
export interface ErrorBody {
  /** urn:minibrowser:error:<code>，必须与 code 严格一致，如 urn:minibrowser:error:session-version-conflict */
  type: string
  title: string
  status: number
  detail?: string
  instance?: string
  code: ErrorCode
}

/** 全组错误码，封闭枚举。规则见 packages/contracts/README.md「错误码规则」：只追加、不删除、不改名；kebab-case 且带域前缀；调用方按 code 分支，不要按 HTTP 状态猜。各模块在自己的前缀下追加。 */
export type ErrorCode = 'invalid-argument' | 'unauthenticated' | 'project-mismatch' | 'session-not-found' | 'session-state-conflict' | 'session-version-conflict' | 'observation-stale' | 'worker-capacity-exhausted' | 'worker-unavailable' | 'queue-full' | 'media-url-invalid' | 'media-not-found' | 'internal' | 'auth-email-taken' | 'auth-invalid-credentials' | 'auth-too-many-attempts' | 'profile-version-invalid' | 'profile-not-found' | 'profile-deleted' | 'run-not-found' | 'task-not-found' | 'artifact-not-found' | 'profile-version-conflict' | 'profile-login-required' | 'profile-not-verified' | 'recording-not-found' | 'profile-ref-invalid' | 'profile-storage-invalid' | 'storage-ref-expired' | 'storage-ref-consumed' | 'storage-ref-invalid' | 'workflow-not-found' | 'eval-run-not-finished' | 'eval-run-state-conflict'

export interface Viewport {
  /** 默认 1280 */
  width: number
  /** 默认 720 */
  height: number
}

export interface CreateSessionRequest {
  /** C5 Profile 引用，非明文，形如 prf_<profileId>@v<N>。**M2 不是把它透传给 worker，而是用它在同进程内向 C5 的 `POST /profiles/load` 换取一次性的 `storageRef`，交给 worker 的是 ref 本身**——worker 全程不收本字段，不要到 worker 侧找它。profileRef 不解析、不落日志、不进 URL/query；版本是否存在、是否仍是最新，全由 C5 判定，M2 不查 */
  profileRef?: string
  /** 调用方的业务标识，M2 **只存不用**：原样落 browser_session.correlation_id，不解析、不校验语义、不参与任何判断、不写日志。M3 建议传自己的 runId——RunDetail 里已有 sessionId 可以正查（run→session），但反查（session→run）目前没有别的路。不传完全正常。**M2 不保证唯一**：不建唯一索引、不查重，同一个值出现在多个会话上是调用方自己的事。 */
  correlationId?: string
  /** 会话用途。run=正常执行任务（默认）；verify=M6 验证登录态的唯一通道，C5 的 loadProfile 仅对 verify 放行 UNVERIFIED 状态，且只签一次 ref、不写 run/事件。**即使 profileRef 为空（匿名会话）也要能带 purpose=verify，M2 不得因 profileRef 为空而拒绝**。M2 原样透传给 C5，不自行改写或按 profileRef 是否为空重新推断；默认 "run" */
  purpose?: 'run' | 'verify'
  viewport?: Viewport
  /** 导航白名单（域名后缀匹配）。为空表示不限。由 M3 传入，M2 在执行 navigate 前强校验，越界即拒 —— 双保险 */
  allowedDomains?: string[]
  recording?: RecordingOptions
  /** 空闲回收阈值（秒）。**只统计控制方动作**：POST /act、WS input 帧、POST /control、POST /snapshots 会刷新 lastActiveAt 并重新计时；GET /sessions、GET /observation、GET /recording 属于观察，一律不续期——否则前端挂一个轮询，会话就永远回收不掉。到期时服务端直接转 STOPPING，此后不再计时；客户端再调任何 /sessions/{id} 接口一律 404 session-not-found，需重新 createSession。注意本阈值只衡量「有没有人在操作浏览器」，与「WS 断开 30s 后把控制权交还 AGENT」（仅在 holder=HUMAN 时触发，记 timeout_auto_release，见 ws/v0.1.md F-03）是两套独立计时器：后者只换控制方，会话还活着。；默认 600 */
  idleTimeoutSeconds?: number
}

/** 录像口径。本期只实现 KEYFRAMES（关键帧 + 事件时间轴），VIDEO 作为 Week4 增强预留。 */
export interface RecordingOptions {
  /** 默认 true */
  enabled?: boolean
  mode?: RecordingMode
  /** 关键帧采样帧率（不是推流帧率，推流固定 15fps）；越高回放越顺，存储越贵。下界为 2：1fps 无法满足「按步骤定位」的回放精度；默认 2 */
  fps?: number
}

/** KEYFRAMES = 帧对象 + 事件时间轴（本期）；VIDEO = 服务端合成视频（Week4） */
export type RecordingMode = 'KEYFRAMES' | 'VIDEO'

/** 回放产物状态。KEYFRAMES 模式下 M4 读 manifestKey 指向的 JSON 清单自行渲染时间轴。清单结构（2026-12-08 定稿）：{ version, startedAt, durationMs, frames: [{offsetMs, frameKey}] }。外层包对象而不是裸数组，是为了后续加字段不破坏既有解析。version 当前固定为 1，解析方遇到不认识的 version 应视为不可回放而不是尝试猜测。startedAt / durationMs 必须与本 schema 的同名字段同源（同一次写入算出、不得各自重算），保证清单脱离 API 也能独立解释 offsetMs 的零点与上界。frames 不含 eventSeq——M2 不感知 C3 的 run 与事件序号，加进来会造成错误的所有权。约束：offsetMs 非负、单条录像内严格递增、不超过 durationMs；frameKey 单条录像内唯一；frameCount 恒等于 frames.length（两者不一致以 frames 为准，属 M2 缺陷）；空清单合法（0 帧仍可为 READY）。**一期只产 KEYFRAMES，videoKey 恒为空，不提供视频文件**：回放取帧走 GET .../recording/frames 分页（afterOffsetMs / limit），预签名 URL 与 /media/{key} 都按整对象返回，**不使用 HTTP Range**；二期引入视频时再定义 Range 语义。 */
export interface Recording {
  mode: RecordingMode
  /** READY 才是可回放；RECORDING 期间 manifestKey 可能为空 */
  status: 'DISABLED' | 'RECORDING' | 'READY' | 'FAILED'
  /** 时间轴清单对象 key（JSON）；仅 READY 后有效 */
  manifestKey?: string
  /** 已落盘的帧对象数 */
  frameCount?: number
  /** 时间轴零点，事件 ts 与帧 ts 都以它为基准对齐 */
  startedAt?: number
  durationMs?: number
  readyAt?: number
  /** 仅 mode=VIDEO 时有值；本期恒为空 */
  videoKey?: string
  /** 时间轴清单的预签名 GET 地址，1 小时有效（m2.recording.presign-ttl）。仅 status=READY 时有值。清单内容拿到后应缓存，不要每次渲染都重取；地址过期后重新调 getRecording，不要重建会话 */
  manifestUrl?: string
  /** 仅 status=FAILED 时有值，一句可直接展示给用户的原因；其他状态为空。不提供 errorCode —— 录像失败的分类对前端没有可执行的动作差异 */
  errorMessage?: string
  /** 录像产物（清单 + 全部帧对象）的保留截止（毫秒时间戳）。status=READY 时必有值，其余状态为 null。**必须不早于同一 run 的 evidenceRetentionUntil**：M2 侧按 readyAt + 保留天数算，readyAt 恒晚于 run 的 finishedAt，方向上是安全的；但若运维把录像保留天数配得比证据短，就会出现「证据在、录像没了」。M4 判断可回放性只看本字段，不要在本地拿 evidenceRetentionUntil 推断录像还在 */
  retentionUntil: number | null
}

/** 只管浏览器本身；控制方在 control 里，不要在这里加 WAITING_HUMAN */
export type SessionStatus = 'CREATING' | 'READY' | 'STOPPING' | 'STOPPED' | 'FAILED'

export type ControlHolder = 'AGENT' | 'HUMAN'

export interface ControlState {
  holder: ControlHolder
  /** 每次转让 +1；act 与输入必须携带，M2 用它做 CAS */
  version: number
  changedAt?: number
}

export interface ControlRequest {
  holder: ControlHolder
  /** 调用方本地持有的版本；与服务端不一致返回 409，不排队、不自动重试 */
  expectedVersion: number
  reason?: 'user_takeover' | 'user_release' | 'agent_handover' | 'timeout_auto_release'
}

/** 仅用于 WS 上行文本帧，没有 POST /input 接口（HTTP 只做控制面，键鼠全走 WS）。结构与文档《详细设计》§5.4 一致：外层带 type/version，内层 event 描述具体动作。 */
export interface InputEvent {
  /** 固定为 input，用于与下行 frame/control/error 帧区分 */
  type: 'input'
  /** 必须是当前 control.version；服务端同时校验 holder==HUMAN，不符回 error(session-version-conflict) 并推一条 control 帧纠正前端，不排队 */
  version: number
  event: InputEventPayload
}

export interface SessionResponse {
  sessionId: string
  /** C1 归属，来自 X-Project-Id，不接受客户端 body 传入 */
  projectId: string
  /** 创建时传入的调用方标识，原样回显；没传就没有这个字段（不是 null）。M2 不解释它是什么 */
  correlationId?: string
  status: SessionStatus
  control: ControlState
  viewport?: Viewport
  /** 帧通道绝对地址，**不含 ticket**。一期 M2 不返回这个字段（它不在 required 里），取地址一律调 POST /sessions/{id}/ws-ticket：那个接口同时给地址和 5 分钟一次性 ticket。地址是地址、票是票，别指望一个 URL 里两样都有——拼在一起会诱导调用方把带票的地址写进日志 */
  wsUrl?: string
  recording?: Recording
  failReason?: FailReason
  /** UTC 毫秒 */
  createdAt: number
  readyAt?: number
  stoppedAt?: number
  lastFrameAt?: number
  /** 空闲回收的计时锚点，UTC 毫秒：最后一次 act / WS input / control 转让 / snapshot 的时间。只读接口不更新它。**不能用 lastFrameAt 代替**：开了录像或页面自己在轮播时帧一直在动，但那不代表有人在操作 */
  lastActiveAt?: number
  /** 该会话的空闲回收阈值，默认 600；与 CreateSessionRequest 同名字段同义，什么算活跃见那里的说明 */
  idleTimeoutSeconds?: number
}

export interface SessionListItem {
  sessionId: string
  projectId: string
  /** 创建时传入的调用方标识，原样回显；没传就没有这个字段。管理页用它把会话挂回业务任务 */
  correlationId?: string
  status: SessionStatus
  control: ControlState
  /** 最后一帧对应的 URL，仅用于列表展示，不作判据 */
  currentUrl?: string
  /** 距最后一次活动的秒数，管理页用来提示"将被回收" */
  idleSeconds?: number
  createdAt: number
  lastFrameAt?: number
}

export interface SessionList {
  items: SessionListItem[]
  page: number
  size: number
  /** 当前过滤条件下的总数，用于分页器 */
  total: number
}

export interface Observation {
  /** 本次观察 ID。act 必须回传；M2 每会话只保留最近一次（含元素表），旧 ID 直接 409 不执行。act 执行后该 ID 即失效，下一步必须重新观察 */
  observationId: string
  sessionId: string
  status: SessionStatus
  control: ControlState
  url: string
  title: string
  viewport?: Viewport
  screenshot?: Screenshot
  /** 可交互节点集合，顺序即 ref 下标。M2 不排序、不筛选、不做业务裁剪 */
  nodes: ObservationNode[]
  /** 截断前的节点总数；与 nodes.length 不等说明被体积保护截断 */
  nodeTotal?: number
  /** true 表示因体积保护被截断，不是业务筛选 */
  truncated?: boolean
  /** 当前帧可见的首个一级标题（h1 或 role=heading 且 aria-level=1），优先正文 main 区域。空串表示无可见一级标题，省略表示不可用、过长或旧版本未提供。独立于网页 title。 */
  mainHeading?: string
  /** 【2026-12-24 新增·M2，可选字段，向后兼容】页面**渲染出来的可见文本**（等价于 document.body.innerText 按行压缩后拼接）。null 表示这一刻读不到（导航中/页面冻结），空串表示读到了但页面确实没文字——两者语义不同，调用方据此决定重试还是放弃。为什么必须有它：nodes 只回答『能点什么』，不回答『页面上写着什么』；实测（2026-12-24）请求『抄一句页面正文』时 agent 八步内 prompt token 恒定、零新增信息、最终 LIMIT_STEPS，且换成最简单的英文静态页同样失败——与站点、语言、反爬无关，纯属观察缺字段。凡是读取/抽取/汇总/判断页面内容的场景都依赖本字段。 */
  visibleText?: string | null
  /** visibleText 是否因超过 10000 字符被硬截断。按字符硬切，不做段落挑选——服务端一旦筛内容就等于替模型判断哪段重要 */
  visibleTextTruncated?: boolean
  /** 截断**前**的完整字符数，用于判断还差多少没给 */
  visibleTextLength?: number
  dialog?: DialogInfo
  capturedAt: number
}

/** 截图失败时为 null（页面 hidden、渲染超时），不阻塞动作；调用方按无图继续 */
export type Screenshot = {
  /** 临时对象 key，24h 生命周期，不等于证据 */
  key: string
  /** 预签名 URL，5 分钟有效；过期用 /snapshots 或重新观察 */
  url: string
  expiresInSeconds?: number
  width: number
  height: number
  format?: 'jpeg'
  capturedAt: number
} | null

export interface ObservationNode {
  /** 本次观察元素表的下标，从 0 开始；跨观察即失效。M2 只是给刚交出去的那张表编号，不代表元素身份、不做重要度判断 */
  ref: number
  /** 无障碍角色，如 button / textbox / link */
  role: string
  /** 可访问名称（文本） */
  name: string
  /** 输入框当前值，无则为空 */
  value?: string
  htmlTag?: string
  bounds: Bounds
  enabled: boolean
  focused?: boolean
  inViewport?: boolean
}

export interface Bounds {
  x: number
  y: number
  width: number
  height: number
}

/** 页面阻塞态；无阻塞时为 null */
export type DialogInfo = {
  kind?: 'confirm' | 'alert' | 'prompt' | 'captcha' | 'auth'
  message?: string
} | null

export interface ActRequest {
  /** wait 是唯一不作用于元素的动作，用于等异步渲染；不带业务判断 */
  action: 'click' | 'type' | 'key' | 'scroll' | 'select' | 'hover' | 'navigate' | 'wait'
  /** 必须是最近一次 observation 的 ID；不是最新一帧一律 409 且不执行（前置校验，防旧 ref 指向别的元素） */
  observationId: string
  /** 指向该 observationId 元素表的下标；与 target 二选一，同时出现以 ref 为准 */
  ref?: number
  target?: Target
  /** action=type 时必填 */
  text?: string
  /** action=key 时必填，如 Enter / Tab / Escape */
  key?: string
  /** action=select 时必填 */
  optionValue?: string
  /** action=scroll 的横向位移 */
  deltaX?: number
  /** action=scroll 的纵向位移 */
  deltaY?: number
  /** action=wait 时必填，上限 10s；M2 不做隐式等待 */
  ms?: number
  /** action=navigate 时必填，M2 校验 allowedDomains，越界返 NAVIGATION_BLOCKED */
  url?: string
  /** 控制权版本号（取自最近一次 observation 的 control.version）。仅在持有者变更时递增，act 成功不递增 */
  expectedVersion: number
}

/** 三种定位方式任选其一，优先级 role+name > selector > 坐标 */
export interface Target {
  role?: string
  name?: string
  /** 同名元素中的第几个，从 0 开始 */
  nth?: number
  /** CSS selector，兜底用 */
  selector?: string
  /** 视口坐标，action=click 时可用 */
  x?: number
  y?: number
}

export interface ActResult {
  /** 业务是否成功；false 时看 error */
  ok: boolean
  action: string
  durationMs: number
  /** URL 或 DOM 与执行前是否变化，供 M3 决定要不要重新观察 */
  pageChanged?: boolean
  /** 执行瞬间目标消失（DOM 抖动）为 true：已尝试执行、未命中，需重新观察。与 409 的 observationId 前置校验是两回事，两者都要处理 */
  staleRef?: boolean
  url?: string
  control: ControlState
  error?: ActError
}

export type ActError = {
  code?: 'TARGET_NOT_FOUND' | 'TARGET_NOT_INTERACTABLE' | 'TIMEOUT' | 'NAVIGATION_BLOCKED' | 'EVALUATION_ERROR'
  message?: string
} | null

export interface SnapshotRequest {
  /** 用途标签，如 step-7 / failure */
  label?: string
  /** 对应 M3 的步骤号，仅用于命名，M2 不解释 */
  step?: number
}

export interface MediaUrl {
  /** 原样回显请求里的对象 key，省得调用方自己拼 */
  key: string
  /** 新的预签名 URL，可直接给 <img src>；形状与 SnapshotRef.url 完全一致 */
  url: string
  /** 本地址的过期时刻，Unix 秒。到期再调一次换签即可，不要缓存过夜 */
  expiresAt: number
}

export interface SnapshotRef {
  /** 永久对象 key，写进 C3 的 screenshotKey */
  key: string
  /** 预签名 URL，默认 300 秒有效。**过期后不能续期**：存证帧调 POST /media/{key}/re-sign 换一条新地址；临时截图重新观察即可，不必换签 */
  url: string
  capturedAt: number
  /** **增量字段（可空）**。对象字节数，M2 落盘时就有，直接透出。M3 的 RunArtifact.sizeBytes 是必填项，v0.1 早期这里没给，导致 M3 只能写死 0、产物列表永远显示「0 字节」。老调用方不认识本字段也不受影响 */
  sizeBytes?: number
  /** **增量字段（可空）**。从 JPEG 的 SOF 段读出，不解码像素。读不出时**整个字段不出现**，调用方按「未知」跳过，不要当 0 —— 0 会被前端当真渲染成 0 宽 */
  width?: number
  /** **增量字段（可空）**，语义同 width */
  height?: number
}

export interface WsTicket {
  ticket: string
  /** 帧通道绝对地址，不含 ticket；调用方自己拼 ?ticket=<ticket>。票一次性、默认 300s：连过一次或过期就作废，重连必须重新调本接口换票 */
  wsUrl: string
  /** 一次性，默认 300s */
  expiresInSeconds: number
}

export type FailReason = {
  code?: 'WORKER_LOST' | 'BROWSER_CRASH' | 'LAUNCH_TIMEOUT' | 'RESOURCE_EXHAUSTED' | 'INTERNAL'
  message?: string
} | null

/** 任务来源（3 值闭合）。MANUAL＝用户在页面上手点提交；WORKFLOW＝M5 工作流把模板渲染成最终值后调 POST /runs；EVAL＝C6 评测批次调 POST /runs。**由调用方传入，M3 不推断**：同一个用户 JWT 下分不出是手点还是别的模块调的，所以只能靠调用方如实声明；不传按 MANUAL（老客户端不受影响）。不只是展示字段：M4 回放页与统计要按它把评测任务、工作流任务、人工任务分开，M5-03 的「列表打 source 标记」也靠它 */
export type TaskSource = 'MANUAL' | 'WORKFLOW' | 'EVAL'

/**  【2026-12-08 定稿·M3】projectId 走 X-Project-Id 头（12-07 M1 已从本 schema 删除）；12-08 新增 startUrl(必填)/title/caseId/profileVersion/deadlineSeconds/budgetTokens，删除 maxBudget。**12-11 新增 source（可选，不传按 MANUAL）**：M5 工作流传 WORKFLOW、C6 评测批次传 EVAL，M3 不推断来源。本 schema 为共享 schema，C5/C6 等分支不得整份替换，需改请出字段请求单（G-02 ⑤）。 */
export interface RunTaskRequest {
  /** 自然语言任务目标 */
  goal: string
  /** 起始页，必须 http/https */
  startUrl: string
  /** 任务标题，不传则取 goal 前 40 字符 */
  title?: string
  /** 来源案例 ID，必须存在且 enabled=true；从案例库带入时传 */
  caseId?: string
  /** C5 Profile 资源 ID，不透明，M3 只透传不解析；约束与 C5 的 ProfileMeta.profileId 同一写法定稿 */
  profileId?: string
  /** C5 Profile 版本快照（整数 revision，不用时间戳）；与 profileId 成对出现，只给一个返 400 invalid-argument，指定的版本不存在返 400 profile-version-invalid（客户端动作不同：后者要重新选 Profile），不自动补最新 */
  profileVersion?: number
  /** 步骤上限，超限即失败；默认 30 */
  maxSteps?: number
  /** run 总时长上限，超时即失败。注意与 C2 会话的 idleTimeoutSeconds(600) 是两个概念：前者是 run 寿命，后者是 session 空闲回收；默认 600 */
  deadlineSeconds?: number
  /** 预算上限，按 token 计不按钱；取代已删除的 maxBudget；默认 200000 */
  budgetTokens?: number
  source?: TaskSource
}

/** run 状态（9 值闭合）。WAITING_HUMAN＝锁在人手上（页面人工接管）；WAITING_CONFIG＝锁已释放、等用户重选 Profile 配置（版本冲突/未验证/登录失效），二者必须分开；WAITING_CONFIRM＝ask_human 已先将控制锁交 HUMAN（agent_handover）并镜像新版本，循环 park 等确认或人工接管；approve/reject 时再交回 AGENT 并继续，人工接管则本地转 WAITING_HUMAN、之后由 return 交还。**2026-12-13 定稿：WAITING_CONFIG 不可自恢复，判为准终态**——进入后没有任何接口能让原 run 带着新 Profile 继续跑（RunDetail 无 profile 字段、无 PATCH /runs、RunTaskRequest 无 taskId），只能由 M3 在锁释放后置 STOPPED；用户重选后**新建 task + run**。前端文案只能是「重选后重新发起 run」，不许写「改了配置继续跑」。上一次用的登录态由 TaskDetail 的创建时快照（profileId/profileVersion）呈现，不回读 Profile 当前版本 */
export type RunStatus = 'CREATED' | 'QUEUED' | 'RUNNING' | 'WAITING_HUMAN' | 'WAITING_CONFIG' | 'WAITING_CONFIRM' | 'SUCCEEDED' | 'FAILED' | 'STOPPED'

/** C3 事件类型（11 值闭合）。一期不做 SSE，M4 用 GET /runs/{runId}/events 轮询拉增量 */
export type RunEventType = 'run.created' | 'run.step.start' | 'agent.action' | 'agent.observe' | 'human.takeover' | 'human.return' | 'confirm.request' | 'confirm.resolved' | 'artifact.screenshot' | 'run.waiting_config' | 'run.finished'

/** run 终态失败码（13 值闭合），只出现在 run.finished 的 errorCode。SESSION_EXPIRED＝会话被 M2 空闲回收（600s 无控制方动作，用户可直接重试），与 SESSION_LOST（会话状态冲突/异常）分开：前者是「等太久」，后者是「出问题」，文案与重试策略不同。LOGIN_REQUIRED 对齐 C5：stepIndex=0 的登录态失效计入评测 invalidTasks，不进成功率分母。**PROFILE_DELETED（2026-12-13 新增，第 13 值）＝创建会话时 Profile 已是墓碑**（POST /sessions 返回 410、code=profile-deleted），与 LOGIN_REQUIRED 必须分开：登录态失效能靠重登恢复、按 invalidTasks 归因；Profile 被删后重登一百次也不会回来，只能回 /profiles 重选并新建 task + run。二者文案与重试策略不同，禁止互相替代 */
export type RunFailReason = 'LIMIT_STEPS' | 'LIMIT_TIME' | 'LIMIT_BUDGET' | 'MODEL_ERROR' | 'MODEL_OUTPUT_INVALID' | 'MODEL_THROTTLED' | 'SESSION_LOST' | 'SESSION_EXPIRED' | 'REJECTED_TWICE' | 'USER_STOP' | 'LOGIN_REQUIRED' | 'PROFILE_DELETED' | 'INTERNAL'

/** 单步失败码（5 值闭合），只出现在 agent.observe 的 errorCode。OBSERVATION_STALE＝act 前 observationId 过期（409，动作未执行，可重取观察重试）；SESSION_STATE_CONFLICT＝session 已停/销毁中（409，转终态）；STALE_REF＝动作已执行但元素消失未命中；ACTION_FAILED＝其他执行失败；OBSERVE_FAILED＝观察/截图失败但可继续。**STALE_REF 不并入 OBSERVATION_STALE**：「执行了没打中」与「没执行」的重试策略完全不同 */
export type StepErrorCode = 'OBSERVATION_STALE' | 'SESSION_STATE_CONFLICT' | 'STALE_REF' | 'ACTION_FAILED' | 'OBSERVE_FAILED'

/** Agent 动作类型（9 类）。仅 agent.action 事件的 action 字段使用 */
export type ActionType = 'click' | 'type' | 'select' | 'scroll' | 'navigate' | 'wait' | 'extract' | 'ask_human' | 'finish'

/** C3 事件流单条（GET /runs/{runId}/events 的 items 元素）。铁律：只追加不修改、同 run 内 seq 严格递增、ts 用服务器 UTC 毫秒。errorCode/errorMessage/screenshotKey 只在顶层出现一次，payload 里不留副本 */
export interface TaskEvent {
  /** 所属 run。逐事件冗余，防 M4 拼接多 run 时串数据 */
  runId: string
  /** run 内单调递增，从 1 起。M4 的 failureSeq 指向它，用于「跳到失败那一步」 */
  seq: number
  /** 服务器 UTC 毫秒。**点击定位必须用 agent.action 的 ts**（先写后执行，等于下发时刻）；agent.observe 是完成后才写，天然晚一个 durationMs（200–2000ms），拿它定位会直接把 M4 的 1s 预算花光 */
  ts: number
  type: RunEventType
  actor: 'AGENT' | 'HUMAN' | 'SYSTEM'
  /** 步序号，从 1 起；run 级事件（run.created / run.finished / run.waiting_config）为 null。字段名就叫 step，不带 Id 后缀——它是序号不是实体主键 */
  step: number | null
  /** 仅 agent.action 非空 */
  action: ActionType | null
  /** 事件记录时 run 的状态快照（nullable）：运行期事件可带 RUNNING，confirm.request 带 WAITING_CONFIRM，run.waiting_config 带 WAITING_CONFIG，run.finished 带终态；run.created 等系统事件可为 null。不要推断为仅 run.finished 非空 */
  status: RunStatus | null
  /** 值域按 type 分派：agent.observe→StepErrorCode(5) 那一套；run.finished→RunFailReason(13) 那一套；run.waiting_config→C5 的 profile 三码。同一事件只能取它自己那一套里的码；三套值域互不相交，但 enum 只能校验「值在并集内」，校验不了「这个值配这个 type」——跨套用错靠 switch(type) 分流 + code review 拦，不要指望类型系统。同理禁止做全局字符串匹配：两套命名风格不同（LOGIN_REQUIRED 大写 vs profile-login-required kebab），语义也不同（前者终态、后者可恢复），不可互相替代 */
  errorCode: 'LIMIT_STEPS' | 'LIMIT_TIME' | 'LIMIT_BUDGET' | 'MODEL_ERROR' | 'MODEL_OUTPUT_INVALID' | 'MODEL_THROTTLED' | 'SESSION_LOST' | 'SESSION_EXPIRED' | 'REJECTED_TWICE' | 'USER_STOP' | 'LOGIN_REQUIRED' | 'PROFILE_DELETED' | 'INTERNAL' | 'OBSERVATION_STALE' | 'SESSION_STATE_CONFLICT' | 'STALE_REF' | 'ACTION_FAILED' | 'OBSERVE_FAILED' | 'profile-version-conflict' | 'profile-not-verified' | 'profile-login-required' | null
  /** 已脱敏的人话说明；与 errorCode 同现同缺 */
  errorMessage: string | null
  /** C4 MinIO 对象 key（证据帧，来自 M2 createSnapshot） */
  screenshotKey: string | null
  /** 按 type 区分结构：agent.action 带 args/latencyMs/usage{inputTokens,cachedTokens,outputTokens}；agent.observe 带 ok/tempScreenshotKey/pageChanged；run.finished 带 result/steps/durationMs/tokensUsed/failureSeq。无内容时显式写 null，不省略字段（与其余可选字段同一套三态规则：要么进 required，要么 nullable，不留第三种）。**不得在此重复 errorCode/errorMessage/screenshotKey** */
  payload: Record<string, unknown> | null
}

/** POST /runs 的 202 响应体。**提交即返回、不等执行**；进入 QUEUED 后由 M3 自己的队列调度 */
export interface RunTaskResponse {
  taskId: string
  /** 后续所有 run 相关操作都用它 */
  runId: string
  status: RunStatus
  createdAt?: number
}

/** 一次人工输入的具体内容。坐标一律用视口 CSS 像素（0–1280 / 0–720），不是 canvas 像素，缩放由前端换算。 */
export interface InputEventPayload {
  /** text 用于直接插入文本（中文等无法用键码表达） */
  kind: 'mouse' | 'key' | 'wheel' | 'text'
  /** mouse 用 move/down/up/click/double；key 用 press/type；text 用 insert；wheel 用 scroll */
  action?: 'move' | 'down' | 'up' | 'click' | 'double' | 'press' | 'type' | 'insert' | 'scroll'
  x?: number
  y?: number
  /** 默认 "left" */
  button?: 'left' | 'right' | 'middle'
  /** double 等于 clickCount=2，但显式给 clickCount 可以表达三击；默认 1 */
  clickCount?: number
  /** 如 Enter / Tab / Backspace */
  key?: string
  /** action=type 或 insert 时的内容 */
  text?: string
  modifiers?: ('Alt' | 'Control' | 'Meta' | 'Shift')[]
  deltaX?: number
  deltaY?: number
}

export interface RunDetail {
  runId: string
  taskId: string
  status: RunStatus
  /** 终态后永久保留，M4 回放页据它取 C4 录像；QUEUED 阶段尚未建会话时为 null */
  sessionId?: string | null
  sessionStatus?: SessionStatus
  /** 控制锁 CAS 版本，接管/确认/归还都拿它比对，不符 409 */
  controlVersion: number
  /** 当前待确认的 confirm.request 事件序号，非待确认或无法匹配时为空 */
  pendingConfirmSeq?: number | null
  /** 结果是否在保存时被截断 */
  resultTruncated?: boolean
  stepsUsed?: number
  maxSteps?: number
  budgetTokens?: number
  /** = inputTokens + outputTokens；cachedTokens 是 input 的子集，不重复加 */
  tokensUsed?: number
  inputTokens?: number
  cachedTokens?: number
  outputTokens?: number
  durationMs?: number | null
  /** Agent 产出的结构化结果 */
  result?: Record<string, unknown> | null
  /** 终态失败码，值域 RunFailReason（12 值）；成功为 null */
  errorCode?: string | null
  errorMessage?: string | null
  /** 失败发生在哪个事件 seq，M4 免解事件流即可定位；成功为 null */
  failureSeq?: number | null
  /** 只放永久证据帧（createSnapshot 产出），不放 24h 过期的临时帧 */
  evidenceScreenshots?: ({ step: number; objectKey: string })[]
  /** 真正拿到 session 并起跑的时刻；QUEUED 期间为 null */
  startedAt?: number | null
  /** createdAt + deadlineSeconds。与 M2 的 idleTimeoutSeconds 是两个概念 */
  deadlineAt?: number | null
  /** 终态时刻（=M4 口径里的 completedAt，同一个值，不再另立字段）；非终态为 null */
  finishedAt?: number | null
  /** 本 run 证据保留截止（毫秒时间戳）。终态时写入 = max(finishedAt + EVIDENCE_RETENTION_DAYS(默认 30 天), 该 run 全部产物 retentionUntil 的最大值)；非终态为 null。终态写入后不再变（后续产物补录也不回改，避免保留窗口漂移）。M4 回放/下载按此判断证据是否还在，不做本地推算 */
  evidenceRetentionUntil?: number | null
  createdAt: number
}

export interface TaskEventPage {
  /** 外层也带一份，M4 校验整批归属 */
  runId: string
  items: TaskEvent[]
  /** 本页最后一项的 seq；空列表时等于请求的 afterSeq */
  nextAfterSeq: number
  hasMore: boolean
}

export interface StopRunRequest {
  /** 谁停的，用于事件 actor 判定与统计区分；默认 "user" */
  reason?: 'user' | 'system' | 'deadline'
}

export interface RunStatusResponse {
  runId: string
  status: RunStatus
  controlVersion?: number
  /** true 表示状态已受理但当前步还没跑完，最终态以 run.finished 事件为准 */
  asyncPending?: boolean
}

export interface TakeoverResponse {
  runId: string
  status: RunStatus
  /** 接管后的控制权版本，前端 WS 上行帧必须带它：RUNNING 路径为 M2 transferControl 返回的新版本；WAITING_CONFIRM 路径沿用 ask_human 已镜像的版本（不递增） */
  controlVersion: number
  sessionId: string
  /** M2 的帧订阅 WS 相对路径 /ws/sessions/{id}/frames，握手用 C2 的 ws-ticket（一次一票） */
  frameWsUrl: string
}

export interface ConfirmRequest {
  decision: 'approve' | 'reject'
  /** decision=reject 时必填，回灌下一轮 prompt */
  note?: string
  /** 沿用 C2 的 session 控制权版本号（WAITING_CONFIRM 时由 ask_human 的 M2 transferControl(agent_handover) 下发并镜像到 run；确认门人工接管不递增版本），不是 run 自身的版本；本字段只用于防误点，不匹配返 409 session-version-conflict */
  controlVersion: number
  /** 用户核对的 confirm.request 事件序号，过期返回 409。迁移期间兼容旧客户端 */
  expectedConfirmSeq?: number
}

export interface ConfirmResponse {
  runId: string
  status: RunStatus
  /** 本次 run 累计驳回次数；超过 maxRejects 直接 FAILED */
  rejectCount?: number
}

export interface CaseParam {
  key: string
  label: string
  type: 'text' | 'number' | 'select'
  defaultValue?: string
  /** 默认 false */
  required?: boolean
  /** type=select 时非空 */
  options?: string[]
}

export interface CaseItem {
  caseId: string
  code: string
  title: string
  description?: string
  startUrl: string
  /** {{key}} 占位由前端替换 */
  goalTemplate: string
  params?: CaseParam[]
}

export interface CaseList {
  items: CaseItem[]
}

export interface TaskSummary {
  taskId: string
  title: string
  currentRunId?: string | null
  status: RunStatus
  stepsUsed?: number
  maxSteps?: number
  tokensUsed?: number
  durationMs?: number | null
  /** 列表页一行摘要，长结果只给前 120 字 */
  resultSummary?: string | null
  createdAt: number
  source?: TaskSource
}

export interface TaskList {
  items: TaskSummary[]
  total: number
  page: number
  size: number
}

export interface TaskHistoryItem {
  runId: string
  status: RunStatus
  errorCode?: string | null
  createdAt: number
}

export interface TaskDetail {
  taskId: string
  title: string
  goal: string
  startUrl: string
  caseId?: string | null
  /** 创建时从 RunTaskRequest 快照下来的 Profile ID，此后不随 Profile 变化；未带 Profile（匿名）的任务为 null。与 profileVersion 成对，要么都有要么都无；pattern 与 C5 的 ProfileMeta.profileId 一致 */
  profileId?: string | null
  /** 创建时的 Profile 版本快照，创建后固定；同一 taskId 重跑不改本字段（重跑换版本另行记录在 run 上）。M4 回放只用这一对值定位当时用的登录态，不回读当前版本 */
  profileVersion?: number | null
  createdAt: number
  /** 最近一次 run 的完整详情；没有 run 时为 null。M3 直接复用 RunDetail，不另立 RunSummary 造成两套字段 */
  currentRun?: RunDetail | null
  /** 只带 runId/status/errorCode/createdAt 四个字段，最多 20 条。**一期恒为单元素**（2026-12-13 补注）：POST /runs 一次同时创建 task 与 run，RunTaskRequest 里没有 taskId，不存在「给已有 task 追加 run」的入口，所以一条 task 永远只有一个 run。数组形态保留是为二期引入按 taskId 重跑时零结构变更，届时才可能多于一条 */
  history?: TaskHistoryItem[]
  source?: TaskSource
}

export interface RunArtifact {
  /** 与事件 screenshotKey 同源同值（createSnapshot 返回的 key）；永不等于 manifest.frameKey——那是 C4 回放帧，语义不同 */
  artifactKey: string
  /** 一期只有 SCREENSHOT；VIDEO 恒空、Week4 预留。KEYFRAME 永不进本枚举 */
  kind: 'SCREENSHOT' | 'VIDEO'
  /** 步序号 */
  step?: number | null
  /** 对应事件 seq，作分页游标 */
  seq: number
  ts: number
  /** 下载建议文件名，step-{step}-{seq}.jpg */
  fileName: string
  /** 一期恒 image/jpeg；显式给，M4 不做扩展名推断 */
  mimeType: string
  sizeBytes: number
  width?: number
  height?: number
  /** M3 相对路径 /api/runs/{runId}/artifacts/content?seq=N，永久有效。不给预签名直链（会过期且泄露存储拓扑） */
  contentPath: string
  /** 该产物对象（MinIO）的保留截止（毫秒时间戳）。与 RunDetail.evidenceRetentionUntil 同源：run 终态时后者取本 run 所有产物此值的最大值。产物早于 run 证据窗口被回收即视为不一致，M4 按 run 级字段展示、按本字段校验单帧 */
  retentionUntil?: number | null
}

export interface RunArtifactPage {
  runId: string
  items: RunArtifact[]
  /** 与事件流同名同语义；空列表时等于请求的 afterSeq */
  nextAfterSeq: number
  hasMore: boolean
}

export interface RegisterRequest {
  /** 登录邮箱，统一小写存储 */
  email: string
  /** 仅允许 ASCII 可见字符（0x21–0x7E，不含空格），8–72 位。每字符占 1 字节，故字符数 = 字节数，与 BCrypt 的 72 字节上限一致。含空格、中文等非 ASCII 字符或长度越界返回 400 invalid-argument */
  password: string
  /** 显示昵称，可选 */
  displayName?: string
}

export interface LoginRequest {
  /** 登录邮箱；比对时服务端统一转小写再比对，避免大小写不同导致查不到人（注册侧为统一小写存储） */
  email: string
  /** 此处不做长度校验，由服务端比对哈希；校验失败一律 401 auth-invalid-credentials，不区分邮箱是否存在 */
  password: string
}

export interface LoginResponse {
  /** JWT，HS256 签名，只含 sub/iat/exp */
  token: string
  tokenType: 'Bearer'
  /** 有效期（秒），当前 7200，可配置；一期无 refresh token */
  expiresIn: number
  user: UserSummary
}

export interface UserSummary {
  /** 用户主键；只在 token 的 sub 里出现，不进 URL */
  id: number
  email: string
  displayName: string | null
}

export interface ProjectSummary {
  /** 项目 ID，UUID v4。不可枚举 —— 自增整数会让 /projects/1 能猜别人项目 */
  id: string
  name: string
  /** 仅用于界面展示。服务端不基于 role 做任何鉴权判断 —— 一期所有成员权限完全相同（方案 §9：细粒度权限与完整审计日志留迭代） */
  role: 'OWNER' | 'MEMBER'
}

/** 列表统一包装。与 SessionList 风格一致，后续加分页字段不破坏调用方。 */
export interface ProjectList {
  /** 当前用户是成员的项目；跨用户不可见 */
  items: ProjectSummary[]
}

export interface CreateProjectRequest {
  /** 项目名称，去首尾空格后不能为空 */
  name: string
}

/** Profile 冲突（409）。allOf ErrorBody，额外带回版本上下文，供调用方决定「重新拉最新版本再建会话」。code 只能取三个值（已在本 schema 内用 enum 收窄）：profile-version-conflict（profileRef 的版本已不是最新）/ profile-login-required（profile 需要人工重新登录）/ profile-not-verified（登录态未通过校验）。M2 返此错误时未创建可执行会话、不占用并发额度，响应体不含 sessionId，调用方不需要调 stopSession。**本 schema 的唯一所有者是 C2 真源**；C5 契约里的同名列必须与本定义逐键一致，不得各自演化。**透传规则**：M2 把 C5 的 409 原样映射过来时，只允许改 status，type / title / detail / code / profileId / currentVersion / profileStatus 一律保留，不重新生成 type、不重写 detail。 */
export type ProfileConflictError = ErrorBody & { code?: 'profile-version-conflict' | 'profile-not-verified' | 'profile-login-required'; profileId: string; requestedVersion?: number; currentVersion: number; profileStatus: 'UNVERIFIED' | 'VALID' | 'EXPIRED' | 'LOGGED_OUT' }

/** M2 调 C5 `POST /profiles/load` 的请求体。**本 schema 的唯一所有者是 C2 真源**：C5 overlay 不得再定义同名列（同名会整份覆盖，不是字段合并，反向漂移会被静默吞掉），只能引用。profileRef 不透明，任何一方都不解析内容、不落库、不打日志。 */
export interface LoadProfileRequest {
  /** 不透明引用，形如 prf_<profileId>@v<N>，约束与 CreateSessionRequest.profileRef 一致。C5 内部解析版本并校验是否仍为最新 */
  profileRef: string
  /** 目标会话：加载完成后该会话的浏览器携带此登录态。C5 只把它当幂等键，不校验该 session 是否已落库——M2 在收到 409 前尚未落会话，ID 是内存预生成、失败即弃 */
  sessionId: string
  /** 加载用途，与 CreateSessionRequest.purpose 同一枚举、同一语义。run=正常执行任务，C5 只对 status=VALID 签发 ref；verify=M6 验证登录态的唯一通道，C5 对 UNVERIFIED 放行一次、ref 只用于加载页面、不进 run 记录。不传按 run 处理。**M2 原样透传，不自行改写、也不因 profileRef 为空而省略**。C5 的幂等键是 (sessionId, profileRef, purpose) 三元组，漏传 purpose 会让 verify 与 run 复用同一个 ref；默认 "run" */
  purpose?: 'run' | 'verify'
}

export interface RecordingFrame {
  /** 相对 Recording.startedAt 的毫秒偏移，与 manifest 的 frames[].offsetMs 同值 */
  offsetMs: number
  /** 对象 key，形如 recf-<sessionId>-<offsetMs 九位>.jpg。帧为 image/jpeg，一期只产 JPEG，不提供 png/webp */
  frameKey: string
  /** 预签名 GET 地址，1 小时有效，可直接用于 <img src> */
  url: string
}

export interface RecordingFramesPage {
  items: RecordingFrame[]
  /** 下一页游标，等于本页最后一条的 offsetMs 原值（不 +1）；hasMore=false 时省略 */
  nextAfterOffsetMs?: number
  hasMore: boolean
}

/** 项目归属只从 X-Project-Id 取，body 不接受 projectId（C1）；createdBy 从 JWT sub 取，body 不接受（D7）。 */
export interface CreateProfileRequest {
  /** 展示名，例如 淘宝-主账号 */
  name: string
  /** 目标站点域名，仅展示/统计 */
  site?: string
}

/** 不返回 projectId：项目归属由 X-Project-Id 唯一决定，避免双来源。 */
export interface ProfileMeta {
  profileId: string
  /** 不透明引用，格式固定 prf_<profileId>@v<version>；M2 只透传、不解析；M3 可解析 @v；C5 解析并校验 */
  profileRef: string
  name: string
  site?: string
  status: 'UNVERIFIED' | 'VALID' | 'EXPIRED' | 'LOGGED_OUT'
  /** 从 1 开始，每次成功写入 +1 */
  currentVersion: number
  keyVersion?: number
  lastVerifiedAt?: number
  lastUsedAt?: number
  createdAt?: number
  updatedAt?: number
  /** 版本元数据保留截止；max(被取代/删除后 30d, evidenceRetentionUntil) */
  retentionUntil?: number
}

export interface ProfileList {
  /** ProfileMeta 数组（必须是 array，不是 type:object 伪数组） */
  items: ProfileMeta[]
  total?: number
}

export interface UpdateStorageRefRequest {
  /** AES-GCM 密文（base64）；明文永不出服务边界 */
  storageStateCipher: string
  /** 密钥版本，支持轮换 */
  keyVersion: number
  /** CAS：必须等于 currentVersion，否则 409 */
  expectedVersion: number
  /** 密文字节（base64 解码后）的 SHA-256 hex；写入校验、兑换回显、worker 解密前校验 */
  sha256: string
}

export interface SessionStorageState {
  /** AES-GCM 密文（base64）；明文永不出服务边界。与 UpdateStorageRefRequest.storageStateCipher 同义，可原样转发给 C5 */
  storageStateCipher: string
  /** 加密用的密钥版本，支持轮换；与 UpdateStorageRefRequest.keyVersion 同名 */
  keyVersion: number
  /** 密文字节（base64 解码后）的 SHA-256 hex；与 UpdateStorageRefRequest.sha256 同名 */
  sha256: string
}

export interface StorageRefResponse {
  profileId: string
  profileVersion: number
  /** 一次性短期凭据；只给 worker，不得进 URL/query/日志/事件/前端 */
  storageRef: string
  /** UTC 毫秒，TTL 600s */
  expiresAt: number
  /** run 正常仅 VALID；purpose=verify 可为 UNVERIFIED */
  status: 'VALID' | 'UNVERIFIED'
}

export interface RedeemStorageRefRequest {
  /** 只放 body；不得放 URL/query */
  storageRef: string
}

export interface RedeemStorageRefResponse {
  profileId: string
  profileVersion: number
  /** 密文原样返回，不解密 */
  storageStateCipher: string
  keyVersion: number
  sha256: string
  redeemedAt: number
}

export interface VerifyProfileResult {
  profileId: string
  profileVersion: number
  /** 原始探测结论 */
  result: 'LOGGED_IN' | 'LOGIN_REQUIRED' | 'UNKNOWN'
  profileStatus: 'UNVERIFIED' | 'VALID' | 'EXPIRED' | 'LOGGED_OUT'
  checkedAt: number
  latencyMs?: number
}

export interface ProfileObservationRequest {
  /** 观测的版本；仅等于 currentVersion 时改 status */
  profileVersion: number
  result: 'LOGGED_IN' | 'LOGIN_REQUIRED' | 'UNKNOWN'
  runId: string
  /** 0=Agent 尚未动作即撞登录墙；>0=运行中登出 */
  stepIndex: number
  observedAt: number
}

export interface ProfileObservationAck {
  /** true=全部字段已落库且需要时 status 已改；false=接受但未改状态（旧版本/UNKNOWN/幂等重放） */
  stored: boolean
  profileStatus: 'UNVERIFIED' | 'VALID' | 'EXPIRED' | 'LOGGED_OUT'
}

/** 工作流模板的单个参数定义。模板里的 {name} 占位符在运行时用该参数的值替换。一期不做强 schema 校验，type 仅作展示。 */
export interface WorkflowInputParam {
  /** 参数名，即 goalTemplate/startUrlTemplate 里的 {占位符} key */
  name: string
  /** 参数类型；一期渲染一律按字符串替换；默认 "string" */
  type?: 'string' | 'number' | 'boolean'
  /** 默认值（字符串表示），运行时未显式填该参数时使用 */
  default?: string | null
  /** 是否必填；运行时缺失必填参数返 400 invalid-argument；默认 false */
  required?: boolean
}

/** 创建/更新工作流模板的请求体（PUT 整量替换）。projectId 走 X-Project-Id 头，body 不接受。 */
export interface WorkflowUpsertRequest {
  /** 模板名，列表页显示 */
  name: string
  /** 模板用途说明 */
  description?: string
  /** 任务说明模板，含 {参数名} 占位符；渲染后需落在 RunTaskRequest.goal 的 2000 上限内 */
  goalTemplate: string
  /** 起始页模板，含 {参数名} 占位符；渲染后需为 http/https URL */
  startUrlTemplate: string
  /** 参数定义列表 */
  inputParams?: WorkflowInputParam[]
  /** C5 Profile 引用，M5 只透传不解析；约束与 ProfileMeta.profileId 一致 */
  profileId?: string
  /** 与 profileId 成对的版本快照；成对出现，只给一个返 400 invalid-argument */
  profileVersion?: number
  /** 输出格式说明 */
  outputFormat?: string
  /** 默认步骤上限，运行时可按参数覆盖；默认 30 */
  maxSteps?: number
  /** 默认时长上限（秒）；默认 600 */
  deadlineSeconds?: number
  /** 默认 token 预算；默认 200000 */
  budgetTokens?: number
}

/** 工作流模板详情。M5 只存 profileId/profileVersion 引用并透传，不解析 profile 内容。 */
export interface Workflow {
  id: string
  name: string
  description?: string | null
  goalTemplate: string
  startUrlTemplate: string
  inputParams?: WorkflowInputParam[] | null
  profileId?: string | null
  profileVersion?: number | null
  outputFormat?: string | null
  maxSteps: number
  deadlineSeconds: number
  budgetTokens: number
  /** UTC 毫秒 */
  createdAt: number
  updatedAt?: number | null
}

export interface WorkflowSummary {
  id: string
  name: string
  description?: string | null
  createdAt: number
  updatedAt?: number | null
}

export interface WorkflowList {
  items: WorkflowSummary[]
  page: number
  size: number
  /** 当前过滤条件下的总数，用于分页器 */
  total: number
}

/** 运行工作流的入参。渲染在 M5 服务端完成，前端只传参数值。 */
export interface RunWorkflowRequest {
  /** 参数值 map，key 对应模板 inputParams 里的 name，value 为字符串；缺失必填参数返 400 invalid-argument */
  params?: Record<string, unknown>
}

export interface RunWorkflowResponse {
  /** M5 运行记录主键（workflow_run.id），用于追溯 M5 自己的留痕 */
  workflowRunId: number
  /** M3 返回的 taskId */
  taskId: string
  /** M3 返回的 runId，跳 M3 详情用它 */
  runId: string
}

/** 一次工作流运行的历史留痕。不复制 run 状态，状态真源在 M3（用 runId 跳详情）。 */
export interface WorkflowRun {
  /** 运行记录自增主键 */
  id: number
  workflowId: string
  taskId: string
  runId: string
  /** 渲染后的最终 goal 留痕；模板日后改了，历史仍是当时跑的字面值 */
  renderedGoal: string
  /** 渲染后的最终 startUrl 留痕 */
  renderedStartUrl: string
  /** 本次实际填的参数值快照，value 为字符串 */
  paramsSnapshot?: Record<string, unknown> | null
  /** 运行发起时间，UTC 毫秒 */
  createdAt: number
}

export interface WorkflowRunList {
  items: WorkflowRun[]
  page: number
  size: number
  total: number
}

/** M4 回放页状态。READY=Recording 可播放；RECORDING=关键帧仍生成；NO_SESSION=Run 尚无 sessionId；DISABLED=录像未启用；FAILED=Recording 生成失败；EXPIRED=Recording 已过 retentionUntil */
export type ReplayStatus = 'READY' | 'RECORDING' | 'NO_SESSION' | 'DISABLED' | 'FAILED' | 'EXPIRED'

export interface ReplaySummary {
  run: RunDetail
  replayStatus: ReplayStatus
  recording?: Recording
}

export interface EvalRunRequest {
  tasksetVersion: string
  subsetId: string
  modelVersion: string
  promptVersion: string
  /** C5 Profile 资源 ID；与 profileVersion 成对出现。C6 从批次配置取这一对，原样透传给 M3 RunTaskRequest，不解析、不建会话；匿名评测时两者都省略该字段；禁止显式 null */
  profileId?: string
  /** C5 Profile 版本快照，取 ProfileMeta.currentVersion；与 profileId 成对。只给一个返 400 invalid-argument，版本不存在返 400 profile-version-invalid，不自动补最新；无值时省略该字段，禁止显式 null */
  profileVersion?: number
  /** C6 固定 EVAL；C6 调用 M3 POST /runs 时透传为 RunTaskRequest.source=EVAL。只允许 EVAL，不允许 MANUAL/WORKFLOW；默认 "EVAL" */
  source?: 'EVAL'
  /** dev=开发评测；formal=正式报告 */
  mode: 'dev' | 'formal'
  maxSteps?: number
  /** CNY，C6 批次预算上限；与 M3 RunTaskRequest.budgetTokens（单 run token 预算）是两件事，不互传、不换算 */
  maxBudget?: number
  /** 显式任务列表；空/不传表示整个 subset。必须是 array<string>，不是 object 伪数组 */
  taskIds?: string[]
}

export interface EvalRun {
  /** C6 评测批次 runId；不是 M3 的 runId（M3 runId 见 EvalTaskResult.m3RunId），两个不互用 */
  runId: string
  tasksetVersion: string
  subsetId: string
  modelVersion: string
  promptVersion: string
  /** C5 Profile 资源 ID；评测配置快照，匿名评测省略该字段；禁止显式 null */
  profileId?: string
  /** C5 Profile 版本快照；与 profileId 成对，匿名评测省略该字段；禁止显式 null */
  profileVersion?: number
  /** 固定 EVAL；与 M3 RunTaskRequest.source 对应 */
  source?: 'EVAL'
  mode: 'dev' | 'formal'
  /** 批次执行态：QUEUED=创建后未开始；RUNNING=至少一个任务开始且未全部终态；SUCCEEDED=全部任务已到终态（单任务失败不改批次完成状态，报告用 successRate/failureDistribution 体现）；FAILED=批次执行级失败；CANCELLED=用户取消 */
  status: 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED'
  maxSteps?: number
  maxBudget?: number
  taskIds?: string[]
  /** 计划任务总数，含未执行与已取消 */
  totalTasks: number
  /** 已产生判定结果（SUCCESS/FAILED/ERROR）的任务数，不含 QUEUED/RUNNING/CANCELLED；取消批次可能小于 totalTasks */
  finishedTasks: number
  createdBy?: string
  createdAt: number
  startedAt?: number
  finishedAt?: number
}

export interface EvalRunList {
  items: EvalRun[]
  total?: number
}

export interface EvalTaskResult {
  /** M3 run id（POST /api/runs 返回，uuid）。回放路径：GET /api/runs/{m3RunId} 拿 RunDetail.sessionId，再由 M4 按 sessionId 取录像；M3 只提供 GET /api/runs/{m3RunId}，不提供报告接口。不是 C6 的 eval run id；C6 报告是 /eval/runs/{runId}/report，两个 runId 不拼。M3 提交成功后必填（即使后续 CANCELLED 也保留）；未提交的 QUEUED、提交失败 ERROR 时可省略；禁止显式 null。Week1 未接 M3 时用 Mock 值 */
  m3RunId?: string
  /** 任务集内的任务标识，如 miniwob.click-button */
  taskId: string
  taskVersion?: string
  /** 执行态；与 outcome 判定态分开 */
  status: 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'ERROR' | 'CANCELLED'
  attempt: number
  /** 判定态；仅 SUCCESS/FAILED/ERROR 时必填；QUEUED/RUNNING/CANCELLED 时省略该字段；禁止显式 null */
  outcome?: 'SUCCESS' | 'FAILED' | 'ERROR'
  /** C6 9 类失败；仅 SUCCESS/FAILED/ERROR 时必填；SUCCESS 固定 NONE；QUEUED/RUNNING/CANCELLED 时省略该字段；禁止显式 null。只有 M3 ProfileObservation.stepIndex=0 的登录墙归 LOGIN_REQUIRED，运行中登出归 MODEL_ACTION_ERROR，避免把中途失败算成无效任务。LOGIN_REQUIRED 依赖 M3 在 stepIndex=0 真实上报 ProfileObservation；Week1 Mock 时不要把它当真实指标 */
  failureCategory?: 'NONE' | 'MODEL_ACTION_ERROR' | 'SELECTOR_NOT_FOUND' | 'TIMEOUT' | 'BUDGET_EXCEEDED' | 'ENV_ERROR' | 'JUDGE_UNCERTAIN' | 'CONTROL_CONFLICT' | 'LOGIN_REQUIRED'
  judgeSource?: 'OFFICIAL' | 'WEBJUDGE' | 'HUMAN'
  steps?: number
  latencyMs?: number
  tokenIn?: number
  tokenOut?: number
  cachedTokens?: number
  /** CNY，按 (tokenIn-cached)*2 + cached*0.04 + tokenOut*8 每百万 */
  cost?: number
  /** 轨迹文件 key；C6 汇总 M3 事件流（GET /runs/{m3RunId}/events 的 agent.action.payload：args/latencyMs/usage）后自行写入对象存储，M3 不产出轨迹文件；C6 读取该 key 做评测回放；Week1 可为空 */
  trajectoryKey?: string
  /** M3 执行循环的 artifacts key（GET /runs/{m3RunId}/artifacts 返回的 artifactKey，与事件 screenshotKey 同源同值）；C6 不建 M2 会话、不调 createSnapshot。取图走该 key 对应的 artifacts/M4 接口 */
  screenshotKey?: string
  startedAt?: number
  finishedAt?: number
}

export interface EvalTaskResultList {
  items: EvalTaskResult[]
  total?: number
}

export interface EvalReport {
  runId: string
  /** 报告只在批次终态返回，不会出现 QUEUED/RUNNING；未终态请求报告返回 409 eval-run-not-finished */
  status: 'SUCCEEDED' | 'FAILED' | 'CANCELLED'
  /** 计划任务总数，含未执行与已取消；批次终态后固定不变 */
  totalTasks: number
  /** 已产生判定结果（SUCCESS/FAILED/ERROR）的任务数，不含 QUEUED/RUNNING/CANCELLED；作为 effectiveTasks 的基数 */
  finishedTasks: number
  /** finishedTasks 中 failureCategory=LOGIN_REQUIRED 的数量；C6 只把 M3 ProfileObservation.stepIndex=0 的登录墙记为该类，运行中登出归 MODEL_ACTION_ERROR，不计入本数 */
  invalidTasks: number
  /** 无效任务判定规则，固定为 failureCategory=LOGIN_REQUIRED；对齐 C5/设计 §7 口径，客户端展示用，不参与计算 */
  invalidTaskRule: string
  /** finishedTasks - invalidTasks；只统计有判定结果的有效任务 */
  effectiveTasks: number
  /** SUCCESS 数 / effectiveTasks；分母为 0 时返回 0 */
  successRate: number
  /** sum(EvalTaskResult.cost)，CNY */
  totalCost: number
  /** totalCost / effectiveTasks；分母为 0 时返回 0 */
  costPerTask: number
  /** 按 failureCategory 分组，含 NONE（成功）；只统计已产生判定结果的任务（SUCCESS/FAILED/ERROR），不含 QUEUED/RUNNING/CANCELLED */
  failureDistribution: EvalFailureCount[]
  p50LatencyMs?: number
  p95LatencyMs?: number
  generatedAt: number
}

export interface EvalFailureCount {
  /** 与 EvalTaskResult.failureCategory 同一套 9 类；报告只统计完成的任务 */
  failureCategory: 'NONE' | 'MODEL_ACTION_ERROR' | 'SELECTOR_NOT_FOUND' | 'TIMEOUT' | 'BUDGET_EXCEEDED' | 'ENV_ERROR' | 'JUDGE_UNCERTAIN' | 'CONTROL_CONFLICT' | 'LOGIN_REQUIRED'
  count: number
}
