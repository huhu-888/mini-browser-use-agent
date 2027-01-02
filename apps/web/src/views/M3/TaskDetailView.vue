<template>
  <div class="task-detail-page" :class="{ 'theater-view': theater }">
    <header class="run-header">
      <div class="run-title">
        <router-link :to="{ name: 'tasks' }" aria-label="返回任务列表"><el-icon><ArrowLeft /></el-icon></router-link>
        <h1 :title="task?.title">
          <button v-if="screenWidth <= 700 && task && task.title.length > 7" type="button" class="expand-title"
            :aria-expanded="titleExpanded" @click="titleExpanded = !titleExpanded">
            {{ task.title }}
          </button>
          <template v-else>{{ task?.title || '任务详情' }}</template>
        </h1>
        <RunStatusTag v-if="run" :status="run.status" />
      </div>
      <div class="console-actions">
        <el-button :icon="Refresh" text aria-label="刷新" title="刷新" :loading="refreshing" :disabled="loading" @click="manualRefresh" />
        <el-button v-if="runId" class="replay-button" :icon="VideoPlay" aria-label="查看回放" title="查看回放"
          :loading="checkingReplay" @click="goReplay">
          <span class="replay-label">查看回放</span>
        </el-button>
        <ControlBar v-if="run" :status="run.status" :pending="pending" :show-rerun="!needsProfile" @stop="onStop"
          @takeover="onTakeover" @return-control="onReturnControl" @go-confirm="goConfirm" @rerun="onRerun" />
      </div>
    </header>
    <div v-if="loading && !task" class="skeleton-panel"><el-skeleton :rows="6" animated /></div>
    <div v-else-if="notFound" class="empty-panel">
      <div class="empty-title">任务不存在</div>
      <div class="empty-desc">{{ loadError || '该任务可能已被删除，或者你当前所在项目无权访问它。' }}</div>
      <el-button type="primary" plain @click="goList">返回任务列表</el-button>
    </div>
    <el-alert v-else-if="loadError && !task" type="error" :closable="false" show-icon :title="`任务详情加载失败：${loadError}`" class="detail-alert">
      <template #default>
        <div class="alert-actions">
          <el-button size="small" @click="manualRefresh">重试</el-button>
          <el-button size="small" text type="primary" @click="goList">返回任务列表</el-button>
        </div></template>
    </el-alert>
    <template v-else-if="task">
      <el-alert v-if="loadError" type="warning" :closable="false" show-icon :title="`状态刷新失败，正在自动重试：${loadError}`" class="detail-alert" />
      <el-alert v-if="needsProfile" type="warning" :closable="false" show-icon title="登录档案不可用，本次运行无法继续" class="detail-alert">
        <template #default>
          <div class="banner-body">
            <p class="banner-text">请先验证登录档案，再选择可用档案新建任务。原运行记录仍会保留。</p>
            <div class="banner-actions">
              <el-button size="small" type="primary" @click="goProfiles">查看登录档案</el-button>
              <el-button size="small" :disabled="pending.stop" @click="onRerun">重选并新建任务</el-button>
            </div>
          </div></template>
      </el-alert>
      <el-alert v-if="actionError" type="error" show-icon :title="actionError" class="detail-alert" @close="actionError = ''" />
      <div class="run-layout" :class="{ 'stage-wide': (focusStage || theater) && canFocus }"
        :style="{ '--inspect-width': panelWidth + 'px' }">
        <section v-if="(runStatus && isTerminalStatus(runStatus)) || needsProfile" class="result-wrap surface">
          <ResultPanel :profile-issue="needsProfile" :run="run" :artifacts="artifacts"
            :artifacts-loading="artifactsLoading" :artifacts-error="artifactsError"
            @retry-artifacts="loadArtifacts" />
        </section>
        <section v-else class="frame-panel">
          <div class="frame-container" :class="{ 'in-control': runStatus === 'WAITING_HUMAN' && sessionId }">
            <header class="browser-tools">
              <div class="stage-role">
                <StudioIcon :name="runStatus === 'WAITING_HUMAN' ? 'cursor' : 'monitor'" />
                {{ runStatus === 'WAITING_HUMAN' ? '人工接管' : '浏览器画面' }}
              </div>
              <div class="address" :title="'起始网址 · ' + startAddress">
                <span>起始网址</span>
                {{ startAddress }}
              </div>
              <div class="stage-actions">
                <button v-if="!theater" class="stage-zoom" :aria-pressed="focusStage"
                  :title="focusStage ? '恢复分栏' : '放大画面'" :aria-label="focusStage ? '恢复分栏' : '放大画面'"
                  @click="focusStage = !focusStage">
                  <el-icon><component :is="focusStage ? Expand : Fold" /></el-icon>
                </button>
                <button type="button" class="theater-button" :aria-pressed="theater"
                  :title="theater ? '退出沉浸模式' : '沉浸模式'" :aria-label="theater ? '退出沉浸模式' : '沉浸模式'"
                  @click="theater = !theater">
                  <el-icon><component :is="theater ? Close : FullScreen" /></el-icon>
                  <span v-if="theater">退出</span>
                </button>
              </div>
            </header>
            <SessionStage v-if="runStatus === 'WAITING_HUMAN' && sessionId" :key="sessionId"
              :session-id="sessionId" :show-control="false" :show-connect="false" :show-meta="false"
              :show-tip="false" :inert="pending.return || pending.stop" />
            <FrameViewer v-else :frame-url="frameUrl" :viewport="viewport" :state="frameState"
              :notice="frameNotice" :overlay-text="frameOverlay.text" :overlay-tone="frameOverlay.tone"
              :protocol-warning="frameProtocolWarning" :fps="fps" :last-frame-id="lastFrameId"
              :show-refresh="canRefreshFrame" :busy="frameBusy" :hint="frameHint"
              @rendered="frameStream.markRendered()" @failed="frameStream.markFailed()" @refresh="onRefreshFrame" />
            <div v-if="runStatus === 'WAITING_HUMAN' && sessionId" class="human-hint">
              <StudioIcon name="cursor" />
              连接后点击画面输入，完成后请归还控制
            </div>
          </div>
        </section>
        <PaneDivider v-if="!theater && !(focusStage && canFocus)" v-model="preferredWidth" reverse
          controls="run-inspector" class="inspect-divider" label="运行记录宽度" :min="292" :max="maxPanel"
          :initial="panelWidth" />
        <aside id="run-inspector" class="inspect surface">
          <el-tabs v-model="activeTab">
            <el-tab-pane label="步骤" name="steps">
              <StepBudget v-if="run && events.length" class="step-heading" title="执行记录" :used="run.stepsUsed" :max="run.maxSteps" />
              <p v-if="eventsErrorText" role="alert">{{ eventsErrorText }}</p>
              <p v-if="!run || !events.length">{{ frameSubtitle }}</p>
              <StepList v-else :events="events" :status="runStatus" :shots="artifacts" />
              <dl v-if="run">
                <template v-if="!events.length"><dt>已执行</dt><dd>{{ formatSteps(run.stepsUsed, run.maxSteps) }}</dd></template>
                <dt>耗时</dt>
                <dd>{{ formatDuration(run.durationMs) }}</dd>
                <dt>来源</dt>
                <dd>{{ taskSourceLabel(task.source) }}</dd>
              </dl>
              <strong>任务目标</strong>
              <p>{{ task.goal }}</p>
            </el-tab-pane>
            <el-tab-pane label="截图" name="shots">
              <template v-if="activeTab === 'shots' && run">
                <el-button text type="primary" :loading="artifactsLoading" @click="loadArtifacts"> 刷新截图 </el-button>
                <p v-if="artifactsError">{{ artifactsError }}</p>
                <p v-else-if="!artifacts.length && !artifactsLoading">暂时没有证据截图</p>
                <EvidenceScreenshot v-for="shot in artifacts" :key="run.runId + ':' + shot.seq" :run-id="run.runId"
                  :seq="shot.seq" :content-path="shot.contentPath"
                  :label="shot.step == null ? '证据截图' : '第 ' + shot.step + ' 步'" :file-name="shot.fileName"
                  :width="shot.width" :height="shot.height" :ts="shot.ts" />
              </template>
            </el-tab-pane>
            <el-tab-pane label="诊断" name="diagnostics">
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
                  <span class="meta-label">登录档案快照</span>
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
              <p>{{ eventsPolling ? '正在同步事件' : '事件同步已暂停' }}</p>
              <EventTimeline v-if="activeTab === 'diagnostics'" :key="runId ?? ''" :events="events"
                :loading="eventsLoading && !events.length" :error="eventsErrorText" height="430px" />
            </el-tab-pane>
          </el-tabs>
        </aside>
      </div></template>
  </div>
</template>
<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import StudioIcon from '@/components/StudioIcon.vue'
import StepBudget from './components/StepBudget.vue'
import PaneDivider from '@/components/PaneDivider.vue'
import { ArrowLeft, Close, Expand, Fold, FullScreen, Refresh, VideoPlay } from '@element-plus/icons-vue'
import EvidenceScreenshot from './components/EvidenceScreenshot.vue'
import StepList from './components/StepList.vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import type { RunArtifact, RunStatus } from '@contracts/types'
import { isAbortError } from '@/api/m3/http'
import { getReplaySummary } from '@/api/m3/runs'
import { readScreenshots } from '@/api/m3/artifacts'
import { confirmStop, useTaskMonitor } from './useTaskMonitor'
import { useFrameStream } from '@/composables/m3/useFrameStream'
import { useRunActions } from '@/composables/m3/useRunActions'
import RunStatusTag from './components/RunStatusTag.vue'
import FrameViewer from './components/FrameViewer.vue'
import SessionStage from '@/views/M2/SessionStage.vue'
import ControlBar from './components/ControlBar.vue'
import EventTimeline from './components/EventTimeline.vue'
import ResultPanel from './components/ResultPanel.vue'
import { formatDateTime, isReplayFinalizing, isTerminalStatus, formatSteps, formatDuration, taskSourceLabel } from './presentation'
import { actionErrorFeedback, apiErrorMessage } from './errorMessages'
const route = useRoute(), router = useRouter()
const taskId = computed<string>(() => String(route.params.id ?? '').trim())
const titleExpanded = ref(false), focusStage = ref(false), theater = ref(false)
const preferredWidth = ref<number>(), screenWidth = ref(window.innerWidth)
const maxPanel = computed(() => Math.min(520, Math.max(326, screenWidth.value - 795)))
const panelWidth = computed(() =>
  Math.min(maxPanel.value, preferredWidth.value ?? Math.round(Math.max(313, Math.min(401, screenWidth.value * 0.24)))))
function measureWidth() { screenWidth.value = window.innerWidth }
function leaveTheater(event: KeyboardEvent) {
  if (!theater.value || event.key !== 'Escape' || event.defaultPrevented ||
    Array.from(document.querySelectorAll('.el-overlay')).some((el) => el.getClientRects().length))
    return
  if (runStatus.value !== 'WAITING_HUMAN') theater.value = false
}
onMounted(() => {
  window.addEventListener('resize', measureWidth)
  window.addEventListener('keydown', leaveTheater)
})
onBeforeUnmount(() => {
  window.removeEventListener('resize', measureWidth)
  window.removeEventListener('keydown', leaveTheater)
})
watch(taskId, () => {
  titleExpanded.value = false
  focusStage.value = false
  theater.value = false
})
// 控制动作（takeover / return / stop 的 pending 状态，供按钮禁用与画面刷新按钮复用）
const actions = useRunActions()
const { pending } = actions
let unloading = false
const { task, run, runId, runStatus, loading, refreshing, loadError, notFound, actionError,
  goList, goProfiles, onRerun, fetchTask, manualRefresh, runEvents, eventsErrorText } = useTaskMonitor(taskId, {
  reset: resetForNewTask, refreshArtifacts: scheduleArtifactsRefresh })
const activeTab = ref('steps')
watch(taskId, () => { activeTab.value = 'steps' })
const sessionId = computed<string | null>(() => run.value?.sessionId ?? null)
const startAddress = computed(() => {
  try {
    const url = new URL(task.value?.startUrl ?? '')
    return url.host ? url.host + (url.pathname === '/' ? '' : url.pathname) : '—'
  } catch { return '—' }
})
const profileSnapshotText = computed<string>(() => {
  const t = task.value
  if (!t) return '—'
  if (t.profileId) {
    return t.profileVersion !== null && t.profileVersion !== undefined
      ? `${t.profileId} · v${t.profileVersion}（创建时快照）` : `${t.profileId}（创建时快照）`
  }
  return '未使用 Profile（匿名运行）'
})
const checkingReplay = ref(false)
let replayController: AbortController | null = null
watch([taskId, runId], () => replayController?.abort())
async function goReplay(): Promise<void> {
  const tid = taskId.value, rid = runId.value
  if (!tid || !rid || checkingReplay.value) return
  const abort = new AbortController()
  replayController = abort
  checkingReplay.value = true
  try {
    // run 进入终态后 M2 仍可能在写录像清单。
    if (isTerminalStatus(runStatus.value)) {
      for (let attempt = 0; attempt < 9; attempt++) {
        const summary = await getReplaySummary(rid, abort.signal)
        if (!isReplayFinalizing(summary)) break
        if (attempt === 8) { ElMessage.info('录像清单尚未就绪，请稍后再试。任务截图可在本页查看。'); return }
        await new Promise(resolve => window.setTimeout(resolve, 500))
        if (abort.signal.aborted) return
      }
    }
    if (!abort.signal.aborted && tid === taskId.value && rid === runId.value) {
      await router.push({ name: 'replay', params: { id: tid }, query: { runId: rid } })
    }
  } catch (err) { if (!abort.signal.aborted) ElMessage.warning(apiErrorMessage(err, '读取回放状态失败，请稍后重试')) } finally {
    checkingReplay.value = false
    replayController = null
  }
}
const { events, polling: eventsPolling, loading: eventsLoading, error: eventsError } = runEvents
// 配置异常会很快从 WAITING_CONFIG 收口为 STOPPED。
const needsProfile = computed(() => runStatus.value === 'WAITING_CONFIG' || run.value?.errorCode === 'LOGIN_REQUIRED' ||
  (runStatus.value === 'STOPPED' && events.value.some(e => e.type === 'run.waiting_config')))
const canFocus = computed(() => !!runStatus.value && !isTerminalStatus(runStatus.value) && !needsProfile.value)
const artifacts = ref<RunArtifact[]>([]), artifactsLoading = ref(false), artifactsError = ref('')
let artifactsController: AbortController | undefined, artifactsTimer: number | undefined
function scheduleArtifactsRefresh() {
  artifactsTimer ??= window.setTimeout(() => {
    artifactsTimer = undefined
    if (!unloading) void loadArtifacts()
  }, 500)
}
function cancelArtifacts() {
  window.clearTimeout(artifactsTimer)
  artifactsTimer = undefined
  artifactsController?.abort()
}
async function loadArtifacts() {
  const id = runId.value
  if (!id) return resetForNewTask()
  artifactsController?.abort()
  const abort = new AbortController()
  artifactsController = abort
  artifactsLoading.value = true
  artifactsError.value = ''
  try {
    const images = await readScreenshots(id, abort.signal)
    if (!abort.signal.aborted) artifacts.value = images
  } catch (err) {
    if (isAbortError(err) || abort.signal.aborted) return
    artifactsError.value = apiErrorMessage(err, '证据列表加载失败，请稍后重试')
  } finally { if (!abort.signal.aborted) artifactsLoading.value = false }
}
watch(runId, id => {
  resetForNewTask()
  if (id) void loadArtifacts()
})
// 实时帧流（WS ticket + 13 字节头 JPEG，全部封装在 useFrameStream）
const frameStream = useFrameStream(sessionId)
const { state: frameState, frameUrl, notice: frameNotice, protocolWarning: frameProtocolWarning, lastFrameId, fps, viewport } = frameStream
const frameBusy = computed<boolean>(() => pending.stop || pending.takeover || pending.return)
function isLiveFrameStatus(status: RunStatus | null): boolean { return status === 'RUNNING' }
function syncFrameMode(): void {
  const sid = sessionId.value, status = run.value?.status ?? null
  if (sid && isLiveFrameStatus(status)) {
    // live() 幂等：已在持续订阅时为空操作
    if (frameState.value !== 'live' && frameState.value !== 'connecting' && frameState.value !== 'reconnecting') {
      frameStream.live()
    }
    return
  }
  frameStream.pause()
}
watch([sessionId, runStatus], () => { syncFrameMode() })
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
  if (isLiveFrameStatus(status)) { frameStream.live(); return }
  if (status === 'WAITING_CONFIRM' && frameState.value !== 'connecting' && frameState.value !== 'live') {
    // 单次取一帧：展示后自动断开，不恢复自动刷新
    frameStream.refreshOnce()
  }
}
const frameOverlay = computed<{ text: string; tone: 'info' | 'success' | 'warning' | 'danger' }>(() => {
  const status = runStatus.value
  switch (status) {
    case 'WAITING_CONFIRM': return { text: '等待人工确认，自动刷新已暂停；可点击「刷新画面」获取当前画面', tone: 'warning' }
    case 'WAITING_CONFIG': return { text: '登录态不可用，本次运行不会自动继续；请重选后重新发起 run', tone: 'warning' }
    case 'SUCCEEDED': return { text: '运行已结束，可查看结果与证据截图', tone: 'info' }
    case 'FAILED': return { text: '任务失败，实时画面已停止，可在下方查看失败原因与证据截图', tone: 'danger' }
    case 'STOPPED': return { text: '任务已停止，实时画面已停止', tone: 'info' }
    default: return { text: '', tone: 'info' }
  }
})
const frameSubtitle = computed<string>(() => {
  const status = runStatus.value
  if (!run.value) return '暂无运行'
  switch (status) {
    case 'CREATED': return '任务已创建，尚未开始执行'
    case 'QUEUED': return '排队中，等待分配浏览器会话'
    case 'RUNNING': return 'Agent 执行中·实时画面'
    case 'WAITING_HUMAN': return '人工接管中'
    case 'WAITING_CONFIG': return '登录态不可用，画面已暂停'
    case 'WAITING_CONFIRM': return '等待人工确认，自动刷新已暂停'
    case 'SUCCEEDED': return '运行已结束'
    case 'FAILED': return '任务失败'
    case 'STOPPED': return '任务已停止'
    default: return '实时画面'
  }
})
const frameHint = computed<string>(() => {
  const status = runStatus.value
  if (status === 'WAITING_CONFIRM') return '确认期间不自动刷新画面，可点击「刷新画面」手动取一帧；处理完成后请到确认页批准或驳回。'
  if (status === 'WAITING_CONFIG') return '本次运行不会自动恢复；请到 Profile 页处理后，重选后重新发起 run。'
  if (status && isTerminalStatus(status)) return '运行已结束，实时画面不再订阅；完整过程可查看下方证据截图或前往回放页。'
  return sessionId.value ? '自动执行 · 只读画面，接管后可操作浏览器' : '浏览器会话建立后会自动显示实时画面。'
})
function handleActionError(err: unknown, fallback: string): void {
  const feedback = actionErrorFeedback(err, fallback, { notFoundFallback: '任务不存在或已被删除', refreshHint: '已为你刷新最新状态，请确认后重试。' })
  actionError.value = feedback.message
  if (feedback.refresh) void fetchTask(true)
}
async function onStop(): Promise<void> {
  const r = run.value
  if (!r || pending.stop || isTerminalStatus(r.status)) return
  if (!await confirmStop()) return
  actionError.value = ''
  try {
    if (r.runId !== runId.value || pending.stop) return
    const res = await actions.stop(r.runId)
    ElMessage.success(res?.status === 'STOPPED' ? '任务已停止' : '已受理停止请求，等待当前步骤结束')
  } catch (err) {
    handleActionError(err, '停止任务失败')
    return
  }
  await fetchTask(true)
}
const onTakeover = () => changeControl(true)
const onReturnControl = () => changeControl(false)
async function changeControl(takeover: boolean) {
  const r = run.value
  if (!r || (takeover ? pending.takeover : pending.return)) return
  if (r.status !== (takeover ? 'RUNNING' : 'WAITING_HUMAN')) {
    const reason = takeover ? '仅运行中的任务可以接管' : '当前不在人工接管状态，无法归还控制'
    actionError.value = reason + '；已为你刷新最新状态，请确认后重试。'
    await fetchTask(true)
    return
  }
  actionError.value = ''
  // 先释放只读帧流，避免旧订阅与人工画布争用首帧。
  if (takeover) frameStream.pause()
  try {
    const res = takeover ? await actions.takeover(r.runId) : await actions.returnControl(r.runId)
    ElMessage.success(takeover ? '已接管浏览器，点击画面即可操作' : '已归还控制权，Agent 将继续执行')
    if (!takeover && res && isTerminalStatus(res.status)) ElMessage.info('本次运行已结束')
  } catch (err) {
    if (takeover) syncFrameMode()
    return handleActionError(err, takeover ? '接管失败' : '归还控制失败')
  }
  await fetchTask(true)
  if (takeover) syncFrameMode()
}
function goConfirm(): void {
  const id = taskId.value
  if (!id) return
  void router.push({ name: 'approval', params: { id } })
}

function resetForNewTask(): void {
  cancelArtifacts()
  artifacts.value = []
  artifactsError.value = ''
  artifactsLoading.value = false
}
onBeforeUnmount(() => {
  unloading = true
  replayController?.abort()
  cancelArtifacts()
})
watch(canFocus, (allowed) => { if (!allowed) { theater.value = false; focusStage.value = false } })
</script>
<style scoped>
.banner-actions { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 8px; }
.banner-actions .el-button { margin: 0; }
.banner-text { margin: 4px 0 0; line-height: 1.7; }
.run-layout { display: grid; position: relative; --gap: clamp(16px, 1.8vw, 28px); gap: var(--gap);
  grid-template-columns: minmax(0, 1fr) var(--inspect-width); }
.frame-panel { min-width: 0; }
.frame-container { margin: auto; max-width: min(100%, max(600px, calc((100dvh - 250px) * 1.778))); background: var(--paper); border-radius: 18px;
  box-shadow: var(--rim), 0 14px 36px rgba(0, 0, 0, 0.06); overflow: hidden; }
.browser-tools, .stage-role, .stage-zoom, .human-hint, .step-heading { display: flex; align-items: center; gap: 8px; }
.browser-tools { display: grid; grid-template-columns: auto minmax(0, 1fr) auto; gap: 10px; min-height: 48px; padding: 9px 10px 9px 14px;
  border-bottom: 1px solid var(--line); background: var(--paper); }
.stage-role { font-size: 13px; font-weight: 600; letter-spacing: -0.005em; color: var(--ink); white-space: nowrap; }
.stage-role svg { width: 17px; height: 17px; flex: none; color: var(--action-text); }
.address { width: fit-content; max-width: 100%; min-width: 0; justify-self: center; padding: 5px 12px; border-radius: 999px; background: var(--soft);
  box-shadow: none; color: var(--muted); font-size: 12px; line-height: 1.5; text-align: center; overflow: hidden; text-overflow: ellipsis;
  white-space: nowrap; }
.address span { margin-right: 6px; color: var(--dim); }
.stage-actions { display: flex; align-items: center; gap: 2px; }
.stage-zoom, .theater-button { display: inline-flex; align-items: center; justify-content: center; gap: 4px; min-width: 34px; min-height: 34px; padding: 7px;
  border: none; border-radius: 999px; background: none; font-size: 16px; color: var(--muted); cursor: pointer;
  transition: background 0.16s ease, color 0.16s ease; }
.stage-zoom:hover, .theater-button:hover { background: var(--hover); color: var(--ink); }
.stage-zoom:focus-visible, .theater-button:focus-visible { outline: none; box-shadow: var(--focus-ring); }
.stage-zoom svg { width: 17px; }
.theater-button span { font-size: 13px; }
.in-control { box-shadow: 0 0 0 1px color-mix(in srgb, var(--el-color-warning) 42%, transparent), var(--rim), 0 14px 36px rgba(0, 0, 0, 0.06); }
.in-control .stage-role, .in-control .stage-role svg { color: var(--el-color-warning); }
.human-hint { justify-content: center; padding: 11px 16px; border-top: 1px solid color-mix(in srgb, var(--el-color-warning) 14%, var(--line));
  background: color-mix(in srgb, var(--el-color-warning) 7%, var(--paper)); color: var(--ink); font-size: 13px; line-height: 1.55; }
.human-hint :deep(svg) { width: 16px; height: 16px; flex: none; color: var(--el-color-warning); }
.in-control :deep(.session-stage) { box-shadow: none; border-radius: 0; }
.in-control :deep(.stage-bar) { padding-inline: 4px; }
.step-heading { margin: 6px 2px 13px; }
.inspect { min-width: 0; padding: 14px 16px 18px; container-type: inline-size; overflow-wrap: anywhere; }
.inspect p { margin: 0; color: var(--muted); font-size: 13px; line-height: 1.75; white-space: pre-wrap; }
.inspect dl { display: grid; grid-template-columns: 1fr 1fr; margin: 14px 0; padding: 12px 0; border-block: 1px solid var(--line); font-size: 13px;
  line-height: 2.15; }
.inspect dt, .meta-label { color: var(--muted); }
.inspect dd { margin: 0; text-align: right; font-weight: 500; color: var(--ink); overflow-wrap: anywhere; }
.meta-label { display: block; font-size: 12px; }
.meta-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(190px, 100%), 1fr)); gap: 12px 16px; margin-bottom: 14px; }
.meta-item { min-width: 0; }
.meta-wide { grid-column: 1 / -1; }
.meta-value { display: block; margin-top: 2px; color: var(--ink); font-size: 13px; font-weight: 500; line-height: 1.65; overflow-wrap: anywhere; }
.meta-value.mono { font-family: var(--mono); font-size: 12px; }
.inspect strong { display: block; margin: 4px 0 3px; color: var(--ink); font-size: 13px; font-weight: 600; }
.evidence-shot { margin-bottom: 12px; }
.meta-time, .meta-reason, .evidence-shot > span { color: var(--muted); font-size: 12px; line-height: 1.7; }
.meta-time, .meta-reason { margin: 0; }
.meta-time { font-variant-numeric: tabular-nums; }
.evidence-shot a { color: var(--action-text); font-weight: 500; text-decoration: none; }
.evidence-shot a:hover { text-decoration: underline; text-underline-offset: 2px; }
.result-wrap { min-width: 0; overflow-wrap: anywhere; padding: clamp(18px, 2vw, 30px); }
.frame-container :deep(.stage-canvas) { max-height: max(220px, calc(100dvh - 296px)); }
.frame-container :deep(.el-card__body) { padding: 9px; }
.inspect :deep(.el-tabs__nav-wrap::after), .inspect :deep(.el-tabs__active-bar) { display: none; }
.inspect :deep(.el-tabs__nav) { display: flex; float: none; width: 100%; gap: 3px; padding: 3px; background: var(--soft); border-radius: 12px; }
.inspect :deep(.el-tabs__item) { flex: 1; min-width: 0; padding: 0 !important; color: var(--muted); height: 34px; font-size: 13px; font-weight: 500; }
.inspect :deep(.el-tabs__item.is-active) { background: var(--paper); border-radius: 9px; color: var(--ink); font-weight: 600; box-shadow: var(--rim); }
.inspect.surface { padding: 14px 16px 18px; }
@media (min-width: 1051px) {
  .stage-wide { grid-template-columns: minmax(0, 1fr); }
  .stage-wide .inspect.surface { display: none; }
  .stage-wide .frame-container { max-width: min(100%, max(625px, calc((100dvh - 240px) * 1.778))); }
  .stage-wide .frame-container :deep(.stage-canvas) { max-height: max(240px, calc(100dvh - 260px)); }
  .result-wrap ~ .inspect.surface { position: sticky; top: calc(var(--nav-height) + 86px); align-self: start; }
  .inspect.surface { max-height: max(375px, calc(100dvh - 116px)); overflow-y: auto; scrollbar-width: thin; }
  .inspect :deep(.el-tabs__header) { position: sticky; top: -14px; background: var(--paper); z-index: 2; padding-block: 14px 10px; margin-block: -12px 7px; }
  .inspect :deep(.el-tabs__content) { overflow: visible; }
}
@media (max-width: 1050px) {
  .stage-zoom { display: none; }
  .run-layout { grid-template-columns: minmax(0, 1fr); }
  .run-layout > * { width: 100%; }
  .inspect.surface { padding: 16px; }
  .inspect-divider { display: none; }
  .address { max-width: 100%; }
}
.inspect-divider { right: calc(var(--inspect-width) + var(--gap) / 2 - 5px); }
.theater-view { position: fixed; inset: 0; z-index: 35; overflow: auto; background: var(--canvas); --nav-height: 0px; overscroll-behavior: contain; }
.theater-view .run-header { min-height: 60px; padding-block: 8px; margin-bottom: 0; background: color-mix(in srgb, var(--canvas) 90%, transparent); }
.theater-view .run-layout { margin: 10px 12px 8px; display: block; }
.theater-view .inspect { display: none; }
.theater-view .frame-container { max-width: min(100%, max(440px, calc((100dvh - 210px) * 1.7778))); }
.theater-view .frame-container :deep(.stage-canvas) { max-height: max(200px, calc(100dvh - 245px)); }
.theater-view .browser-tools { padding-block: 6px; }
@media (max-width: 700px) {
  .task-detail-page .run-header { flex-wrap: wrap; row-gap: 4px; padding-block: 6px; }
  .task-detail-page:has(.result-wrap) .replay-button .replay-label { display: inline; }
  .task-detail-page:has(.result-wrap) .replay-button { padding-inline: 12px; }
  .browser-tools { gap: 8px; min-height: 46px; padding: 7px 8px 7px 11px; }
  .stage-role { gap: 5px; font-size: 12px; }
  .address { padding: 5px 10px; }
  .address span { display: none; }
  .stage-zoom, .theater-button { min-width: 44px; min-height: 44px; padding: 10px; }
  .human-hint { justify-content: flex-start; gap: 6px; align-items: flex-start; padding: 10px 12px; font-size: 12px; line-height: 1.6; }
  .human-hint :deep(svg) { margin-top: 1px; width: 15px; height: 15px; }
  .result-wrap { padding: 18px 16px; }
  .replay-button { padding-inline: 0; min-width: 44px; }
  .replay-button .replay-label { display: none; }
  .inspect.surface { padding: 14px; }
}
@media (max-width: 410px) {
  .browser-tools { gap: 6px; padding: 6px 6px 6px 10px; }
  .stage-role { font-size: 12px; }
  .theater-button { min-width: 44px; min-height: 44px; padding: 10px; }
  .theater-button span { display: none; }
}
</style>
