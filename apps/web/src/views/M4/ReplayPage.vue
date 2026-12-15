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
          <strong>{{ manifest?.frames.length ?? frames.length }}</strong>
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
            :started-at="timelineStartedAt"
            :duration-ms="timelineDurationMs"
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
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import type {
  RecordingFrame,
  ReplaySummary,
  RunArtifact,
  TaskEvent,
} from '@contracts/types'
import {
  getAllArtifacts,
  getAllEvents,
  getAllRecordingFrames,
  getReplaySummary,
  getTask,
  readableError,
  replayStatusMeta,
} from './api'
import {
  eventOffsetMs,
  initialReplayEvent,
  nearestPrecedingIndex,
  RecordingManifestLoader,
  type RecordingManifest,
} from './timeline'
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
const manifest = ref<RecordingManifest | null>(null)
const events = ref<TaskEvent[]>([])
const artifacts = ref<RunArtifact[]>([])
const frames = ref<RecordingFrame[]>([])
const selectedSeq = ref<number | null>(null)
const selectedFrameIndex = ref(-1)
const manifestLoader = new RecordingManifestLoader()

const statusMeta = computed(() => {
  if (!summary.value) {
    return replayStatusMeta('DISABLED')
  }
  return replayStatusMeta(summary.value.replayStatus)
})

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
  return eventOffsetMs(selectedEvent.value, timelineStartedAt.value)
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

async function load(): Promise<void> {
  loading.value = true
  error.value = ''
  warnings.value = []
  summary.value = null
  manifest.value = null
  events.value = []
  artifacts.value = []
  frames.value = []
  selectedSeq.value = null
  selectedFrameIndex.value = -1

  try {
    manifestLoader.clear()
    if (!taskId.value) {
      throw new Error('URL 缺少 taskId')
    }

    let runId = explicitRunId.value
    if (!runId) {
      const task = await getTask(taskId.value)
      runId = task.currentRun?.runId ?? ''
      if (!runId) {
        emptyText.value = '该任务还没有 Run'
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

    if (summary.value.replayStatus === 'READY' && summary.value.run.sessionId) {
      if (summary.value.recording) {
        try {
          const loaded = await manifestLoader.load(summary.value.recording)
          manifest.value = loaded.manifest
          warnings.value.push(...loaded.warnings)
        } catch (reason) {
          warnings.value.push(
            `时间轴清单无效或加载失败：${readableError(reason)}`,
          )
        }
      } else {
        warnings.value.push('Recording 缺失，无法加载时间轴清单')
      }

      try {
        frames.value = await getAllRecordingFrames(summary.value.run.sessionId)
      } catch (reason) {
        warnings.value.push(`关键帧加载失败：${readableError(reason)}`)
      }
    }

    const initialEvent = initialReplayEvent(events.value, summary.value.run.failureSeq)
    if (initialEvent) {
      selectEvent(initialEvent)
    }
  } catch (reason) {
    error.value = readableError(reason)
  } finally {
    loading.value = false
  }
}

function selectEvent(event: TaskEvent): void {
  selectedSeq.value = event.seq
  if (frames.value.length === 0) {
    selectedFrameIndex.value = -1
    return
  }
  const offsetMs = eventOffsetMs(event, timelineStartedAt.value)
  if (offsetMs == null) {
    selectedFrameIndex.value = 0
    return
  }
  const index = nearestPrecedingIndex(frames.value, offsetMs)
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

watch([taskId, explicitRunId], load, { immediate: true })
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
