<template>
  <div class="goal-input">
    <el-input :model-value="modelValue" type="textarea" :autosize="{ minRows: rows, maxRows: 10 }"
      :placeholder="placeholder" :maxlength="maxlength" show-word-limit :disabled="disabled"
      @update:model-value="onInput" @keydown.ctrl.enter="onSubmit" @keydown.meta.enter="onSubmit" />
    <div v-if="examples.length > 0" class="goal-examples">
      <span class="goal-examples-label">示例目标：</span>
      <el-button v-for="item in examples" :key="item.value" size="small" text :disabled="disabled" @click="onPick(item)">
        {{ item.label }}
      </el-button>
    </div>
    <div class="goal-footer">
      <span class="goal-tip">Ctrl / ⌘ + Enter 提交</span>
      <div class="goal-actions"><slot name="actions" /></div>
    </div>
  </div>
</template>
<script setup lang="ts">
export interface GoalExample { label: string; value: string }
const props = withDefaults(defineProps<{ modelValue: string; placeholder?: string; rows?: number; maxlength?: number; disabled?: boolean;
  examples?: GoalExample[] }>(), {
    placeholder: '描述你希望在网页上完成的任务，例如：在携程搜索 2026-05-01 上海到杭州的高铁', rows: 4, maxlength: 2000,
    disabled: false, examples: () => [] })
const emit = defineEmits<{
  (e: 'update:modelValue', value: string): void
  (e: 'pick', example: GoalExample): void
  (e: 'submit'): void
}>()
function onInput(value: string): void { emit('update:modelValue', String(value ?? '').slice(0, props.maxlength)) }
function onPick(item: GoalExample): void {
  if (props.disabled) return
  emit('pick', item)
}
function onSubmit(): void {
  if (props.disabled) return
  emit('submit')
}
</script>
<style scoped>
.goal-input { display: flex; flex-direction: column; gap: 10px; min-width: 0; }
.goal-input :deep(.el-textarea__inner) { min-height: 118px; padding: 13px 14px 34px; border-radius: 16px; background: var(--alt);
  box-shadow: 0 0 0 1px var(--line) inset; color: var(--ink); font-size: 14px; line-height: 1.7; letter-spacing: -0.005em; resize: none;
  transition: background-color 0.18s ease, box-shadow 0.18s ease; }
.goal-input :deep(.el-textarea__inner::placeholder) { color: var(--muted); }
.goal-input :deep(.el-textarea__inner:hover) { box-shadow: 0 0 0 1px var(--line-strong, var(--muted)) inset; }
.goal-input :deep(.el-textarea__inner:focus) { background: var(--paper); box-shadow: 0 0 0 1px var(--action) inset, var(--focus-ring); }
.goal-input :deep(.el-textarea .el-input__count) { right: 12px; bottom: 9px; padding: 1px 6px; border-radius: var(--radius-pill);
  background: color-mix(in srgb, var(--soft) 82%, var(--paper)); color: var(--muted); font-size: 12px; line-height: 1.5; font-variant-numeric: tabular-nums; }
.goal-examples { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; color: var(--muted); font-size: 12.5px; }
.goal-examples-label { margin-right: 1px; color: var(--muted); font-size: 12.5px; }
.goal-examples .el-button { margin: 0; min-height: 30px; padding: 4px 10px; border-radius: var(--radius-pill); background: var(--soft); color: var(--ink);
  font-size: 12.5px; font-weight: 500; }
.goal-examples .el-button:hover:not(.is-disabled) { background: var(--hover); color: var(--ink); }
.goal-footer { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 8px 10px; }
.goal-tip { color: var(--muted); font-size: 12px; line-height: 1.4; letter-spacing: 0; }
.goal-actions { display: flex; align-items: center; gap: 10px; margin-left: auto; }
.goal-actions :deep(.el-button) { min-height: 38px; margin: 0; }
@media (max-width: 700px) {
  .goal-input :deep(.el-textarea__inner) { min-height: 132px; padding: 13px 14px 36px; font-size: 16px; }
  .goal-examples .el-button { min-height: 36px; }
  .goal-actions { width: 100%; }
  .goal-actions :deep(.el-button) { width: 100%; min-height: 44px; }
}
@media (prefers-reduced-motion: reduce) { .goal-input :deep(.el-textarea__inner), .goal-examples .el-button { transition: none; } }
</style>
