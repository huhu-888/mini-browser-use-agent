<template>
  <div class="control-bar">
    <div class="control-actions">
      <el-button v-if="canConfirm" type="primary" class="control-primary" :disabled="busy" @click="emit('go-confirm')"> 去确认 </el-button>
      <el-button v-if="canTakeover" type="primary" class="control-primary" :loading="Boolean(pending.takeover)"
        :disabled="busy" @click="emit('takeover')">
        <StudioIcon name="cursor" class="pointer" />
        接管浏览器
      </el-button>
      <el-button v-if="canReturn" type="primary" class="control-primary" :loading="Boolean(pending.return)"
        :disabled="busy" @click="emit('return-control')">
        归还控制
      </el-button>
      <el-button v-if="canRerun && showRerun" type="primary" class="control-primary" :disabled="busy" @click="emit('rerun')">
        {{ rerunLabel }}
      </el-button>
      <el-button v-if="canStop" type="danger" plain class="control-stop" :loading="Boolean(pending.stop)"
        :disabled="busy" @click="emit('stop')">
        停止
      </el-button>
    </div>
  </div>
</template>
<script setup lang="ts">
import StudioIcon from '@/components/StudioIcon.vue'
import { computed } from 'vue'
import type { RunStatus } from '@contracts/types'
import { isTerminalStatus } from '../presentation'
const props = withDefaults(defineProps<{ status?: RunStatus | null;
  pending?: { stop?: boolean; takeover?: boolean; return?: boolean; confirm?: boolean };
  showRerun?: boolean }>(), { status: null, pending: () => ({}), showRerun: true })
const emit = defineEmits<{
  (e: 'stop'): void
  (e: 'takeover'): void
  (e: 'return-control'): void
  (e: 'go-confirm'): void
  (e: 'rerun'): void
}>()
const busy = computed(() => Boolean(props.pending.stop || props.pending.takeover || props.pending.return || props.pending.confirm))
const canStop = computed(() =>
    props.status === 'RUNNING' || props.status === 'WAITING_HUMAN' || props.status === 'WAITING_CONFIRM' ||
    props.status === 'WAITING_CONFIG')
const canTakeover = computed(() => props.status === 'RUNNING')
const canReturn = computed(() => props.status === 'WAITING_HUMAN')
const canConfirm = computed(() => props.status === 'WAITING_CONFIRM')
const canRerun = computed(() => props.status === 'WAITING_CONFIG' || isTerminalStatus(props.status))
const rerunLabel = computed(() => (props.status === 'WAITING_CONFIG' ? '重选并新建任务' : '再次发起'))
</script>
<style scoped>
.control-bar { display: inline-flex; align-items: center; }
.control-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.control-actions .el-button { margin: 0; }
.control-actions .control-primary { padding-inline: 18px; font-weight: 600; }
/* 停止是次操作：保留危险语义，但降为无底色的轻量文字按钮，避免与唯一主操作抢视觉。 */
.control-actions .control-stop { padding-inline: 12px; background: transparent; color: var(--el-color-danger); box-shadow: none; font-weight: 500; }
.control-actions .control-stop:hover, .control-actions .control-stop:focus-visible { background: var(--el-color-danger-light-9);
  color: var(--el-color-danger); filter: none; }
.control-actions .control-stop:focus-visible { box-shadow: var(--focus-ring); }
.pointer { width: 17px; margin-right: 5px; }
@media (max-width: 700px) {
  .control-actions .el-button { min-height: 44px; }
  .control-actions .control-primary { padding-inline: 16px; }
  .control-actions .control-stop { padding-inline: 10px; }
}
@media (max-width: 550px) { .pointer { display: none; } }
</style>
