<template>
  <el-tag :type="meta.type" :size="size" effect="light" disable-transitions class="status-tag">
    <span class="status-dot" :class="`is-${meta.type}`" />
    {{ meta.label }}
  </el-tag>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import type { RunStatus } from '@contracts/types'
import { statusMeta } from '../presentation'

const props = withDefaults(defineProps<{ status?: RunStatus | null; size?: 'large' | 'default' | 'small' }>(), {
  status: null,
  size: 'default',
})

const meta = computed(() => statusMeta(props.status))
</script>

<style scoped>
.status-tag {
  font-weight: 500;
}
.status-dot {
  display: inline-block;
  width: 6px;
  height: 6px;
  margin-right: 6px;
  border-radius: 50%;
  vertical-align: middle;
  background: #909399;
}
.status-dot.is-primary {
  background: #409eff;
}
.status-dot.is-success {
  background: #67c23a;
}
.status-dot.is-warning {
  background: #e6a23c;
}
.status-dot.is-danger {
  background: #f56c6c;
}
</style>
