<template>
  <div class="limit-form">
    <div class="limit-head">
      <span class="limit-title">运行限制</span>
      <el-button class="limit-reset" size="small" text :disabled="disabled" @click="restoreDefaults">恢复默认</el-button>
    </div>
    <div class="limit-grid">
      <div v-for="rule in LIMIT_RULES" :key="rule.field" class="limit-field" :class="{ 'is-invalid': Boolean(errors[rule.field]) }">
        <label class="limit-label" :title="rule.hint" :for="inputId(rule.field)">{{ rule.label }}</label>
        <el-input :id="inputId(rule.field)" :model-value="textOf(rule.field)" type="number" :min="rule.min"
          :max="rule.max" :step="rule.field === 'budgetTokens' ? 10000 : 1" :disabled="disabled"
          @update:model-value="onInput(rule.field, $event)">
          <template #suffix><span class="limit-unit">{{ rule.unit }}</span></template>
        </el-input>
        <div v-if="errors[rule.field]" class="limit-error">{{ errors[rule.field] }}</div>
      </div>
    </div>
    <div class="limit-footer"><span :title="defaultSummary">达到任一上限时任务结束</span></div>
  </div>
</template>
<script setup lang="ts">
import { computed } from 'vue'
import { LIMIT_RULES, defaultLimitForm, parseLimitInput, validateLimitForm, type LimitField, type LimitFormErrors,
  type LimitFormValue } from '../limitForm'
const props = withDefaults(defineProps<{
    modelValue: LimitFormValue
    disabled?: boolean
    // 外部（提交时）补充的错误，会覆盖/合并内部校验。
    externalErrors?: LimitFormErrors
  }>(), { disabled: false, externalErrors: () => ({}) })
const emit = defineEmits<{ (e: 'update:modelValue', value: LimitFormValue): void }>()
const errors = computed<LimitFormErrors>(() => ({ ...validateLimitForm(props.modelValue), ...props.externalErrors}))
const defaultSummary = computed(() =>
  LIMIT_RULES.map((rule) => `${rule.label} ${rule.defaultValue.toLocaleString('en-US')} ${rule.unit === 'tokens' ? '' : rule.unit}`.trim()).join(' · '))
function inputId(field: LimitField): string { return `m3-limit-${field}` }
function textOf(field: LimitField): string {
  const v = props.modelValue[field]
  return v === null || v === undefined ? '' : String(v)
}
function onInput(field: LimitField, raw: unknown): void {
  emit('update:modelValue', { ...props.modelValue, [field]: parseLimitInput(raw) })
}
function restoreDefaults(): void { emit('update:modelValue', defaultLimitForm()) }
</script>
<style scoped>
.limit-form { margin-top: 20px; padding-top: 18px; border-top: 1px solid var(--line); min-width: 0; }
.limit-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 12px; }
.limit-title { color: var(--ink); font-size: 13px; font-weight: 550; line-height: 1.4; letter-spacing: -0.005em; }
.limit-head .limit-reset.el-button { margin: 0; min-height: 30px; padding: 0 9px; border-radius: var(--radius-pill); color: var(--action-text);
  font-size: 12.5px; font-weight: 550; }
.limit-head .limit-reset.el-button:hover:not(.is-disabled) { background: var(--action-soft); color: var(--action-text); }
.limit-field { display: grid; grid-template-columns: minmax(0, 1fr) minmax(104px, 132px); align-items: center; column-gap: 10px; row-gap: 4px;
  margin-bottom: 10px; }
.limit-field:last-child { margin-bottom: 0; }
.limit-label { color: var(--ink); font-size: 13px; font-weight: 500; line-height: 1.4; letter-spacing: -0.005em; }
.limit-field :deep(.el-input__wrapper) { min-height: 38px; padding-inline: 10px; border-radius: 11px; }
.limit-field :deep(.el-input__inner) { font-size: 13.5px; font-variant-numeric: tabular-nums; }
.limit-field.is-invalid :deep(.el-input__wrapper) { box-shadow: 0 0 0 1px var(--el-color-danger) inset; }
.limit-unit { margin-left: 2px; color: var(--muted); font-size: 11.5px; line-height: 1; }
.limit-error { grid-column: 1 / -1; color: var(--el-color-danger); font-size: 12px; line-height: 1.5; }
.limit-footer { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-top: 12px; color: var(--muted); font-size: 12px;
  line-height: 1.5; }
@media (max-width: 700px) {
  .limit-field { grid-template-columns: minmax(0, 1fr) 124px; margin-bottom: 12px; }
  .limit-field :deep(.el-input__wrapper) { min-height: 44px; }
  .limit-field :deep(.el-input__inner) { font-size: 16px; }
  .limit-label { font-size: 13.5px; }
}
</style>
