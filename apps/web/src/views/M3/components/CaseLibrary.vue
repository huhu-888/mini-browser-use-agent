<template>
  <div class="case-library">
    <component :is="inline ? 'section' : 'details'" class="case-direct" :class="{ 'goal-compose': inline }">
      <h2 v-if="inline">浏览器要帮你完成什么？</h2>
      <summary v-else>
        <span class="summary-copy"><strong>直接输入任务目标</strong><small>不选案例，直接描述你想让浏览器完成的事</small></span>
        <span class="summary-chevron" aria-hidden="true"></span>
      </summary>
      <div class="case-direct-body">
        <GoalInput v-model="goal" :rows="inline ? 2 : 3" placeholder="例如，打开图书目录，整理前 5 本书的书名和价格" :maxlength="GOAL_MAX_LENGTH" @submit="goCreateWithGoal">
          <template #actions>
            <el-button v-if="inline && !goal.trim()" type="primary" @click="goCreatePlain">新建任务</el-button>
            <el-button v-else type="primary" :disabled="!canCreateWithGoal" @click="goCreateWithGoal">继续设置</el-button>
          </template>
        </GoalInput>
      </div>
    </component>
    <div class="console-heading case-library-head">
      <strong>从案例开始</strong>
      <el-button class="reload-cases" text :loading="loading" @click="reload">刷新案例</el-button>
    </div>
    <el-alert v-if="loadError" :title="loadError" type="warning" :closable="false" class="case-library-alert" />
    <p v-if="!caseItems.length && !loading && !loadError" class="case-empty">还没有可用案例，可以直接填写目标。</p>
    <p v-else-if="loading && !caseItems.length" class="case-empty" aria-live="polite">正在加载案例…</p>
    <div v-if="caseItems.length" class="case-list">
      <div v-for="c in caseItems" :key="c.caseId" class="case-row">
        <CaseCard :case-item="c" :disabled="editingId === c.caseId && !validParams(c)" @select="goCreateWithCase" />
        <el-button v-if="c.params?.length" text class="adjust-case" :aria-expanded="editingId === c.caseId"
          :aria-label="(editingId === c.caseId ? '收起参数' : '调整参数') + ' · ' + c.title" @click="toggleParams(c)">{{ editingId === c.caseId ? '收起' : '调参数' }}</el-button>
        <div v-if="editingId === c.caseId" class="case-config">
          <CaseParamForm v-model="values" :params="c.params ?? []" />
          <p class="goal-preview">{{ goal.trim() || renderGoalTemplate(c.goalTemplate ?? '', values) }}</p>
          <small v-if="goal.trim()">将保留你填写的目标，可在创建页按参数重新生成。</small>
          <el-button type="primary" :disabled="!validParams(c)" @click="goCreateWithCase(c)">使用此案例</el-button>
        </div>
      </div>
    </div>
    <el-button v-if="!inline && !caseItems.length && !loading" class="case-plain-btn" @click="goCreatePlain">新建空白任务</el-button>
  </div>
</template>
<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import type { CaseItem } from '@contracts/types'
import { listCases } from '@/api/m3/cases'
import { isAbortError } from '@/api/m3/http'
import GoalInput from './GoalInput.vue'
import CaseParamForm from './CaseParamForm.vue'
import { renderGoalTemplate } from '../presentation'
import CaseCard from './CaseCard.vue'
import { apiErrorMessage } from '../errorMessages'
import { buildGoalCreateQuery, buildTaskCreateLocation, GOAL_MAX_LENGTH } from '../createFlow'
defineProps<{ inline?: boolean }>()
const router = useRouter()
const editingId = ref(''), values = ref<Record<string, string>>({})
function toggleParams(item: CaseItem): void {
  editingId.value = editingId.value === item.caseId ? '' : item.caseId
  values.value = Object.fromEntries((item.params ?? []).map(p => [p.key, p.defaultValue ?? '']))
}
function validParams(item: CaseItem): boolean {
  return (item.params ?? []).every(p => {
    const value = (values.value[p.key] ?? '').trim()
    return !value ? !p.required : p.type !== 'select' || !p.options?.length || p.options.includes(value)
  })
}
const goal = ref(''), caseItems = ref<CaseItem[]>([]), loading = ref(false), loadError = ref('')
let controller: AbortController | null = null, loadSeq = 0
const canCreateWithGoal = computed(() => goal.value.trim().length > 0 && goal.value.trim().length <= GOAL_MAX_LENGTH)
async function reload(): Promise<void> {
  const mySeq = ++loadSeq
  controller?.abort()
  const abort = new AbortController()
  controller = abort
  loading.value = true
  loadError.value = ''
  try {
    const res = await listCases(abort.signal)
    if (mySeq !== loadSeq) return
    const items = Array.isArray(res?.items) ? res.items : []
    editingId.value = ''
    caseItems.value = items.filter((c): c is CaseItem => Boolean(c && c.caseId && c.title))
  } catch (err) {
    if (isAbortError(err) || mySeq !== loadSeq) return
    loadError.value = apiErrorMessage(err, '案例加载失败，请稍后重试')
  } finally { if (mySeq === loadSeq) loading.value = false }
}
function goCreateWithGoal(): void {
  if (!canCreateWithGoal.value) return
  // 与后端契约一致：最多 2000 字，整段带到创建页，不再截断到 1500。
  const query = buildGoalCreateQuery(goal.value)
  if (!query) return
  void router.push(buildTaskCreateLocation(query))
}
function goCreatePlain(): void { void router.push({ name: 'task-create' }) }
function goCreateWithCase(caseItem: CaseItem): void {
  const query: Record<string, string> = { caseId: caseItem.caseId }
  if (editingId.value === caseItem.caseId) {
    if (!validParams(caseItem)) return
    query.params = JSON.stringify(values.value)
  }
  // 已填写的目标完整带到创建页：创建页在「手写目标 + caseId」并存时保留手写目标并提示可重新生成，避免点案例时非预期丢失用户输入；目标为空时仍按案例模板自动生成。
  const goalQuery = buildGoalCreateQuery(goal.value)
  if (goalQuery) query.goal = goalQuery.goal
  void router.push(buildTaskCreateLocation(query))
}
onBeforeUnmount(() => {
  loadSeq++
  controller?.abort()
})
onMounted(() => { void reload() })
</script>
<style scoped>
.case-library { display: grid; grid-template-columns: minmax(0, 1fr); gap: 12px; min-width: 0; }
.case-library-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; min-height: 0; margin: 0; padding: 0 2px; }
.case-library-head strong { color: var(--ink); font-size: 17px; font-weight: 600; line-height: 1.3; letter-spacing: -0.02em; }
.case-library-head .reload-cases.el-button { margin: 0; min-height: 36px; padding: 0 12px; border-radius: var(--radius-pill); color: var(--muted);
  font-size: 13px; font-weight: 550; }
.case-library-head .reload-cases.el-button:hover { background: var(--hover); color: var(--ink); }
.case-library-alert { margin: 0; }
.case-empty { margin: 0; padding: 16px 4px; color: var(--muted); font-size: 13px; line-height: 1.6; }
.case-list { display: grid; padding: 5px; border: 1px solid var(--line); border-radius: 20px; background: var(--paper);
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.03); }
.case-list, .case-config { min-width: 0; grid-template-columns: minmax(0, 1fr); }
.case-row { min-width: 0; display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; }
.case-row + .case-row { border-top: 1px solid var(--line); }
.adjust-case.el-button { color: var(--action-text); min-height: 44px; margin: 0; font-size: 13px; }
.case-config { grid-column: 1 / -1; display: grid; gap: 12px; padding: 12px; color: var(--muted); }
.goal-preview { margin: 0; color: var(--ink); font-size: 14px; line-height: 1.6; overflow-wrap: anywhere; white-space: pre-wrap; }
.case-config > .el-button { justify-self: end; min-height: 40px; }
.case-direct.goal-compose { padding: clamp(16px, 3vw, 24px); margin-bottom: 12px; }
.goal-compose h2 { margin: 0; color: var(--ink); font-size: clamp(19px, 2vw, 23px); font-weight: 600; letter-spacing: -.025em; }
.goal-compose .case-direct-body { border-top: none; }
@media (max-width: 480px) {
  .case-row :deep(.case-arrow) { display: none; }
  .adjust-case.el-button { padding-inline: 8px; }
  .case-config > .el-button { justify-self: stretch; }
}
.case-direct { padding: 0 16px; border: 1px solid var(--line); border-radius: 20px; background: var(--paper); box-shadow: 0 1px 2px rgba(15, 23, 42, 0.03);
  transition: border-color 0.16s ease; }
.case-direct[open] { padding-bottom: 16px; }
.case-direct summary { display: flex; align-items: center; gap: 12px; min-height: 62px; padding: 10px 0; list-style: none; cursor: pointer; }
.case-direct summary::-webkit-details-marker { display: none; }
.case-direct summary:hover strong { color: var(--action-text); }
.summary-copy { display: grid; flex: 1; gap: 1px; min-width: 0; }
.summary-copy strong { color: var(--ink); font-size: 14px; font-weight: 600; line-height: 1.4; letter-spacing: -0.01em; transition: color 0.16s ease; }
.summary-copy small { color: var(--muted); font-size: 12px; line-height: 1.45; }
.summary-chevron { flex: none; width: 8px; height: 8px; margin-right: 4px; border-right: 1.6px solid var(--muted); border-bottom: 1.6px solid var(--muted);
  transform: rotate(45deg) translateY(-1px); transition: transform 0.18s ease; }
.case-direct[open] .summary-chevron { transform: rotate(225deg) translateY(-1px); }
.case-direct-body { padding-top: 14px; border-top: 1px solid var(--line); }
.case-direct-body :deep(.goal-examples) { margin-top: 2px; }
.case-plain-btn { justify-self: start; }
@media (max-width: 700px) {
  .case-library-head strong { font-size: 16px; }
  .case-direct { padding-inline: 14px; }
  .case-direct summary { min-height: 64px; }
  .summary-copy small { display: none; }
}
@media (prefers-reduced-motion: reduce) { .case-direct, .summary-copy strong, .summary-chevron { transition: none; } }
</style>
