<template>
  <div class="goal-input">
    <el-input
      :model-value="modelValue"
      type="textarea"
      :autosize="{ minRows: rows, maxRows: 10 }"
      :placeholder="placeholder"
      :maxlength="maxlength"
      show-word-limit
      :disabled="disabled"
      @update:model-value="onInput"
      @keydown.ctrl.enter="onSubmit"
      @keydown.meta.enter="onSubmit"
    />
    <div v-if="examples.length > 0" class="goal-examples">
      <span class="goal-examples-label">示例目标：</span>
      <el-button
        v-for="item in examples"
        :key="item.value"
        size="small"
        text
        :disabled="disabled"
        @click="onPick(item)"
      >
        {{ item.label }}
      </el-button>
    </div>
    <div class="goal-footer">
      <span class="goal-tip">Ctrl / ⌘ + Enter 提交</span>
      <div class="goal-actions">
        <slot name="actions" />
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
export interface GoalExample {
  label: string
  value: string
}

const props = withDefaults(
  defineProps<{
    modelValue: string
    placeholder?: string
    rows?: number
    maxlength?: number
    disabled?: boolean
    examples?: GoalExample[]
  }>(),
  {
    placeholder: '描述你希望在网页上完成的任务，例如：在携程搜索 2026-05-01 上海到杭州的高铁',
    rows: 4,
    maxlength: 2000,
    disabled: false,
    examples: () => [],
  },
)

const emit = defineEmits<{
  (e: 'update:modelValue', value: string): void
  (e: 'pick', example: GoalExample): void
  (e: 'submit'): void
}>()

function onInput(value: string): void {
  emit('update:modelValue', String(value ?? '').slice(0, props.maxlength))
}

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
.goal-input {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.goal-examples {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 8px;
  font-size: 13px;
  color: #606266;
}
.goal-examples-label {
  color: #909399;
}
.goal-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
}
.goal-tip {
  font-size: 12px;
  color: #909399;
}
.goal-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-left: auto;
}
</style>
