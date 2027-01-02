<template>
  <div class="desk" :class="{ divided: !compact && !collapsed && selected }" :style="{ '--list-width': listWidth + 'px' }">
    <section id="task-list" class="task-list-page">
      <div class="queue-head" :class="{ 'is-first': isFirstVisit }">
        <header class="console-heading">
          <div class="heading-copy"><h1>任务</h1><p v-if="isFirstVisit" class="heading-sub">写下目标或选择案例，确认设置后开始运行。</p></div>
          <div v-if="!isFirstVisit" class="console-actions heading-actions">
            <el-button class="cases-btn" text @click="showCases = true"><StudioIcon name="book" class="book-icon" /> 案例库 </el-button>
            <el-button type="primary" class="create-task" :icon="Plus" title="新建任务" aria-label="新建任务" @click="goCreate">
              <span class="create-label">新建任务</span>
            </el-button>
          </div>
        </header>
        <div v-if="!isFirstVisit" class="tools">
          <div class="toolbar">
            <div class="search">
              <el-input v-model="keywordInput" clearable aria-label="搜索标题或目标" placeholder="搜索标题或目标"
                @keyup.enter="applyFilters" @clear="onKeywordClear" @focus="filterPopover?.hide()">
                <template #prefix>
                  <button type="button" aria-label="搜索" @click="applyFilters"><el-icon><Search /></el-icon></button>
                </template>
              </el-input>
            </div>
            <el-popover ref="filterPopover" trigger="click" width="225" placement="bottom-end">
              <template #reference>
                <el-button class="filter-btn" :class="{ active: statusFilter.length > 0 }" title="筛选状态" aria-label="筛选状态">
                  <StudioIcon name="tune" />
                  <span v-if="statusFilter.length" class="filter-count">{{ statusFilter.length }}</span>
                </el-button></template>
              <el-checkbox-group v-model="statusFilter" class="status-checks" @change="applyFilters">
                <el-checkbox v-for="opt in RUN_STATUS_OPTIONS" :key="opt.value" :value="opt.value">{{ opt.label }}</el-checkbox>
              </el-checkbox-group>
              <el-button text type="primary" class="filter-reset" @click="resetFilters">重置筛选</el-button>
            </el-popover>
          </div>
          <div class="tabs segmented">
            <button v-for="f in filters" :key="f.label" :aria-pressed="statusFilter.join() === f.values.join()"
              @click="setFilter(f.values)">
              {{ f.label }}
              <span v-if="f.values[0] === 'WAITING_CONFIRM' && pendingCount" class="count">{{ pendingCount }}</span>
            </button>
          </div>
        </div>
      </div>
      <div v-if="isFirstVisit" class="first"><CaseLibrary class="first-library" inline /></div>
      <template v-else>
        <el-alert v-if="loadError" type="error" :title="loadError" :closable="false">
          <el-button text @click="reload">重试</el-button>
        </el-alert>
        <div v-else v-loading="loading && !!tasks.length" class="records">
          <div v-if="loading && !tasks.length" class="skeletons" aria-label="正在加载任务">
            <el-skeleton v-for="i in 5" :key="i" animated :rows="1" />
          </div>
          <template v-for="(row, index) in tasks" :key="row.taskId">
            <h2 v-if="!index || dates[index] !== dates[index - 1]" class="date-label">{{ dates[index] }}</h2>
            <div class="record" :class="{ active: !compact && !collapsed && selected?.taskId === row.taskId }" @click="onRowClick(row)">
              <span class="origin" :class="row.source">
                <StudioIcon :name="row.source === 'WORKFLOW' ? 'flow' : row.source === 'EVAL' ? 'chart' : 'pen'" />
              </span>
              <div class="info">
                <button class="row-title" :aria-pressed="!compact && !collapsed ? selected?.taskId === row.taskId : undefined"
                  :title="row.title" @keydown.up.prevent="focusRow($event, -1)"
                  @keydown.down.prevent="focusRow($event, 1)" @click.stop="onRowClick(row)">
                  {{ row.title }}
                </button>
                <span class="details" :title="formatSteps(row.stepsUsed, row.maxSteps) + ' 步'">
                  {{ taskSourceLabel(row.source) }} · {{ row.stepsUsed ?? '—' }} 步 ·
                  {{ formatDuration(row.durationMs) }}
                </span>
              </div>
              <span v-if="collapsed && !compact" class="summary" :title="row.resultSummary || ''">
                {{ truncateText(row.resultSummary || '—', 120) }}
              </span>
              <div class="meta">
                <time class="row-time" :title="'创建于 ' + formatDateTime(row.createdAt)">{{ createdTime(row.createdAt) }}</time>
                <RunStatusTag :status="row.status" />
              </div>
              <button v-if="!compact" class="open-detail" :aria-label="'打开详情 ' + row.title"
                :title="'打开详情 · ' + formatDateTime(row.createdAt)" @click.stop="goDetail(row)">
                <el-icon><ArrowRight /></el-icon>
              </button>
            </div></template>
          <div v-if="!loading && !tasks.length" class="empty">
            <WindowSketch mode="search" />
            <div class="empty-copy"><strong>没有符合条件的任务</strong><span>换个关键词，或重置筛选条件再试试。</span></div>
            <el-button @click="resetFilters">重置筛选</el-button>
          </div>
        </div>
        <div class="pager">
          <span>共 {{ total }} 项任务</span>
          <div class="console-actions">
            <el-button :icon="Refresh" :loading="loading" aria-label="刷新列表" title="刷新列表" @click="reload" />
            <el-button v-if="collapsed && !compact" :icon="Expand" title="显示任务预览" aria-label="显示任务预览" @click="collapsed = false" />
          </div>
          <el-pagination v-if="total > 10 || size > 10" size="small" :current-page="page + 1" :page-size="size"
            :total="total" :pager-count="5" :disabled="loading" :page-sizes="[10, 20, 50]"
            layout="sizes, prev, pager, next" @current-change="onPageChange" @size-change="onSizeChange" />
        </div></template>
    </section>
    <PaneDivider v-if="selected && !collapsed && !compact && maxWidth > 326" v-model="customWidth"
      controls="task-list" label="任务列表宽度" class="list-divider" :initial="listWidth" :min="326" :max="maxWidth" />
    <TaskPreview v-if="selected && !collapsed && !compact" :row="selected" @collapse="collapsed = true" @refresh="reload" />
    <el-dialog class="form-dialog" v-model="showCases" width="min(520px, 92vw)" title="案例库" destroy-on-close><CaseLibrary /></el-dialog>
  </div>
</template>
<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import type { RunStatus, TaskSummary } from '@contracts/types'
import { isAbortError } from '@/api/m3/http'
import { listTasks } from '@/api/m3/tasks'
import { ArrowRight, Expand, Plus, Refresh, Search } from '@element-plus/icons-vue'
import WindowSketch from '@/components/WindowSketch.vue'
import PaneDivider from '@/components/PaneDivider.vue'
import StudioIcon from '@/components/StudioIcon.vue'
import { sidebarCollapsed, taskCount } from '@/composables/workspace'
import CaseLibrary from './components/CaseLibrary.vue'
import TaskPreview from './components/TaskPreview.vue'
import RunStatusTag from './components/RunStatusTag.vue'
import { RUN_STATUS_OPTIONS, formatDateTime, formatDuration, formatSteps, taskSourceLabel, truncateText } from './presentation'
import { apiErrorMessage } from './errorMessages'
const router = useRouter()
const keywordInput = ref(''), appliedKeyword = ref(''), statusFilter = ref<RunStatus[]>([]), page = ref(0)
const size = ref(10), total = ref(0), pendingCount = ref(0), tasks = ref<TaskSummary[]>([])
const loading = ref(false), loadError = ref('')
let controller: AbortController | null = null, loadSeq = 0
const filterPopover = ref<{ hide: () => void }>()
function dismissFilter(event: KeyboardEvent) { if (event.key === 'Escape') filterPopover.value?.hide() }
const showCases = ref(false), collapsed = ref(false), narrow = window.matchMedia('(max-width: 980px)')
const compact = ref(narrow.matches), viewportWidth = ref(window.innerWidth), customWidth = ref<number>()
const maxWidth = computed(() => Math.max(326,
    Math.min(540, viewportWidth.value - (sidebarCollapsed.value ? 78 : viewportWidth.value <= 1220 ? 193 : 230) - 442)))
const listWidth = computed(() =>
  Math.min(maxWidth.value, customWidth.value ?? Math.round(Math.min(480, Math.max(350, viewportWidth.value * 0.285)))))
function focusRow(event: KeyboardEvent, delta: number) {
  const button = event.currentTarget as HTMLButtonElement
  const rows = Array.from(button.closest('.records')?.querySelectorAll<HTMLButtonElement>('.row-title') ?? [])
  const next = rows[rows.indexOf(button) + delta]
  if (!next) return
  next.focus()
  next.closest('.record')?.scrollIntoView({ block: 'nearest' })
  if (!compact.value && !collapsed.value) next.click()
}
// 只给服务端返回的当前页加日期标题，不改变搜索、分页或排序。
const dates = computed(() => {
  const now = new Date(), today = formatDateTime(now.getTime()).slice(0, 10)
  now.setDate(now.getDate() - 1)
  const yesterday = formatDateTime(now.getTime()).slice(0, 10)
  return tasks.value.map((t) => {
    const date = formatDateTime(t.createdAt).slice(0, 10)
    if (date === '—') return '时间未知'
    if (date === today) return '今天'
    if (date === yesterday) return '昨天'
    if (date.slice(0, 4) !== today.slice(0, 4)) return date
    return Number(date.slice(5, 7)) + ' 月 ' + Number(date.slice(8, 10)) + ' 日'
  })
})
const selectedId = ref('')
const selected = computed(() => tasks.value.find((t) => t.taskId === selectedId.value) ?? tasks.value[0])
const filters: { label: string; values: RunStatus[] }[] = [{ label: '全部', values: [] },
  { label: '运行中', values: ['RUNNING'] }, { label: '待确认', values: ['WAITING_CONFIRM'] },
  { label: '异常', values: ['FAILED', 'WAITING_CONFIG'] }, ]
const isFirstVisit = computed(() =>
    !loading.value && !loadError.value && !total.value && !appliedKeyword.value && !statusFilter.value.length &&
    page.value === 0)
function createdTime(ts?: number | null) {
  const date = formatDateTime(ts)
  return date === '—' ? date : date.slice(11, 16)
}
function setFilter(values: RunStatus[]) { statusFilter.value = [...values]; applyFilters() }
function resize() { compact.value = narrow.matches; viewportWidth.value = window.innerWidth }
async function fetchTasks(): Promise<void> {
  appliedKeyword.value = keywordInput.value.trim()
  const mySeq = ++loadSeq
  controller?.abort()
  const abort = new AbortController()
  controller = abort
  loading.value = true
  loadError.value = ''
  // 角标始终取整个项目的待确认总数，不能从当前分页推算。
  void listTasks({ statuses: ['WAITING_CONFIRM'], size: 1 }, abort.signal).then((data) => { if (mySeq === loadSeq) pendingCount.value = data.total })
   .catch(() => { if (mySeq === loadSeq) pendingCount.value = 0 })
  try {
    const res = await listTasks({
        page: page.value, size: size.value, statuses: statusFilter.value.slice(), keyword: appliedKeyword.value },
      abort.signal)
    if (mySeq !== loadSeq) return
    const items = Array.isArray(res?.items) ? res.items : []
    tasks.value = items
    const resTotal = typeof res?.total === 'number' && Number.isFinite(res.total) ? res.total : items.length
    total.value = Math.max(0, resTotal)
    if (!appliedKeyword.value && !statusFilter.value.length) taskCount.value = total.value
  } catch (err) {
    if (isAbortError(err) || mySeq !== loadSeq) return
    loadError.value = apiErrorMessage(err, '任务列表加载失败，请稍后重试')
    tasks.value = []
    total.value = 0
  } finally { if (mySeq === loadSeq) loading.value = false }
}
function reload(): Promise<void> { return fetchTasks() }
function applyFilters(): void {
  page.value = 0
  void fetchTasks()
}
function onKeywordClear(): void { keywordInput.value = ''; applyFilters() }
function resetFilters(): void {
  filterPopover.value?.hide()
  keywordInput.value = ''
  statusFilter.value = []
  page.value = 0
  size.value = 10
  void fetchTasks()
}
function onPageChange(nextOneBased: number): void {
  const next = Math.max(0, nextOneBased - 1)
  if (next === page.value) return
  page.value = next
  void fetchTasks()
}
function onSizeChange(nextSize: number): void {
  size.value = nextSize
  page.value = 0
  void fetchTasks()
}
function onRowClick(row: TaskSummary): void {
  if (!row || !row.taskId) return
  if (!compact.value && !collapsed.value) selectedId.value = row.taskId
  else if (row.status === 'WAITING_CONFIRM') goApproval(row)
  else goDetail(row)
}
function goDetail(row: TaskSummary): void { void router.push({ name: 'task-detail', params: { id: row.taskId } }) }
function goApproval(row: TaskSummary): void { void router.push({ name: 'approval', params: { id: row.taskId } }) }
function goCreate(): void { void router.push({ name: 'task-create' }) }
onBeforeUnmount(() => {
  document.removeEventListener('keydown', dismissFilter)
  taskCount.value = null
  window.removeEventListener('resize', resize)
  loadSeq++
  controller?.abort()
})
onMounted(() => {
  document.addEventListener('keydown', dismissFilter)
  window.addEventListener('resize', resize)
  void fetchTasks()
})
</script>
<style scoped>
.desk { --page-bg: var(--canvas); --head-bg: color-mix(in srgb, var(--canvas) 88%, transparent); background: var(--page-bg);
  min-height: calc(100dvh - var(--nav-height)); }
.desk.divided { --page-bg: var(--alt); --head-bg: color-mix(in srgb, var(--alt) 88%, transparent); display: grid; position: relative;
  grid-template-columns: var(--list-width) minmax(0, 1fr); height: 100dvh; }
.task-list-page { --gap: 20px; width: 100%; max-width: 940px; margin: 0 auto; min-width: 0; }
.divided .task-list-page { display: flex; flex-direction: column; max-width: none; margin: 0; overflow-y: auto; border-right: 1px solid var(--line);
  scrollbar-width: thin; }
.divided .task-list-page > * { flex: none; }
.task-list-page > .el-alert { margin: 14px var(--gap) 0; border-radius: 16px; }
.queue-head { position: sticky; z-index: 9; top: var(--nav-height); padding: 32px var(--gap) 14px; background: var(--head-bg);
  -webkit-backdrop-filter: saturate(150%) blur(18px); backdrop-filter: saturate(150%) blur(18px); border-bottom: 1px solid transparent; }
@supports not ((backdrop-filter: blur(1px)) or (-webkit-backdrop-filter: blur(1px))) { .queue-head { background: var(--page-bg); } }
.queue-head:not(.is-first) { border-bottom-color: var(--line); }
.console-heading { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 10px 16px; margin: 0 0 18px; }
.heading-copy { display: grid; gap: 8px; min-width: 0; }
.console-heading h1 { margin: 0; line-height: 1.1; }
.heading-sub { margin: 0 !important; max-width: 40ch; color: var(--muted); font-size: 15px; line-height: 1.55; letter-spacing: -0.01em; }
.heading-actions { display: flex; align-items: center; gap: 4px; flex: none; }
.heading-actions .cases-btn.el-button { height: 40px; min-height: 40px; margin: 0; padding: 0 12px; border-radius: var(--radius-pill); color: var(--ink);
  font-size: 14px; font-weight: 550; }
.heading-actions .cases-btn.el-button:hover { background: var(--hover); color: var(--ink); }
.book-icon { width: 17px; height: 17px; margin-right: 6px; }
.heading-actions .create-task.el-button { height: 40px; min-height: 40px; margin: 0; padding: 0 17px; font-size: 14px; font-weight: 550;
  letter-spacing: -0.01em; }
.create-task :deep(.el-icon) { font-size: 15px; }
.create-task :deep(.el-icon + span) { margin-left: 5px; }
.tools { display: grid; gap: 10px; }
.toolbar { display: flex; align-items: center; gap: 8px; }
.search { flex: 1; min-width: 0; }
.search :deep(.el-input__wrapper) { min-height: 40px; padding: 0 8px 0 10px; border: 1px solid transparent; border-radius: 12px; background: var(--soft);
  box-shadow: none; transition: background-color 0.16s ease, border-color 0.16s ease, box-shadow 0.16s ease; }
[data-theme='dark'] .search :deep(.el-input__wrapper), .dark .search :deep(.el-input__wrapper) { background: var(--paper); }
.search :deep(.el-input__wrapper:hover) { background: color-mix(in srgb, var(--soft) 62%, var(--paper)); }
.search :deep(.el-input__wrapper.is-focus) { background: var(--paper); border-color: color-mix(in srgb, var(--action) 70%, transparent);
  box-shadow: var(--focus-ring); }
.search :deep(.el-input__inner) { height: 38px; line-height: 38px; color: var(--ink); font-size: 14px; }
.search :deep(.el-input__inner::placeholder) { color: var(--muted); }
.search :deep(.el-input__prefix-inner button) { display: inline-flex; align-items: center; justify-content: center; width: 28px; height: 32px;
  margin-right: 1px; padding: 0; border: 0; border-radius: 8px; background: none; color: var(--muted); cursor: pointer; }
.search :deep(.el-input__prefix-inner button:hover) { color: var(--ink); }
.search :deep(.el-input__prefix-inner button .el-icon) { font-size: 16px; }
.search :deep(.el-input__suffix-inner) { gap: 2px; }
.toolbar .filter-btn.el-button { position: relative; flex: none; width: 40px; height: 40px; min-height: 40px; margin: 0; padding: 0;
  border: 1px solid transparent; border-radius: 12px; background: var(--soft); color: var(--ink); box-shadow: none; }
[data-theme='dark'] .toolbar .filter-btn.el-button, .dark .toolbar .filter-btn.el-button { background: var(--paper); }
.toolbar .filter-btn.el-button:hover { background: var(--hover); color: var(--ink); }
.toolbar .filter-btn.el-button.active { background: var(--action-soft); color: var(--action-text);
  border-color: color-mix(in srgb, var(--action) 14%, transparent); }
.toolbar .filter-btn.el-button .studio-icon, .toolbar .filter-btn.el-button svg { width: 18px; height: 18px; }
.filter-count { display: inline-block; margin-left: 3px; min-width: 15px; height: 15px; padding: 0 4px; border-radius: var(--radius-pill);
  background: var(--action); color: #fff; font-size: 10px; font-weight: 650; line-height: 15px; text-align: center; font-variant-numeric: tabular-nums; }
.status-checks { display: grid; gap: 2px; margin-bottom: 6px; }
.filter-reset { margin-top: 2px; }
.tabs.segmented { display: flex; align-items: center; gap: 2px; width: 100%; padding: 3px; border-radius: 13px; background: var(--soft); }
[data-theme='dark'] .tabs.segmented, .dark .tabs.segmented { background: var(--paper); }
.tabs.segmented button { flex: 1 1 0; min-width: 0; min-height: 34px; padding: 0 6px; border: 0; border-radius: 10px; background: transparent;
  color: var(--muted); font-size: 13px; font-weight: 550; letter-spacing: -0.005em; display: inline-flex; align-items: center; justify-content: center;
  gap: 5px; white-space: nowrap; cursor: pointer; transition: background-color 0.18s ease, color 0.18s ease, box-shadow 0.18s ease; }
.tabs.segmented button:hover { color: var(--ink); }
.tabs.segmented button[aria-pressed='true'] { background: var(--paper); color: var(--ink); font-weight: 600;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.08), 0 0 0 0.5px rgba(0, 0, 0, 0.04); }
.count { min-width: 17px; height: 17px; padding: 0 5px; border-radius: var(--radius-pill); background: var(--action-soft); color: var(--action-text);
  font-size: 11px; font-weight: 600; line-height: 17px; text-align: center; font-variant-numeric: tabular-nums; }
.tabs.segmented button[aria-pressed='true'] .count { background: var(--action); color: #fff; }
.records { margin: 16px var(--gap) 0; padding: 6px; min-height: 100px; background: var(--paper); border: 1px solid var(--line); border-radius: 24px;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.03); }
.divided .records { margin: 0; padding: 0 10px; background: transparent; border: 0; border-radius: 0; box-shadow: none; }
.records :deep(.el-loading-mask) { border-radius: inherit; }
.records > :first-child { margin-top: 0; }
.record { position: relative; display: flex; align-items: center; gap: 12px; min-height: 68px; padding: 10px 10px 10px 12px; border-radius: 16px;
  cursor: pointer; transition: background-color 0.16s ease, box-shadow 0.16s ease; }
.record::after { content: ''; position: absolute; left: 62px; right: 12px; bottom: 0; height: 1px; background: var(--line); opacity: 0.8;
  pointer-events: none; transition: opacity 0.16s ease; }
.record:last-child::after, .record:has(+ .date-label)::after, .record.active::after, .record:has(+ .active)::after, .record:hover::after, .record:hover + .record::after, .record:focus-within::after { opacity: 0; }
.record:hover, .record:focus-within { background: var(--hover); }
.record.active { background: var(--picked); box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--action) 13%, transparent); }
.record.active:hover, .record.active:focus-within { background: var(--picked); }
.origin { display: grid; place-items: center; flex: none; width: 38px; height: 38px; border-radius: 12px; background: var(--soft); color: var(--muted);
  font-size: 17px; transition: background-color 0.16s ease, color 0.16s ease; }
.origin .studio-icon, .origin svg { width: 18px; height: 18px; }
.record:hover .origin { background: color-mix(in srgb, var(--paper) 78%, transparent); color: var(--ink); }
.record.active .origin { background: color-mix(in srgb, var(--paper) 72%, transparent); color: var(--action-text); }
.info { flex: 1; display: grid; gap: 4px; min-width: 0; }
.row-title, .open-detail { padding: 0; border: 0; background: none; font: inherit; cursor: pointer; }
.row-title { text-align: left; color: var(--ink); font-size: 14.5px; font-weight: 600; line-height: 1.42; letter-spacing: -0.01em; text-overflow: ellipsis;
  overflow: hidden; white-space: nowrap; }
.row-title:hover { color: var(--action-text); }
.row-title:focus-visible { outline-offset: 3px; border-radius: 4px; }
.details, .summary { color: var(--muted); font-size: 12.5px; line-height: 1.4; white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
  font-variant-numeric: tabular-nums; }
.summary { flex: 1 1 180px; min-width: 0; padding-left: 4px; border-left: 1px solid var(--line); font-size: 13px; }
.meta { display: grid; justify-items: end; gap: 5px; flex: none; text-align: right; color: var(--muted); font-size: 12px; }
.row-time { line-height: 1.3; color: var(--muted); font-variant-numeric: tabular-nums; }
.meta :deep(.status-tag) { padding: 3px 8px; border-radius: var(--radius-pill); font-size: 11.5px; font-weight: 550; gap: 4px; line-height: 1.35; }
.meta :deep(.status-tag .el-icon) { font-size: 13px; }
.open-detail { display: inline-flex; align-items: center; justify-content: center; flex: none; width: 30px; height: 30px; margin-right: -2px;
  border-radius: var(--radius-pill); color: var(--muted); opacity: 0.55; transition: opacity 0.16s ease, background-color 0.16s ease, color 0.16s ease; }
.open-detail .el-icon { font-size: 15px; }
.record:hover .open-detail, .open-detail:focus-visible { opacity: 1; }
.open-detail:hover { background: color-mix(in srgb, var(--ink) 6%, transparent); color: var(--ink); }
.date-label { display: flex; align-items: center; gap: 10px; padding: 14px 12px 6px; margin: 0; color: var(--muted); font-size: 12px; font-weight: 600;
  letter-spacing: 0.01em; }
.date-label::after { content: ''; flex: 1; height: 1px; background: var(--line); opacity: 0.7; }
.record + .date-label { margin-top: 4px; padding-top: 18px; }
.skeletons { display: grid; gap: 22px; padding: 22px 16px; }
.skeletons :deep(.el-skeleton__item) { border-radius: 8px; }
.empty { display: grid; justify-items: center; gap: 12px; padding: 56px 20px 64px; color: var(--muted); font-size: 14px; text-align: center; }
.empty :deep(.empty-sketch), .empty :deep(.illustration), .empty :deep(.window-sketch) { width: 104px; max-width: 100%; height: auto; margin-bottom: 2px;
  color: var(--muted); }
.empty-copy { display: grid; gap: 4px; max-width: 28ch; }
.empty-copy strong { color: var(--ink); font-size: 15px; font-weight: 600; letter-spacing: -0.01em; }
.empty-copy span { font-size: 13px; line-height: 1.55; }
.empty .el-button { margin-top: 4px; }
.pager { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 8px 12px; padding: 14px var(--gap) 36px;
  color: var(--muted); font-size: 13px; font-variant-numeric: tabular-nums; }
.pager > span { padding-left: 4px; }
.pager .console-actions { display: flex; align-items: center; gap: 2px; margin-left: auto; }
.pager .el-button { width: 36px; height: 36px; min-height: 36px; margin: 0; padding: 0; border: 0; border-radius: var(--radius-pill);
  background: transparent; color: var(--muted); box-shadow: none; }
.pager .el-button:hover { background: var(--hover); color: var(--ink); }
.pager .el-pagination { width: 100%; justify-content: center; }
.divided .pager { position: sticky; bottom: 0; z-index: 4; margin-top: auto; padding: 8px 16px 10px; background: var(--head-bg);
  -webkit-backdrop-filter: saturate(150%) blur(16px); backdrop-filter: saturate(150%) blur(16px); box-shadow: 0 -1px var(--line); row-gap: 4px;
  font-size: 12px; }
.first { display: grid; gap: 18px; width: 100%; padding: 4px var(--gap) 48px; }
.divided .queue-head { padding: 22px 16px 12px; }
.divided .console-heading { margin-bottom: 14px; }
.divided .heading-actions .cases-btn.el-button { padding-inline: 9px; }
.divided .heading-actions .create-task.el-button { padding-inline: 14px; }
.divided .tabs.segmented button { font-size: 12.5px; }
.divided .record { scroll-margin-block: 175px 86px; }
.divided .date-label { padding-inline: 12px; }
.list-divider { left: calc(var(--list-width) - 5px); }
@media (max-width: 900px) { .summary { display: none; } }
@media (max-width: 700px) {
  .task-list-page { --gap: 16px; }
  .queue-head { padding: 20px var(--gap) 12px; }
  .console-heading { align-items: center; margin-bottom: 14px; gap: 8px 10px; }
  .heading-copy { gap: 6px; }
  .heading-sub { font-size: 13.5px; }
  .heading-actions { gap: 0; }
  .heading-actions .cases-btn.el-button { height: 44px; min-height: 44px; padding: 0 8px; }
  .heading-actions .create-task.el-button { height: 44px; min-height: 44px; padding: 0 16px; }
  .search :deep(.el-input__wrapper) { min-height: 44px; padding-inline: 10px 6px; }
  .search :deep(.el-input__inner) { height: 42px; line-height: 42px; font-size: 16px; }
  .toolbar .filter-btn.el-button { width: 44px; height: 44px; min-height: 44px; }
  .tabs.segmented { border-radius: 14px; }
  .tabs.segmented button { min-height: 42px; font-size: 13.5px; }
  .records { margin: 12px var(--gap) 0; padding: 0; background: transparent; border: 0; border-radius: 0; box-shadow: none; }
  .skeletons { padding: 18px 14px; background: var(--paper); border: 1px solid var(--line); border-radius: 18px; }
  .date-label { padding: 14px 4px 8px; }
  .date-label::after { opacity: 0.55; }
  .record { min-height: 76px; gap: 11px; margin-bottom: 8px; padding: 12px; background: var(--paper); border: 1px solid var(--line); border-radius: 18px;
    box-shadow: 0 1px 2px rgba(15, 23, 42, 0.025); }
  .record:last-child { margin-bottom: 0; }
  .record::after { display: none; }
  .record:hover, .record:focus-within { background: var(--paper); }
  .record.active { background: var(--picked); border-color: color-mix(in srgb, var(--action) 16%, transparent); box-shadow: none; }
  .record:hover .origin { background: var(--soft); color: var(--muted); }
  .record.active .origin { background: var(--action-soft); color: var(--action-text); }
  .origin { width: 36px; height: 36px; border-radius: 11px; }
  .row-title { display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; white-space: normal; overflow-wrap: anywhere; font-size: 15px; }
  .details { font-size: 12px; }
  .meta :deep(.status-tag) { padding: 3px 7px; font-size: 11px; }
  .open-detail { display: none; }
  .pager { padding: 14px var(--gap) 28px; }
  .empty { padding: 44px 16px 48px; background: var(--paper); border: 1px solid var(--line); border-radius: 20px; }
  .first { gap: 14px; padding: 0 var(--gap) 36px; }
}
@media (max-width: 380px) {
  .task-list-page { --gap: 14px; }
  .tabs.segmented button { font-size: 12.5px; gap: 3px; padding: 0 3px; }
  .heading-actions .cases-btn.el-button { padding-inline: 6px; }
  .heading-actions .create-task.el-button { padding-inline: 13px; }
  .book-icon { margin-right: 3px; }
  .origin { width: 32px; height: 32px; border-radius: 10px; }
  .record { gap: 9px; padding: 11px 10px; }
}
@media (max-height: 760px) {
  .queue-head { padding-top: 22px; }
  .divided .queue-head { padding-top: 16px; }
  .record { min-height: 62px; padding-block: 8px; }
  .date-label { padding-top: 10px; }
}
@media (max-height: 560px) { .divided .pager, .queue-head { position: static; } }
@media (prefers-reduced-motion: reduce) { .record, .origin, .open-detail, .tabs.segmented button { transition: none; } }
</style>
