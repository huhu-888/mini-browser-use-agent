<template>
  <el-card class="timeline-card" shadow="never">
    <template #header>
      <div class="card-header">
        <span>事件时间轴</span>
        <el-tag size="small" type="info">{{ events.length }} 条</el-tag>
      </div>
    </template>

    <div
      v-if="events.length > 0"
      class="overview-track"
      aria-label="事件时间轴概览"
    >
      <span
        v-for="marker in markers"
        :key="marker.event.seq"
        class="overview-marker"
        :class="{
          selected: marker.event.seq === selectedSeq,
          failure: marker.event.seq === failureSeq,
        }"
        :style="{ left: `${marker.positionPercent}%` }"
        :title="`#${marker.event.seq} ${marker.event.type}`"
        @click="$emit('select', marker.event)"
      />
    </div>

    <el-scrollbar height="560px">
      <div v-if="events.length === 0" class="empty">
        <el-empty description="暂无事件" />
      </div>
      <section
        v-for="group in groups"
        :key="group.key"
        class="event-group"
      >
        <div class="group-title">
          {{ group.step == null ? 'Run 级事件' : `步骤 ${group.step}` }}
        </div>
        <button
          v-for="event in group.events"
          :key="event.seq"
          type="button"
          class="event-row"
          :class="{
            selected: event.seq === selectedSeq,
            failure: event.seq === failureSeq,
          }"
          @click="$emit('select', event)"
        >
          <span class="seq">#{{ event.seq }}</span>
          <span class="body">
            <span class="title">
              <span>{{ event.type }}</span>
              <el-tag v-if="event.seq === failureSeq" size="small" type="danger">失败</el-tag>
            </span>
            <span class="meta">
              <span v-if="event.action">{{ event.action }}</span>
              <span>{{ relativeTime(event.ts) }}</span>
              <span class="actor">{{ event.actor }}</span>
            </span>
          </span>
        </button>
      </section>
    </el-scrollbar>
  </el-card>
</template>

<script setup lang="ts">
import type { TaskEvent } from '@contracts/types'
import { computed } from 'vue'
import { formatOffset } from '../api'
import {
  buildTimelineMarkers,
  groupEventsByStep,
} from '../timeline'

const props = defineProps<{
  events: TaskEvent[]
  selectedSeq: number | null
  failureSeq?: number | null
  startedAt?: number | null
  durationMs?: number | null
}>()

defineEmits<{
  select: [event: TaskEvent]
}>()

const groups = computed(() => groupEventsByStep(props.events))
const markers = computed(() => buildTimelineMarkers(
  props.events,
  props.startedAt,
  props.durationMs,
))

function relativeTime(ts: number): string {
  if (props.startedAt == null) {
    return new Date(ts).toLocaleTimeString()
  }
  return formatOffset(Math.max(0, ts - props.startedAt))
}
</script>

<style scoped>
.timeline-card {
  height: 100%;
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.empty {
  padding-top: 80px;
}

.overview-track {
  position: relative;
  height: 28px;
  margin: 0 10px 12px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 14px;
  background: linear-gradient(
    90deg,
    var(--el-fill-color-lighter),
    var(--el-fill-color-light),
    var(--el-fill-color-lighter)
  );
}

.overview-marker {
  position: absolute;
  top: 50%;
  width: 9px;
  height: 9px;
  padding: 0;
  border: 2px solid #fff;
  border-radius: 50%;
  background: var(--el-color-primary);
  box-shadow: 0 0 0 1px var(--el-color-primary-light-5);
  cursor: pointer;
  transform: translate(-50%, -50%);
}

.overview-marker.selected {
  z-index: 2;
  width: 13px;
  height: 13px;
  background: var(--el-color-primary-dark-2);
}

.overview-marker.failure {
  z-index: 3;
  width: 15px;
  height: 15px;
  background: var(--el-color-danger);
  box-shadow: 0 0 0 2px var(--el-color-danger-light-5);
}

.event-group + .event-group {
  border-top: 1px solid var(--el-border-color-lighter);
}

.group-title {
  position: sticky;
  top: 0;
  z-index: 1;
  padding: 7px 10px;
  background: var(--el-fill-color-light);
  color: var(--el-text-color-secondary);
  font-size: 12px;
  font-weight: 600;
}

.event-row {
  width: 100%;
  display: flex;
  gap: 10px;
  padding: 12px 10px;
  border: 0;
  border-bottom: 1px solid var(--el-border-color-lighter);
  background: transparent;
  color: inherit;
  text-align: left;
  cursor: pointer;
}

.event-row:hover {
  background: var(--el-fill-color-light);
}

.event-row.selected {
  background: var(--el-color-primary-light-9);
  box-shadow: inset 3px 0 var(--el-color-primary);
}

.event-row.failure {
  background: var(--el-color-danger-light-9);
}

.seq {
  flex: 0 0 38px;
  color: var(--el-text-color-secondary);
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
}

.body {
  min-width: 0;
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: 5px;
}

.title,
.meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.title {
  color: var(--el-text-color-primary);
  font-size: 13px;
}

.step,
.meta {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.actor {
  margin-left: auto;
}
</style>
