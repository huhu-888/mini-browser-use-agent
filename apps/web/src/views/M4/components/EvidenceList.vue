<template>
  <el-card class="evidence-card" shadow="never">
    <template #header>
      <div class="card-header">
        <div class="card-heading">
          <span class="card-title">证据列表</span>
          <el-tag size="small" type="info">{{ artifacts.length }} 项</el-tag>
        </div>
        <span class="card-hint">点击证据定位对应事件</span>
      </div>
    </template>

    <div v-if="sortedArtifacts.length === 0" class="evidence-empty">
      {{ emptyText }}
    </div>

    <ul v-else class="evidence-list">
      <li
        v-for="artifact in sortedArtifacts"
        :key="artifact.artifactKey"
        class="evidence-item"
        :class="{ selected: selectedKey === artifact.artifactKey }"
      >
        <button
          type="button"
          class="evidence-select"
          :aria-pressed="selectedKey === artifact.artifactKey"
          :aria-label="`定位证据 #${artifact.seq}`"
          @click="$emit('select', artifact)"
        >
          <span class="evidence-seq">#{{ artifact.seq }}</span>
          <span class="evidence-copy">
            <span class="evidence-name">{{ artifact.fileName || artifact.artifactKey }}</span>
            <span class="evidence-meta">
              <span>{{ kindLabel(artifact.kind) }}</span>
              <span>{{ artifact.step == null ? 'Run 级' : `步骤 ${artifact.step}` }}</span>
              <span>{{ formatArtifactTime(artifact.ts) }}</span>
            </span>
          </span>
        </button>

        <span class="evidence-size">{{ formatBytes(artifact.sizeBytes) }}</span>

        <el-button
          class="evidence-download"
          size="small"
          text
          type="primary"
          :loading="downloadingKey === artifact.artifactKey"
          :aria-label="`下载截图 ${artifact.fileName || artifact.artifactKey}`"
          @click="$emit('download', artifact)"
        >
          <el-icon v-if="downloadingKey !== artifact.artifactKey"><Download /></el-icon>
          <span>下载</span>
        </el-button>
      </li>
    </ul>
  </el-card>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { Download } from '@element-plus/icons-vue'
import type { RunArtifact } from '@contracts/types'
import { formatOffset } from '../api'

const props = withDefaults(
  defineProps<{
    artifacts: RunArtifact[]
    selectedKey?: string | null
    downloadingKey?: string | null
    startedAt?: number | null
    emptyText?: string
  }>(),
  {
    selectedKey: null,
    downloadingKey: null,
    startedAt: null,
    emptyText: '本次运行暂无可查看的证据截图',
  },
)

defineEmits<{
  select: [artifact: RunArtifact]
  download: [artifact: RunArtifact]
}>()

const sortedArtifacts = computed(() =>
  [...props.artifacts].sort((left, right) => left.seq - right.seq),
)

function kindLabel(kind: RunArtifact['kind']): string {
  if (kind === 'SCREENSHOT') {
    return '证据截图'
  }
  if (kind === 'VIDEO') {
    return '视频'
  }
  return String(kind)
}

function formatArtifactTime(ts: number): string {
  if (!Number.isFinite(ts) || ts <= 0) {
    return '时间未知'
  }
  if (props.startedAt != null && Number.isFinite(props.startedAt)) {
    return `录制偏移 ${formatOffset(Math.max(0, ts - props.startedAt))}`
  }
  return new Date(ts).toLocaleTimeString()
}

function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) {
    return '—'
  }
  if (bytes < 1024) {
    return `${bytes} B`
  }
  if (bytes < 1024 * 1024) {
    return `${(bytes / 1024).toFixed(1)} KB`
  }
  return `${(bytes / 1024 / 1024).toFixed(2)} MB`
}
</script>

<style scoped>
.evidence-card {
  min-width: 0;
}

.evidence-card :deep(.el-card__header) {
  padding: 16px 20px 14px;
}

.evidence-card :deep(.el-card__body) {
  padding: 14px 16px 16px;
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.card-heading {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.card-title {
  color: var(--ink);
  font-size: 16px;
  font-weight: 600;
  line-height: 1.4;
  letter-spacing: 0;
}

.card-hint {
  color: var(--muted);
  font-size: 12px;
  line-height: 1.5;
}

.evidence-empty {
  padding: 24px 16px;
  border-radius: var(--radius-md);
  background: var(--soft);
  color: var(--muted);
  font-size: 13px;
  line-height: 1.6;
  text-align: center;
}

.evidence-list {
  display: grid;
  gap: 6px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.evidence-item {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto auto;
  align-items: center;
  gap: 10px;
  min-width: 0;
  padding: 7px 10px 7px 8px;
  border-radius: var(--radius-md);
  background: var(--paper);
  box-shadow: inset 0 0 0 1px var(--line);
  transition:
    background-color var(--motion-fast) var(--ease-out),
    box-shadow var(--motion-fast) var(--ease-out);
}

.evidence-item:hover {
  background: var(--hover);
}

.evidence-item.selected {
  background: var(--picked);
  box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--action) 24%, transparent);
}

.evidence-select {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
  padding: 4px 2px;
  border: 0;
  border-radius: var(--radius-xs);
  background: transparent;
  color: inherit;
  font: inherit;
  text-align: left;
  cursor: pointer;
}

.evidence-select:focus-visible {
  outline: 2px solid var(--action);
  outline-offset: 2px;
}

.evidence-seq {
  flex: 0 0 36px;
  color: var(--muted);
  font-family: var(--mono);
  font-size: 12px;
  font-weight: 500;
  line-height: 1.5;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.evidence-item.selected .evidence-seq {
  color: var(--action-text);
}

.evidence-copy {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.evidence-name {
  color: var(--ink);
  font-size: 13px;
  font-weight: 600;
  line-height: 1.45;
  overflow-wrap: anywhere;
}

.evidence-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 2px 8px;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.5;
}

.evidence-size {
  color: var(--muted);
  font-family: var(--mono);
  font-size: 12px;
  line-height: 1.5;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.evidence-download {
  flex: none;
  padding-inline: 4px;
  font-weight: 600;
}

.evidence-download :deep(.el-icon) {
  margin-right: 4px;
}

@media (max-width: 700px) {
  .evidence-card :deep(.el-card__header) {
    padding: 14px 16px 12px;
  }

  .evidence-card :deep(.el-card__body) {
    padding: 12px;
  }

  .card-hint {
    display: none;
  }

  .evidence-item {
    grid-template-columns: minmax(0, 1fr) auto;
    gap: 4px 8px;
    padding: 8px 10px;
  }

  .evidence-size {
    display: none;
  }

  .evidence-select,
  .evidence-download {
    min-height: 44px;
  }
}
</style>
