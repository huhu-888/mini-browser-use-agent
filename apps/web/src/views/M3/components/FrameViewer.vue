<template>
  <div class="frame-viewer">
    <div class="frame-head">
      <div class="frame-title-wrap">
        <span class="frame-title">实时画面</span>
        <span class="frame-state" :class="`is-${state}`">{{ stateLabel }}</span>
        <span v-if="fps !== null && fps !== undefined" class="frame-meta">当前 {{ fps }} fps</span>
        <span v-if="lastFrameId !== null && lastFrameId !== undefined" class="frame-meta">帧 #{{ lastFrameId }}</span>
        <span class="frame-meta">{{ viewport.width }} × {{ viewport.height }}</span>
      </div>
      <el-button v-if="showRefresh" size="small" :disabled="busy" :loading="state === 'connecting'" @click="emit('refresh')">
        刷新画面
      </el-button>
    </div>

    <el-alert
      v-if="protocolWarning"
      type="warning"
      :closable="false"
      show-icon
      :title="protocolWarning"
      class="frame-alert"
    />
    <el-alert
      v-if="notice && !overlayText"
      type="warning"
      :closable="false"
      show-icon
      :title="notice"
      class="frame-alert"
    />

    <div class="frame-stage" :style="{ aspectRatio: `${viewport.width} / ${viewport.height}` }">
      <img
        v-if="frameUrl"
        :key="frameUrl"
        :src="frameUrl"
        class="frame-image"
        :alt="`实时画面 帧 ${lastFrameId ?? ''}`"
        draggable="false"
        @load="emit('rendered')"
        @error="emit('failed')"
      />
      <div v-else class="frame-empty">
        <div class="frame-empty-icon" :class="{ 'is-pulsing': state === 'connecting' || state === 'live' || state === 'reconnecting' }" />
        <div class="frame-empty-text">{{ emptyText }}</div>
        <div v-if="notice" class="frame-empty-sub">{{ notice }}</div>
      </div>
      <div v-if="overlayText && frameUrl" class="frame-overlay" :class="`is-${tone}`">
        <span class="frame-overlay-text">{{ overlayText }}</span>
      </div>
      <div v-if="(state === 'connecting' || state === 'reconnecting') && frameUrl" class="frame-pill">
        {{ notice || '画面重连中…' }}
      </div>
    </div>
    <div v-if="hint" class="frame-hint">{{ hint }}</div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import type { FrameStreamState, FrameViewport } from '@/composables/m3/useFrameStream'

const props = withDefaults(
  defineProps<{
    frameUrl: string | null
    viewport: FrameViewport
    state: FrameStreamState
    notice?: string
    /** 覆盖在画面上的状态文案（如「等待人工确认」「画面已暂停」）。 */
    overlayText?: string
    overlayTone?: 'info' | 'success' | 'warning' | 'danger'
    protocolWarning?: string
    fps?: number | null
    lastFrameId?: number | null
    showRefresh?: boolean
    busy?: boolean
    hint?: string
  }>(),
  {
    notice: '',
    overlayText: '',
    overlayTone: 'info',
    protocolWarning: '',
    fps: null,
    lastFrameId: null,
    showRefresh: true,
    busy: false,
    hint: '',
  },
)

const emit = defineEmits<{
  (e: 'rendered'): void
  (e: 'failed'): void
  (e: 'refresh'): void
}>()

const stateLabel = computed(() => {
  switch (props.state) {
    case 'live':
      return '实时'
    case 'connecting':
      return '连接中'
    case 'reconnecting':
      return '重连中'
    case 'suspended':
      return '已暂停'
    case 'closed':
      return '已断开'
    default:
      return '未开始'
  }
})

const tone = computed(() => props.overlayTone ?? 'info')

const emptyText = computed(() => {
  if (props.overlayText) return props.overlayText
  switch (props.state) {
    case 'connecting':
      return '正在连接实时画面…'
    case 'live':
      return '已连接，等待首帧画面…'
    case 'reconnecting':
      return props.notice || '画面连接断开，正在重连…'
    case 'closed':
      return props.notice || '画面通道已断开'
    case 'suspended':
      return '画面已暂停，点击「刷新画面」可重新取一帧'
    default:
      return '实时画面将在运行开始后显示'
  }
})
</script>

<style scoped>
.frame-viewer {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.frame-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}
.frame-title-wrap {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px 10px;
}
.frame-title {
  font-size: 15px;
  font-weight: 600;
  color: #303133;
}
.frame-state {
  padding: 1px 8px;
  font-size: 12px;
  line-height: 18px;
  color: #909399;
  background: #f4f4f5;
  border-radius: 10px;
}
.frame-state.is-live {
  color: #67c23a;
  background: #f0f9eb;
}
.frame-state.is-connecting,
.frame-state.is-reconnecting {
  color: #e6a23c;
  background: #fdf6ec;
}
.frame-state.is-closed {
  color: #f56c6c;
  background: #fef0f0;
}
.frame-meta {
  font-size: 12px;
  color: #909399;
}
.frame-alert {
  margin-bottom: 2px;
}
.frame-stage {
  position: relative;
  width: 100%;
  overflow: hidden;
  background: #1f2329;
  border-radius: 8px;
  display: flex;
  align-items: center;
  justify-content: center;
}
.frame-image {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: contain;
  user-select: none;
}
.frame-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 10px;
  padding: 24px;
  text-align: center;
  color: #c9cdd4;
}
.frame-empty-icon {
  width: 34px;
  height: 34px;
  border-radius: 50%;
  border: 2px solid #5c6370;
  border-top-color: #409eff;
}
.frame-empty-icon.is-pulsing {
  animation: frame-spin 1.1s linear infinite;
}
@keyframes frame-spin {
  to {
    transform: rotate(360deg);
  }
}
.frame-empty-text {
  font-size: 13px;
  line-height: 1.6;
}
.frame-empty-sub {
  font-size: 12px;
  color: #909399;
}
.frame-overlay {
  position: absolute;
  left: 0;
  right: 0;
  bottom: 0;
  padding: 8px 12px;
  font-size: 13px;
  text-align: center;
  color: #fff;
  background: rgba(31, 35, 41, 0.78);
}
.frame-overlay.is-success {
  background: rgba(46, 125, 50, 0.82);
}
.frame-overlay.is-warning {
  background: rgba(160, 98, 10, 0.85);
}
.frame-overlay.is-danger {
  background: rgba(168, 40, 40, 0.85);
}
.frame-pill {
  position: absolute;
  top: 10px;
  left: 50%;
  transform: translateX(-50%);
  max-width: 90%;
  padding: 3px 12px;
  font-size: 12px;
  color: #fff;
  background: rgba(31, 35, 41, 0.8);
  border-radius: 12px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.frame-hint {
  font-size: 12px;
  line-height: 1.6;
  color: #909399;
}
</style>
