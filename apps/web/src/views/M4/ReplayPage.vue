<template>
  <div class="replay-page">
    <div class="page-header">
      <div>
        <h2>任务回放</h2>
        <div class="subline">
          <span v-if="activeRunId">Run {{ activeRunId }}</span>
          <span v-else>等待解析 Run</span>
          <span v-if="taskId">Task {{ taskId }}</span>
        </div>
      </div>
      <div class="header-actions">
        <el-tag
          v-if="summary"
          :type="statusMeta.tag"
          effect="dark"
        >
          {{ statusMeta.label }}
        </el-tag>
        <el-button :loading="loading" @click="load">刷新</el-button>
      </div>
    </div>

    <el-alert
      v-if="error"
      :title="error"
      type="error"
      :closable="false"
      show-icon
    />

    <template v-if="!loading && !error && !summary">
      <el-empty :description="emptyText">
        <el-button type="primary" @click="load">重新加载</el-button>
      </el-empty>
    </template>

    <template v-if="summary">
      <el-alert
        v-if="summary.replayStatus !== 'READY'"
        :title="statusMeta.description"
        :type="summary.replayStatus === 'FAILED' ? 'error' : 'warning'"
        :closable="false"
        show-icon
      >
        <template #default>
          <span v-if="summary.replayStatus === 'FAILED'">
            {{ summary.recording?.errorMessage ?? 'Recording 生成失败' }}
          </span>
          <span v-else-if="summary.replayStatus === 'RECORDING'">
            当前可查看事件，录制完成后再刷新即可播放关键帧。
          </span>
          <span v-else>
            回放区不可用，但仍保留 Run 与事件审计信息。
          </span>
        </template>
      </el-alert>

      <el-alert
        v-for="warning in warnings"
        :key="warning"
        :title="warning"
        type="warning"
        :closable="false"
        show-icon
      />

      <div class="summary-strip">
        <div class="metric">
          <span>Run 状态</span>
          <strong>{{ summary.run.status }}</strong>
        </div>
        <div class="metric">
          <span>步骤</span>
          <strong>{{ summary.run.stepsUsed ?? 0 }} / {{ summary.run.maxSteps ?? '—' }}</strong>
        </div>
        <div class="metric">
          <span>关键帧</span>
          <strong>{{ frames.length }}</strong>
        </div>
        <div class="metric">
          <span>事件 / 证据</span>
          <strong>{{ events.length }} / {{ artifacts.length }}</strong>
        </div>
      </div>

      <el-row :gutter="16">
        <el-col :xs="24" :xl="10">
          <FrameViewer
            :frame="currentFrame"
            :frame-index="selectedFrameIndex"
            :frame-count="frames.length"
            :can-previous="canPreviousFrame"
            :can-next="canNextFrame"
            :empty-text="frameEmptyText"
            @previous="selectPreviousFrame"
            @next="selectNextFrame"
          />
        </el-col>
        <el-col :xs="24" :xl="9">
          <EventTimeline
            :events="events"
            :selected-seq="selectedEvent?.seq ?? null"
            :failure-seq="summary.run.failureSeq"
            :started-at="summary.recording?.startedAt"
            @select="selectEvent"
          />
        </el-col>
        <el-col :xs="24" :xl="5">
          <EventDetail
            :event="selectedEvent"
            :artifact="selectedArtifact"
            :frame-offset="selectedFrameOffset"
          />
        </el-col>
      </el-row>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import type {
  RecordingFrame,
  ReplaySummary,
  RunArtifact,
  TaskEvent,
} from '@contracts/types'
import { isAbortError } from '@/api/client'
import {
  getAllArtifacts,
  getAllEvents,
  getAllRecordingFrames,
  getReplaySummary,
  getTask,
  nearestPrecedingFrame,
  readableError,
  replayStatusMeta,
  toRecordingOffset,
} from './api'
import EventDetail from './components/EventDetail.vue'
import EventTimeline from './components/EventTimeline.vue'
import FrameViewer from './components/FrameViewer.vue'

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
const emptyText = ref('没有可显示的 Run')
const activeRunId = ref('')
const summary = ref<ReplaySummary | null>(null)
const events = ref<TaskEvent[]>([])
const artifacts = ref<RunArtifact[]>([])
const frames = ref<RecordingFrame[]>([])
const selectedSeq = ref<number | null>(null)
const selectedFrameIndex = ref(-1)

const statusMeta = computed(() => {
  if (!summary.value) {
    return replayStatusMeta('DISABLED')
  }
  return replayStatusMeta(summary.value.replayStatus)
})

const selectedEvent = computed(
  () => events.value.find(event => event.seq === selectedSeq.value) ?? null,
)

const selectedArtifact = computed(() => {
  if (!selectedEvent.value) {
    return null
  }
  return artifacts.value.find(item => item.seq === selectedEvent.value?.seq) ?? null
})

const currentFrame = computed(
  () => frames.value[selectedFrameIndex.value] ?? null,
)

const canPreviousFrame = computed(() => selectedFrameIndex.value > 0)
const canNextFrame = computed(
  () => selectedFrameIndex.value >= 0
    && selectedFrameIndex.value < frames.value.length - 1,
)

const selectedFrameOffset = computed(() => {
  if (!selectedEvent.value) {
    return null
  }
  return toRecordingOffset(selectedEvent.value, summary.value?.recording?.startedAt)
})

const frameEmptyText = computed(() => {
  switch (summary.value?.replayStatus) {
    case 'READY':
      return '本次录像没有关键帧'
    case 'RECORDING':
      return '关键帧仍在生成'
    case 'NO_SESSION':
      return '该 Run 没有浏览器会话'
    case 'DISABLED':
      return '该 Run 未启用录像'
    case 'FAILED':
      return 'Recording 生成失败'
    case 'EXPIRED':
      return '录像已超过保留期'
    default:
      return '暂无关键帧'
  }
})

/**
 * 竞态控制：
 *  - 每次 load（含刷新、任务/runId 切换）都会先取消上一轮并递增 requestSeq；
 *  - 每个 await 之后都用 isStale(seq) 判断，只允许最新一轮请求写状态，慢响应不会覆盖新选择的任务；
 *  - AbortController 传给底层 fetch，让被取代/卸载后的请求尽快结束；
 *  - 卸载时 disposed=true 并取消在途请求，之后任何回调都不再写响应式状态。
 * 本页当前没有轮询定时器（只有 watch 触发的一次性加载）；若后续加入轮询，需在 cancelPending/onBeforeUnmount 中同样清理定时器。
 */
let requestSeq = 0
let disposed = false
let activeController: AbortController | null = null

function isStale(seq: number): boolean {
  return disposed || seq !== requestSeq
}

function cancelPending(): void {
  requestSeq += 1
  if (activeController) {
    activeController.abort()
    activeController = null
  }
}

/** 切换任务/切换 runId/重新加载前清空上一份回放的全部可见状态与选择 */
function resetReplayState(): void {
  loading.value = false
  error.value = ''
  warnings.value = []
  emptyText.value = '没有可显示的 Run'
  activeRunId.value = ''
  summary.value = null
  events.value = []
  artifacts.value = []
  frames.value = []
  selectedSeq.value = null
  selectedFrameIndex.value = -1
}

async function load(): Promise<void> {
  cancelPending()
  const seq = requestSeq
  const controller = new AbortController()
  activeController = controller
  const signal = controller.signal

  resetReplayState()
  loading.value = true

  try {
    const currentTaskId = taskId.value
    if (!currentTaskId) {
      throw new Error('URL 缺少 taskId')
    }

    let runId = explicitRunId.value
    if (!runId) {
      const task = await getTask(currentTaskId, signal)
      if (isStale(seq)) return
      runId = task.currentRun?.runId ?? ''
      if (!runId) {
        emptyText.value = '该任务还没有 Run'
        return
      }
    }
    activeRunId.value = runId
    const nextSummary = await getReplaySummary(runId, signal)
    if (isStale(seq)) return
    // 归属校验：只展示当前任务/当前 run 的数据，避免错误归属的响应被渲染
    if (nextSummary.run.runId !== runId) {
      throw new Error(
        `回放摘要归属不一致：请求 Run ${runId}，响应为 ${String(nextSummary.run.runId)}`,
      )
    }
    if (nextSummary.run.taskId !== currentTaskId) {
      throw new Error(`该 Run 不属于当前任务：${runId}`)
    }
    summary.value = nextSummary

    const [eventResult, artifactResult] = await Promise.allSettled([
      getAllEvents(runId, signal),
      getAllArtifacts(runId, signal),
    ])
    if (isStale(seq)) return

    if (eventResult.status === 'fulfilled') {
      events.value = eventResult.value
    } else if (!isAbortError(eventResult.reason)) {
      warnings.value.push(`事件时间轴加载失败：${readableError(eventResult.reason)}`)
    }

    if (artifactResult.status === 'fulfilled') {
      artifacts.value = artifactResult.value
    } else if (!isAbortError(artifactResult.reason)) {
      warnings.value.push(`证据产物加载失败：${readableError(artifactResult.reason)}`)
    }

    if (summary.value.replayStatus === 'READY' && summary.value.run.sessionId) {
      try {
        const nextFrames = await getAllRecordingFrames(summary.value.run.sessionId, signal)
        if (isStale(seq)) return
        frames.value = nextFrames
      } catch (reason) {
        if (isStale(seq) || isAbortError(reason)) return
        warnings.value.push(`关键帧加载失败：${readableError(reason)}`)
      }
    }
    if (isStale(seq)) return

    const failureSeq = summary.value.run.failureSeq
    const initialEvent = failureSeq == null
      ? events.value[0]
      : events.value.find(event => event.seq === failureSeq) ?? events.value[0]
    if (initialEvent) {
      selectEvent(initialEvent)
    }
  } catch (reason) {
    // 被新一轮请求取代、或组件已卸载导致的 abort 不写状态、不报错
    if (isStale(seq) || isAbortError(reason)) return
    error.value = readableError(reason)
  } finally {
    // 只有最新一轮请求才有资格结束 loading 状态
    if (seq === requestSeq && !disposed) {
      loading.value = false
    }
    if (activeController === controller) {
      activeController = null
    }
  }
}

function selectEvent(event: TaskEvent): void {
  selectedSeq.value = event.seq
  if (frames.value.length === 0) {
    selectedFrameIndex.value = -1
    return
  }
  const offsetMs = toRecordingOffset(event, summary.value?.recording?.startedAt)
  if (offsetMs == null) {
    selectedFrameIndex.value = 0
    return
  }
  const index = nearestPrecedingFrame(frames.value, offsetMs)
  selectedFrameIndex.value = index >= 0 ? index : 0
}

function selectPreviousFrame(): void {
  if (canPreviousFrame.value) {
    selectedFrameIndex.value--
  }
}

function selectNextFrame(): void {
  if (canNextFrame.value) {
    selectedFrameIndex.value++
  }
}

watch([taskId, explicitRunId], () => {
  // 任务或 runId 变化：load 内部会同步取消旧请求并重置 activeRunId/摘要/事件/帧/选择
  void load()
}, { immediate: true })

onBeforeUnmount(() => {
  disposed = true
  cancelPending()
})
</script>

<style scoped>
.replay-page {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.page-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}

.page-header h2 {
  margin: 0;
  font-size: 22px;
}

.subline {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  margin-top: 6px;
  color: var(--el-text-color-secondary);
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
}

.header-actions {
  display: flex;
  align-items: center;
  gap: 10px;
}

.summary-strip {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
}

.metric {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 14px 16px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  background: var(--el-bg-color);
}

.metric span {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.metric strong {
  overflow: hidden;
  color: var(--el-text-color-primary);
  font-size: 16px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

@media (max-width: 900px) {
  .summary-strip {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
