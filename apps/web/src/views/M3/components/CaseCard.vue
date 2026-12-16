<template>
  <div class="case-card-wrapper">
    <button
      type="button"
      class="case-card"
      :class="{ 'is-selected': selected }"
      :disabled="disabled"
      :aria-pressed="selected"
      @click="onSelect"
    >
      <div class="case-head">
        <span class="case-title" :title="caseItem.title">{{ caseItem.title }}</span>
        <span v-if="caseItem.code" class="case-code" :title="`案例编码 ${caseItem.code}`">{{ caseItem.code }}</span>
      </div>
      <p v-if="caseItem.description" class="case-desc">{{ caseItem.description }}</p>
      <p v-else class="case-desc case-desc--muted">暂无案例描述</p>
      <div class="case-goal" :title="caseItem.goalTemplate">{{ caseItem.goalTemplate }}</div>
      <div class="case-meta">
        <span v-if="paramCount > 0" class="case-meta-item">{{ paramCount }} 个可填参数</span>
        <span v-else class="case-meta-item">无参数模板</span>
        <span class="case-site" :title="caseItem.startUrl">{{ siteOf(caseItem.startUrl) }}</span>
        <span class="case-pick">{{ selected ? '已选中' : '使用此案例' }} →</span>
      </div>
    </button>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import type { CaseItem } from '@contracts/types'

const props = withDefaults(
  defineProps<{
    caseItem: CaseItem
    selected?: boolean
    disabled?: boolean
  }>(),
  { selected: false, disabled: false },
)

const emit = defineEmits<{
  (e: 'select', caseItem: CaseItem): void
}>()

const paramCount = computed(() => (Array.isArray(props.caseItem.params) ? props.caseItem.params.length : 0))

function siteOf(url: string | undefined | null): string {
  if (!url) return ''
  try {
    return new URL(url).host
  } catch {
    return url
  }
}

function onSelect(): void {
  if (props.disabled) return
  emit('select', props.caseItem)
}
</script>

<style scoped>
.case-card-wrapper {
  display: flex;
  height: 100%;
}
.case-card {
  display: flex;
  flex-direction: column;
  width: 100%;
  min-height: 186px;
  padding: 16px;
  text-align: left;
  font: inherit;
  color: inherit;
  cursor: pointer;
  background: #fff;
  border: 1px solid #e4e7ed;
  border-radius: 10px;
  transition: border-color 0.15s ease, box-shadow 0.15s ease, transform 0.15s ease;
}
.case-card:hover:not(:disabled) {
  border-color: #a0cfff;
  box-shadow: 0 6px 18px rgba(64, 158, 255, 0.12);
  transform: translateY(-1px);
}
.case-card.is-selected {
  border-color: #409eff;
  background: #f5faff;
  box-shadow: 0 0 0 1px rgba(64, 158, 255, 0.2);
}
.case-card:disabled {
  cursor: not-allowed;
  opacity: 0.65;
}
.case-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 8px;
}
.case-title {
  font-size: 15px;
  font-weight: 600;
  color: #303133;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}
.case-code {
  flex-shrink: 0;
  max-width: 96px;
  padding: 2px 8px;
  font-size: 12px;
  color: #606266;
  background: #f0f2f5;
  border-radius: 10px;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}
.case-desc {
  margin: 0 0 10px;
  font-size: 13px;
  line-height: 1.6;
  color: #606266;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.case-desc--muted {
  color: #a8abb2;
}
.case-goal {
  margin-bottom: 12px;
  padding: 8px 10px;
  font-size: 12px;
  line-height: 1.6;
  color: #606266;
  background: #f7f8fa;
  border-radius: 6px;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}
.case-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: auto;
  font-size: 12px;
  color: #909399;
}
.case-meta-item {
  flex-shrink: 0;
}
.case-site {
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
  max-width: 140px;
}
.case-pick {
  margin-left: auto;
  flex-shrink: 0;
  color: #409eff;
  font-weight: 500;
}
</style>
