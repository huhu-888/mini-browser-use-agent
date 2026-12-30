<template>
  <el-card class="frame-card" shadow="never">
    <template #header>
      <div class="card-header">
        <span class="card-title">关键帧</span>
        <el-tag v-if="frame" size="small" type="info">{{ frameIndex + 1 }} / {{ frameCount }}</el-tag>
      </div>
    </template>

    <div v-if="frame || frameCount > 0" class="frame-stage">
      <el-image
        v-if="frame?.url"
        :src="frame.url"
        :preview-src-list="[frame.url]"
        :alt="`关键帧 ${frameIndex + 1} / ${frameCount}`"
        fit="contain"
        preview-teleported
        class="frame-image"
        @error="$emit('frame-error')"
      >
        <template #error>
          <p class="no-frames">关键帧地址已失效，请刷新回放</p>
        </template>
      </el-image>
      <el-skeleton v-else-if="frame && loading" animated :rows="4" class="frame-skeleton" />
      <p v-else class="no-frames">{{ emptyText }}</p>
      <span v-if="frame?.url" class="zoom-hint" aria-hidden="true">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">
          <circle cx="11" cy="11" r="6.5" />
          <path d="M16 16l4.5 4.5M11 8.5v5M8.5 11h5" />
        </svg>
        点击放大
      </span>
    </div>

    <div v-else class="frame-empty">
      <span class="empty-mark" aria-hidden="true">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round">
          <rect x="3" y="5" width="18" height="14" rx="3" />
          <path d="M3.5 15.5l4.6-4.2a1.6 1.6 0 0 1 2.1 0l3.2 2.9 1.7-1.5a1.6 1.6 0 0 1 2.1 0l3.3 3" />
          <circle cx="15.5" cy="9.5" r="1.1" fill="currentColor" stroke="none" />
        </svg>
      </span>
      <p class="empty-title">{{ emptyText }}</p>
    </div>

    <div v-if="frame || frameCount > 0" class="frame-controls">
      <el-button :disabled="!canPrevious" @click="$emit('previous')">上一帧</el-button>
      <span class="offset" aria-label="当前帧录制偏移">
        {{ frame ? formatOffset(frame.offsetMs) : '--:--.-' }}
      </span>
      <el-button :disabled="!canNext" @click="$emit('next')">下一帧</el-button>
      <el-button
        v-if="canDownload"
        class="download-frame"
        plain
        type="primary"
        :loading="downloading"
        :disabled="!frame?.url"
        @click="$emit('download')"
      >
        <el-icon v-if="!downloading"><Download /></el-icon>
        <span>下载当前帧</span>
      </el-button>
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { Download } from '@element-plus/icons-vue'
import { formatOffset } from '../api'

interface DisplayFrame {
  offsetMs: number
  frameKey: string
  url?: string
}

defineProps<{
  frame: DisplayFrame | null
  frameIndex: number
  frameCount: number
  canPrevious: boolean
  canNext: boolean
  canDownload?: boolean
  downloading?: boolean
  emptyText: string
  loading?: boolean
}>()

defineEmits<{
  previous: []
  next: []
  download: []
  'frame-error': []
}>()
</script>

<style scoped>
.frame-card {
  height: 100%;
  min-width: 0;
}

.frame-card :deep(.el-card__header) {
  padding: 16px 20px 14px;
}

.frame-card :deep(.el-card__body) {
  padding: 14px 16px 16px;
}

.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.card-title {
  color: var(--ink);
  font-size: 16px;
  font-weight: 600;
  line-height: 1.4;
  letter-spacing: 0;
}

.frame-stage {
  position: relative;
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  grid-template-rows: minmax(0, 1fr);
  place-items: center;
  aspect-ratio: 16 / 9;
  padding: 8px;
  overflow: hidden;
  border-radius: var(--radius-md);
  background: var(--soft);
  box-shadow: inset 0 0 0 1px var(--line);
}

.frame-image {
  width: 100%;
  height: 100%;
  overflow: hidden;
  border-radius: 10px;
  background: var(--paper);
  cursor: zoom-in;
}

.frame-image :deep(.el-image__inner) {
  border-radius: 10px;
}

.frame-skeleton {
  width: min(520px, 88%);
  padding: 16px;
  border-radius: 12px;
  background: var(--paper);
}

.no-frames {
  margin: 0;
  padding: 14px;
  color: var(--muted);
  font-size: 13.5px;
  line-height: 1.5;
  text-align: center;
}

.zoom-hint {
  position: absolute;
  right: 18px;
  bottom: 18px;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 4px 9px 4px 7px;
  border-radius: var(--radius-pill);
  background: color-mix(in srgb, var(--paper) 84%, transparent);
  box-shadow: 0 0 0 0.5px var(--line), 0 2px 8px rgba(0, 0, 0, 0.06);
  color: var(--muted);
  font-size: 12px;
  font-weight: 500;
  line-height: 1.5;
  letter-spacing: 0;
  white-space: nowrap;
  pointer-events: none;
  backdrop-filter: blur(8px);
  opacity: 0.9;
  transition: opacity 0.18s var(--ease-out);
}

.zoom-hint svg {
  width: 12px;
  height: 12px;
}

.frame-stage:hover .zoom-hint {
  opacity: 1;
}

.frame-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 12px;
  min-height: 156px;
  padding: 24px 16px;
  border-radius: var(--radius-md);
  background: var(--alt);
  box-shadow: inset 0 0 0 1px var(--line);
  text-align: center;
}

.empty-mark {
  display: grid;
  place-items: center;
  width: 44px;
  height: 44px;
  border-radius: 50%;
  background: var(--soft);
  color: var(--dim);
}

.empty-mark svg {
  width: 22px;
  height: 22px;
}

.empty-title {
  margin: 0;
  color: var(--ink);
  font-size: 14px;
  font-weight: 500;
  line-height: 1.5;
  letter-spacing: 0;
}

.frame-controls {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
  margin-top: 14px;
}

.frame-controls :deep(.el-button) {
  min-width: 76px;
}

.frame-controls .download-frame {
  flex: none;
  margin-left: 0;
}

.frame-controls .download-frame :deep(.el-icon) {
  margin-right: 4px;
}

.offset {
  flex: 1 1 auto;
  min-width: 64px;
  padding: 7px 10px;
  border-radius: var(--radius-pill);
  background: var(--soft);
  color: var(--muted);
  font-family: var(--mono);
  font-size: 12px;
  font-weight: 500;
  line-height: 1.4;
  letter-spacing: 0;
  font-variant-numeric: tabular-nums;
  text-align: center;
  white-space: nowrap;
}

@media (max-width: 820px) {
  .frame-stage {
    padding: 6px;
    border-radius: 14px;
  }

  .zoom-hint {
    right: 12px;
    bottom: 12px;
  }

  .frame-empty {
    min-height: 136px;
    padding: 20px 14px;
    border-radius: 14px;
  }
}

@media (max-width: 700px) {
  .frame-card :deep(.el-card__header) {
    padding: 14px 16px 12px;
  }

  .frame-card :deep(.el-card__body) {
    padding: 12px;
  }

  .frame-card .frame-controls :deep(.el-button) {
    min-height: 44px;
  }

  .frame-controls {
    gap: 10px;
  }

  .frame-controls .download-frame {
    flex: 1 0 100%;
  }

  .frame-image,
  .frame-image :deep(.el-image__inner) {
    border-radius: 9px;
  }
}
</style>
