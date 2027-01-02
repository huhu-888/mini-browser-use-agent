<template>
  <div class="frame-viewer">
    <div class="frame-head">
      <div class="frame-title-wrap">
        <span class="frame-state" :class="`is-${state}`">{{ stateLabel }}</span>
        <span v-if="frameUrl && renderedAt" class="frame-time" :title="formatDateTime(renderedAt)">
          更新于 {{ formatClock(renderedAt) }}
        </span>
        <span v-if="fps !== null && fps !== undefined" class="frame-meta">当前 {{ fps }} fps</span>
        <span v-if="lastFrameId !== null && lastFrameId !== undefined" class="frame-meta"> 帧 #{{ lastFrameId }}</span>
        <span class="frame-meta">{{ viewport.width }} × {{ viewport.height }}</span>
      </div>
      <el-button v-if="showRefresh" size="small" :disabled="busy" :loading="state === 'connecting'" @click="emit('refresh')">
        刷新画面
      </el-button>
    </div>
    <el-alert v-if="protocolWarning" type="warning" :closable="false" show-icon :title="protocolWarning" class="frame-alert" />
    <el-alert v-if="notice && !overlayText && frameUrl && state !== 'reconnecting' && state !== 'connecting'"
      type="warning" :closable="false" show-icon :title="notice" class="frame-alert" />
    <div class="frame-stage" :style="{ aspectRatio: `${viewport.width} / ${viewport.height}` }">
      <img v-if="frameUrl" :key="frameUrl" :src="frameUrl" class="frame-image" :alt="`实时画面 帧 ${lastFrameId ?? ''}`"
        draggable="false" @load="onRendered" @error="emit('failed')" />
      <div v-else class="frame-empty">
        <div class="frame-empty-icon" :class="{ 'is-pulsing': state === 'connecting' || state === 'live' || state === 'reconnecting' }" />
        <div class="frame-empty-text">{{ emptyText }}</div>
        <div v-if="notice && notice !== emptyText" class="frame-empty-sub">{{ notice }}</div>
      </div>
      <div v-if="overlayText && frameUrl" class="frame-overlay" :class="`is-${tone}`">
        <span class="frame-overlay-text">{{ overlayText }}</span>
      </div>
      <div v-if="(state === 'connecting' || state === 'reconnecting') && frameUrl" class="frame-pill">{{ notice || '画面重连中…' }}</div>
    </div>
    <div v-if="hint" class="frame-hint">{{ hint }}</div>
  </div>
</template>
<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { formatClock, formatDateTime } from '../presentation'
import type { FrameStreamState, FrameViewport } from '@/composables/m3/useFrameStream'
const props = withDefaults(defineProps<{ frameUrl: string | null; viewport: FrameViewport; state: FrameStreamState; notice?: string;
  overlayText?: string; overlayTone?: 'info' | 'success' | 'warning' | 'danger';
  protocolWarning?: string; fps?: number | null; lastFrameId?: number | null; showRefresh?: boolean;
  busy?: boolean; hint?: string }>(), {
    notice: '', overlayText: '', overlayTone: 'info', protocolWarning: '', fps: null, lastFrameId: null, showRefresh: true,
    busy: false, hint: '' })
const emit = defineEmits<{ (e: 'rendered'): void; (e: 'failed'): void; (e: 'refresh'): void }>()
// 标明本机实际显示时间。
const renderedAt = ref(0)
function onRendered() {
  const now = Date.now()
  if (Math.floor(renderedAt.value / 1000) !== Math.floor(now / 1000)) renderedAt.value = now
  emit('rendered')
}
watch(() => props.frameUrl, (url) => { if (!url) renderedAt.value = 0 })
const stateLabel = computed(() => {
  switch (props.state) {
    case 'live': return '实时'
    case 'connecting': return '连接中'
    case 'reconnecting': return '重连中'
    case 'suspended': return '已暂停'
    case 'closed': return '已断开'
    default: return '未开始'
  }
})
const tone = computed(() => props.overlayTone ?? 'info')
const emptyText = computed(() => {
  if (props.overlayText) return props.overlayText
  switch (props.state) {
    case 'connecting': return '正在连接实时画面…'
    case 'live': return '已连接，等待首帧画面…'
    case 'reconnecting': return props.notice || '画面连接断开，正在重连…'
    case 'closed': return props.notice || '画面通道已断开'
    case 'suspended': return '画面已暂停，点击「刷新画面」可重新取一帧'
    default: return '实时画面将在运行开始后显示'
  }
})
</script>
<style scoped>
.frame-viewer { display: flex; flex-direction: column; gap: 0; }
.frame-head { order: 1; display: flex; align-items: center; justify-content: space-between; gap: 9px; flex-wrap: wrap; padding: 10px 16px;
  border-top: 1px solid var(--line); }
.frame-title-wrap { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 10px; }
.frame-state { display: inline-flex; align-items: center; min-height: 22px; padding: 2px 9px; font-size: 12px; font-weight: 600; line-height: 18px;
  color: var(--muted); background: var(--soft); border-radius: 999px; }
.frame-state.is-live::before { content: ''; display: inline-block; width: 6px; height: 6px; margin-right: 5px; background: currentColor; border-radius: 50%;
  vertical-align: 2px; }
.frame-state.is-live { color: var(--el-color-success); background: color-mix(in srgb, var(--el-color-success) 12%, transparent); }
.frame-state.is-connecting, .frame-state.is-reconnecting { color: var(--el-color-warning);
  background: color-mix(in srgb, var(--el-color-warning) 13%, transparent); }
.frame-state.is-closed { color: var(--el-color-danger); background: color-mix(in srgb, var(--el-color-danger) 11%, transparent); }
.frame-meta { font-size: 12px; color: var(--muted); }
.frame-alert { margin-bottom: 2px; }
.frame-stage { position: relative; width: 100%; overflow: hidden; background: #1d1d1f; border-radius: 0; display: flex; align-items: center;
  justify-content: center; }
.frame-image { display: block; width: 100%; height: 100%; object-fit: contain; user-select: none; }
.frame-empty { display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 10px; padding: 24px; text-align: center;
  color: rgba(255, 255, 255, 0.74); }
.frame-empty-icon { width: 34px; height: 34px; border-radius: 50%; border: 2px solid rgba(255, 255, 255, 0.22); border-top-color: #f5f5f7; }
.frame-empty-icon.is-pulsing { animation: frame-spin 1.1s linear infinite; }
@keyframes frame-spin { to { transform: rotate(360deg); } }
.frame-empty-text { font-size: 13px; line-height: 1.6; }
.frame-empty-sub { font-size: 12px; color: rgba(255, 255, 255, 0.5); }
.frame-overlay { position: absolute; left: 0; right: 0; bottom: 0; padding: 9px 14px; font-size: 13px; line-height: 1.5; text-align: center; color: #fff;
  background: rgba(29, 29, 31, 0.82); backdrop-filter: blur(14px) saturate(1.4); -webkit-backdrop-filter: blur(14px) saturate(1.4); }
.frame-overlay.is-success { background: rgba(28, 100, 58, 0.88); }
.frame-overlay.is-warning { background: rgba(140, 86, 12, 0.9); }
.frame-overlay.is-danger { background: rgba(150, 36, 36, 0.9); }
.frame-pill { position: absolute; top: 10px; left: 50%; transform: translateX(-50%); max-width: 90%; padding: 4px 12px; font-size: 12px; color: #fff;
  background: rgba(29, 29, 31, 0.76); box-shadow: inset 0 0 0 1px rgba(255, 255, 255, 0.14); backdrop-filter: blur(14px) saturate(1.4);
  -webkit-backdrop-filter: blur(14px) saturate(1.4); border-radius: 999px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.frame-hint { order: 2; color: var(--muted); font-size: 12.5px; padding: 0 16px 12px; line-height: 1.65; }
.frame-time { font-size: 12px; color: var(--muted); font-variant-numeric: tabular-nums; }
.frame-state.is-connecting, .frame-state.is-reconnecting { color: var(--el-color-warning); }
.frame-meta { color: var(--muted); }
@media (max-width: 600px) {
  .frame-meta { display: none; }
  .frame-head { padding: 9px 12px; }
  .frame-hint { padding: 0 12px 11px; }
}
</style>
