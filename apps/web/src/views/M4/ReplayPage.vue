<template>
  <div class="replay-page">
    <header class="console-heading">
      <div class="console-actions">
        <router-link class="back-link" :to="{ name: 'task-detail', params: { id: taskId } }" aria-label="返回任务详情">
          ← 任务详情
        </router-link>
        <h1>任务回放</h1>
        <el-tag v-if="summary" :type="statusMeta.tag">{{ statusMeta.label }}</el-tag>
      </div>
      <el-button class="refresh-btn" :loading="loading" @click="load">刷新</el-button>
    </header>

    <div v-if="error || warnings.length > 0" class="notices">
      <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
      <el-alert
        v-for="warning in warnings"
        :key="warning"
        :title="warning"
        type="warning"
        :closable="false"
        show-icon
      />
    </div>

    <section
      v-if="loading && !summary"
      class="state-loading surface"
      aria-busy="true"
      aria-label="正在加载任务回放"
    >
      <el-skeleton animated :rows="6" />
    </section>

    <section
      v-else-if="!error && !summary"
      class="state-empty surface"
      aria-live="polite"
    >
      <span class="state-icon" aria-hidden="true">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
          <rect x="3" y="4.5" width="18" height="15" rx="3.5" />
          <path d="M10 9.2l4.6 2.8-4.6 2.8V9.2z" fill="currentColor" stroke="none" />
        </svg>
      </span>
      <h2 class="state-title">{{ emptyText }}</h2>
      <p class="state-desc">{{ emptyHint }}</p>
      <el-button type="primary" @click="load">重新加载</el-button>
    </section>

    <template v-if="summary">
      <div
        v-if="summary.replayStatus === 'RECORDING'"
        class="state-notice is-live"
        role="status"
      >
        <span class="notice-icon" aria-hidden="true">
          <span class="notice-live-dot" />
        </span>
        <div class="notice-copy">
          <p class="notice-title">{{ statusMeta.description }}</p>
          <p class="notice-desc">当前可查看事件，页面每 1 秒自动刷新；录制完成后将自动接上关键帧。</p>
        </div>
      </div>

      <div class="summary-strip" aria-label="回放摘要">
        <div class="metric">
          <span>任务状态</span>
          <strong>{{ statusLabel[summary.run.status] || summary.run.status }}</strong>
        </div>
        <div class="metric">
          <span>步骤</span>
          <strong>{{ summary.run.stepsUsed ?? 0 }} / {{ summary.run.maxSteps ?? '—' }}</strong>
        </div>
        <div class="metric">
          <span>关键帧</span>
          <strong>{{ manifest?.frames.length ?? 0 }}</strong>
        </div>
        <div class="metric">
          <span>事件 / 证据</span>
          <strong>{{ events.length }} / {{ artifacts.length }}</strong>
        </div>
      </div>

      <div class="replay-layout">
        <div class="replay-frame">
          <div
            v-if="replayUnavailable"
            class="replay-unavailable"
            :role="summary.replayStatus === 'FAILED' ? 'alert' : 'status'"
          >
            <span class="unavailable-mark" aria-hidden="true">
              <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
                <rect x="3" y="4.5" width="18" height="15" rx="3.5" />
                <path d="M10 9.2l4.6 2.8-4.6 2.8V9.2z" fill="currentColor" stroke="none" />
              </svg>
            </span>
            <p class="unavailable-title">{{ statusMeta.description }}</p>
            <p class="unavailable-desc">
              <template v-if="summary.replayStatus === 'FAILED'">
                {{ summary.recording?.errorMessage ? summary.recording.errorMessage + '。' : '' }}事件时间轴与证据仍可核对。
              </template>
              <template v-else>{{ frameEmptyText }}。事件时间轴与证据仍可核对。</template>
            </p>
            <router-link
              class="unavailable-action"
              :to="{ name: 'task-detail', params: { id: taskId } }"
            >
              返回任务详情
            </router-link>
          </div>
          <FrameViewer
            v-else
            :frame="currentFrame"
            :frame-index="selectedFrameIndex"
            :frame-count="manifest?.frames.length ?? 0"
            :can-previous="canPreviousFrame"
            :can-next="canNextFrame"
            :can-download="Boolean(currentFrame?.url)"
            :downloading="frameDownloading"
            :empty-text="frameEmptyText"
            :loading="framesLoading"
            @previous="selectPreviousFrame"
            @next="selectNextFrame"
            @download="downloadCurrentFrame"
            @frame-error="retryCurrentFrame"
          />
        </div>
        <div class="replay-events">
          <EventTimeline
            :events="events"
            :selected-seq="selectedEvent?.seq ?? null"
            :failure-seq="summary.run.failureSeq"
            :started-at="timelineStartedAt"
            :duration-ms="timelineDurationMs"
            @select="selectEvent"
          />
        </div>
        <div class="replay-detail">
          <EventDetail :event="selectedEvent" :artifact="selectedArtifact" :frame-offset="selectedFrameOffset" />
        </div>
      </div>
      <EvidenceList
        :artifacts="sortedArtifacts"
        :selected-key="selectedArtifact?.artifactKey ?? null"
        :downloading-key="downloadingArtifactKey || null"
        :started-at="timelineStartedAt"
        :empty-text="artifactEmptyText"
        @select="locateArtifact"
        @download="downloadArtifactFile"
      />
      <details class="ids">
        <summary>任务与运行编号</summary>
        <p>任务　{{ taskId }}</p>
        <p>运行　{{ activeRunId }}</p>
      </details>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import type {
  ReplaySummary,
  RunArtifact,
  TaskEvent,
} from '@contracts/types'
import {
  downloadArtifact,
  downloadFrameUrl,
  getAllArtifacts,
  getAllEvents,
  getArtifactsPage,
  getEventsPage,
  getRecordingFramesPage,
  getReplaySummary,
  getTask,
  readableError,
  replayStatusMeta,
} from './api'
import {
  artifactForEvent,
  eventAnchorOffsetMs,
  eventForArtifact,
  initialReplayEvent,
  nearestPrecedingIndex,
  RecordingManifestLoader,
  type RecordingManifest,
} from './timeline'
import { RecordingFrameUrlStore } from './frameUrls'
import { SerialPoller } from './polling'
import EventDetail from './components/EventDetail.vue'
import EvidenceList from './components/EvidenceList.vue'
import EventTimeline from './components/EventTimeline.vue'
import FrameViewer from './components/FrameViewer.vue'

const statusLabel: Record<string, string> = {
  CREATED: '已创建', QUEUED: '排队中', RUNNING: '运行中', WAITING_CONFIRM: '待确认',
  WAITING_HUMAN: '人工接管中', WAITING_CONFIG: '需重新配置', FAILED: '已失败',
  SUCCEEDED: '运行已结束', STOPPED: '已停止',
}
const route = useRoute()
const taskId = computed(() => {
  const value = route.params.id
  return Array.isArray(value) ? String(value[0] ?? '') : String(value ?? '')
})
const explicitRunId = computed(() => {
  const value = route.query.runId
  return typeof value === 'string' ? value : ''
})

const loading = ref(false)
const error = ref('')
const warnings = ref<string[]>([])
const emptyText = ref('没有可显示的运行记录')
const activeRunId = ref('')
const summary = ref<ReplaySummary | null>(null)
const manifest = ref<RecordingManifest | null>(null)
const events = ref<TaskEvent[]>([])
const artifacts = ref<RunArtifact[]>([])
const frameUrls = ref<Record<string, string>>({})
const framesLoading = ref(false)
const frameDownloading = ref(false)
const downloadingArtifactKey = ref('')
const selectedSeq = ref<number | null>(null)
const selectedFrameIndex = ref(-1)
const manifestLoader = new RecordingManifestLoader()
const frameStore = new RecordingFrameUrlStore(getRecordingFramesPage)
const frameRefreshAttempts = new Map<string, number>()
const poller = new SerialPoller(1_000, pollReplay)
let pollErrorWarned = false

const statusMeta = computed(() => {
  if (!summary.value) {
    return replayStatusMeta('DISABLED')
  }
  return replayStatusMeta(summary.value.replayStatus)
})

const replayUnavailable = computed(() => {
  const status = summary.value?.replayStatus
  return status === 'DISABLED' || status === 'NO_SESSION' || status === 'FAILED' || status === 'EXPIRED'
})

const emptyHint = computed(() => (emptyText.value === '该任务还没有运行记录'
  ? '任务开始运行后，这里会展示关键帧与事件时间轴。'
  : '可以重新加载，或返回任务详情确认运行状态。'))

const selectedEvent = computed(
  () => events.value.find(event => event.seq === selectedSeq.value) ?? null,
)

const timelineStartedAt = computed(
  () => manifest.value?.startedAt ?? summary.value?.recording?.startedAt,
)
const timelineDurationMs = computed(
  () => manifest.value?.durationMs ?? summary.value?.recording?.durationMs,
)

const selectedArtifact = computed(() => {
  // 同 seq 精确匹配优先；动作/观察事件回退到同 step 的证据产物（M3 的永久截图是独立的
  // artifact.screenshot 事件，按 seq 直接匹配会找不到）。
  return artifactForEvent(selectedEvent.value, artifacts.value)
})

const sortedArtifacts = computed(() =>
  [...artifacts.value].sort((left, right) => left.seq - right.seq),
)

const artifactEmptyText = computed(() =>
  summary.value?.replayStatus === 'RECORDING'
    ? '运行仍在进行，证据截图产生后会显示在这里'
    : '本次运行暂无可查看的证据截图',
)

const currentFrame = computed(() => {
  const frame = manifest.value?.frames[selectedFrameIndex.value]
  if (!frame) {
    return null
  }
  return {
    ...frame,
    url: frameUrls.value[frame.frameKey],
  }
})

const canPreviousFrame = computed(() => selectedFrameIndex.value > 0)
const canNextFrame = computed(
  () => selectedFrameIndex.value >= 0
    && selectedFrameIndex.value < (manifest.value?.frames.length ?? 0) - 1,
)

const selectedFrameOffset = computed(() => {
  if (!selectedEvent.value) {
    return null
  }
  return eventAnchorOffsetMs(selectedEvent.value, events.value, timelineStartedAt.value)
})

const frameEmptyText = computed(() => {
  switch (summary.value?.replayStatus) {
    case 'READY':
      return '本次录像没有关键帧'
    case 'RECORDING':
      return '关键帧仍在生成'
    case 'NO_SESSION':
      return '本次运行没有浏览器会话'
    case 'DISABLED':
      return '本次运行未启用录像'
    case 'FAILED':
      return '录像生成失败'
    case 'EXPIRED':
      return '录像已超过保留期'
    default:
      return '暂无关键帧'
  }
})

async function load(): Promise<void> {
  poller.stop()
  loading.value = true
  error.value = ''
  warnings.value = []
  summary.value = null
  manifest.value = null
  events.value = []
  artifacts.value = []
  frameUrls.value = {}
  frameDownloading.value = false
  downloadingArtifactKey.value = ''
  frameRefreshAttempts.clear()
  selectedSeq.value = null
  selectedFrameIndex.value = -1
  pollErrorWarned = false

  try {
    manifestLoader.clear()
    frameStore.clear()
    if (!taskId.value) {
      throw new Error('URL 缺少 taskId')
    }

    let runId = explicitRunId.value
    if (!runId) {
      const task = await getTask(taskId.value)
      runId = task.currentRun?.runId ?? ''
      if (!runId) {
        emptyText.value = '该任务还没有运行记录'
        return
      }
    }
    activeRunId.value = runId
    summary.value = await getReplaySummary(runId)

    const [eventResult, artifactResult] = await Promise.allSettled([
      getAllEvents(runId),
      getAllArtifacts(runId),
    ])

    if (eventResult.status === 'fulfilled') {
      events.value = eventResult.value
    } else {
      warnings.value.push(`事件时间轴加载失败：${readableError(eventResult.reason)}`)
    }

    if (artifactResult.status === 'fulfilled') {
      artifacts.value = artifactResult.value
    } else {
      warnings.value.push(`证据产物加载失败：${readableError(artifactResult.reason)}`)
    }

    if (summary.value.replayStatus === 'READY') {
      await loadReadyManifest(summary.value)
    }

    const initialEvent = initialReplayEvent(events.value, summary.value.run.failureSeq)
    if (initialEvent) {
      await selectEvent(initialEvent)
    }
    if (summary.value.replayStatus === 'RECORDING') {
      poller.start()
    }
  } catch (reason) {
    error.value = readableError(reason)
  } finally {
    loading.value = false
  }
}

async function loadReadyManifest(current: ReplaySummary): Promise<void> {
  if (manifest.value) {
    return
  }
  if (!current.run.sessionId) {
    return
  }
  if (!current.recording) {
    const warning = 'Recording 缺失，无法加载时间轴清单'
    if (!warnings.value.includes(warning)) {
      warnings.value.push(warning)
    }
    return
  }
  try {
    const loaded = await manifestLoader.load(current.recording)
    manifest.value = loaded.manifest
    for (const warning of loaded.warnings) {
      if (!warnings.value.includes(warning)) {
        warnings.value.push(warning)
      }
    }
  } catch (reason) {
    const warning = `时间轴清单无效或加载失败：${readableError(reason)}`
    if (!warnings.value.includes(warning)) {
      warnings.value.push(warning)
    }
  }
}

async function pollReplay(): Promise<boolean> {
  const runId = activeRunId.value
  if (!runId || summary.value?.replayStatus !== 'RECORDING') {
    return false
  }
  try {
    const next = await getReplaySummary(runId)
    if (runId !== activeRunId.value) {
      return false
    }
    summary.value = next
    await refreshIncremental(runId, next.replayStatus !== 'RECORDING')
    pollErrorWarned = false

    if (next.replayStatus === 'RECORDING') {
      return true
    }
    if (next.replayStatus === 'READY') {
      await loadReadyManifest(next)
      const target = selectedEvent.value
        ?? initialReplayEvent(events.value, next.run.failureSeq)
      if (target) {
        await selectEvent(target)
      }
    }
    return false
  } catch (reason) {
    if (!pollErrorWarned) {
      warnings.value.push(`回放自动刷新失败：${readableError(reason)}`)
      pollErrorWarned = true
    }
    return true
  }
}

async function refreshIncremental(runId: string, drain: boolean): Promise<void> {
  let eventCursor = lastSeq(events.value)
  let artifactCursor = lastSeq(artifacts.value)
  let continuePaging: boolean
  do {
    const previousEventCursor = eventCursor
    const previousArtifactCursor = artifactCursor
    const [eventPage, artifactPage] = await Promise.all([
      getEventsPage(runId, eventCursor),
      getArtifactsPage(runId, artifactCursor),
    ])
    if ((eventPage.hasMore && eventPage.nextAfterSeq <= previousEventCursor)
        || (artifactPage.hasMore && artifactPage.nextAfterSeq <= previousArtifactCursor)) {
      throw new Error('增量刷新分页游标没有前进')
    }
    events.value = mergeBySeq(events.value, eventPage.items)
    artifacts.value = mergeBySeq(artifacts.value, artifactPage.items)
    eventCursor = Math.max(eventCursor, eventPage.nextAfterSeq)
    artifactCursor = Math.max(artifactCursor, artifactPage.nextAfterSeq)
    continuePaging = drain && (eventPage.hasMore || artifactPage.hasMore)
  } while (continuePaging)
}

function lastSeq(items: readonly { seq: number }[]): number {
  return items.reduce((maximum, item) => Math.max(maximum, item.seq), 0)
}

function mergeBySeq<T extends { seq: number }>(current: readonly T[], incoming: readonly T[]): T[] {
  const bySeq = new Map<number, T>()
  for (const item of current) {
    bySeq.set(item.seq, item)
  }
  for (const item of incoming) {
    bySeq.set(item.seq, item)
  }
  return [...bySeq.values()].sort((left, right) => left.seq - right.seq)
}

async function selectEvent(event: TaskEvent): Promise<void> {
  selectedSeq.value = event.seq
  if (!manifest.value || manifest.value.frames.length === 0) {
    selectedFrameIndex.value = -1
    return
  }
  const offsetMs = eventAnchorOffsetMs(event, events.value, timelineStartedAt.value)
  if (offsetMs == null) {
    selectedFrameIndex.value = 0
    await ensureFramesAround(selectedFrameIndex.value)
    return
  }
  const index = nearestPrecedingIndex(manifest.value.frames, offsetMs)
  selectedFrameIndex.value = index >= 0 ? index : 0
  await ensureFramesAround(selectedFrameIndex.value)
}

async function locateArtifact(artifact: RunArtifact): Promise<void> {
  const target = eventForArtifact(artifact, events.value)
  if (target) {
    await selectEvent(target)
  }
}

async function downloadArtifactFile(artifact: RunArtifact): Promise<void> {
  if (downloadingArtifactKey.value) {
    return
  }
  downloadingArtifactKey.value = artifact.artifactKey
  try {
    await downloadArtifact(artifact)
  } catch (reason) {
    ElMessage.error(readableError(reason))
  } finally {
    downloadingArtifactKey.value = ''
  }
}

async function downloadCurrentFrame(): Promise<void> {
  const frame = currentFrame.value
  if (!frame?.url || frameDownloading.value) {
    return
  }
  frameDownloading.value = true
  try {
    await downloadFrameUrl(frame.url, `frame-${String(frame.offsetMs).padStart(9, '0')}.jpg`)
  } catch (reason) {
    ElMessage.error(readableError(reason))
  } finally {
    frameDownloading.value = false
  }
}

function selectPreviousFrame(): void {
  if (canPreviousFrame.value) {
    selectedFrameIndex.value--
    void ensureFramesAround(selectedFrameIndex.value)
  }
}

function selectNextFrame(): void {
  if (canNextFrame.value) {
    selectedFrameIndex.value++
    void ensureFramesAround(selectedFrameIndex.value)
  }
}

async function ensureFramesAround(index: number): Promise<void> {
  const recording = summary.value?.recording
  const sessionId = summary.value?.run.sessionId
  if (!manifest.value || !recording || !sessionId || index < 0) {
    return
  }
  framesLoading.value = true
  try {
    const result = await frameStore.ensureAround(
      sessionId,
      manifest.value.frames,
      index,
    )
    frameUrls.value = frameStore.snapshot()
    for (const warning of result.warnings) {
      if (!warnings.value.includes(warning)) {
        warnings.value.push(warning)
      }
    }
  } catch (reason) {
    const warning = `关键帧 URL 获取失败：${readableError(reason)}`
    if (!warnings.value.includes(warning)) {
      warnings.value.push(warning)
    }
  } finally {
    framesLoading.value = false
  }
}

async function retryCurrentFrame(): Promise<void> {
  const frame = currentFrame.value
  if (!frame || !manifest.value) {
    return
  }
  const attempts = frameRefreshAttempts.get(frame.frameKey) ?? 0
  if (attempts >= 2) {
    const warning = `关键帧重新取址后仍无法加载：${frame.frameKey}`
    if (!warnings.value.includes(warning)) {
      warnings.value.push(warning)
    }
    return
  }
  frameRefreshAttempts.set(frame.frameKey, attempts + 1)
  frameStore.invalidateAround(manifest.value.frames, selectedFrameIndex.value)
  frameUrls.value = frameStore.snapshot()
  await ensureFramesAround(selectedFrameIndex.value)
}

watch([taskId, explicitRunId], load, { immediate: true })
onBeforeUnmount(() => poller.stop())
</script>

<style scoped>
.replay-page {
  display: flex;
  flex-direction: column;
  gap: 18px;
  min-width: 0;
}
.console-heading {
  margin: 0;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px 12px;
}
.refresh-btn:not(.is-link, .is-text) {
  flex: none;
  margin-left: auto;
  --el-button-bg-color: var(--paper);
  --el-button-hover-bg-color: color-mix(in srgb, var(--ink) 5%, var(--paper));
  --el-button-active-bg-color: color-mix(in srgb, var(--ink) 9%, var(--paper));
  --el-button-border-color: transparent;
  --el-button-hover-border-color: transparent;
  --el-button-text-color: var(--ink);
  --el-button-hover-text-color: var(--ink);
  background: var(--paper);
  border-color: transparent;
  color: var(--ink);
  box-shadow: 0 0 0 1px var(--line), 0 1px 2px rgba(0, 0, 0, 0.03);
}
.refresh-btn:not(.is-disabled):hover {
  background: color-mix(in srgb, var(--ink) 5%, var(--paper));
}
.console-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  row-gap: 8px;
  min-width: 0;
}
.back-link {
  display: inline-flex;
  align-items: center;
  min-height: 32px;
  margin-left: -4px;
  padding: 4px 10px 4px 8px;
  border-radius: var(--radius-pill);
  color: var(--action-text);
  font-size: 13px;
  font-weight: 500;
  line-height: 1.4;
  white-space: nowrap;
  transition: background-color 0.18s var(--ease-out);
}
.back-link:hover {
  background: var(--action-soft);
}
.notices {
  display: grid;
  gap: 10px;
}
.notices :deep(.el-alert) {
  border-radius: var(--radius-md);
}
.state-loading {
  padding: 30px 26px;
}
.state-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: 56px 24px 60px;
  text-align: center;
}
.state-icon {
  display: grid;
  place-items: center;
  width: 56px;
  height: 56px;
  margin-bottom: 16px;
  border-radius: 50%;
  background: var(--action-soft);
  color: var(--action-text);
}
.state-icon svg {
  width: 26px;
  height: 26px;
}
.state-title {
  margin: 0;
  color: var(--ink);
  font-size: 19px;
  font-weight: 600;
  line-height: 1.4;
  letter-spacing: 0;
}
.state-desc {
  max-width: 340px;
  margin: 8px 0 22px;
  color: var(--muted);
  font-size: 13px;
  line-height: 1.6;
}
.state-notice {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 13px 16px;
  border-radius: var(--radius-md);
  background: var(--paper);
  box-shadow: inset 0 0 0 1px var(--line);
}
.state-notice.is-live {
  background: color-mix(in srgb, var(--action) 5%, var(--paper));
  box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--action) 14%, transparent);
}
.state-notice.is-warning {
  background: color-mix(in srgb, var(--el-color-warning) 6%, var(--paper));
  box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--el-color-warning) 18%, transparent);
}
.state-notice.is-danger {
  background: color-mix(in srgb, var(--el-color-danger) 6%, var(--paper));
  box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--el-color-danger) 18%, transparent);
}
.notice-icon {
  flex: none;
  display: grid;
  place-items: center;
  width: 32px;
  height: 32px;
  border-radius: 50%;
  background: var(--soft);
  color: var(--muted);
}
.notice-icon svg {
  width: 18px;
  height: 18px;
}
.state-notice.is-live .notice-icon {
  background: var(--action-soft);
  color: var(--action-text);
}
.state-notice.is-warning .notice-icon {
  background: color-mix(in srgb, var(--el-color-warning) 12%, var(--paper));
  color: var(--el-color-warning);
}
.state-notice.is-danger .notice-icon {
  background: color-mix(in srgb, var(--el-color-danger) 12%, var(--paper));
  color: var(--el-color-danger);
}
.notice-copy {
  min-width: 0;
  padding-top: 1px;
}
.notice-title {
  margin: 0;
  color: var(--ink);
  font-size: 14px;
  font-weight: 600;
  line-height: 1.45;
  letter-spacing: 0;
}
.notice-desc {
  margin: 2px 0 0;
  color: var(--muted);
  font-size: 13px;
  line-height: 1.55;
}
.notice-live-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--action);
  box-shadow: 0 0 0 4px color-mix(in srgb, var(--action) 18%, transparent);
  animation: v7-live-pulse 1.8s ease-in-out infinite;
}
@keyframes v7-live-pulse {
  0%,
  100% {
    opacity: 1;
  }
  50% {
    opacity: 0.45;
  }
}
.summary-strip {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px 24px;
  padding: 13px 2px;
  border-top: 1px solid var(--line);
  border-bottom: 1px solid var(--line);
}
.metric {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}
.metric span {
  color: var(--muted);
  font-size: 12px;
  line-height: 1.4;
  letter-spacing: 0;
}
.metric strong {
  color: var(--ink);
  font-size: 15px;
  font-weight: 600;
  line-height: 1.35;
  letter-spacing: 0;
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}
.ids {
  padding: 0 2px;
  color: var(--muted);
  font-size: 12.5px;
  overflow-wrap: anywhere;
}
.ids summary {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-height: 32px;
  color: var(--muted);
  font-weight: 500;
  list-style: none;
  cursor: pointer;
}
.ids summary::-webkit-details-marker {
  display: none;
}
.ids summary::marker {
  content: '';
}
.ids summary::before {
  content: '';
  width: 6px;
  height: 6px;
  margin-left: 2px;
  border-right: 1.5px solid currentColor;
  border-bottom: 1.5px solid currentColor;
  transform: rotate(-45deg);
  transition: transform 0.2s var(--ease-out);
}
.ids[open] summary::before {
  transform: rotate(45deg);
}
.ids p {
  margin: 6px 0 0;
  padding: 8px 12px;
  border-radius: 10px;
  background: var(--soft);
  color: var(--muted);
  font-family: var(--mono);
  font-size: 12px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}
.ids p + p {
  margin-top: 4px;
}
.replay-unavailable {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  padding: 36px 24px 32px;
  border-radius: var(--radius-md);
  background: var(--soft);
  box-shadow: inset 0 0 0 1px var(--line);
  text-align: center;
}
.unavailable-mark {
  display: grid;
  place-items: center;
  width: 44px;
  height: 44px;
  margin-bottom: 4px;
  border-radius: 50%;
  background: var(--paper);
  color: var(--muted);
}
.unavailable-mark svg {
  width: 22px;
  height: 22px;
}
.unavailable-title {
  margin: 0;
  color: var(--ink);
  font-size: 15px;
  font-weight: 600;
  line-height: 1.45;
  letter-spacing: 0;
}
.unavailable-desc {
  max-width: 360px;
  margin: 0;
  color: var(--muted);
  font-size: 13px;
  line-height: 1.6;
}
.unavailable-action {
  display: inline-flex;
  align-items: center;
  min-height: 36px;
  margin-top: 10px;
  padding: 0 16px;
  border-radius: var(--radius-pill);
  background: var(--paper);
  box-shadow: inset 0 0 0 1px var(--line);
  color: var(--action-text);
  font-size: 13px;
  font-weight: 600;
  text-decoration: none;
  transition: background-color 0.16s var(--ease-out);
}
.unavailable-action:hover {
  background: var(--action-soft);
}
.replay-layout {
  display: grid;
  grid-template-columns: minmax(0, 1fr) clamp(320px, 28vw, 400px);
  gap: 20px;
  align-items: start;
}
.replay-layout > * {
  min-width: 0;
  overflow-wrap: anywhere;
}
.replay-events {
  grid-area: 1 / 2 / 3;
  position: sticky;
  top: 24px;
  align-self: start;
}
@media (max-width: 1110px) {
  .replay-layout {
    grid-template-columns: minmax(0, 1fr);
    gap: 18px;
  }
  .replay-events {
    grid-area: auto;
    position: static;
  }
  .summary-strip {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 10px 20px;
  }
}
@media (max-width: 820px) {
  .replay-page {
    gap: 16px;
  }
  .summary-strip {
    padding: 12px 2px;
  }
  .state-loading {
    padding: 22px 18px;
  }
  .state-empty {
    padding: 40px 18px 44px;
  }
  .state-notice {
    padding: 12px 14px;
  }
  .notice-icon {
    width: 30px;
    height: 30px;
  }
  .ids p {
    padding: 8px 10px;
  }
}
@media (max-width: 700px) {
  .replay-page .console-heading :deep(.el-button) {
    min-height: 44px;
  }
  .back-link {
    min-height: 44px;
    padding: 4px 12px 4px 8px;
  }
  .ids summary {
    min-height: 44px;
  }
  .replay-page .state-empty :deep(.el-button) {
    min-height: 44px;
  }
  .unavailable-action {
    min-height: 44px;
  }
}
@media (prefers-reduced-motion: reduce) {
  .notice-live-dot {
    animation: none;
  }
}
</style>
