<template>
  <div class="limit-form">
    <div class="limit-grid">
      <div v-for="rule in LIMIT_RULES" :key="rule.field" class="limit-field">
        <label class="limit-label" :for="inputId(rule.field)">
          {{ rule.label }}
          <span class="limit-range">{{ rule.min }}–{{ rule.max }} {{ rule.unit }}</span>
        </label>
        <el-input
          :id="inputId(rule.field)"
          :model-value="textOf(rule.field)"
          type="number"
          :min="rule.min"
          :max="rule.max"
          :step="rule.field === 'budgetTokens' ? 10000 : 1"
          :disabled="disabled"
          :class="{ 'is-invalid': Boolean(errors[rule.field]) }"
          @update:model-value="onInput(rule.field, $event)"
        >
          <template #suffix>
            <span class="limit-unit">{{ rule.unit }}</span>
          </template>
        </el-input>
        <div v-if="errors[rule.field]" class="limit-error">{{ errors[rule.field] }}</div>
        <div v-else class="limit-hint">{{ rule.hint }}</div>
      </div>
    </div>
    <div class="limit-footer">
      <span class="limit-footer-tip">超过任一上限，任务会以对应失败码结束；默认值：{{ defaultSummary }}</span>
      <el-button size="small" text :disabled="disabled" @click="restoreDefaults">恢复默认</el-button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import {
  LIMIT_RULES,
  defaultLimitForm,
  parseLimitInput,
  validateLimitForm,
  type LimitField,
  type LimitFormErrors,
  type LimitFormValue,
} from '../limitForm'

const props = withDefaults(
  defineProps<{
    modelValue: LimitFormValue
    disabled?: boolean
    /** 外部（提交时）补充的错误，会覆盖/合并内部校验。 */
    externalErrors?: LimitFormErrors
  }>(),
  { disabled: false, externalErrors: () => ({}) },
)

const emit = defineEmits<{
  (e: 'update:modelValue', value: LimitFormValue): void
}>()

const errors = computed<LimitFormErrors>(() => ({
  ...validateLimitForm(props.modelValue),
  ...props.externalErrors,
}))

const defaultSummary = computed(() =>
  LIMIT_RULES.map((rule) => `${rule.label} ${rule.defaultValue.toLocaleString('en-US')} ${rule.unit === 'tokens' ? '' : rule.unit}`.trim()).join(' · '),
)

function inputId(field: LimitField): string {
  return `m3-limit-${field}`
}

function textOf(field: LimitField): string {
  const v = props.modelValue[field]
  return v === null || v === undefined ? '' : String(v)
}

function onInput(field: LimitField, raw: unknown): void {
  emit('update:modelValue', { ...props.modelValue, [field]: parseLimitInput(raw) })
}

function restoreDefaults(): void {
  emit('update:modelValue', defaultLimitForm())
}
</script>

<style scoped>
.limit-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 14px 18px;
}
.limit-field {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.limit-label {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  font-size: 13px;
  font-weight: 500;
  color: #303133;
}
.limit-range {
  font-size: 12px;
  font-weight: 400;
  color: #909399;
}
.limit-unit {
  font-size: 12px;
  color: #909399;
}
.limit-field :deep(.is-invalid .el-input__wrapper) {
  box-shadow: 0 0 0 1px #f56c6c inset;
}
.limit-error {
  font-size: 12px;
  line-height: 1.5;
  color: #f56c6c;
}
.limit-hint {
  font-size: 12px;
  line-height: 1.5;
  color: #909399;
}
.limit-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 6px 12px;
  margin-top: 12px;
  font-size: 12px;
  color: #909399;
}
.limit-footer-tip {
  flex: 1 1 260px;
  line-height: 1.5;
}
</style>
