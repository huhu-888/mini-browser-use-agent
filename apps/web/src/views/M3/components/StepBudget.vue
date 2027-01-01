<template>
  <div class="step-budget">
    <strong>{{ title }}</strong>
    <div class="budget-label">
      <span v-if="valid" class="bar" aria-hidden="true"><i :style="{ width: percent + '%' }"></i></span>
      <span title="已使用步数与本次运行的步数上限">已用 {{ used ?? '—' }} / {{ max ?? '—' }} 步</span>
    </div>
  </div>
</template>
<script setup lang="ts">
import { computed } from 'vue'
const props = defineProps<{ title: string; used?: number | null; max?: number | null }>()
const valid = computed(() => props.used != null && props.used >= 0 && props.max != null && props.max > 0)
const percent = computed(() => (valid.value ? Math.min(100, (100 * props.used!) / props.max!) : 0))
</script>
<style scoped>
.step-budget, .budget-label { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.step-budget { justify-content: space-between; font-size: 15px; font-weight: 650; letter-spacing: -0.01em; color: var(--ink); }
.budget-label { font-size: 12px; color: var(--muted); font-variant-numeric: tabular-nums; }
.bar { width: 72px; height: 6px; border-radius: 999px; background: var(--soft); overflow: hidden; }
.bar i { display: block; height: 100%; background: var(--action-fill); border-radius: 999px; transition: width 0.24s; }
@container (width < 300px) { .bar { display: none; } }
</style>
