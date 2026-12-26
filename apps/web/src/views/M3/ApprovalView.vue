<template>
  <div class="m3-page approval-page">
    <div class="top-nav">
      <router-link :to="detailLink" class="back-link">← 返回任务详情</router-link>
      <el-button size="small" :loading="refreshing" :disabled="loading" @click="manualRefresh">刷新</el-button>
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
      class="approval-alert"
    >
      <template #default>
        <div class="alert-actions">
          <el-button size="small" @click="manualRefresh">重试</el-button>
          <el-button size="small" text type="primary" @click="goList">返回任务列表</el-button>
        </div>
      </template>
    </el-alert>

    <template v-else-if="task">
      <!-- 头部 -->
      <section class="approval-head">
        <div class="title-row">
          <h1 class="page-title">人工确认</h1>
          <RunStatusTag v-if="run" :status="run.status" size="default" />
          <el-tag v-else size="small" type="info" effect="plain">尚无运行记录</el-tag>
        </div>
        <div class="head-sub">
          <span class="head-title">{{ task.title || '任务详情' }}</span>
          <span class="head-meta">Task {{ task.taskId }}</span>
          <template v-if="run">
            <span class="head-meta">Run {{ run.runId }}</span>
            <span class="head-meta">控制版本 v{{ run.controlVersion }}</span>
          </template>
        </div>
      </section>

      <!-- 后台静默刷新失败 -->
      <el-alert
        v-if="loadError"
        type="warning"
        :closable="false"
        show-icon
        :title="`状态刷新失败，正在自动重试：${loadError}`"
        class="approval-alert"
      />

      <!-- 操作错误（含 409 / 404 刷新提示） -->
      <el-alert
        v-if="actionError"
        type="error"
        show-icon
        :title="actionError"
        class="approval-alert"
        @close="actionError = ''"
      />

      <!-- 尚无 run -->
      <div v-if="!run" class="empty-panel state-panel">
        <div class="empty-title">该任务尚未开始运行</div>
        <div class="empty-desc">当前没有需要确认的操作。运行开始后若 Agent 请求人工确认，本页会自动显示确认请求。</div>
        <div class="state-actions">
          <el-button type="primary" plain @click="goDetail">返回任务详情</el-button>
          <el-button @click="manualRefresh">刷新</el-button>
        </div>
      </div>

      <!-- WAITING_CONFIG：准终态，不可自恢复；文案只能是「重选后重新发起 run」 -->
      <div v-else-if="runStatus === 'WAITING_CONFIG'" class="state-card state-card--warning">
        <div class="state-title">登录态 / Profile 配置不可用，本次运行无法继续</div>
        <p class="state-text">
          当前 run 不会自动恢复，也不会改用新的 Profile 继续执行。请到 Profile 页处理登录态（重新登录验证或选择可用的 Profile），然后「重选后重新发起 run」——会创建一个新任务。
        </p>
        <div class="state-actions">
          <el-button type="primary" @click="goProfiles">去 Profile 页处理</el-button>
          <el-button @click="onRerun">重选后重新发起 run</el-button>
          <el-button text type="primary" @click="goDetail">返回任务详情</el-button>
        </div>
      </div>

      <!-- 终态 -->
      <div v-else-if="runStatus && isTerminalStatus(runStatus)" class="empty-panel state-panel">
        <div class="empty-title">{{ terminalTitle }}</div>
        <div class="empty-desc">{{ terminalDesc }}</div>
        <el-button type="primary" plain @click="goDetail">返回任务详情查看结果与证据</el-button>
      </div>

      <!-- 人工接管中 -->
      <div v-else-if="runStatus === 'WAITING_HUMAN'" class="empty-panel state-panel">
        <div class="empty-title">你已接管浏览器，当前没有等待确认的操作</div>
        <div class="empty-desc">
          Agent 正在等待你归还控制权，本次确认不再等待批准或驳回。请到任务详情页查看实时画面手动处理，完成后点击「归还控制」。
        </div>
        <el-button type="primary" plain @click="goDetail">去任务详情</el-button>
      </div>

      <!-- 有等待处理的确认请求 -->
      <section v-else-if="awaiting" class="confirm-grid">
        <div class="panel confirm-main">
          <div class="panel-head">
            <h2 class="panel-title">Agent 请求确认</h2>
            <span class="panel-sub">
              步骤 {{ lastConfirm?.step ?? '—' }} · {{ formatDateTime(lastConfirm?.ts) }} · 事件 seq {{ lastConfirm?.seq ?? '—' }}
            </span>
          </div>

          <!-- 300s 倒计时：仅展示，不触发任何自动动作 -->
          <div class="countdown-row" :class="{ 'countdown-row--overdue': countdown.overdue }">
            <div class="countdown-main">
              <span class="countdown-label">{{ countdown.overdue ? '已超过建议确认时间' : '建议确认倒计时' }}</span>
              <span class="countdown-value">{{ countdown.overdue ? '已超时' : formatMsCountdown(countdown.remainingMs) }}</span>
            </div>
            <span class="countdown-note">
              300 秒仅为建议处理时长，仅作展示：不会自动批准或驳回，也不会自动取消本次运行；超时后你仍可继续处理。
            </span>
          </div>
          <div class="countdown-track" aria-hidden="true">
            <div class="countdown-fill" :style="{ width: `${countdown.percent}%` }"></div>
          </div>

          <div class="question-block">
            <div class="block-label">Agent 的问题</div>
            <div class="question-text">{{ confirmQuestion }}</div>
          </div>

          <div v-if="confirmOptions.length > 0" class="options-block">
            <div class="block-label">Agent 原本的选项（仅供参考，请直接在右侧选择批准、驳回或我来操作）</div>
            <ul class="option-list">
              <li v-for="(opt, idx) in confirmOptions" :key="idx" class="option-item">{{ opt }}</li>
            </ul>
          </div>

          <el-alert
            v-if="confirmBlockingDialog"
            type="info"
            :closable="false"
            show-icon
            title="该确认涉及阻塞式弹窗：批准后 Agent 会继续处理页面上的弹窗。"
            class="approval-alert"
          />

          <div class="shot-block">
            <div class="block-label">确认时的页面截图</div>
            <EvidenceScreenshot
              v-if="confirmShot"
              :run-id="activeRunId"
              :seq="confirmShot.seq"
              :content-path="confirmShot.contentPath"
              :label="confirmShot.label"
              :file-name="confirmShot.fileName"
              :size-bytes="confirmShot.sizeBytes"
              :width="confirmShot.width"
              :height="confirmShot.height"
              :ts="confirmShot.ts"
            />
            <div v-else-if="shotKey && shotLoading" class="shot-empty">正在定位确认截图…</div>
            <div v-else class="shot-empty">
              {{ shotKey ? '截图信息暂时无法获取，请稍后刷新或到任务详情页查看全部证据截图。' : '本次确认事件未附带证据截图（screenshotKey 为空）。' }}
            </div>
            <div v-if="shotKey" class="shot-key">
              <span class="shot-key-label">screenshotKey</span>
              <span class="mono">{{ shotKey }}</span>
            </div>
          </div>
        </div>

        <aside class="panel confirm-side">
          <div class="panel-head">
            <h2 class="panel-title">你的决定</h2>
            <span class="panel-sub">请确认后选择一种处理方式</span>
          </div>

          <div class="decision-section">
            <div class="decision-title">批准并继续</div>
            <p class="decision-desc">
              同意 Agent 执行这一步操作，它会继续后续步骤；若之后再次遇到关键操作，仍会重新请求你确认。
            </p>
            <el-button type="primary" class="decision-btn" :loading="pending.confirm" :disabled="busy" @click="onApprove">
              批准并继续
            </el-button>
          </div>

          <div class="decision-divider"></div>

          <div class="decision-section">
            <div class="decision-title">驳回并说明理由</div>
            <p class="decision-desc">
              拒绝执行这一步。理由必填，会反馈给 Agent 作为下一步的参考；累计驳回次数超过上限时本次运行会直接结束。
            </p>
            <el-input
              v-model="rejectNote"
              type="textarea"
              :rows="4"
              maxlength="500"
              show-word-limit
              resize="none"
              placeholder="必填：说明为什么不能执行该操作（例如「不要提交订单，先核对收货地址」）"
              :disabled="busy"
              @input="rejectError = ''"
            />
            <div v-if="rejectError" class="field-error">{{ rejectError }}</div>
            <el-button type="danger" plain class="decision-btn" :loading="pending.confirm" :disabled="busy" @click="onReject">
              驳回并说明理由
            </el-button>
          </div>

          <div class="decision-divider"></div>

          <div class="decision-section">
            <div class="decision-title">我来操作</div>
            <p class="decision-desc">
              接管浏览器后 Agent 会暂停操作，本次确认不再等待批准或驳回。你可以到任务详情页查看实时画面并手动处理，完成后归还控制权。
            </p>
            <el-button
              class="decision-btn"
              data-testid="approval-takeover-awaiting"
              :loading="pending.takeover"
              :disabled="busy"
              @click="onTakeover"
            >
              我来操作
            </el-button>
          </div>

          <div class="side-foot">所有决定都会记录到本次 run 的事件时间线中。</div>
        </aside>
      </section>

      <!-- WAITING_CONFIRM 但事件流尚未给出可处理的确认请求 -->
      <div v-else class="empty-panel state-panel">
        <template v-if="runStatus === 'WAITING_CONFIRM'">
          <template v-if="lastResolved">
            <div class="empty-title">本次确认已提交，正在同步最新状态…</div>
            <div class="empty-desc">
              你（或协作者）已选择「{{ resolvedDecisionText }}」<template v-if="resolvedNote">，理由：{{ resolvedNote }}</template>。正在等待运行状态更新，本页会自动刷新；也可以直接前往任务详情查看后续步骤。
            </div>
          </template>
          <template v-else-if="eventsErrorText">
            <div class="empty-title">确认请求暂时无法获取</div>
            <div class="empty-desc">{{ eventsErrorText }}。事件流会自动重试，你也可以稍后点击「刷新」。</div>
          </template>
          <template v-else-if="!eventsDeliveredOnce">
            <div class="empty-title">正在获取待确认操作…</div>
            <div class="empty-desc">正在读取本次 run 的事件，定位最后一条确认请求（confirm.request）。</div>
          </template>
          <template v-else>
            <div class="empty-title">事件流中暂未找到确认请求</div>
            <div class="empty-desc">
              运行状态为等待确认，但已拉取的事件里还没有 confirm.request。页面每 1 秒增量拉取事件，出现后会自动显示；若长时间如此，请刷新或返回任务详情。
            </div>
          </template>
        </template>
        <template v-else>
          <div class="empty-title">当前没有等待你确认的操作</div>
          <div class="empty-desc">
            Run 状态：{{ statusMeta(runStatus).label }}。若 Agent 后续请求人工确认，本页会自动显示；你也可以返回任务详情查看进展。
          </div>
        </template>
        <div class="state-actions">
          <!-- 回退态（事件流失败/未找到 confirm.request/lastResolved 滞后）也允许直接接管：只依赖 run 仍为 WAITING_CONFIRM -->
          <el-button
            v-if="runStatus === 'WAITING_CONFIRM'"
            type="primary"
            data-testid="approval-takeover-fallback"
            :loading="pending.takeover"
            :disabled="busy"
            @click="onTakeover"
          >
            我来操作
          </el-button>
          <el-button type="primary" plain @click="goDetail">返回任务详情</el-button>
          <el-button :loading="refreshing" @click="manualRefresh">刷新</el-button>
        </div>
      </div>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import type {
  ConfirmRequest,
  ConfirmResponse,
  RunArtifact,
  RunDetail,
  RunStatus,
  TaskDetail,
  TaskEvent,
} from '@contracts/types'
import { asApiError, isAbortError } from '@/api/m3/http'
import { getTask } from '@/api/m3/tasks'
import { listRunArtifacts } from '@/api/m3/artifacts'
import { useRunEvents } from '@/composables/m3/useRunEvents'
import { useRunActions } from '@/composables/m3/useRunActions'
import RunStatusTag from './components/RunStatusTag.vue'
import EvidenceScreenshot from './components/EvidenceScreenshot.vue'
import {
  formatDateTime,
  formatMsCountdown,
  isTerminalStatus,
  payloadRecord,
  payloadString,
  payloadStringList,
  statusMeta,
  truncateText,
} from './presentation'
import { actionErrorFeedback, apiErrorMessage, runFailMessage } from './errorMessages'

const route = useRoute()
const router = useRouter()

const taskId = computed<string>(() => String(route.params.id ?? '').trim())
const detailLink = computed(() => ({ name: 'task-detail', params: { id: taskId.value } }))

// 运行控制动作（confirm / takeover 的在途标记）
const actions = useRunActions()
const { pending } = actions
const busy = computed<boolean>(() => pending.confirm || pending.takeover)

// ---------------------------------------------------------------------------
// 任务详情 + 轮询（2s 静默刷新；run 终态后停止）
// ---------------------------------------------------------------------------
const task = ref<TaskDetail | null>(null)
const loading = ref(true)
const refreshing = ref(false)
const loadError = ref('')
const notFound = ref(false)
const actionError = ref('')

let taskSeq = 0
let taskController: AbortController | null = null
let taskTimer: number | null = null
let unloading = false

const run = computed<RunDetail | null>(() => task.value?.currentRun ?? null)
const runId = computed<string | null>(() => run.value?.runId ?? null)
const runStatus = computed<RunStatus | null>(() => run.value?.status ?? null)
const activeRunId = computed<string>(() => run.value?.runId ?? '')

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
// 事件流：1s 增量轮询（useRunEvents 负责去重、hasMore 续拉、终态停轮询）
// ---------------------------------------------------------------------------
function handleNewEvents(batch: TaskEvent[]): void {
  let needRefresh = false
  for (const ev of batch) {
    if (!ev || !ev.type) continue
    if (
      ev.type === 'confirm.request' ||
      ev.type === 'confirm.resolved' ||
      ev.type === 'run.finished' ||
      ev.type === 'run.waiting_config' ||
      ev.type === 'human.takeover' ||
      ev.type === 'human.return'
    ) {
      needRefresh = true
      break
    }
  }
  if (needRefresh) void fetchTask(true)
}

const runEvents = useRunEvents(runId, {
  intervalMs: 1000,
  limit: 200,
  isTerminal: () => isTerminalStatus(run.value?.status),
  onNewEvents: handleNewEvents,
})
const { events, loading: eventsLoading, error: eventsError, deliveredOnce: eventsDeliveredOnce } = runEvents

const eventsErrorText = computed<string>(() =>
  eventsError.value ? apiErrorMessage(eventsError.value, '事件流拉取失败，正在自动重试') : '',
)

/** 本次 run 事件中最后一条 confirm.request（按 seq 取最大）。 */
const lastConfirm = computed<TaskEvent | null>(() => {
  let found: TaskEvent | null = null
  for (const ev of events.value) {
    if (ev && ev.type === 'confirm.request') {
      if (!found || ev.seq > found.seq) found = ev
    }
  }
  return found
})

/** 针对最后一条 confirm.request 的 confirm.resolved（seq 必须更大；没有则视为尚未处理）。 */
const lastResolved = computed<TaskEvent | null>(() => {
  const req = lastConfirm.value
  if (!req) return null
  let found: TaskEvent | null = null
  for (const ev of events.value) {
    if (ev && ev.type === 'confirm.resolved' && ev.seq > req.seq) {
      if (!found || ev.seq > found.seq) found = ev
    }
  }
  return found
})

const awaiting = computed<boolean>(
  () => runStatus.value === 'WAITING_CONFIRM' && lastConfirm.value !== null && lastResolved.value === null,
)

const confirmQuestion = computed<string>(() => {
  const ev = lastConfirm.value
  if (!ev) return ''
  return payloadString(ev, 'question').trim() || 'Agent 请求你确认是否执行当前操作。'
})

const confirmOptions = computed<string[]>(() => {
  const ev = lastConfirm.value
  if (!ev) return []
  return payloadStringList(ev, 'options')
})

const confirmBlockingDialog = computed<boolean>(() => {
  const ev = lastConfirm.value
  if (!ev) return false
  const rec = payloadRecord(ev)
  return Boolean(rec?.blockingDialog)
})

const shotKey = computed<string>(() => {
  const key = lastConfirm.value?.screenshotKey
  return typeof key === 'string' ? key : ''
})

const resolvedDecisionText = computed<string>(() => {
  const ev = lastResolved.value
  if (!ev) return ''
  const decision = payloadString(ev, 'decision')
  if (decision === 'approve') return '批准'
  if (decision === 'reject') return '驳回'
  return decision || '已处理'
})

const resolvedNote = computed<string>(() => (lastResolved.value ? payloadString(lastResolved.value, 'note') : ''))

// 切换确认请求时清空上一条请求的驳回输入，避免误把旧理由提交给新的确认
watch(
  () => lastConfirm.value?.seq ?? 0,
  () => {
    rejectNote.value = ''
    rejectError.value = ''
  },
)

// ---------------------------------------------------------------------------
// 确认时的证据截图：优先按 screenshotKey 在产物清单里定位（artifactKey 与 screenshotKey 同源同值）；
// 找不到时回退按确认事件的 seq 直接取内容。清单拉取失败不阻塞确认操作。
// ---------------------------------------------------------------------------
interface ConfirmShot {
  seq: number
  contentPath: string
  label: string
  fileName: string
  sizeBytes: number
  width: number
  height: number
  ts: number
}

const screenshotArtifact = ref<RunArtifact | null>(null)
const shotLoading = ref(false)
let shotSeq = 0
let shotController: AbortController | null = null

async function loadShotArtifact(): Promise<void> {
  const rid = runId.value
  const key = shotKey.value
  const my = ++shotSeq
  shotController?.abort()
  shotController = null
  screenshotArtifact.value = null
  if (!rid || !key) {
    shotLoading.value = false
    return
  }
  shotLoading.value = true
  const abort = new AbortController()
  shotController = abort
  try {
    let afterSeq = 0
    for (let page = 0; page < 20; page += 1) {
      const res = await listRunArtifacts(rid, { kind: 'SCREENSHOT', afterSeq, limit: 100 }, abort.signal)
      if (my !== shotSeq) return
      const items = Array.isArray(res?.items) ? res.items : []
      const hit = items.find((item) => item && item.artifactKey === key)
      if (hit) {
        if (my === shotSeq) screenshotArtifact.value = hit
        return
      }
      if (!res?.hasMore || items.length === 0) break
      const lastSeq = items[items.length - 1]?.seq ?? afterSeq
      const nextSeq = typeof res.nextAfterSeq === 'number' && res.nextAfterSeq > afterSeq ? res.nextAfterSeq : lastSeq
      if (nextSeq <= afterSeq) break
      afterSeq = nextSeq
    }
  } catch (err) {
    // 清单拉取失败/被取消：静默回退到按 seq 取内容；真正取图失败由 EvidenceScreenshot 展示并可重试
    if (isAbortError(err)) return
  } finally {
    if (my === shotSeq) shotLoading.value = false
  }
}

watch([runId, shotKey], () => {
  void loadShotArtifact()
})

const confirmShot = computed<ConfirmShot | null>(() => {
  const ev = lastConfirm.value
  const rid = runId.value
  const key = shotKey.value
  if (!ev || !rid || !key) return null
  // 产物清单尚在加载：先不渲染，避免用错误的 seq 抢先取图
  if (!screenshotArtifact.value && shotLoading.value) return null
  const art = screenshotArtifact.value
  if (art) {
    return {
      seq: art.seq,
      contentPath: art.contentPath || '',
      label: '确认时的页面截图',
      fileName: art.fileName || '',
      sizeBytes: art.sizeBytes || 0,
      width: art.width ?? 0,
      height: art.height ?? 0,
      ts: art.ts || ev.ts,
    }
  }
  return {
    seq: ev.seq,
    contentPath: `/runs/${encodeURIComponent(rid)}/artifacts/content?seq=${ev.seq}`,
    label: '确认时的页面截图',
    fileName: '',
    sizeBytes: 0,
    width: 0,
    height: 0,
    ts: ev.ts,
  }
})

// ---------------------------------------------------------------------------
// 300 秒建议确认倒计时：仅展示，不触发任何自动动作
// ---------------------------------------------------------------------------
const CONFIRM_WINDOW_MS = 300_000
const nowMs = ref<number>(Date.now())
let clockTimer: number | null = null

function stopClock(): void {
  if (clockTimer !== null) {
    window.clearInterval(clockTimer)
    clockTimer = null
  }
}

function startClock(): void {
  stopClock()
  nowMs.value = Date.now()
  clockTimer = window.setInterval(() => {
    nowMs.value = Date.now()
  }, 1000)
}

const countdown = computed<{ remainingMs: number; overdue: boolean; percent: number }>(() => {
  const ev = lastConfirm.value
  const base = ev && typeof ev.ts === 'number' && Number.isFinite(ev.ts) && ev.ts > 0 ? ev.ts : 0
  if (!base) return { remainingMs: CONFIRM_WINDOW_MS, overdue: false, percent: 100 }
  const remaining = base + CONFIRM_WINDOW_MS - nowMs.value
  if (remaining <= 0) return { remainingMs: 0, overdue: true, percent: 0 }
  return {
    remainingMs: remaining,
    overdue: false,
    percent: Math.max(0, Math.min(100, Math.round((remaining / CONFIRM_WINDOW_MS) * 100))),
  }
})

// ---------------------------------------------------------------------------
// 终态文案
// ---------------------------------------------------------------------------
const terminalTitle = computed<string>(() => {
  switch (runStatus.value) {
    case 'SUCCEEDED':
      return '本次运行已成功完成，没有需要确认的操作'
    case 'STOPPED':
      return '本次运行已停止，没有需要确认的操作'
    case 'FAILED':
      return '本次运行已失败，没有需要确认的操作'
    default:
      return '本次运行已结束，没有需要确认的操作'
  }
})

const terminalDesc = computed<string>(() => {
  const r = run.value
  const status = runStatus.value
  if (!r) return ''
  if (status === 'SUCCEEDED') return '任务已成功结束，可在任务详情页查看结果与证据截图。'
  if (status === 'STOPPED') return '运行已被停止，未处理的确认请求不再生效。'
  if (status === 'FAILED') {
    const reason = runFailMessage(r.errorCode) || '运行失败'
    const detail = (r.errorMessage ?? '').trim()
    const extra = detail && detail !== reason ? `：${detail}` : ''
    return `${reason}${extra}。可在任务详情页查看失败原因与证据截图。`
  }
  return '可在任务详情页查看结果与证据。'
})

// ---------------------------------------------------------------------------
// 决定动作：批准 / 驳回（理由必填）/ 我来操作（接管后跳详情）
// ---------------------------------------------------------------------------
const rejectNote = ref('')
const rejectError = ref('')

function handleActionError(err: unknown, fallback: string): void {
  const feedback = actionErrorFeedback(err, fallback, {
    notFoundFallback: '任务或运行不存在',
    refreshHint: '已为你刷新最新状态，请核对最新的确认请求后再操作。',
  })
  actionError.value = feedback.message
  if (feedback.refresh) void fetchTask(true)
}

interface ActionContext {
  run: RunDetail
  confirm: TaskEvent
}

/** 提交前校验页面上的确认仍然有效，并取最新的 controlVersion 防误点。 */
function currentActionContext(): ActionContext | null {
  const r = run.value
  const c = lastConfirm.value
  if (!r) {
    actionError.value = '尚未获取到运行信息，请稍后重试。'
    return null
  }
  if (r.status !== 'WAITING_CONFIRM' || !c || lastResolved.value) {
    actionError.value = '当前没有等待你处理的确认请求（可能已被处理或状态已变化），已为你刷新最新状态。'
    void fetchTask(true)
    return null
  }
  return { run: r, confirm: c }
}

async function submitDecision(
  decision: 'approve' | 'reject',
  rid: string,
  controlVersion: number,
  note?: string,
): Promise<void> {
  actionError.value = ''
  rejectError.value = ''
  let res: ConfirmResponse
  try {
    const body: ConfirmRequest = { decision, controlVersion }
    if (decision === 'reject') body.note = note ?? ''
    res = await actions.confirm(rid, body)
  } catch (err) {
    handleActionError(err, decision === 'approve' ? '批准失败' : '驳回失败')
    return
  }
  if (decision === 'approve') {
    ElMessage.success('已批准，Agent 将继续执行')
  } else if (res && res.status === 'FAILED') {
    const times = typeof res.rejectCount === 'number' ? `（累计驳回 ${res.rejectCount} 次）` : ''
    ElMessage.warning(`已驳回${times}；本次运行已结束，请在任务详情查看失败原因`)
  } else {
    const times = res && typeof res.rejectCount === 'number' ? `（累计驳回 ${res.rejectCount} 次）` : ''
    ElMessage.success(`已驳回${times}，Agent 会参考你的理由调整下一步操作`)
  }
  rejectNote.value = ''
  goDetail()
}

async function onApprove(): Promise<void> {
  if (busy.value) return
  const first = currentActionContext()
  if (!first) return
  let questionPreview = ''
  const q = payloadString(first.confirm, 'question').trim()
  questionPreview = truncateText(q || '确认是否执行当前操作', 60)
  try {
    await ElMessageBox.confirm(
      `批准后 Agent 会继续执行：${questionPreview}。确定批准这一步操作吗？`,
      '确认批准',
      {
        confirmButtonText: '批准并继续',
        cancelButtonText: '再看看',
        type: 'warning',
      },
    )
  } catch {
    return
  }
  // 对话框期间状态可能已被其他操作改变：重新校验并取最新 controlVersion
  const ctx = currentActionContext()
  if (!ctx) return
  await submitDecision('approve', ctx.run.runId, ctx.run.controlVersion)
}

async function onReject(): Promise<void> {
  if (busy.value) return
  const note = rejectNote.value.trim()
  if (!note) {
    rejectError.value = '驳回时必须填写理由，Agent 会参考该理由调整下一步操作。'
    return
  }
  if (note.length > 500) {
    rejectError.value = '驳回理由不能超过 500 个字符。'
    return
  }
  const ctx = currentActionContext()
  if (!ctx) return
  await submitDecision('reject', ctx.run.runId, ctx.run.controlVersion, note)
}

async function onTakeover(): Promise<void> {
  if (busy.value) return
  // 确认页的「我来操作」不依赖 confirm.request 事件：后端允许 WAITING_CONFIRM 直接转人工接管，
  // 只要页面上的 run 仍处于等待确认状态即可发起；并发冲突（如已被批准/停止）由后端 409 兜底。
  const r = run.value
  if (!r) {
    actionError.value = '尚未获取到运行信息，请稍后重试。'
    return
  }
  if (r.status !== 'WAITING_CONFIRM') {
    actionError.value = '当前没有等待你处理的确认请求（可能已被处理或状态已变化），已为你刷新最新状态。'
    void fetchTask(true)
    return
  }
  actionError.value = ''
  try {
    await actions.takeover(r.runId)
    ElMessage.success('已接管浏览器，正在前往任务详情…')
  } catch (err) {
    handleActionError(err, '接管失败')
    return
  }
  goDetail()
}

// ---------------------------------------------------------------------------
// 导航
// ---------------------------------------------------------------------------
function goList(): void {
  void router.push({ name: 'tasks' })
}

function goDetail(): void {
  const id = taskId.value
  if (!id) {
    void router.push({ name: 'tasks' })
    return
  }
  void router.push({ name: 'task-detail', params: { id } })
}

function goProfiles(): void {
  void router.push({ name: 'profiles' })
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
  taskSeq += 1
  taskController?.abort()
  taskController = null
  shotSeq += 1
  shotController?.abort()
  shotController = null
  task.value = null
  loading.value = true
  refreshing.value = false
  loadError.value = ''
  notFound.value = false
  actionError.value = ''
  rejectNote.value = ''
  rejectError.value = ''
  screenshotArtifact.value = null
  shotLoading.value = false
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
  startClock()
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
  clearTaskTimer()
  stopClock()
  taskSeq += 1
  taskController?.abort()
  taskController = null
  shotSeq += 1
  shotController?.abort()
  shotController = null
})
</script>

<style scoped>
.approval-page {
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
  max-width: 520px;
  font-size: 13px;
  line-height: 1.7;
  color: #909399;
  margin-bottom: 6px;
}
.state-actions {
  display: flex;
  align-items: center;
  justify-content: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 4px;
}
.state-panel {
  padding: 44px 20px;
}
.state-card {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 18px 20px;
  border: 1px solid #f3d19e;
  border-radius: 10px;
  background: #fdf6ec;
}
.state-title {
  font-size: 15px;
  font-weight: 600;
  color: #b88230;
}
.state-text {
  margin: 0;
  font-size: 13px;
  line-height: 1.75;
  color: #7d5b22;
}
.state-card .state-actions {
  justify-content: flex-start;
  margin-top: 6px;
}
.approval-alert {
  margin: 0;
}
.alert-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 6px;
}
.approval-head {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.title-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}
.page-title {
  margin: 0;
  font-size: 20px;
  font-weight: 600;
  color: #303133;
}
.head-sub {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 14px;
  font-size: 12px;
  color: #909399;
}
.head-title {
  color: #606266;
  font-size: 13px;
}
.head-meta {
  word-break: break-all;
}
.panel {
  padding: 16px 18px;
  background: #fff;
  border: 1px solid #ebeef5;
  border-radius: 10px;
}
.panel-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 6px 12px;
  padding-bottom: 10px;
  border-bottom: 1px solid #f0f2f5;
  margin-bottom: 12px;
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
.confirm-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.5fr) minmax(280px, 1fr);
  gap: 14px;
  align-items: start;
}
@media (max-width: 900px) {
  .confirm-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
.countdown-row {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 10px 12px;
  border: 1px solid #e4e7ed;
  border-radius: 8px;
  background: #fafafa;
}
.countdown-row--overdue {
  border-color: #f3d19e;
  background: #fdf6ec;
}
.countdown-main {
  display: flex;
  align-items: baseline;
  gap: 10px;
}
.countdown-label {
  font-size: 13px;
  color: #606266;
}
.countdown-value {
  font-size: 20px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  color: #303133;
  letter-spacing: 0.5px;
}
.countdown-note {
  font-size: 12px;
  line-height: 1.65;
  color: #909399;
}
.countdown-track {
  height: 6px;
  margin: 8px 0 16px;
  border-radius: 3px;
  background: #f0f2f5;
  overflow: hidden;
}
.countdown-fill {
  height: 100%;
  border-radius: 3px;
  background: #409eff;
  transition: width 0.4s linear;
}
.countdown-row--overdue + .countdown-track .countdown-fill {
  background: #e6a23c;
}
.block-label {
  font-size: 13px;
  font-weight: 600;
  color: #303133;
  margin-bottom: 8px;
}
.question-block {
  margin-bottom: 16px;
}
.question-text {
  padding: 12px 14px;
  font-size: 14px;
  line-height: 1.75;
  color: #303133;
  background: #f5f7fa;
  border-left: 3px solid #409eff;
  border-radius: 6px;
  white-space: pre-wrap;
  word-break: break-word;
}
.options-block {
  margin-bottom: 16px;
}
.option-list {
  margin: 0;
  padding-left: 20px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.option-item {
  font-size: 13px;
  line-height: 1.7;
  color: #606266;
  word-break: break-word;
}
.shot-block {
  margin-top: 14px;
}
.shot-empty {
  padding: 14px;
  font-size: 13px;
  color: #909399;
  background: #fafafa;
  border: 1px dashed #dcdfe6;
  border-radius: 8px;
}
.shot-key {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 8px;
  font-size: 12px;
  color: #909399;
}
.shot-key-label {
  flex-shrink: 0;
}
.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  word-break: break-all;
}
.confirm-side {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.confirm-side .panel-head {
  margin-bottom: 0;
}
.decision-section {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.decision-title {
  font-size: 14px;
  font-weight: 600;
  color: #303133;
}
.decision-desc {
  margin: 0;
  font-size: 12px;
  line-height: 1.7;
  color: #909399;
}
.decision-btn {
  width: 100%;
  margin-top: 2px;
}
.decision-divider {
  height: 1px;
  background: #f0f2f5;
}
.field-error {
  font-size: 12px;
  line-height: 1.5;
  color: #f56c6c;
}
.side-foot {
  font-size: 12px;
  color: #c0c4cc;
  line-height: 1.6;
}
</style>
