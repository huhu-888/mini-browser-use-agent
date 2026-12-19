<template>
  <div class="case-param-form">
    <el-alert
      v-if="params.length === 0"
      type="info"
      :closable="false"
      show-icon
      title="该案例没有需要填写的参数，可直接使用案例目标模板提交。"
    />
    <el-form v-else label-position="top" :disabled="disabled" class="case-param-form-inner" @submit.prevent>
      <div class="case-param-grid">
        <el-form-item v-for="param in params" :key="param.key" class="case-param-item">
          <template #label>
            <span class="param-label">
              <span>{{ param.label || param.key }}</span>
              <code class="param-key" title="模板占位符">{{ placeholderFor(param.key) }}</code>
              <span v-if="param.required" class="param-required" title="必填">*</span>
            </span>
          </template>
          <el-select
            v-if="param.type === 'select'"
            :model-value="valueOf(param.key)"
            :placeholder="`请选择 ${param.label || param.key}`"
            clearable
            :disabled="disabled"
            class="param-control"
            @update:model-value="onFieldInput(param.key, $event)"
          >
            <el-option v-for="opt in selectOptions(param)" :key="opt" :label="opt" :value="opt" />
          </el-select>
          <el-input
            v-else
            :model-value="valueOf(param.key)"
            :type="param.type === 'number' ? 'number' : 'text'"
            :placeholder="`请输入 ${param.label || param.key}`"
            clearable
            :disabled="disabled"
            @update:model-value="onFieldInput(param.key, $event)"
          />
          <div v-if="hintFor(param)" class="param-hint">{{ hintFor(param) }}</div>
        </el-form-item>
      </div>
    </el-form>
  </div>
</template>

<script setup lang="ts">
import type { CaseParam } from '@contracts/types'

const props = withDefaults(
  defineProps<{
    params: CaseParam[]
    modelValue: Record<string, string>
    disabled?: boolean
  }>(),
  { disabled: false },
)

const emit = defineEmits<{
  (e: 'update:modelValue', value: Record<string, string>): void
}>()

function placeholderFor(key: string): string {
  return `{{${key}}}`
}

function valueOf(key: string): string {
  return props.modelValue?.[key] ?? ''
}

function onFieldInput(key: string, value: unknown): void {
  emit('update:modelValue', { ...(props.modelValue ?? {}), [key]: value === null || value === undefined ? '' : String(value) })
}

function selectOptions(param: CaseParam): string[] {
  return Array.isArray(param.options) ? param.options : []
}

function hintFor(param: CaseParam): string {
  const parts: string[] = []
  if (param.type === 'select' && selectOptions(param).length > 0) {
    parts.push(`可选：${selectOptions(param).join(' / ')}`)
  }
  if (param.type === 'number') parts.push('数字')
  if (param.required) parts.push('必填')
  if (param.defaultValue !== undefined && param.defaultValue !== null && param.defaultValue !== '') {
    parts.push(`默认值：${param.defaultValue}`)
  }
  return parts.join(' · ')
}
</script>

<style scoped>
.case-param-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(240px, 1fr));
  gap: 4px 16px;
}
.case-param-item {
  margin-bottom: 14px;
}
.param-label {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  color: #303133;
}
.param-key {
  padding: 0 5px;
  font-size: 11px;
  line-height: 18px;
  color: #909399;
  background: #f4f4f5;
  border-radius: 4px;
}
.param-required {
  color: #f56c6c;
}
.param-control {
  width: 100%;
}
.param-hint {
  margin-top: 4px;
  font-size: 12px;
  line-height: 1.5;
  color: #909399;
}
</style>
