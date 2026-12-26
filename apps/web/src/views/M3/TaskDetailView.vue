<template>
  <div class="m3-page task-detail-page">
    <div class="top-nav">
      <router-link :to="{ name: 'tasks' }" class="back-link">← 返回任务列表</router-link>
      <div class="top-actions">
        <el-button
          v-if="runId"
          size="small"
          type="primary"
          plain
          :loading="checkingReplay"
          @click="goReplay"
        >
          {{ checkingReplay ? '正在准备回放' : '查看回放' }}
        </el-button>
        <el-button size="small" :loading="refreshing" :disabled="loading" @click="manualRefresh">刷新</el-button>
      </div>
    </div>

    <!-- 首次加载 -->
    <div v-if="loading && !task" class="skeleton-panel">
      <el-skeleton :rows="6" animated />
    </div>

    <!-- 404 / 不存在 -->
    <div v-else-if="notFound" class="empty-panel">
      <div class="empty-title">任务不存在</div>
      <div class="empty-desc">{{ loadError || '该任务可能已被删除，或者你当前所在项目无权访问它。' }}</div>
      <el-button type="primary" plain @click="goList">返回任务列表</el-button>
    </div>

    <!-- 首次加载失败 -->
    <el-alert
      v-else-if="loadError && !task"
      type="error"
      :closable="false"
      show-icon
      :title="`任务详情加载失败：${loadError}`"
      class="detail-alert"
    >
      <template #default>
        <div class="alert-actions">
          <el-button size="small" @click="manualRefresh">重试</el-button>
          <el-button size="small" text type="primary" @click="goList">返回任务列表</el-button>
        </div>
      </template>
    </el-alert>

    <template v-else-if="task">
      <!-- 任务头部 -->
      <section class="detail-head">
        <div class="title-row">
          <h1 class="page-title">{{ task.title || '任务详情' }}</h1>
          <RunStatusTag v-if="run" :status="run.status" size="default" />
          <el-tag v-else size="small" type="info" effect="plain">尚无运行记录</el-tag>
        </div>
        <div class="meta-grid">
          <div class="meta-item">
            <span class="meta-label">Task ID</span>
            <span class="meta-value mono">{{ task.taskId }}</span>
          </div>
          <div class="meta-item">
            <span class="meta-label">Run ID</span>
            <span class="meta-value mono">{{ run ? run.runId : '尚未创建' }}</span>
          </div>
          <div class="meta-item">
            <span class="meta-label">创建时间</span>
            <span class="meta-value">{{ formatDateTime(task.createdAt) }}</span>
          </div>
          <div class="meta-item">
            <span class="meta-label">创建时 Profile 快照</span>
            <span class="meta-value">{{ profileSnapshotText }}</span>
          </div>
          <div class="meta-item meta-wide">
            <span class="meta-label">任务目标</span>
            <span class="meta-value">{{ task.goal }}</span>
          </div>
          <div class="meta-item meta-wide">
            <span class="meta-label">开始地址</span>
            <span class="meta-value mono">{{ task.startUrl }}</span>
          </div>
        </div>
      </section>

      <!-- 后台静默刷新失败 -->
      <el-alert
        v-if="loadError"
        type="warning"
        :closable="false"
        show-icon
        :title="`状态刷新失败，正在自动重试：${loadError}`"
        class="detail-alert"
      />

      <!-- 状态横幅 -->
      <el-alert
        v-if="needsProfile"
        type="warning"
        :closable="false"
        show-icon
        title="登录态 / Profile 配置不可用，本次运行无法继续"
        class="detail-alert"
      >
        <template #default>
          <div class="banner-body">
            <p class="banner-text">
              当前 run 不会自动恢复，也不会改用新的 Profile 继续执行。请到 Profile 页处理登录态（重新登录验证或选择可用的 Profile），然后「重选后重新发起 run」——会创建一个新任务。
            </p>
            <div class="banner-actions">
              <el-button size="small" type="primary" @click="goProfiles">去 Profile 页处理</el-button>
              <el-button size="small" :disabled="pending.stop" @click="onRerun">重选后重新发起 run</el-button>
            </div>
          </div>
        </template>
      </el-alert>
      <el-alert
        v-else-if="runStatus === 'WAITING_HUMAN'"
        type="info"
        :closable="false"
        show-icon
        title="你已接管浏览器，Agent 正在等待控制权归还"
        description="点击画面即可操作远程浏览器。输入完成后点击「归还控制」，Agent 会重新查看页面并继续任务。"
        class="detail-alert"
      />
      <el-alert
        v-else-if="runStatus === 'WAITING_CONFIRM'"
        type="warning"
        :closable="false"
        show-icon
        title="Agent 正在等待你确认关键操作"
        class="detail-alert"
      >
        <template #default>
          <div class="banner-body">
            <p class="banner-text">Agent 已暂停等待人工确认，自动画面刷新已暂停。请前往确认页批准或驳回本次操作。</p>
            <div class="banner-actions">
              <el-button size="small" type="primary" @click="goConfirm">去确认</el-button>
            </div>
          </div>
        </template>
      </el-alert>

      <!-- 操作错误（含 409 刷新提示） -->
      <el-alert
        v-if="actionError"
        type="error"
        show-icon
        :title="actionError"
        class="detail-alert"
        @close="actionError = ''"
      />

      <!-- 主体：左画面+控制，右时间线 -->
      <div class="detail-body">
        <section class="panel frame-panel">
          <div class="panel-head">
            <h2 class="panel-title">实时画面</h2>
            <span class="panel-sub">{{ frameSubtitle }}</span>
          </div>
          <!-- 仅人工阶段挂载带输入的 M2 画面。控制权只能通过下方的 M3 按钮转移。 -->
          <SessionStage
            v-if="runStatus === 'WAITING_HUMAN' && sessionId"
            :key="sessionId"
            :session-id="sessionId"
            :show-control="false"
            :show-tip="false"
            :inert="pending.return || pending.stop"
          />
          <FrameViewer
            v-else
            :frame-url="frameUrl"
            :viewport="viewport"
            :state="frameState"
            :notice="frameNotice"
            :overlay-text="frameOverlay.text"
            :overlay-tone="frameOverlay.tone"
            :protocol-warning="frameProtocolWarning"
            :fps="fps"
            :last-frame-id="lastFrameId"
            :show-refresh="canRefreshFrame"
            :busy="frameBusy"
            :hint="frameHint"
            @rendered="frameStream.markRendered()"
            @failed="frameStream.markFailed()"
            @refresh="onRefreshFrame"
          />
          <div class="control-wrap">
            <ControlBar
              v-if="run"
              :status="run.status"
              :pending="pending"
              :show-rerun="!needsProfile"
              @stop="onStop"
              @takeover="onTakeover"
              @return-control="onReturnControl"
              @go-confirm="goConfirm"
              @rerun="onRerun"
            />
            <div v-else class="control-empty">尚无运行记录，等待 run 创建后可使用控制按钮。</div>
          </div>
        </section>

        <section class="panel timeline-panel">
          <div class="panel-head">
            <h2 class="panel-title">步骤时间线</h2>
            <span class="panel-sub timeline-sub">
              <template v-if="runId">
                <span>每 1 秒增量拉取 · 已加载 {{ events.length }} 条</span>
                <span v-if="eventsPolling" class="poll-flag poll-flag--on">轮询中</span>
                <span v-else-if="runStatus && isTerminalStatus(runStatus)" class="poll-flag">已停止轮询</span>
              </template>
              <template v-else>等待运行开始…</template>
            </span>
          </div>
          <EventTimeline
            :events="events"
            :loading="eventsLoading && events.length === 0"
            :error="eventsErrorText"
            height="480px"
          />
        </section>
      </div>

      <!-- 结果与证据 -->
      <section class="panel result-wrap">
        <ResultPanel
          :task="task"
          :run="run"
          :artifacts="artifacts"
          :artifacts-loading="artifactsLoading"
          :artifacts-error="artifactsError"
          @retry-artifacts="loadArtifacts"
        />
      </section>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import type { RunArtifact, RunDetail, RunStatus, TaskDetail, TaskEvent } from '@contracts/types'
import { asApiError, isAbortError } from '@/api/m3/http'
import { getTask } from '@/api/m3/tasks'
import { getReplaySummary } from '@/api/m3/runs'
import { listRunArtifacts } from '@/api/m3/artifacts'
import { useRunEvents } from '@/composables/m3/useRunEvents'
import { useFrameStream } from '@/composables/m3/useFrameStream'
import { useRunActions } from '@/composables/m3/useRunActions'
import RunStatusTag from './components/RunStatusTag.vue'
import FrameViewer from './components/FrameViewer.vue'
import SessionStage from '@/views/M2/SessionStage.vue'
import ControlBar from './components/ControlBar.vue'
import EventTimeline from './components/EventTimeline.vue'
import ResultPanel from './components/ResultPanel.vue'
import { formatDateTime, isTerminalStatus } from './presentation'
import { actionErrorFeedback, apiErrorMessage } from './errorMessages'

const route = useRoute()
const router = useRouter()

const taskId = computed<string>(() => String(route.params.id ?? '').trim())

// 控制动作（takeover / return / stop 的 pending 状态，供按钮禁用与画面刷新按钮复用）
const actions = useRunActions()
const { pending } = actions
const actionError = ref('')

// ---------------------------------------------------------------------------
// 任务详情 + 轮询
// ---------------------------------------------------------------------------
const task = ref<TaskDetail | null>(null)
const loading = ref(true)
const refreshing = ref(false)
const loadError = ref('')
const notFound = ref(false)

let taskSeq = 0
let taskController: AbortController | null = null
let taskTimer: number | null = null
let unloading = false

const run = computed<RunDetail | null>(() => task.value?.currentRun ?? null)
const runId = computed<string | null>(() => run.value?.runId ?? null)
const runStatus = computed<RunStatus | null>(() => run.value?.status ?? null)
const sessionId = computed<string | null>(() => run.value?.sessionId ?? null)

const profileSnapshotText = computed<string>(() => {
  const t = task.value
  if (!t) return '—'
  if (t.profileId) {
    return t.profileVersion !== null && t.profileVersion !== undefined
      ? `${t.profileId} · v${t.profileVersion}（创建时快照）`
      : `${t.profileId}（创建时快照）`
  }
  return '未使用 Profile（匿名运行）'
})

const checkingReplay = ref(false)
let replayController: AbortController | null = null

watch([taskId, runId], () => replayController?.abort())

async function goReplay(): Promise<void> {
  const tid = taskId.value
  const rid = runId.value
  if (!tid || !rid || checkingReplay.value) return
  const abort = new AbortController()
  replayController = abort
  checkingReplay.value = true
  try {
    // run 进入终态后 M2 仍可能在写录像清单。仅等待这一短暂窗口，其余状态由 M4 展示。
    if (isTerminalStatus(runStatus.value)) {
      for (let attempt = 0; attempt < 9; attempt++) {
        const { replayStatus, recording } = await getReplaySummary(rid, abort.signal)
        if (replayStatus !== 'READY' || recording?.manifestUrl?.trim()) break
        if (attempt === 8) {
          ElMessage.info('录像清单尚未就绪，请稍后再试。任务截图可在本页查看。')
          return
        }
        await new Promise(resolve => window.setTimeout(resolve, 500))
        if (abort.signal.aborted) return
      }
    }
    if (!abort.signal.aborted && tid === taskId.value && rid === runId.value) {
      await router.push({ name: 'replay', params: { id: tid }, query: { runId: rid } })
    }
  } catch (err) {
    if (!abort.signal.aborted) ElMessage.warning(apiErrorMessage(err, '读取回放状态失败，请稍后重试'))
  } finally {
    checkingReplay.value = false
    replayController = null
  }
}

function clearTaskTimer(): void {
  if (taskTimer !== null) {
    window.clearTimeout(taskTimer)
    taskTimer = null
  }
}

async function fetchTask(silent: boolean): Promise<boolean> {
  if (!taskId.value) return false
  const mySeq = ++taskSeq
  taskController?.abort()
  const abort = new AbortController()
  taskController = abort
  if (silent) {
    refreshing.value = true
  } else if (!task.value) {
    loading.value = true
  }
  try {
    const res = await getTask(taskId.value, null, abort.signal)
    if (mySeq !== taskSeq) return false
    if (!res || !res.taskId) {
      notFound.value = true
      loadError.value = '服务端返回的任务数据为空'
      clearTaskTimer()
      return false
    }
    task.value = res
    notFound.value = false
    loadError.value = ''
    return true
  } catch (err) {
    if (isAbortError(err) || mySeq !== taskSeq) return false
    const apiErr = asApiError(err)
    if (apiErr?.status === 404) {
      notFound.value = true
      loadError.value = apiErrorMessage(err, '任务不存在或已被删除')
      clearTaskTimer()
      return false
    }
    loadError.value = apiErrorMessage(err, '任务详情加载失败，请稍后重试')
    return false
  } finally {
    if (mySeq === taskSeq) {
      loading.value = false
      refreshing.value = false
      scheduleTaskPoll()
    }
  }
}

function scheduleTaskPoll(): void {
  clearTaskTimer()
  if (unloading || notFound.value) return
  // run 已终态：停止任务详情轮询（事件轮询由 useRunEvents 按同一终态判定自行停止）
  if (task.value && isTerminalStatus(run.value?.status)) return
  taskTimer = window.setTimeout(() => {
    taskTimer = null
    if (unloading || notFound.value) return
    void fetchTask(true)
  }, 2000)
}

async function manualRefresh(): Promise<void> {
  if (loading.value || refreshing.value) return
  await fetchTask(true)
}

// ---------------------------------------------------------------------------
// 事件流：1s 增量轮询 + 去重由 useRunEvents 负责；hasMore 立即续拉也在内部
// ---------------------------------------------------------------------------
function handleNewEvents(batch: TaskEvent[]): void {
  let needRefresh = false
  let needArtifacts = false
  for (const ev of batch) {
    if (!ev || !ev.type) continue
    if (ev.type === 'artifact.screenshot' || ev.type === 'run.finished') needArtifacts = true
    if (
      ev.type === 'run.finished' ||
      ev.type === 'run.waiting_config' ||
      ev.type === 'confirm.request' ||
      ev.type === 'confirm.resolved' ||
      ev.type === 'human.takeover' ||
      ev.type === 'human.return'
    ) {
      needRefresh = true
    }
  }
  if (needArtifacts) scheduleArtifactsRefresh()
  if (needRefresh) void fetchTask(true)
}

const runEvents = useRunEvents(runId, {
  intervalMs: 1000,
  limit: 200,
  isTerminal: () => isTerminalStatus(run.value?.status),
  onNewEvents: handleNewEvents,
})
const { events, polling: eventsPolling, loading: eventsLoading, error: eventsError } = runEvents

// 配置异常会很快从 WAITING_CONFIG 收口为 STOPPED。刷新后也能恢复重选入口。
const needsProfile = computed(() =>
  runStatus.value === 'WAITING_CONFIG' ||
  run.value?.errorCode === 'LOGIN_REQUIRED' ||
  (runStatus.value === 'STOPPED' && events.value.some(e => e.type === 'run.waiting_config')),
)

const eventsErrorText = computed<string>(() =>
  eventsError.value ? apiErrorMessage(eventsError.value, '事件流拉取失败，正在自动重试') : '',
)

// ---------------------------------------------------------------------------
// 证据产物
// ---------------------------------------------------------------------------
const artifacts = ref<RunArtifact[]>([])
const artifactsLoading = ref(false)
const artifactsError = ref('')
let artifactsSeq = 0
let artifactsController: AbortController | null = null
let artifactsTimer: number | null = null

function clearArtifactsTimer(): void {
  if (artifactsTimer !== null) {
    window.clearTimeout(artifactsTimer)
    artifactsTimer = null
  }
}

function scheduleArtifactsRefresh(): void {
  if (artifactsTimer !== null) return
  artifactsTimer = window.setTimeout(() => {
    artifactsTimer = null
    if (!unloading) void loadArtifacts()
  }, 500)
}

async function loadArtifacts(): Promise<void> {
  const rid = runId.value
  if (!rid) {
    artifacts.value = []
    artifactsError.value = ''
    return
  }
  const mySeq = ++artifactsSeq
  artifactsController?.abort()
  const abort = new AbortController()
  artifactsController = abort
  artifactsLoading.value = true
  artifactsError.value = ''
  try {
    const collected: RunArtifact[] = []
    const seen = new Set<number>()
    let afterSeq = 0
    for (let page = 0; page < 30; page += 1) {
      const res = await listRunArtifacts(rid, { kind: 'SCREENSHOT', afterSeq, limit: 100 }, abort.signal)
      if (mySeq !== artifactsSeq) return
      const items = Array.isArray(res?.items) ? res.items : []
      for (const item of items) {
        if (item && !seen.has(item.seq)) {
          seen.add(item.seq)
          collected.push(item)
        }
      }
      if (!res?.hasMore || items.length === 0) break
      const lastSeq = items[items.length - 1]?.seq ?? afterSeq
      const nextSeq = typeof res.nextAfterSeq === 'number' && res.nextAfterSeq > afterSeq ? res.nextAfterSeq : lastSeq
      if (nextSeq <= afterSeq) break
      afterSeq = nextSeq
    }
    if (mySeq !== artifactsSeq) return
    artifacts.value = collected.sort((a, b) => a.seq - b.seq)
  } catch (err) {
    if (isAbortError(err) || mySeq !== artifactsSeq) return
    artifactsError.value = apiErrorMessage(err, '证据列表加载失败，请稍后重试')
  } finally {
    if (mySeq === artifactsSeq) artifactsLoading.value = false
  }
}

watch(
  runId,
  (nextId, prevId) => {
    if (nextId === prevId) return
    artifactsSeq += 1
    artifactsController?.abort()
    artifactsController = null
    clearArtifactsTimer()
    artifacts.value = []
    artifactsError.value = ''
    artifactsLoading.value = false
    if (nextId) void loadArtifacts()
  },
  { immediate: false },
)

// ---------------------------------------------------------------------------
// 实时帧流（WS ticket + 13 字节头 JPEG，全部封装在 useFrameStream）
// ---------------------------------------------------------------------------
const frameStream = useFrameStream(sessionId)
const {
  state: frameState,
  frameUrl,
  notice: frameNotice,
  protocolWarning: frameProtocolWarning,
  lastFrameId,
  fps,
  viewport,
} = frameStream

const frameBusy = computed<boolean>(() => pending.stop || pending.takeover || pending.return)

function isLiveFrameStatus(status: RunStatus | null): boolean {
  return status === 'RUNNING'
}

function syncFrameMode(): void {
  const sid = sessionId.value
  const status = run.value?.status ?? null
  if (sid && isLiveFrameStatus(status)) {
    // live() 幂等：已在持续订阅时为空操作
    if (frameState.value !== 'live' && frameState.value !== 'connecting' && frameState.value !== 'reconnecting') {
      frameStream.live()
    }
    return
  }
  // 非实时状态：断开自动订阅但保留最后一帧（由叠层给出原因文案）
  frameStream.pause()
}

watch([sessionId, runStatus], () => {
  syncFrameMode()
})

const canRefreshFrame = computed<boolean>(() => {
  if (!sessionId.value) return false
  const status = runStatus.value
  if (isLiveFrameStatus(status)) {
    return frameState.value === 'closed' || frameState.value === 'idle' || frameState.value === 'suspended'
  }
  return status === 'WAITING_CONFIRM' && frameState.value !== 'connecting' && frameState.value !== 'live'
})

function onRefreshFrame(): void {
  if (!sessionId.value) return
  const status = runStatus.value
  if (isLiveFrameStatus(status)) {
    frameStream.live()
    return
  }
  if (status === 'WAITING_CONFIRM' && frameState.value !== 'connecting' && frameState.value !== 'live') {
    // 单次取一帧：展示后自动断开，不恢复自动刷新
    frameStream.refreshOnce()
  }
}

const frameOverlay = computed<{ text: string; tone: 'info' | 'success' | 'warning' | 'danger' }>(() => {
  const status = runStatus.value
  switch (status) {
    case 'WAITING_CONFIRM':
      return { text: '等待人工确认，自动刷新已暂停；可点击「刷新画面」获取当前画面', tone: 'warning' }
    case 'WAITING_CONFIG':
      return { text: '登录态不可用，本次运行不会自动继续；请重选后重新发起 run', tone: 'warning' }
    case 'SUCCEEDED':
      return { text: '任务已完成，实时画面已停止，可在下方查看证据截图', tone: 'success' }
    case 'FAILED':
      return { text: '任务失败，实时画面已停止，可在下方查看失败原因与证据截图', tone: 'danger' }
    case 'STOPPED':
      return { text: '任务已停止，实时画面已停止', tone: 'info' }
    default:
      return { text: '', tone: 'info' }
  }
})

const frameSubtitle = computed<string>(() => {
  const status = runStatus.value
  if (!run.value) return '暂无运行'
  switch (status) {
    case 'CREATED':
      return '任务已创建，尚未开始执行'
    case 'QUEUED':
      return '排队中，等待分配浏览器会话'
    case 'RUNNING':
      return 'Agent 执行中·实时画面'
    case 'WAITING_HUMAN':
      return '人工接管中'
    case 'WAITING_CONFIG':
      return '登录态不可用，画面已暂停'
    case 'WAITING_CONFIRM':
      return '等待人工确认，自动刷新已暂停'
    case 'SUCCEEDED':
      return '任务已完成'
    case 'FAILED':
      return '任务失败'
    case 'STOPPED':
      return '任务已停止'
    default:
      return '实时画面'
  }
})

const frameHint = computed<string>(() => {
  const status = runStatus.value
  if (status === 'WAITING_CONFIRM') return '确认期间不自动刷新画面，可点击「刷新画面」手动取一帧；处理完成后请到确认页批准或驳回。'
  if (status === 'WAITING_CONFIG') return '本次运行不会自动恢复；请到 Profile 页处理后，重选后重新发起 run。'
  if (status && isTerminalStatus(status)) return '运行已结束，实时画面不再订阅；完整过程可查看下方证据截图或前往回放页。'
  if (sessionId.value) return '画面为浏览器实时帧，自动跟随 Agent 运行状态。'
  return '浏览器会话建立后会自动显示实时画面。'
})

// ---------------------------------------------------------------------------
// 控制动作实现
// ---------------------------------------------------------------------------
function handleActionError(err: unknown, fallback: string): void {
  const feedback = actionErrorFeedback(err, fallback, {
    notFoundFallback: '任务不存在或已被删除',
    refreshHint: '已为你刷新最新状态，请确认后重试。',
  })
  actionError.value = feedback.message
  if (feedback.refresh) void fetchTask(true)
}

async function onStop(): Promise<void> {
  const r = run.value
  if (!r || pending.stop || isTerminalStatus(r.status)) return
  try {
    await ElMessageBox.confirm(
      '停止后当前 run 会尽快结束（进行中的步骤以最终 run.finished 事件为准），此操作不可恢复。确认停止？',
      '确认停止任务',
      {
        confirmButtonText: '确认停止',
        cancelButtonText: '取消',
        type: 'warning',
      },
    )
  } catch {
    return
  }
  actionError.value = ''
  try {
    const res = await actions.stop(r.runId)
    if (res && res.status === 'STOPPED') {
      ElMessage.success('任务已停止')
    } else {
      ElMessage.success('已受理停止请求，等待当前步骤结束')
    }
  } catch (err) {
    handleActionError(err, '停止任务失败')
    return
  }
  await fetchTask(true)
}

async function onTakeover(): Promise<void> {
  const r = run.value
  if (!r || pending.takeover) return
  if (r.status !== 'RUNNING') {
    actionError.value = '仅运行中的任务可以接管；已为你刷新最新状态，请确认后重试。'
    await fetchTask(true)
    return
  }
  actionError.value = ''
  try {
    await actions.takeover(r.runId)
    ElMessage.success('已接管浏览器，点击画面即可操作')
  } catch (err) {
    handleActionError(err, '接管失败')
    return
  }
  await fetchTask(true)
}

async function onReturnControl(): Promise<void> {
  const r = run.value
  if (!r || pending.return) return
  if (r.status !== 'WAITING_HUMAN') {
    actionError.value = '当前不在人工接管状态，无法归还控制；已为你刷新最新状态，请确认后重试。'
    await fetchTask(true)
    return
  }
  actionError.value = ''
  try {
    const res = await actions.returnControl(r.runId)
    ElMessage.success('已归还控制权，Agent 将继续执行')
    if (res && isTerminalStatus(res.status)) ElMessage.info('本次运行已结束')
  } catch (err) {
    handleActionError(err, '归还控制失败')
    return
  }
  await fetchTask(true)
}

function goList(): void {
  void router.push({ name: 'tasks' })
}

function goProfiles(): void {
  void router.push({ name: 'profiles' })
}

function goConfirm(): void {
  const id = taskId.value
  if (!id) return
  void router.push({ name: 'approval', params: { id } })
}

function onRerun(): void {
  const t = task.value
  if (!t) return
  // 重新发起 = 新建 task + run：进入创建页并预填目标、开始地址与标题；Profile 需在创建页重新选择（不复用旧版本快照）
  const query: Record<string, string> = {
    goal: t.goal,
    startUrl: t.startUrl,
  }
  if (t.title) query.title = t.title.slice(0, 100)
  if (t.caseId) query.caseId = t.caseId
  void router.push({ name: 'task-create', query })
}

// ---------------------------------------------------------------------------
// 生命周期与路由参数变化
// ---------------------------------------------------------------------------
function resetForNewTask(): void {
  clearTaskTimer()
  clearArtifactsTimer()
  taskSeq += 1
  artifactsSeq += 1
  taskController?.abort()
  taskController = null
  artifactsController?.abort()
  artifactsController = null
  task.value = null
  loading.value = true
  refreshing.value = false
  loadError.value = ''
  notFound.value = false
  actionError.value = ''
  artifacts.value = []
  artifactsError.value = ''
  artifactsLoading.value = false
}

watch(taskId, (nextId, prevId) => {
  if (nextId === prevId) return
  resetForNewTask()
  if (nextId) {
    void fetchTask(false)
  } else {
    loading.value = false
    notFound.value = true
    loadError.value = '缺少任务 ID'
  }
})

onMounted(() => {
  unloading = false
  if (!taskId.value) {
    loading.value = false
    notFound.value = true
    loadError.value = '缺少任务 ID'
    return
  }
  void fetchTask(false)
})

onBeforeUnmount(() => {
  unloading = true
  replayController?.abort()
  clearTaskTimer()
  clearArtifactsTimer()
  taskSeq += 1
  artifactsSeq += 1
  taskController?.abort()
  taskController = null
  artifactsController?.abort()
  artifactsController = null
})
</script>

<style scoped>
.task-detail-page {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.top-nav {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.back-link {
  font-size: 13px;
  color: #606266;
  text-decoration: none;
}
.back-link:hover {
  color: #409eff;
}
.skeleton-panel {
  padding: 20px;
  background: #fff;
  border: 1px solid #ebeef5;
  border-radius: 10px;
}
.empty-panel {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  padding: 40px 20px;
  text-align: center;
  background: #fafafa;
  border: 1px dashed #dcdfe6;
  border-radius: 10px;
}
.empty-title {
  font-size: 15px;
  font-weight: 600;
  color: #303133;
}
.empty-desc {
  max-width: 460px;
  font-size: 13px;
  line-height: 1.7;
  color: #909399;
  margin-bottom: 6px;
}
.detail-alert {
  margin: 0;
}
.alert-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 6px;
}
.banner-body {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-top: 4px;
}
.banner-text {
  margin: 0;
  font-size: 13px;
  line-height: 1.7;
}
.banner-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.detail-head {
  padding: 16px 18px;
  background: #fff;
  border: 1px solid #ebeef5;
  border-radius: 10px;
}
.title-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}
.page-title {
  margin: 0;
  font-size: 19px;
  font-weight: 700;
  line-height: 1.4;
  color: #1f2d3d;
  word-break: break-word;
}
.meta-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 8px 18px;
}
.meta-item {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}
.meta-wide {
  grid-column: 1 / -1;
}
.meta-label {
  font-size: 12px;
  color: #909399;
}
.meta-value {
  font-size: 13px;
  line-height: 1.6;
  color: #303133;
  word-break: break-word;
  white-space: pre-wrap;
}
.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
.detail-body {
  display: grid;
  grid-template-columns: minmax(0, 1.15fr) minmax(0, 0.85fr);
  gap: 14px;
  align-items: start;
}
.panel {
  min-width: 0;
  padding: 14px 16px 16px;
  background: #fff;
  border: 1px solid #ebeef5;
  border-radius: 10px;
}
.panel-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}
.panel-title {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
  color: #303133;
}
.panel-sub {
  font-size: 12px;
  color: #909399;
}
.timeline-sub {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.poll-flag {
  display: inline-flex;
  align-items: center;
  padding: 1px 8px;
  font-size: 12px;
  line-height: 18px;
  color: #909399;
  background: #f4f4f5;
  border-radius: 9px;
}
.poll-flag--on {
  color: #67c23a;
  background: #f0f9eb;
}
.control-wrap {
  margin-top: 12px;
}
.control-empty {
  padding: 10px 12px;
  font-size: 12px;
  color: #909399;
  background: #fafafa;
  border-radius: 8px;
}
.result-wrap {
  padding: 4px 16px 16px;
}
@media (max-width: 1024px) {
  .detail-body {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
