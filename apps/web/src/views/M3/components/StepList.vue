<template>
  <ol v-if="steps.length" class="step-list">
    <li v-for="item in steps" :key="item.key" :class="{ current: item.active, expanded: expanded === item.key }">
      <button
        type="button"
        class="step-row"
        :aria-expanded="expanded === item.key"
        :title="expanded === item.key ? '收起步骤' : '展开步骤'"
        @click="expanded = expanded === item.key ? '' : item.key"
      >
        <span
          v-if="item.success"
          class="marker observed"
          role="img"
          :aria-label="'第 ' + item.step + ' 步执行成功'"
        >
          <el-icon><Check /></el-icon>
        </span>
        <span
          v-else-if="item.failed"
          class="marker failed"
          role="img"
          :aria-label="'第 ' + item.step + ' 步执行失败'"
        >
          <el-icon><Close /></el-icon>
        </span>
        <span v-else class="marker">{{ item.step }}</span>
        <strong>{{ item.label }}</strong>
        <el-icon v-if="item.shot" class="has-shot" title="有截图"><Camera /></el-icon>
        <time :title="formatDateTime(item.start.ts)">{{ formatClock(item.start.ts) }}</time>
        <el-icon class="chevron"><ArrowRight /></el-icon>
      </button>
      <div v-if="expanded === item.key" class="step-detail">
        <div class="detail-head">
          <b>第 {{ item.step }} 步</b>
          <span>
            {{ item.success ? '已成功' : item.failed ? '执行失败' : item.active ? '等待观测' : '暂无执行结论' }}
          </span>
          <span v-if="item.duration != null">动作至观测 {{ formatDuration(item.duration) }}</span>
        </div>
        <p v-if="item.observation?.errorMessage">{{ item.observation.errorMessage }}</p>
        <p v-if="item.question">{{ item.question }}</p>
        <EvidenceScreenshot
          v-if="item.shot"
          :key="item.shot.seq"
          :seq="item.shot.seq"
          :run-id="item.start.runId"
          :content-path="item.shot.contentPath"
          :label="'第 ' + item.step + ' 步截图'"
          :ts="item.shot.ts"
          :file-name="item.shot.fileName"
          :width="item.shot.width"
          :height="item.shot.height"
        />
      </div>
    </li>
  </ol>
  <p v-else class="muted">还没有执行步骤</p>
</template>
<script setup lang="ts">
import { ArrowRight, Camera, Check, Close } from '@element-plus/icons-vue'
import { computed, ref } from 'vue'
import type { TaskEvent, RunArtifact, RunStatus } from '@contracts/types'
import {
  actionLabel,
  eventTypeLabel,
  formatClock,
  formatDateTime,
  formatDuration,
  payloadString,
} from '../presentation'
import { stepHistory } from '../stepHistory'
import EvidenceScreenshot from './EvidenceScreenshot.vue'
const props = defineProps<{
  events: TaskEvent[]
  limit?: number
  shots?: RunArtifact[]
  status?: RunStatus | null
}>()
const expanded = ref('')
const steps = computed(() => {
  const entries = stepHistory(props.events, props.shots, props.status)
  const visible = props.limit ? entries.slice(-props.limit) : entries
  return visible.map((item, index) => {
    const { start, observation } = item
    const success = observation?.payload?.ok === true && !observation.errorCode
    const failed = !!observation?.errorCode || observation?.payload?.ok === false
    const active = index === visible.length - 1 && props.status === 'RUNNING' && !observation
    const duration =
      start.type === 'agent.action' && observation && observation.ts >= start.ts ? observation.ts - start.ts : null
    return {
      ...item,
      success,
      failed,
      active,
      duration,
      key: start.runId + ':' + item.step,
      question: start.type === 'confirm.request' ? payloadString(start, 'question') : '',
      label: start.action ? actionLabel(start.action) : eventTypeLabel(start.type),
    }
  })
})
</script>
<style scoped>
.step-list {
  list-style: none;
  padding: 0;
  margin: 6px 0 14px;
  font-size: 13.5px;
}
li {
  position: relative;
}
li:not(:last-child)::before {
  content: '';
  position: absolute;
  top: 33px;
  bottom: -8px;
  left: 17px;
  width: 1px;
  background: var(--line);
}
li:has(.observed)::before {
  background: color-mix(in srgb, var(--el-color-success) 22%, var(--line));
}
.step-row {
  width: 100%;
  background: none;
  cursor: pointer;
  position: relative;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 9px 8px;
  border-radius: 12px;
  font: inherit;
  text-align: left;
  color: var(--ink);
  border: 0;
  transition: background 0.16s ease;
}
.marker {
  width: 24px;
  height: 24px;
  display: grid;
  place-items: center;
  flex: none;
  border-radius: 50%;
  background: var(--soft);
  box-shadow: inset 0 0 0 1px var(--line);
  font-size: 11px;
  font-weight: 650;
  color: var(--muted);
}
.observed,
.failed {
  font-size: 12px;
  background: color-mix(in srgb, var(--el-color-success) 13%, transparent);
  box-shadow: none;
  color: var(--el-color-success);
}
.failed {
  color: var(--el-color-danger);
  background: color-mix(in srgb, var(--el-color-danger) 12%, transparent);
}
.current .marker {
  background: var(--action-fill);
  box-shadow: 0 0 0 4px var(--picked);
  color: white;
}
strong {
  font-weight: 500;
  line-height: 1.55;
  overflow-wrap: anywhere;
}
.current strong {
  color: var(--ink);
  font-weight: 650;
}
time,
.has-shot,
.chevron {
  color: var(--muted);
  font-size: 12px;
  flex: none;
}
time {
  margin-left: auto;
  font-variant-numeric: tabular-nums;
}
.has-shot {
  font-size: 15px;
}
.chevron {
  transition: transform 0.16s;
}
.expanded .chevron {
  transform: rotate(90deg);
}
.step-row:is(:hover, :focus-visible),
.expanded .step-row {
  background: var(--hover);
}
.step-row:focus-visible {
  outline: none;
  box-shadow: var(--focus-ring);
}
.step-detail {
  margin: 2px 0 10px 34px;
  font-size: 12px;
  line-height: 1.65;
  padding: 10px 12px;
  background: var(--soft);
  border-radius: 12px;
  color: var(--muted);
  overflow-wrap: anywhere;
}
.detail-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 10px;
}
.detail-head b {
  color: var(--ink);
}
.step-detail .evidence-shot {
  margin-top: 10px;
}
@media (max-width: 700px) {
  .step-list {
    font-size: 14px;
  }
  .step-row {
    min-height: 44px;
    padding: 10px 8px;
    gap: 11px;
  }
  .step-detail {
    margin-left: 36px;
  }
}
@media (prefers-reduced-motion: no-preference) {
  .observed .el-icon {
    animation: tick 0.2s ease-out;
  }
  @keyframes tick {
    from {
      scale: 0.6;
    }
    to {
      scale: 1;
    }
  }
}
@container (width < 300px) {
  .step-row {
    gap: 7px;
    font-size: 13px;
  }
}
</style>
