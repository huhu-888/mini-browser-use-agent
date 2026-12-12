<template>
  <el-card class="detail-card" shadow="never">
    <template #header>
      <div class="card-header">
        <span>事件详情</span>
        <el-tag v-if="event" size="small">#{{ event.seq }}</el-tag>
      </div>
    </template>

    <el-empty v-if="!event" description="选择一条事件查看详情" />
    <template v-else>
      <el-descriptions :column="1" size="small" border>
        <el-descriptions-item label="类型">{{ event.type }}</el-descriptions-item>
        <el-descriptions-item label="步骤">{{ event.step ?? 'Run 级事件' }}</el-descriptions-item>
        <el-descriptions-item label="动作">{{ event.action ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="状态">{{ event.status ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="执行方">{{ event.actor }}</el-descriptions-item>
        <el-descriptions-item label="录制偏移">
          {{ frameOffset == null ? '—' : formatOffset(frameOffset) }}
        </el-descriptions-item>
        <el-descriptions-item label="错误">
          {{ event.errorCode ?? '—' }}
        </el-descriptions-item>
        <el-descriptions-item label="错误说明">
          {{ event.errorMessage ?? '—' }}
        </el-descriptions-item>
        <el-descriptions-item label="证据帧">
          {{ artifact?.fileName ?? event.screenshotKey ?? '—' }}
        </el-descriptions-item>
      </el-descriptions>

      <div class="payload-title">payload</div>
      <pre class="payload">{{ payloadText }}</pre>
    </template>
  </el-card>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import type { RunArtifact, TaskEvent } from '@contracts/types'
import { formatOffset } from '../api'

const props = defineProps<{
  event: TaskEvent | null
  artifact: RunArtifact | null
  frameOffset: number | null
}>()

const payloadText = computed(() => {
  if (!props.event?.payload) {
    return 'null'
  }
  return JSON.stringify(props.event.payload, null, 2)
})
</script>

<style scoped>
.detail-card {
  height: 100%;
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.payload-title {
  margin: 16px 0 8px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.payload {
  max-height: 240px;
  margin: 0;
  padding: 12px;
  overflow: auto;
  border-radius: 6px;
  background: #111827;
  color: #d1d5db;
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-word;
}
</style>
