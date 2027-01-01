<template>
  <div class="m3-page approval-page">
    <header class="run-header">
      <div class="run-title">
        <router-link :to="detailLink" aria-label="返回任务详情"><el-icon><ArrowLeft /></el-icon></router-link>
        <h1 :title="task?.title">
          <button v-if="phone && task && task.title.length > 4" type="button" class="expand-title"
            :aria-expanded="titleExpanded" @click="titleExpanded = !titleExpanded">
            {{ task.title }}
          </button>
          <template v-else>{{ task?.title || '人工确认' }}</template>
        </h1>
        <RunStatusTag v-if="run && !(phone && awaiting)" :status="run.status" />
      </div>
      <div class="console-actions">
        <el-button :icon="Refresh" text aria-label="刷新" title="刷新" :loading="refreshing" :disabled="loading" @click="manualRefresh" />
        <el-button v-if="awaiting" type="danger" plain class="approval-stop" :loading="pending.stop" :disabled="busy" @click="onStop">
          停止
        </el-button>
      </div>
    </header>
    <div id="mobile-decisions"></div>
    <div class="approval-scroll">
      <div v-if="loading && !task" class="skeleton-panel"><el-skeleton :rows="6" animated /></div>
      <div v-else-if="notFound" class="empty-panel">
        <div class="empty-title">任务不存在</div>
        <div class="empty-desc">{{ loadError || '该任务可能已被删除，或者你当前所在项目无权访问它。' }}</div>
        <el-button type="primary" plain @click="goList">返回任务列表</el-button>
      </div>
      <el-alert v-else-if="loadError && !task" type="error" :closable="false" show-icon
        :title="`任务详情加载失败：${loadError}`" class="approval-alert">
        <template #default>
          <div class="alert-actions">
            <el-button size="small" @click="manualRefresh">重试</el-button>
            <el-button size="small" text type="primary" @click="goList">返回任务列表</el-button>
          </div></template>
      </el-alert>
      <template v-else-if="task">
        <el-alert v-if="loadError" type="warning" :closable="false" show-icon :title="`状态刷新失败，正在自动重试：${loadError}`"
          class="approval-alert" />
        <el-alert v-if="actionError" type="error" show-icon :title="actionError" class="approval-alert" @close="actionError = ''" />
        <div v-if="!run" class="empty-panel state-panel">
          <div class="empty-title">该任务尚未开始运行</div>
          <div class="empty-desc"> 当前没有需要确认的操作。运行开始后若 Agent 请求人工确认，本页会自动显示确认请求。 </div>
          <div class="state-actions">
            <el-button type="primary" plain @click="goDetail">返回任务详情</el-button>
            <el-button @click="manualRefresh">刷新</el-button>
          </div>
        </div>
        <div v-else-if="runStatus === 'WAITING_CONFIG'" class="state-card state-card--warning">
          <div class="state-title">登录态 / Profile 配置不可用，本次运行无法继续</div>
          <p class="state-text">
            当前 run 不会自动恢复，也不会改用新的 Profile 继续执行。请到 Profile
            页处理登录态（重新登录验证或选择可用的 Profile），然后「重选后重新发起 run」——会创建一个新任务。
          </p>
          <div class="state-actions">
            <el-button type="primary" @click="goProfiles">去 Profile 页处理</el-button>
            <el-button @click="onRerun">重选后重新发起 run</el-button>
            <el-button text type="primary" @click="goDetail">返回任务详情</el-button>
          </div>
        </div>
        <div v-else-if="runStatus && isTerminalStatus(runStatus)" class="empty-panel state-panel">
          <div class="empty-title">{{ terminalTitle }}</div>
          <div class="empty-desc">{{ terminalDesc }}</div>
          <el-button type="primary" plain @click="goDetail">返回任务详情查看结果与证据</el-button>
        </div>
        <div v-else-if="runStatus === 'WAITING_HUMAN'" class="empty-panel state-panel">
          <div class="empty-title">你已接管浏览器，当前没有等待确认的操作</div>
          <div class="empty-desc"> Agent 正在等待你归还控制权，本次确认不再等待批准或驳回。请到任务详情页查看实时画面手动处理，完成后点击「归还控制」。 </div>
          <el-button type="primary" plain @click="goDetail">去任务详情</el-button>
        </div>
        <section v-else-if="awaiting" class="confirm-grid">
          <div class="panel confirm-main">
            <div class="shot-block">
              <div v-if="!confirmShot" class="block-label">确认时的页面截图</div>
              <EvidenceScreenshot v-if="confirmShot" :run-id="runId ?? ''" :seq="confirmShot.seq"
                :content-path="confirmShot.contentPath" :label="confirmShot.label"
                :file-name="confirmShot.fileName" :size-bytes="confirmShot.sizeBytes" :width="confirmShot.width"
                :height="confirmShot.height" :ts="confirmShot.ts" />
              <div v-else-if="shotKey && shotLoading" class="shot-empty">正在定位确认截图…</div>
              <div v-else class="shot-empty">{{ shotKey ? '截图信息暂时无法获取，请稍后刷新或到任务详情页查看全部证据截图。' : '本次确认事件未附带证据截图。' }}</div>
            </div>
          </div>
          <aside class="panel confirm-side surface">
            <div class="confirm-head">
              <h2 ref="heading" tabindex="-1">{{ manualOnly ? '需要你接管浏览器' : '等待你的确认' }}</h2>
              <div class="advice">
                {{
                  countdown.overdue
                    ? '已超过建议处理时间，仍可操作'
                    : '建议在 ' + formatMsCountdown(countdown.remainingMs) + ' 内处理'
                }}{{ manualOnly ? '。' : '，超时不会自动批准。' }}
              </div>
            </div>
            <p class="question-text">{{ confirmQuestion }}</p>
            <ul v-if="confirmOptions.length" class="confirm-options">
              <li v-for="(option, index) in confirmOptions" :key="index">{{ option }}</li>
            </ul>
            <el-alert v-if="manualOnly" type="warning" :closable="false" title="完成操作后，点击「归还控制」继续任务。" />
            <div v-if="!ready" class="sync-notice" role="status">
              {{ projectChanged ? '项目已切换，请返回任务列表' : '正在核对最新请求' }}
              <el-button v-if="!projectChanged" link type="primary" :loading="refreshing" @click="manualRefresh">重试</el-button>
            </div>
            <Teleport to="#mobile-decisions" :disabled="!phone">
              <div class="decisions">
                <el-button type="primary" v-if="!rejectOpen && !manualOnly" class="decision-btn decision-approve"
                  :loading="pending.confirm" :disabled="busy || !ready" @click="openDecision(false)">
                  批准并继续
                </el-button>
                <el-button v-if="!rejectOpen" class="decision-btn decision-reject" :disabled="busy || !ready" @click="openDecision(true)">
                  驳回并说明理由
                </el-button>
                <template v-else>
                  <div class="reject-editor">
                    <el-input v-model="rejectNote" aria-label="驳回理由" type="textarea" :rows="3" maxlength="500"
                      show-word-limit placeholder="请输入驳回理由，将反馈给执行程序" :disabled="busy" @input="rejectError = ''" />
                    <div v-if="rejectError" class="field-error" role="alert">{{ rejectError }}</div>
                    <small>累计驳回超过上限时，本次运行会结束。</small>
                    <div class="reject-actions">
                      <el-button :disabled="busy" @click="dismissDecision">取消</el-button>
                      <el-button type="danger" plain :loading="pending.confirm" :disabled="busy" @click="onReject"> 确认驳回 </el-button>
                    </div>
                  </div></template>
                <el-button v-if="!rejectOpen" class="decision-btn" :class="{ 'decision-takeover': !manualOnly }"
                  :type="manualOnly ? 'primary' : 'default'" data-testid="approval-takeover-awaiting"
                  :loading="pending.takeover" :disabled="busy" @click="onTakeover">
                  我来操作
                </el-button>
              </div>
            </Teleport>
            <details class="context">
              <summary>任务目标与确认记录</summary>
              <p>{{ task.goal }}</p>
              <p>第 {{ lastConfirm?.step ?? '—' }} 步 · {{ formatDateTime(lastConfirm?.ts) }}</p>
              <p>任务编号　{{ task.taskId }}</p>
              <p>运行编号　{{ run.runId }} · 版本 {{ run.controlVersion }}</p>
              <p v-if="shotKey">截图编号　{{ shotKey }}</p>
            </details>
          </aside>
        </section>
        <div v-else class="empty-panel state-panel">
          <template v-if="runStatus === 'WAITING_CONFIRM'">
            <template v-if="lastResolved">
              <div class="empty-title">本次确认已提交，正在同步最新状态…</div>
              <div class="empty-desc">
                你（或协作者）已选择「{{ resolvedDecisionText }}」
                <template v-if="resolvedNote">，理由：{{ resolvedNote }}</template>
                。正在等待运行状态更新，本页会自动刷新；也可以直接前往任务详情查看后续步骤。
              </div></template>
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
              <div class="empty-desc"> 运行状态为等待确认，但已拉取的事件里还没有 confirm.request。页面每 1 秒增量拉取事件，出现后会自动显示；若长时间如此，请刷新或返回任务详情。 </div>
            </template></template>
          <template v-else>
            <div class="empty-title">当前没有等待你确认的操作</div>
            <div class="empty-desc"> Run 状态：{{ statusMeta(runStatus).label }}。若 Agent 后续请求人工确认，本页会自动显示；你也可以返回任务详情查看进展。 </div>
          </template>
          <div class="state-actions">
            <el-button v-if="runStatus === 'WAITING_CONFIRM'" type="primary"
              data-testid="approval-takeover-fallback" :loading="pending.takeover" :disabled="busy"
              @click="onTakeover">
              我来操作
            </el-button>
            <el-button type="primary" plain @click="goDetail">返回任务详情</el-button>
            <el-button :loading="refreshing" @click="manualRefresh">刷新</el-button>
          </div>
        </div></template>
    </div>
    <dialog ref="review" class="review" aria-labelledby="review-title" @cancel.prevent="dismissDecision">
      <template v-if="snapshot && !rejectOpen">
        <header><h2 id="review-title">确认本次操作</h2><button type="button" aria-label="关闭" @click="dismissDecision">×</button></header>
        <section tabindex="0" aria-label="待确认的操作">
          <strong>{{ snapshot.title }}</strong>
          <p>起始站点 {{ snapshot.site }} · 第 {{ snapshot.step ?? '—' }} 步</p>
          <p class="review-question">{{ snapshot.question }}</p>
          <ul v-if="snapshot.options.length"><li v-for="(option, index) in snapshot.options" :key="index">{{ option }}</li></ul>
          <p>批准后，Agent 将继续执行任务。</p>
          <div v-if="snapshot.evidence" class="review-evidence">
            <EvidenceScreenshot v-if="reviewShot" :key="reviewShot.seq + ':' + reviewShot.contentPath"
              :run-id="snapshot.runId" :seq="reviewShot.seq" :content-path="reviewShot.contentPath"
              :label="reviewShot.label" :file-name="reviewShot.fileName" :size-bytes="reviewShot.sizeBytes"
              :width="reviewShot.width" :height="reviewShot.height" :ts="reviewShot.ts" />
            <p v-else class="review-evidence-note">{{ shotLoading ? '正在加载确认截图…' : '截图信息暂时无法获取，请稍后刷新或返回任务详情查看全部证据截图。' }}</p>
          </div>
          <p v-else class="review-evidence-note">本次确认未附带证据截图。</p>
        </section>
        <footer>
          <button type="button" autofocus @click="dismissDecision">再看看</button>
          <el-button v-if="!manualOnly" type="primary" :disabled="busy || !ready" @click="submitDecision('approve')">批准并继续</el-button>
        </footer></template>
    </dialog>
  </div>
</template>
<script setup lang="ts">
import { getProjectId } from '@/api/session'
import { approvalIdentity, matchesApproval, requiresTakeover, siteHost } from './approvalContext'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { useCompactTable } from '@/composables/useCompactTable'
import { useRoute, useRouter } from 'vue-router'
import { ArrowLeft, Refresh } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import type { ConfirmRequest, ConfirmResponse, RunArtifact, TaskEvent } from '@contracts/types'
import { readScreenshots } from '@/api/m3/artifacts'
import { confirmStop, useTaskMonitor } from './useTaskMonitor'
import { useRunActions } from '@/composables/m3/useRunActions'
import RunStatusTag from './components/RunStatusTag.vue'
import EvidenceScreenshot from './components/EvidenceScreenshot.vue'
import { formatDateTime, formatMsCountdown, isTerminalStatus, payloadString, payloadStringList, statusMeta } from './presentation'
import { actionErrorFeedback, runFailMessage } from './errorMessages'
const route = useRoute(), phone = useCompactTable(700), router = useRouter()
const taskId = computed<string>(() => String(route.params.id ?? '').trim())
const detailLink = computed(() => ({ name: 'task-detail', params: { id: taskId.value } }))
// 移动端标题空间有限：与任务详情一致，点标题可在省略号与完整标题间切换。
const titleExpanded = ref(false)
watch(taskId, () => { titleExpanded.value = false })
const actions = useRunActions()
const { pending } = actions
const project = getProjectId(), projectChanged = ref(false)
function syncProject() {
  if (project !== getProjectId()) {
    projectChanged.value = true
    clearTaskTimer()
    loadError.value = '当前项目已切换，请从任务列表重新进入。'
  }
}
const review = ref<HTMLDialogElement>(), heading = ref<HTMLElement>(), rejectOpen = ref(false)
const checking = ref(false)
const busy = computed(() => projectChanged.value || checking.value || pending.confirm || pending.takeover || pending.stop)
// 任务详情 + 轮询（2s 静默刷新；run 终态后停止）
let unloading = false
const { task, run, runId, runStatus, loading, refreshing, loadError, notFound, actionError,
  goList, goProfiles, onRerun, fetchTask, manualRefresh, runEvents, eventsErrorText, clearTaskTimer } = useTaskMonitor(taskId, {
  reset: resetForNewTask, refreshEvents: true, canRead() {
    syncProject()
    return !projectChanged.value
  } })
const { events, loading: eventsLoading, error: eventsError, deliveredOnce: eventsDeliveredOnce } = runEvents
function latestEvent(type: TaskEvent['type'], after = -Infinity) {
  return events.value.reduce<TaskEvent | null>((last, ev) => ev?.type === type && ev.seq > (last?.seq ?? after) ? ev : last, null)
}
const lastConfirm = computed(() => latestEvent('confirm.request'))
const lastResolved = computed(() => lastConfirm.value ? latestEvent('confirm.resolved', lastConfirm.value.seq) : null)
const awaiting = computed(() => runStatus.value === 'WAITING_CONFIRM' && !!lastConfirm.value && !lastResolved.value)
const confirmQuestion = computed(() => lastConfirm.value
  ? payloadString(lastConfirm.value, 'question').trim() || 'Agent 请求你确认是否执行当前操作。' : '')
const confirmOptions = computed(() => lastConfirm.value ? payloadStringList(lastConfirm.value, 'options') : [])
const manualOnly = computed(() => requiresTakeover(lastConfirm.value))
const shotKey = computed<string>(() => {
  const key = lastConfirm.value?.screenshotKey
  return typeof key === 'string' ? key : ''
})
const resolvedDecisionText = computed<string>(() => {
  const ev = lastResolved.value
  if (!ev) return ''
  const decision = payloadString(ev, 'decision')
  if (decision === 'approve') return '批准'
  return decision === 'reject' ? '驳回' : decision || '已处理'
})
const resolvedNote = computed<string>(() => (lastResolved.value ? payloadString(lastResolved.value, 'note') : ''))
// 确认时的证据截图：优先按 screenshotKey 在产物清单里定位（artifactKey 与 screenshotKey 同源同值）；找不到时回退按确认事件的 seq 直接取内容。
interface ConfirmShot { seq: number; contentPath: string; label: string; fileName: string; sizeBytes: number; width: number;
  height: number; ts: number }
const screenshotArtifact = ref<RunArtifact | null>(null), shotLoading = ref(false)
watch([runId, shotKey], async ([id, key], _, onCleanup) => {
  screenshotArtifact.value = null
  shotLoading.value = !!(id && key)
  if (!id || !key) return
  const abort = new AbortController()
  onCleanup(() => abort.abort())
  try {
    const [image] = await readScreenshots(id, abort.signal, { key })
    if (!abort.signal.aborted) screenshotArtifact.value = image ?? null
  } catch {
    // 清单不可用时按事件序号取图，取图组件负责提示和重试。
  } finally { if (!abort.signal.aborted) shotLoading.value = false }
})
const confirmShot = computed<ConfirmShot | null>(() => {
  const ev = lastConfirm.value, rid = runId.value, key = shotKey.value
  if (!ev || !rid || !key) return null
  // 产物清单尚在加载：先不渲染，避免用错误的 seq 抢先取图
  if (!screenshotArtifact.value && shotLoading.value) return null
  const art = screenshotArtifact.value
  if (art) {
    return {
      seq: art.seq, contentPath: art.contentPath || '', label: '确认时的页面截图', fileName: art.fileName || '',
      sizeBytes: art.sizeBytes || 0, width: art.width ?? 0, height: art.height ?? 0, ts: art.ts || ev.ts }
  }
  return {
    seq: ev.seq, contentPath: `/runs/${encodeURIComponent(rid)}/artifacts/content?seq=${ev.seq}`,
    label: '确认时的页面截图', fileName: '', sizeBytes: 0, width: 0, height: 0, ts: ev.ts }
})
// 确认框内只展示打开确认框时那份快照对应的截图；证据键变化时 identity 已变，弹窗会被关闭。
const reviewShot = computed<ConfirmShot | null>(() => {
  const current = snapshot.value
  return !current?.evidence || current.evidence !== shotKey.value ? null : confirmShot.value
})
// 300 秒建议确认倒计时：仅展示，不触发任何自动动作
const CONFIRM_WINDOW_MS = 300_000, nowMs = ref<number>(Date.now())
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
  clockTimer = window.setInterval(() => { nowMs.value = Date.now() }, 1000)
}
const countdown = computed<{ remainingMs: number; overdue: boolean; percent: number }>(() => {
  const ev = lastConfirm.value
  const base = ev && typeof ev.ts === 'number' && Number.isFinite(ev.ts) && ev.ts > 0 ? ev.ts : 0
  if (!base) return { remainingMs: CONFIRM_WINDOW_MS, overdue: false, percent: 100 }
  const remaining = base + CONFIRM_WINDOW_MS - nowMs.value
  if (remaining <= 0) return { remainingMs: 0, overdue: true, percent: 0 }
  return {
    remainingMs: remaining, overdue: false,
    percent: Math.max(0, Math.min(100, Math.round((remaining / CONFIRM_WINDOW_MS) * 100))) }
})
// 终态文案
const terminalTitle = computed<string>(() => {
  switch (runStatus.value) {
    case 'SUCCEEDED': return '运行已结束，没有需要确认的操作'
    case 'STOPPED': return '本次运行已停止，没有需要确认的操作'
    case 'FAILED': return '本次运行已失败，没有需要确认的操作'
    default: return '本次运行已结束，没有需要确认的操作'
  }
})
const terminalDesc = computed<string>(() => {
  const r = run.value, status = runStatus.value
  if (!r) return ''
  if (status === 'SUCCEEDED') return '运行已结束，可在任务详情页查看结果与证据截图。'
  if (status === 'STOPPED') return '运行已被停止，未处理的确认请求不再生效。'
  if (status === 'FAILED') {
    const reason = runFailMessage(r.errorCode) || '运行失败', detail = (r.errorMessage ?? '').trim()
    const extra = detail && detail !== reason ? `：${detail}` : ''
    return `${reason}${extra}。可在任务详情页查看失败原因与证据截图。`
  }
  return '可在任务详情页查看结果与证据。'
})
const rejectNote = ref(''), rejectError = ref('')
function handleActionError(err: unknown, fallback: string): void {
  const feedback = actionErrorFeedback(err, fallback, { notFoundFallback: '任务或运行不存在', refreshHint: '已为你刷新最新状态，请核对最新的确认请求后再操作。' })
  actionError.value = feedback.message
  if (feedback.refresh) void fetchTask(true)
}
function currentIdentity() {
  const event = lastConfirm.value, superseded = event && events.value.some(ev => ev.seq > event.seq &&
    ['human.takeover', 'human.return', 'run.finished', 'confirm.resolved'].includes(ev.type))
  return approvalIdentity(project, taskId.value, run.value, event,
    !unloading && !projectChanged.value && !checking.value && !loadError.value && !eventsError.value &&
    task.value?.taskId === taskId.value && runEvents.caughtUp.value && !superseded &&
    !!event && !!payloadString(event, 'question').trim())
}
const ready = computed(currentIdentity)
function capture() {
  const identity = currentIdentity()
  if (!identity || identity.projectId !== getProjectId()) return null
  return Object.freeze({...identity, title: task.value?.title, site: siteHost(task.value?.startUrl ?? ''),
    step: lastConfirm.value?.step, question: confirmQuestion.value,
    options: Object.freeze([...confirmOptions.value]), evidence: shotKey.value })
}
const snapshot = shallowRef<ReturnType<typeof capture>>(null)
let returnFocus: HTMLElement | null = null
function closeDecision(restoreFocus: boolean) {
  const wasOpen = Boolean(review.value?.open), target = returnFocus
  review.value?.close()
  snapshot.value = null
  rejectOpen.value = false
  rejectNote.value = ''
  rejectError.value = ''
  returnFocus = null
  if (restoreFocus && wasOpen && target?.isConnected) {
    void nextTick(() => { if (!snapshot.value && !review.value?.open) target.focus() })
  }
}
function dismissDecision() { closeDecision(true) }
function invalidate() {
  closeDecision(false)
  actionError.value = '确认内容已更新，请重新核对。'
  void nextTick(() => heading.value?.focus())
}
watch(ready, identity => { if (snapshot.value && !matchesApproval(snapshot.value, identity)) invalidate() }, { flush: 'sync' })
async function openDecision(reject: boolean) {
  syncProject()
  if (busy.value || snapshot.value || (!reject && manualOnly.value)) return
  const value = capture()
  if (!value) return invalidate()
  actionError.value = ''
  if (!reject) returnFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null
  snapshot.value = value
  rejectOpen.value = reject
  await nextTick()
  if (snapshot.value !== value) return
  if (reject) document.querySelector<HTMLTextAreaElement>('.reject-editor textarea')?.focus()
  else review.value?.showModal()
}
async function submitDecision(decision: 'approve' | 'reject', note?: string): Promise<void> {
  syncProject()
  if (busy.value || !snapshot.value) return
  if (decision === 'approve' && manualOnly.value) return invalidate()
  const original = snapshot.value
  if (!matchesApproval(original, capture())) return invalidate()
  closeDecision(false)
  checking.value = true
  actionError.value = ''
  let res: ConfirmResponse
  try {
    const body: ConfirmRequest = { decision, controlVersion: original.controlVersion, expectedConfirmSeq: original.seq }
    if (decision === 'reject') body.note = note ?? ''
    res = await actions.confirm(original.runId, body)
    if (unloading || original.taskId !== taskId.value || original.projectId !== getProjectId() ||
        original.runId !== runId.value) return
  } catch (err) {
    if (unloading || original.taskId !== taskId.value) return
    actionError.value = actionErrorFeedback(err, '未能确认提交结果，请刷新核对后再操作。', {
      refreshHint: '请核对最新请求后重新操作。', notFoundFallback: '任务或运行不存在' }).message
    runEvents.refreshNow()
    await fetchTask(true)
    return
  } finally { checking.value = false }
  if (decision === 'approve') { ElMessage.success('已批准，Agent 将继续执行') } else if (res && res.status === 'FAILED') {
    const times = typeof res.rejectCount === 'number' ? `（累计驳回 ${res.rejectCount} 次）` : ''
    ElMessage.warning(`已驳回${times}；本次运行已结束，请在任务详情查看失败原因`)
  } else {
    const times = res && typeof res.rejectCount === 'number' ? `（累计驳回 ${res.rejectCount} 次）` : ''
    ElMessage.success(`已驳回${times}，Agent 会参考你的理由调整下一步操作`)
  }
  rejectNote.value = ''
  goDetail()
}
async function onStop(): Promise<void> {
  const current = run.value
  syncProject()
  if (!current || busy.value || !awaiting.value) return
  if (!await confirmStop()) return
  syncProject()
  if (busy.value || !awaiting.value || current.runId !== run.value?.runId ||
    current.controlVersion !== run.value?.controlVersion) return
  try {
    await actions.stop(current.runId)
    await fetchTask(true)
  } catch (err) { handleActionError(err, '停止任务失败') }
}
async function onReject(): Promise<void> {
  if (busy.value) return
  const note = rejectNote.value.trim()
  if (!note) { rejectError.value = '驳回时必须填写理由，Agent 会参考该理由调整下一步操作。'; return }
  if (note.length > 500) { rejectError.value = '驳回理由不能超过 500 个字符。'; return }
  await submitDecision('reject', note)
}
async function onTakeover(): Promise<void> {
  syncProject()
  if (busy.value) return
  // 确认页的「我来操作」不依赖 confirm.request 事件：后端允许 WAITING_CONFIRM 直接转人工接管，只要页面上的 run 仍处于等待确认状态即可发起；并发冲突（如已被批准/停止）由后端 409 兜底。
  const r = run.value
  if (!r) { actionError.value = '尚未获取到运行信息，请稍后重试。'; return }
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
function goDetail() {
  void router.push(taskId.value ? detailLink.value : { name: 'tasks' })
}
function resetForNewTask(): void {
  rejectNote.value = ''
  rejectError.value = ''
  screenshotArtifact.value = null
  shotLoading.value = false
}
onMounted(() => {
  window.addEventListener('storage', syncProject)
  startClock()
})
onBeforeUnmount(() => {
  unloading = true
  window.removeEventListener('storage', syncProject)
  dismissDecision()
  stopClock()
})
</script>
<style scoped>
.review { width: min(544px, calc(100vw - 32px)); max-width: none; max-height: calc(var(--visible-height, 100dvh) - 32px); margin: auto; padding: 0;
  border: 1px solid var(--line); border-radius: 20px; background: var(--el-bg-color); color: var(--ink); overflow: hidden; }
.review[open] { display: flex; flex-direction: column; }
.review::backdrop { background: rgb(0 0 0 / 48%); }
.review header, .review footer, .sync-notice { display: flex; align-items: center; justify-content: space-between; flex: none; padding: 10px 18px; }
.review footer { justify-content: flex-end; gap: 10px; border-top: 1px solid var(--line); flex-wrap: wrap; }
.review button { min-height: 44px; min-width: 44px; }
.review button:not(.el-button) { background: transparent; border: 0; color: inherit; font: inherit; cursor: pointer; }
.review header button:not(.el-button) { font-size: 24px; }
.review section { padding: 0 20px 12px; overflow-y: auto; overscroll-behavior: contain; overflow-wrap: anywhere; line-height: 1.65; }
.review p { margin: 4px 0; color: var(--muted); }
.review .review-question { margin: 14px 0; color: var(--ink); white-space: pre-wrap; font-size: 17px; }
.review-evidence { margin: 12px 0 4px; min-width: 0; }
.review .review-evidence :deep(.evidence-shot) { background: var(--alt); border-radius: 12px; box-shadow: 0 0 0 1px var(--line); }
.review .review-evidence :deep(.shot-stage) { max-height: min(38dvh, 340px); }
.review-evidence-note { margin: 10px 0 4px; padding: 10px 12px; border: 1px dashed var(--line-strong); border-radius: 12px; background: var(--soft);
  color: var(--muted); font-size: 13px; line-height: 1.6; }
.sync-notice { padding-inline: 0; color: var(--muted); }
@media (max-width: 700px) {
  .confirm-grid .confirm-side { order: -1; }
  .review footer { padding: 10px 12px max(10px, env(safe-area-inset-bottom)); }
}
.approval-stop { background: transparent; box-shadow: none; color: var(--el-color-danger); font-weight: 500; }
.approval-stop:hover, .approval-stop:focus-visible { background: var(--el-color-danger-light-9); color: var(--el-color-danger); filter: none; }
.confirm-grid { grid-template-columns: minmax(0, 1fr) clamp(340px, 31vw, 440px); }
.confirm-main { min-width: 0; padding: 14px; overflow: hidden; }
.shot-block { width: 100%; max-width: none; margin: 0; }
.shot-block :deep(.evidence-shot) { background: var(--alt); border-radius: 16px; box-shadow: 0 0 0 1px var(--line); }
.shot-block :deep(.shot-stage) { max-height: min(64dvh, 620px); }
.shot-block :deep(.shot-meta) { padding: 12px 8px 4px; background: transparent; }
.block-label { margin: 0 0 10px; padding-left: 4px; color: var(--muted); font-size: 12px; font-weight: 600; letter-spacing: 0.02em; }
.shot-empty { display: grid; place-items: center; min-height: 240px; padding: 40px 24px; background: var(--soft); border: 1px dashed var(--line-strong);
  border-radius: 16px; text-align: center; font-size: 14px; line-height: 1.75; color: var(--muted); }
.confirm-side { position: sticky; top: calc(var(--nav-height) + 92px); min-width: 0; padding: clamp(20px, 2.2vw, 28px); overflow-wrap: anywhere; }
.confirm-head { display: flex; flex-direction: column; gap: 8px; }
h2 { display: flex; align-items: center; gap: 9px; margin: 0; font-size: 20px; line-height: 1.35; font-weight: 650; letter-spacing: -0.01em;
  color: var(--ink); }
h2::before { content: ''; flex: none; width: 8px; height: 8px; border-radius: 50%; background: var(--el-color-warning);
  box-shadow: 0 0 0 4px color-mix(in srgb, var(--el-color-warning) 14%, transparent); }
.advice { display: flex; align-items: flex-start; gap: 7px; font-size: 13px; line-height: 1.6; color: var(--muted); font-variant-numeric: tabular-nums; }
.advice::before { content: ''; flex: none; width: 5px; height: 5px; margin-top: 0.6em; border-radius: 50%; background: var(--dim); }
.question-text { margin: 14px 0 0; padding: 14px 16px; background: var(--soft); border: 1px solid var(--line); border-radius: 16px; font-size: 15px;
  line-height: 1.75; font-weight: 500; color: var(--ink); white-space: pre-wrap; }
.confirm-options { display: grid; gap: 6px; margin: 12px 0 0; padding: 0; list-style: none; font-size: 14px; line-height: 1.7; color: var(--ink); }
.confirm-options li { position: relative; padding-left: 16px; }
.confirm-options li::before { content: ''; position: absolute; left: 3px; top: 0.72em; width: 5px; height: 5px; border-radius: 50%; background: var(--dim); }
.confirm-side :deep(.el-alert) { margin-top: 12px; border-radius: 14px; }
.decisions { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 10px; margin: 18px 0 0; }
.decisions .decision-btn { width: 100%; min-width: 0; height: 46px; margin: 0; padding-inline: 10px; border-radius: 12px; font-size: 14px; }
.decisions .decision-approve { grid-column: 1 / -1; height: 50px; border-radius: 999px; font-size: 15px; font-weight: 600; letter-spacing: 0.01em; }
.decisions .decision-approve:hover { filter: brightness(0.95); }
.decisions .decision-reject { color: var(--el-color-danger); background: transparent;
  box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--el-color-danger) 18%, var(--line)); font-weight: 500; }
.decisions .decision-reject:hover { color: var(--el-color-danger); background: var(--el-color-danger-light-9); filter: none; }
.decisions .decision-takeover { background: var(--soft); color: var(--ink); box-shadow: none; }
.decisions .decision-takeover:hover { background: var(--hover); filter: none; }
.reject-editor { grid-column: 1 / -1; display: grid; gap: 9px; }
.reject-editor small { font-size: 12px; line-height: 1.6; color: var(--muted); }
.reject-actions { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 10px; }
.reject-actions .el-button { width: 100%; height: 44px; margin: 0; }
.field-error { color: var(--el-color-danger); font-size: 13px; line-height: 1.6; }
.context { margin-top: 18px; padding-top: 14px; border-top: 1px solid var(--line); font-size: 13px; line-height: 1.7; color: var(--muted); }
.context summary { width: fit-content; cursor: pointer; padding: 2px 0; font-weight: 500; color: var(--muted); user-select: none; }
.context summary:hover { color: var(--ink); }
.context p { margin: 8px 0 0; }
.context p:first-of-type { color: var(--ink); font-weight: 500; white-space: pre-wrap; }
.approval-page :is(.state-actions, .alert-actions) .el-button { min-height: 42px; }
@media (max-width: 1020px) {
  .confirm-grid { grid-template-columns: minmax(0, 1fr); }
  .confirm-grid > * { width: 100%; }
  .confirm-side { position: static; padding: 20px; }
  .confirm-main { padding: 12px; }
}
@media (max-width: 700px) {
  .confirm-grid { gap: 12px; }
  .confirm-side { padding: 18px 16px; }
  .confirm-main { padding: 10px; }
  h2 { font-size: 19px; }
  .question-text { padding: 12px 14px; line-height: 1.7; }
  .shot-block :deep(.shot-stage) { max-height: min(46dvh, 420px); }
  .approval-page :is(.state-actions, .alert-actions) .el-button { min-height: 44px; }
}
.approval-scroll { display: contents; }
#mobile-decisions:empty { display: none; }
@media (max-width: 700px) {
  .approval-page { display: flex; flex-direction: column; height: 100%; min-height: 0; }
  .approval-page .run-header .run-title { flex: 1 1 auto; }
  .approval-page .run-header .run-title h1 { font-size: 17px; }
  .approval-page .run-header .console-actions { flex: 0 0 auto; flex-wrap: nowrap; gap: 4px; }
  .approval-scroll { display: block; flex: 1 1 0; overflow: auto; padding-bottom: 12px; }
  #mobile-decisions { order: 2; padding: 10px var(--gutter) max(10px, env(safe-area-inset-bottom)); background: var(--paper);
    border-top: 1px solid var(--line); max-height: 54%; overflow: auto; }
  .decisions { gap: 8px; margin: 0; }
  .decisions .decision-btn { height: 46px; padding: 0 5px; font-size: 14px; }
  .reject-actions .el-button { height: 44px; }
}
@media (max-width: 700px) and (max-height: 780px) {
  .approval-page .run-header { min-height: 54px; padding-block: 7px; }
  .confirm-side { padding: 14px; }
  .advice { font-size: 12px; }
}
</style>
