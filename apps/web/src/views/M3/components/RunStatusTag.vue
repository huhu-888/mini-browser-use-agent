<template>
  <span class="status-tag" :class="status" :title="meta.hint">
    <span v-if="status === 'RUNNING'" class="sound" aria-hidden="true"><i /><i /><i /><i /><i /></span>
    <el-icon v-else><component :is="(status && icons[status]) || Clock" /></el-icon>
    {{ meta.label }}
  </span>
</template>
<script setup lang="ts">
import { computed } from 'vue'
import { Document, CircleClose, Clock, Loading, Plus, SwitchButton, VideoPause, Warning, Pointer } from '@element-plus/icons-vue'
import type { RunStatus } from '@contracts/types'
import { statusMeta } from '../presentation'
const props = defineProps<{ status?: RunStatus | null; size?: 'large' | 'default' | 'small' }>()
const meta = computed(() => statusMeta(props.status))
const icons = {
  CREATED: Plus, QUEUED: Clock, RUNNING: Loading, WAITING_HUMAN: Pointer, WAITING_CONFIRM: VideoPause,
  WAITING_CONFIG: Warning, FAILED: CircleClose, SUCCEEDED: Document, STOPPED: SwitchButton }
</script>
<style scoped>
.status-tag { display: inline-flex; align-items: center; gap: 5px; padding: 3px 10px 3px 9px; min-height: 24px; border-radius: var(--radius-pill, 999px);
  background: var(--soft); font-weight: 600; font-size: 12px; line-height: 1.3; letter-spacing: 0.01em; color: var(--el-color-info); white-space: nowrap;
  font-variant-numeric: tabular-nums; }
.status-tag .el-icon { font-size: 13px; }
.RUNNING { color: var(--action-text); background: var(--action-soft); }
.SUCCEEDED { color: var(--muted); background: var(--soft); }
.WAITING_HUMAN, .WAITING_CONFIRM { color: var(--el-color-warning); background: color-mix(in srgb, var(--el-color-warning) 11%, transparent); }
.FAILED, .WAITING_CONFIG { color: var(--el-color-danger); background: color-mix(in srgb, var(--el-color-danger) 10%, transparent); }
.STOPPED { color: var(--muted); background: var(--soft); }
.sound { display: flex; gap: 1.5px; align-items: center; height: 12px; }
.sound i { height: 4px; width: 2px; border-radius: 4px; background: currentColor; }
.sound i:nth-child(2), .sound i:nth-child(4) { height: 9px; }
.sound i:nth-child(3) { height: 13px; }
@media (prefers-reduced-motion: no-preference) {
  .sound i { animation: signal 1.1s ease-in-out infinite alternate; }
  .sound i:nth-child(2n) { animation-delay: -0.55s; }
  .sound i:nth-child(3) { animation-delay: -0.82s; }
  @keyframes signal {
    from { transform: scaleY(0.46); }
    to { transform: scaleY(1.03); }
  }
}
</style>
