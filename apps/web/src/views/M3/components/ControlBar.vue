<template>
  <div class="control-bar">
    <div class="control-info">
      <RunStatusTag :status="status" size="large" />
      <span class="control-desc">{{ description }}</span>
    </div>
    <div class="control-actions">
      <el-button v-if="canConfirm" type="warning" :disabled="busy" @click="emit('go-confirm')">去确认</el-button>
      <el-button
        v-if="canTakeover"
        type="primary"
        :loading="Boolean(pending.takeover)"
        :disabled="busy"
        @click="emit('takeover')"
      >
        接管
      </el-button>
      <el-button
        v-if="canReturn"
        type="primary"
        :loading="Boolean(pending.return)"
        :disabled="busy"
        @click="emit('return-control')"
      >
        归还控制
      </el-button>
      <el-button v-if="canRerun && showRerun" type="primary" plain :disabled="busy" @click="emit('rerun')">
        {{ rerunLabel }}
      </el-button>
      <el-button
        v-if="canStop"
        type="danger"
        plain
        :loading="Boolean(pending.stop)"
        :disabled="busy"
        @click="emit('stop')"
      >
        停止
      </el-button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import type { RunStatus } from '@contracts/types'
import RunStatusTag from './RunStatusTag.vue'
import { isTerminalStatus } from '../presentation'

const props = withDefaults(
  defineProps<{
    status?: RunStatus | null
    pending?: { stop?: boolean; takeover?: boolean; return?: boolean; confirm?: boolean }
    /** 终态是否也显示「再次发起」。 */
    showRerun?: boolean
  }>(),
  { status: null, pending: () => ({}), showRerun: true },
)

const emit = defineEmits<{
  (e: 'stop'): void
  (e: 'takeover'): void
  (e: 'return-control'): void
  (e: 'go-confirm'): void
  (e: 'rerun'): void
}>()

const busy = computed(() =>
  Boolean(props.pending.stop || props.pending.takeover || props.pending.return || props.pending.confirm),
)

/** 状态 → 按钮矩阵（与 docs/开发文档/07-前端开发指南.md §5 一致）。 */
const canStop = computed(() =>
  props.status === 'RUNNING' || props.status === 'WAITING_HUMAN' || props.status === 'WAITING_CONFIRM' || props.status === 'WAITING_CONFIG',
)
const canTakeover = computed(() => props.status === 'RUNNING')
const canReturn = computed(() => props.status === 'WAITING_HUMAN')
const canConfirm = computed(() => props.status === 'WAITING_CONFIRM')
const canRerun = computed(() => props.status === 'WAITING_CONFIG' || isTerminalStatus(props.status))

const rerunLabel = computed(() => (props.status === 'WAITING_CONFIG' ? '重选后重新发起 run' : '再次发起'))

const description = computed(() => {
  switch (props.status) {
    case 'CREATED':
      return '任务已创建，等待进入队列…'
    case 'QUEUED':
      return '排队中：当前并发已满时会自动等待空闲执行位（队列有上限）。'
    case 'RUNNING':
      return 'Agent 正在执行；你可以接管浏览器手动操作，或停止任务。'
    case 'WAITING_HUMAN':
      return '你正在控制浏览器：操作完成后请归还控制，Agent 才能继续。'
    case 'WAITING_CONFIRM':
      return 'Agent 请求人工确认，请前往确认页批准或驳回。'
    case 'WAITING_CONFIG':
      return '运行需要的登录态/配置已不可用。请到 Profile 页处理并重选，然后用新配置重新发起 run；当前 run 可停止。'
    case 'SUCCEEDED':
      return '任务成功完成。'
    case 'FAILED':
      return '任务执行失败，请查看失败原因与证据截图。'
    case 'STOPPED':
      return '任务已停止。'
    default:
      return '暂无运行记录。'
  }
})
</script>

<style scoped>
.control-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px 16px;
  padding: 12px 16px;
  background: #fafbfc;
  border: 1px solid #eef0f3;
  border-radius: 8px;
}
.control-info {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 12px;
  min-width: 0;
  flex: 1 1 320px;
}
.control-desc {
  font-size: 13px;
  line-height: 1.5;
  color: #606266;
}
.control-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
</style>
